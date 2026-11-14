package net.bigtangle.server.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Collection;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtangle.core.Block;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.BlockType;
import net.bigtangle.script.Script;
import net.bigtangle.core.ContractEventInfo;
import net.bigtangle.core.EVMTransactionInfo;
import net.bigtangle.core.OrderCancelInfo;
import net.bigtangle.core.OrderOpenInfo;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionInput;
import net.bigtangle.core.TransactionOutPoint;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.UserSettingDataInfo;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.Utils;
import net.bigtangle.exception.VerificationException;
import net.bigtangle.server.data.TransactionStatus;
import net.bigtangle.server.data.TransactionStatusRecord;
import net.bigtangle.store.BlockStoreInterface;

@Service
public class MempoolService {

    /**
     * Process-wide singleton for recovery paths that run on manually
     * constructed service instances (e.g. {@code new ServiceBaseCheck(...)} in
     * the solidify/beacon path). Those instances have no Spring injection, so
     * their optional mempool reference is null and orphaned transactions from
     * an invalidated batch block were marked DROPPED instead of re-queued.
     * Spring registers the bean here; tests may override it.
     */
    private static volatile MempoolService processInstance;

    @jakarta.annotation.PostConstruct
    public void registerProcessInstance() {
        processInstance = this;
    }

    @jakarta.annotation.PreDestroy
    public void unregisterProcessInstance() {
        if (processInstance == this) {
            processInstance = null;
        }
    }

    public static MempoolService getProcessInstance() {
        return processInstance;
    }

    /** Test hook: restore the previous process instance after a test. */
    static void setProcessInstanceForTest(MempoolService instance) {
        processInstance = instance;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    protected P2PRelayService p2pRelayService;


    private static final Logger log = LoggerFactory.getLogger(MempoolService.class);

    /**
     * Local admission cap for one client transaction. The consensus block
     * limit is much larger, but a single transaction with thousands of
     * outputs (e.g. a 10k-wallet funding tx) is one indivisible object that
     * bypasses the batch-block count/byte grouping and can OOM a small
     * validator. 1 MiB is well above normal payments/token creation.
     */
    private static final int MAX_TRANSACTION_BYTES = Integer.getInteger("server.maxTxBytes", 1024 * 1024);

    @Autowired
    private StoreService storeService;

    @Autowired
    private NetworkParameters networkParameters;

    private final ConcurrentLinkedQueue<Transaction> pendingTxns = new ConcurrentLinkedQueue<>();

    private final Map<BlockType, ConcurrentLinkedQueue<Transaction>> pendingTxnsByType = new EnumMap<>(
            BlockType.class);

    private final AtomicInteger totalSubmitted = new AtomicInteger(0);

    /**
     * Double-spend guard: outpoint -> hash of the pending tx spending it.
     * The VALUE is only a compare-token for guarded removal (each outpoint is
     * claimed exactly once — {@link #checkMempoolConflicts} rejects a second
     * spend), so storing the 32-byte hash instead of the full parsed
     * Transaction avoids pinning every submitted-but-unconfirmed tx in memory
     * (~2 GB at 200k outstanding txs).
     */
    private final ConcurrentHashMap<TransactionOutPoint, Sha256Hash> spentOutpoints = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<Transaction, Set<TransactionOutPoint>> txOutpoints = new ConcurrentHashMap<>();

    /**
     * Current mempool occupancy. Tracked explicitly: {@code Queue.size()} is
     * O(n) on ConcurrentLinkedQueue and this counter also backs the admission
     * cap ({@code server.mempoolMaxTx}).
     */
    private final AtomicInteger mempoolSize = new AtomicInteger(0);

    @Autowired
    private net.bigtangle.server.config.ServerConfiguration serverConfiguration;

    private void checkCapacity() {
        if (serverConfiguration == null) {
            return;
        }
        int max = serverConfiguration.getMempoolMaxTx();
        if (max > 0 && mempoolSize.get() >= max) {
            throw new VerificationException.MempoolFullException(mempoolSize.get(), max);
        }
    }

    public void submit(Block block) {
        BlockType blockType = block.getBlockType();
        List<Transaction> txs = block.getTransactions();
        if (txs != null) {
            checkCapacity();
            ConcurrentLinkedQueue<Transaction> typeQueue = pendingTxnsByType
                    .computeIfAbsent(blockType, k -> new ConcurrentLinkedQueue<>());
            int accepted = 0;
            for (Transaction tx : txs) {
                // Only fresh txs are queued (see submitTransaction); a tx that
                // is already pending must not be queued again or the drain
                // would batch it twice and create conflicting twin blocks.
                if (checkAndAdd(tx)) {
                    pendingTxns.add(tx);
                    typeQueue.add(tx);
                    accepted++;
                }
            }
            if (accepted > 0) {
                mempoolSize.addAndGet(accepted);
                totalSubmitted.addAndGet(accepted);
            }
        }
    }

    /** Reject one indivisible oversized transaction before it reaches a block. */
    private void checkTransactionSize(Transaction tx) {
        if (MAX_TRANSACTION_BYTES <= 0) {
            return;
        }
        // bitcoinSerialize() measures the actual payload (including memo/data);
        // getMessageSize() can still hold the pre-setData length for a locally
        // built transaction.
        int size = tx.bitcoinSerialize().length;
        if (size > MAX_TRANSACTION_BYTES) {
            throw new VerificationException("Transaction too large: " + size
                    + " bytes (max " + MAX_TRANSACTION_BYTES + ")");
        }
    }

    public void submitTransaction(Transaction tx) {
        checkTransactionSize(tx);
        checkCapacity();
        // checkAndAdd returns false for a duplicate resubmission (already seen
        // this run, e.g. a client retry or a self-delivered gossip/kafka copy).
        // Only a FRESH tx must be queued: queueing the duplicate would let the
        // same transaction be drained into TWO batch blocks, which then
        // conflict (each spends the same inputs) and one is orphaned — the
        // orphaned block's tx keeps a BATCHED status forever even though the
        // twin confirmed.
        if (checkAndAdd(tx)) {
            addToPending(tx);
            if (p2pRelayService != null) {
                p2pRelayService.announceTransaction(tx);
            }
        }
    }

    /**
     * Re-enters a transaction whose block was orphaned by a reorg so it can
     * confirm on the winning chain. This is NOT a client duplicate retry — the
     * transaction is no longer pending (it was drained into the orphaned
     * block), so the {@code seenTxIds} dedup is bypassed.
     *
     * <p>Two things the normal submit path would wrongly reject here are
     * handled for recovery:
     * <ul>
     * <li>the transaction's own outpoint spend-guard (kept since its drain to
     * close the double-spend window) is released first, so the conflict check
     * does not reject its own spend;</li>
     * <li>verification is fee-relaxed — a whole-UTXO lock the chain already
     * accepted (e.g. a vault peg-in paying out exactly its input value) is
     * valid on-chain even though it pays no fee.</li>
     * </ul>
     */
    public void reSubmit(Transaction tx, BlockStoreInterface store) {
        if (isPending(tx.getHash())) {
            return;
        }
        // Refuse to re-admit a transaction already sealed in a live
        // (non-dropped) block. reSubmit is reorg recovery for ORPHANED blocks
        // (the caller marks DROPPED first); re-queueing a still-sealed tx would
        // batch it into a second block, creating conflicting twins that spend
        // the same inputs. Refusing is safe: the original sealed copy remains.
        try {
            TransactionStatusRecord record = store.getTransactionStatus(tx.getHash());
            if (record != null && isSealed(record.getStatus())) {
                log.warn("reSubmit refused: tx {} already sealed (status={}, block={}); not orphaned",
                        tx.getHash(), record.getStatus(), record.getBlockHash());
                return;
            }
        } catch (Exception e) {
            log.warn("reSubmit status check failed for tx {}, proceeding", tx.getHash(), e);
        }
        reSubmitUnsealed(tx, store);
    }

    /**
     * Re-admit a transaction from a batch block the caller has already proven
     * invalid (negative chainlength / parked by conflict detection). Its status
     * still points at that block and is therefore {@code BATCHED}, which the
     * sealed guard in {@link #reSubmit} refuses. The caller must have verified
     * that the transaction has no confirmed twin; skipping the guard is safe
     * and keeps the status untouched (it is rewritten when the tx is batched
     * again or confirmed).
     */
    public void reSubmitFromInvalidBlock(Transaction tx, BlockStoreInterface store) {
        if (isPending(tx.getHash())) {
            return;
        }
        reSubmitUnsealed(tx, store);
    }

    private void reSubmitUnsealed(Transaction tx, BlockStoreInterface store) {
        checkTransactionSize(tx);
        releaseOutpoints(tx);
        checkMempoolConflicts(tx);
        verifyTransaction(tx, store, false);
        finishCheckAndAdd(tx);
        addToPending(tx);
    }

    /** Sealed in a block that was not dropped: must not be re-admitted. */
    private static boolean isSealed(TransactionStatus status) {
        return status == TransactionStatus.BATCHED || status == TransactionStatus.IN_BLOCK
                || status == TransactionStatus.SOLID || status == TransactionStatus.CONFIRMED;
    }

    private boolean isPending(Sha256Hash txHash) {
        for (Transaction pending : pendingTxns) {
            if (pending.getHash().equals(txHash)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Releases the double-spend guard {@code spentOutpoints} holds for
     * {@code tx}'s outpoints. The guard is kept when a transaction drains into
     * a batch block (until it confirms) so a conflicting spend cannot slip into
     * a second block; when that block is later orphaned the transaction must be
     * free to re-enter the mempool.
     */
    public void releaseOutpoints(Transaction tx) {
        Set<TransactionOutPoint> ops = txOutpoints.remove(tx);
        if (ops == null || ops.isEmpty()) {
            ops = new HashSet<>();
            if (tx.getInputs() != null) {
                for (TransactionInput in : tx.getInputs()) {
                    TransactionOutPoint op = in.getOutpoint();
                    if (op != null && !op.isCoinBase()) {
                        ops.add(op);
                    }
                }
            }
        }
        for (TransactionOutPoint op : ops) {
            spentOutpoints.remove(op, tx.getHash());
        }
    }

    /**
     * Batch submit with a SHARED store: UTXO verification needs a DB read per
     * input, and opening/closing a pooled store per transaction adds hundreds
     * of checkouts to every large submit call. The caller owns the store
     * lifecycle; each tx is still fully verified and conflict-checked.
     */
    public void submitTransactions(List<Transaction> txs, BlockStoreInterface store) {
        // ATOMIC ADMISSION: a mid-payload failure (MempoolFull, single
        // conflicting item, ...) previously left the earlier half admitted
        // while clients discarded the WHOLE flush — orphaning spend-pending
        // claims whose transactions existed nowhere else, deadlocking later
        // submissions behind 'already spent by pending' until restart
        // (observed as a permanent ~4000-claim wedge on every max-load run).
        List<Transaction> added = new ArrayList<>();
        try {
            for (Transaction tx : txs) {
                checkTransactionSize(tx);
                checkCapacity();
                // Only fresh transactions are queued (see submitTransaction);
                // a duplicate in the batch must not be drained twice.
                if (checkAndAdd(tx, store)) {
                    addToPending(tx);
                    added.add(tx);
                }
            }
        } catch (Exception e) {
            for (Transaction t : added) {
                removeFromPending(t);
            }
            throw e;
        }
    }

    /** Rollback helper for atomic admission above. */
    private void removeFromPending(Transaction tx) {
        if (!pendingTxns.remove(tx)) {
            return; // duplicate no-op that was never queued
        }
        ConcurrentLinkedQueue<Transaction> typeQueue =
                pendingTxnsByType.get(getTransactionType(tx));
        if (typeQueue != null) {
            typeQueue.remove(tx);
        }
        mempoolSize.decrementAndGet();
        // Release THIS tx's spend-pending claims so honest retries succeed.
        Set<TransactionOutPoint> ops = txOutpoints.remove(tx);
        if (ops != null) {
            for (TransactionOutPoint op : ops) {
                spentOutpoints.remove(op, tx.getHash());
            }
        }
    }

    /**
     * Drop pending transactions that carry the given token. Called when a
     * stablecoin policy confirms: transfers admitted before the policy became
     * effective must not be batched against the old rules. Clients resubmit
     * and are then checked by {@code StablecoinTransferHandler} admission.
     */
    public int evictTokenTransactions(String tokenid) {
        if (tokenid == null || tokenid.isEmpty()) {
            return 0;
        }
        byte[] id;
        try {
            id = Utils.HEX.decode(tokenid);
        } catch (RuntimeException e) {
            return 0;
        }
        int removed = 0;
        for (Transaction tx : new ArrayList<>(pendingTxns)) {
            if (carriesToken(tx, id)) {
                removeFromPending(tx);
                removed++;
            }
        }
        if (removed > 0) {
            log.info("evicted {} pending transaction(s) for token {}", removed, tokenid);
        }
        return removed;
    }

    private static boolean carriesToken(Transaction tx, byte[] tokenid) {
        if (tx.getOutputs() == null) {
            return false;
        }
        for (TransactionOutput out : tx.getOutputs()) {
            if (out.getValue() != null
                    && java.util.Arrays.equals(tokenid, out.getValue().getTokenid())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Re-queue txs whose batch block failed to save AFTER they were drained.
     * They already passed verification, so skip re-checks but RESTORE the
     * conflict bookkeeping removed at drain time — otherwise the txs are lost
     * while their outpoints remain chain-valid, silently shrinking capacity.
     */
    public void requeue(Collection<Transaction> txs) {
        if (txs == null) {
            return;
        }
        // Skip txs already pending: queueing a second copy would drain it into
        // a twin block spending the same inputs.
        Set<Sha256Hash> pending = new HashSet<>();
        for (Transaction p : pendingTxns) {
            pending.add(p.getHash());
        }
        for (Transaction tx : txs) {
            if (!pending.add(tx.getHash())) {
                log.debug("requeue skipped already-pending tx {}", tx.getHash());
                continue;
            }
            pendingTxnsByType.computeIfAbsent(getTransactionType(tx),
                    k -> new ConcurrentLinkedQueue<>()).add(tx);
            pendingTxns.add(tx);
            mempoolSize.incrementAndGet();
            Set<TransactionOutPoint> ops = new HashSet<>();
            if (tx.getInputs() != null) {
                for (TransactionInput in : tx.getInputs()) {
                    TransactionOutPoint op = in.getOutpoint();
                    if (op != null && !op.isCoinBase()) {
                        ops.add(op);
                    }
                }
            }
            for (TransactionOutPoint op : ops) {
                spentOutpoints.put(op, tx.getHash());
            }
            if (!ops.isEmpty()) {
                txOutpoints.put(tx, ops);
            }
        }
    }

    private void addToPending(Transaction tx) {
        BlockType blockType = getTransactionType(tx);
        ConcurrentLinkedQueue<Transaction> typeQueue = pendingTxnsByType
                .computeIfAbsent(blockType, k -> new ConcurrentLinkedQueue<>());
        pendingTxns.add(tx);
        typeQueue.add(tx);
        mempoolSize.incrementAndGet();
        totalSubmitted.incrementAndGet();
    }

    /**
     * Submits an order transaction (buy/sell/cancel) into the typed mempool
     * queue for its order type (ORDER_OPEN / ORDER_CANCEL). Orders are
     * transactions only — no block is created here; block assembly drains the
     * typed queues via {@link #drainAllByType()}.
     *
     * @throws VerificationException if the transaction is not an order
     */
    public void submitOrder(Transaction tx) {
        BlockType blockType = getTransactionType(tx);
        if (blockType != BlockType.BLOCKTYPE_ORDER_OPEN && blockType != BlockType.BLOCKTYPE_ORDER_CANCEL) {
            throw new VerificationException("Not an order transaction: " + tx.getDataClassName());
        }
        submitTransaction(tx);
    }

    /** Snapshot of the transactions currently pending for a block type. */
    public List<Transaction> getPendingByType(BlockType blockType) {
        ConcurrentLinkedQueue<Transaction> queue = pendingTxnsByType.get(blockType);
        return queue == null ? Collections.emptyList() : new ArrayList<>(queue);
    }

    /** Number of transactions currently pending for a block type. */
    public int countByType(BlockType blockType) {
        ConcurrentLinkedQueue<Transaction> queue = pendingTxnsByType.get(blockType);
        return queue == null ? 0 : queue.size();
    }

    /**
     * Verifies and accepts a single transaction into the mempool conflict
     * bookkeeping. Returns {@code false} when the transaction is a duplicate
     * resubmission (already seen this run) — the caller must then NOT queue
     * it, or the same transaction would be drained twice into two batch
     * blocks. Throws {@link VerificationException} for conflicting or invalid
     * transactions.
     */
    private boolean checkAndAdd(Transaction tx) {
        // No store opened here: transactions without spendable inputs (e.g.
        // orders) never need one, so the open stays lazy inside
        // {@link #verifyTransaction(Transaction)}.
        if (isDuplicateResubmission(tx)) {
            return false;
        }
        checkMempoolConflicts(tx);
        verifyTransaction(tx);
        finishCheckAndAdd(tx);
        return true;
    }

    private boolean checkAndAdd(Transaction tx, BlockStoreInterface sharedStore) {
        if (isDuplicateResubmission(tx)) {
            return false;
        }
        checkMempoolConflicts(tx);
        verifyTransaction(tx, sharedStore);
        finishCheckAndAdd(tx);
        return true;
    }

    /**
     * Txid idempotency: clients legitimately retry submissions whose response
     * timed out, and input-less transactions (orders, userdata) have no
     * outpoint guard, so a retried copy otherwise passes every check again and
     * gets included MULTIPLE times in batch blocks. Observed as one ORDER_OPEN
     * block containing the same sell order three times — the matcher executes
     * one copy and the duplicates keep getOrders non-empty forever.
     */
    private final java.util.Set<Sha256Hash> seenTxIds = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<>());

    private boolean isDuplicateResubmission(Transaction tx) {
        boolean fresh = seenTxIds.add(tx.getHash());
        if (seenTxIds.size() > 100_000) {
            // Bounded memory; entries only matter until their batch confirms.
            seenTxIds.clear();
            seenTxIds.add(tx.getHash());
        }
        return !fresh;
    }

    /**
     * Mempool double-spend guard: an outpoint already pending in the mempool
     * cannot be spent again until the first spend confirms (and is then
     * rejected by the confirmed-UTXO state) or is dropped.
     */
    private void checkMempoolConflicts(Transaction tx) {
        List<TransactionInput> inputs = tx.getInputs();
        if (inputs == null) {
            return;
        }
        for (TransactionInput in : inputs) {
            TransactionOutPoint outpoint = in.getOutpoint();
            if (outpoint == null || outpoint.isCoinBase()) {
                continue;
            }
            if (spentOutpoints.containsKey(outpoint)) {
                throw new VerificationException.ConflictPossibleException(
                        "Mempool double-spend: outpoint " + outpoint + " already spent by pending tx");
            }
        }
    }

    /** Records the accepted tx's outpoints in the mempool conflict maps. */
    private void finishCheckAndAdd(Transaction tx) {
        List<TransactionInput> inputs = tx.getInputs();
        Set<TransactionOutPoint> outpoints = new HashSet<>();
        if (inputs != null) {
            for (TransactionInput in : inputs) {
                TransactionOutPoint outpoint = in.getOutpoint();
                if (outpoint == null || outpoint.isCoinBase()) {
                    continue;
                }
                outpoints.add(outpoint);
            }
        }
        for (TransactionOutPoint outpoint : outpoints) {
            spentOutpoints.put(outpoint, tx.getHash());
        }
        if (!outpoints.isEmpty()) {
            txOutpoints.put(tx, outpoints);
        }
    }

    private void verifyTransaction(Transaction tx) {
        // Lazy store open: transactions without spendable inputs (orders,
        // coinbase-like) never touch the DB, so no store is opened for them.
        if (!hasSpendableInput(tx)) {
            verifyTransaction(tx, null);
            return;
        }
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
        } catch (Exception e) {
            throw new VerificationException("Mempool: cannot open store for verification");
        }
        try {
            verifyTransaction(tx, store);
        } finally {
            try {
                store.close();
            } catch (Exception e) {
                log.warn("Error closing store in mempool verification", e);
            }
        }
    }

    private static boolean hasSpendableInput(Transaction tx) {
        List<TransactionInput> inputs = tx.getInputs();
        if (inputs == null) {
            return false;
        }
        for (TransactionInput in : inputs) {
            if (in.getOutpoint() != null && !in.getOutpoint().isCoinBase()) {
                return true;
            }
        }
        return false;
    }

    private void verifyTransaction(Transaction tx, BlockStoreInterface sharedStore) {
        verifyTransaction(tx, sharedStore, true);
    }

    /**
     * @param requireFee when false (reorg recovery of a transaction the chain
     *            already accepted) the strict fee requirement is skipped: a
     *            whole-UTXO lock (e.g. a vault peg-in that pays out exactly its
     *            input value) is valid on-chain even though it pays no fee.
     */
    private void verifyTransaction(Transaction tx, BlockStoreInterface sharedStore, boolean requireFee) {
        tx.verify();
        // Coinbase-like transactions mint value by protocol design; their value
        // conservation is validated by the reward solidity checks, not here.
        if (tx.isCoinBase()) {
            return;
        }
        List<TransactionInput> inputs = tx.getInputs();

        Map<String, net.bigtangle.core.Coin> valueIn = new HashMap<>();
        Map<String, net.bigtangle.core.Coin> valueOut = new HashMap<>();

        for (TransactionOutput out : tx.getOutputs()) {
            String tokenKey = Utils.HEX.encode(out.getValue().getTokenid());
            if (valueOut.containsKey(tokenKey)) {
                valueOut.put(tokenKey, valueOut.get(tokenKey).add(out.getValue()));
            } else {
                valueOut.put(tokenKey, out.getValue());
            }
            if (out.getValue().signum() < 0) {
                throw new VerificationException.InvalidTransactionException(
                        "Transaction output value negative");
            }
        }

        // Fetch and verify each spendable (non-coinbase) input against its UTXO.
        List<UTXO> inputUtxos = null;
        if (hasSpendableInput(tx)) {
            inputUtxos = new java.util.ArrayList<>(java.util.Collections.nCopies(inputs.size(), (UTXO) null));
            for (int index = 0; index < inputs.size(); index++) {
                TransactionInput in = inputs.get(index);
                TransactionOutPoint outpoint = in.getOutpoint();
                if (outpoint == null || outpoint.isCoinBase()) {
                    continue;
                }
                UTXO utxo;
                try {
                    utxo = sharedStore.getTransactionOutput(outpoint.getBlockHash(),
                            outpoint.getTxHash(), outpoint.getIndex());
                } catch (net.bigtangle.exception.BlockStoreException e) {
                    throw new VerificationException("Mempool: UTXO lookup failed for " + outpoint, e);
                }
                if (utxo == null) {
                    throw new VerificationException("Mempool: UTXO not found for " + outpoint);
                }
                inputUtxos.set(index, utxo);
                String tokenKey = Utils.HEX.encode(utxo.getValue().getTokenid());
                if (valueIn.containsKey(tokenKey)) {
                    valueIn.put(tokenKey, valueIn.get(tokenKey).add(utxo.getValue()));
                } else {
                    valueIn.put(tokenKey, utxo.getValue());
                }
                Script scriptPubKey = utxo.getScript();
                if (scriptPubKey == null) {
                    throw new VerificationException("Mempool: no scriptPubKey for UTXO " + outpoint);
                }
                in.getScriptSig().correctlySpends(tx, index, scriptPubKey, Script.ALL_VERIFY_FLAGS);
            }
        }

        // Value conservation: every output token must be backed by an input of
        // the same token. Runs for every transaction (even empty-input ones), so
        // a tx that creates value from nothing is rejected here exactly as the
        // block-level checkTxInputOutput would.
        boolean feePaid = false;
        for (Map.Entry<String, net.bigtangle.core.Coin> entry : valueOut.entrySet()) {
            net.bigtangle.core.Coin inVal = valueIn.get(entry.getKey());
            if (inVal == null) {
                throw new VerificationException.InvalidTransactionException(
                        "Transaction input and output values do not match");
            }
            if (entry.getValue().isBIG() && !feePaid) {
                if (inVal.compareTo(entry.getValue().add(net.bigtangle.core.Coin.FEE_DEFAULT)) >= 0) {
                    feePaid = true;
                }
            }
            if (inVal.compareTo(entry.getValue()) < 0) {
                throw new VerificationException.InvalidTransactionException(
                        "Transaction input and output values do not match");
            }
        }
        if (!feePaid) {
            net.bigtangle.core.Coin bigInput = valueIn.get(NetworkParameters.BIGTANGLE_TOKENID_STRING);
            net.bigtangle.core.Coin bigOutput = valueOut.get(NetworkParameters.BIGTANGLE_TOKENID_STRING);
            if (bigOutput == null && bigInput != null
                    && bigInput.compareTo(net.bigtangle.core.Coin.FEE_DEFAULT) >= 0) {
                feePaid = true;
            }
        }
        if (requireFee && !feePaid && valueIn.containsKey(NetworkParameters.BIGTANGLE_TOKENID_STRING)) {
            log.debug("NoFeeException reject: tx={} inputs={} valueIn={} valueOut={}",
                    tx.getHash(), inputs == null ? 0 : inputs.size(), valueIn, valueOut);
            throw new VerificationException.NoFeeException(net.bigtangle.core.Coin.FEE_DEFAULT.toString());
        }

        // Type-specific data validation mirroring the block-level
        // checkFullTypeSpecificSolidity so a mempool-accepted tx is guaranteed
        // solid (rejects, e.g., malformed orders instead of producing a
        // silently-invalid (solid=-1) block later).
        verifyTransactionData(tx);

        // Stablecoin policy is consensus state stored in confirmed blocks, so
        // it is not derivable from the transaction alone. Enforce it here too:
        // a transfer from an ineligible owner (or to an ineligible recipient)
        // must never be admitted, otherwise it would only fail later when the
        // batch block is validated. Skip ordinary BIG-only payments, which are
        // the overwhelming majority of mempool traffic.
        if (sharedStore != null && hasNonBigToken(valueIn, valueOut)) {
            try {
                if (!net.bigtangle.server.stablecoin.StablecoinTransferHandler
                        .isTransactionEligible(tx, inputUtxos, sharedStore, networkParameters)) {
                    throw new VerificationException.InvalidTransactionException(
                            "Transaction violates the stablecoin policy: " + tx.getHash());
                }
            } catch (net.bigtangle.exception.BlockStoreException e) {
                throw new VerificationException("Mempool: stablecoin policy lookup failed", e);
            }
        }
    }

    private static boolean hasNonBigToken(Map<String, net.bigtangle.core.Coin> valueIn,
            Map<String, net.bigtangle.core.Coin> valueOut) {
        for (String tokenid : valueIn.keySet()) {
            if (!NetworkParameters.BIGTANGLE_TOKENID_STRING.equals(tokenid)) {
                return true;
            }
        }
        for (String tokenid : valueOut.keySet()) {
            if (!NetworkParameters.BIGTANGLE_TOKENID_STRING.equals(tokenid)) {
                return true;
            }
        }
        return false;
    }

    private void verifyTransactionData(Transaction tx) {
        String dataClassName = tx.getDataClassName();
        if (dataClassName == null || tx.getData() == null) {
            return;
        }
        switch (dataClassName) {
        case "OrderOpen":
            verifyOrderOpenData(tx);
            break;
        case "OrderCancelInfo":
            verifyOrderCancelData(tx);
            break;
        case "ContractEventInfo":
            verifyContractEventData(tx);
            break;
        case "EVMTransactionInfo":
            verifyEVMData(tx);
            break;
        case "UserSettingDataInfo":
            verifyUserSettingData(tx);
            break;
        default:
            break;
        }
    }

    /** Mirrors {@code checkFormalOrderOpenSolidity} for a single order tx. */
    private void verifyOrderOpenData(Transaction tx) {
        try {
            OrderOpenInfo info = new OrderOpenInfo().parse(tx.getData());
            if (info.getTargetTokenid() == null) {
                throw new VerificationException.InvalidTransactionDataException("Invalid target tokenid");
            }
            if (info.getTargetValue() < 1 || info.getTargetValue() > Long.MAX_VALUE) {
                throw new VerificationException.InvalidTransactionDataException("Invalid target value");
            }
            long from = info.getValidFromTime() == null ? 0 : info.getValidFromTime();
            long to = info.getValidToTime() == null ? 0 : info.getValidToTime();
            if (to > Math.addExact(from, NetworkParameters.ORDER_TIMEOUT_MAX)) {
                throw new VerificationException.InvalidTransactionException(
                        "Order timeout exceeds maximum of " + NetworkParameters.ORDER_TIMEOUT_MAX
                                + " seconds (validFrom=" + from + ", validTo=" + to + ")");
            }
            if (!PQKey.fromPublicOnly(info.getBeneficiaryPubKey()).toAddress(networkParameters).toBase58()
                    .equals(info.getBeneficiaryAddress())) {
                throw new VerificationException.InvalidOrderException(
                        "The address does not match with the given pubkey.");
            }
        } catch (VerificationException e) {
            throw e;
        } catch (Exception e) {
            throw new VerificationException("Mempool: malformed order transaction data: " + e.getMessage());
        }
    }

    /** Mirrors {@code checkFormalOrderOpSolidity} for a single cancel tx. */
    private void verifyOrderCancelData(Transaction tx) {
        if (!tx.getOutputs().isEmpty()) {
            throw new VerificationException.TransactionOutputsDisallowedException();
        }
        OrderCancelInfo info;
        try {
            info = new OrderCancelInfo().parse(tx.getData());
        } catch (IOException e) {
            throw new VerificationException.MalformedTransactionDataException();
        }
        if (info.getBlockHash() == null) {
            throw new VerificationException.InvalidTransactionDataException("Invalid target txhash");
        }
    }

    /** Mirrors {@code checkFormalContractEventSolidity} for a single event tx. */
    private void verifyContractEventData(Transaction tx) {
        ContractEventInfo info;
        try {
            info = new ContractEventInfo().parse(tx.getData());
        } catch (IOException e) {
            throw new VerificationException.MalformedTransactionDataException();
        }
        if (info.getContractTokenid() == null) {
            throw new VerificationException.InvalidTransactionDataException("Invalid contract tokenid");
        }
    }

    /** Mirrors {@code checkFullEVMTransactionSolidity}'s store-free checks. */
    private void verifyEVMData(Transaction tx) {
        EVMTransactionInfo info;
        try {
            info = new EVMTransactionInfo().parse(tx.getData());
        } catch (IOException e) {
            throw new VerificationException.MalformedTransactionDataException();
        }
        if (info.getContractTokenid() == null || info.getFromAddress() == null) {
            throw new VerificationException.InvalidTransactionDataException(
                    "Invalid EVM contract tokenid or sender");
        }
        if (info.getValue() == null || info.getGasPrice() == null) {
            throw new VerificationException.InvalidTransactionDataException("EVM value and gasPrice are required");
        }
        if (info.getGasLimit() <= 0) {
            throw new VerificationException.InvalidTransactionDataException("Invalid EVM gas limit");
        }
        if (info.getValue().signum() < 0) {
            throw new VerificationException.InvalidTransactionDataException("Invalid EVM value");
        }
    }

    /** Ensures the user-setting payload parses. */
    private void verifyUserSettingData(Transaction tx) {
        try {
            new UserSettingDataInfo().parse(tx.getData());
        } catch (IOException e) {
            throw new VerificationException.MalformedTransactionDataException();
        }
    }

    public List<Transaction> drainAll() {
        List<Transaction> batch = new ArrayList<>();
        Transaction tx;
        while ((tx = pendingTxns.poll()) != null) {
            removeOutpoints(tx);
            batch.add(tx);
        }
        for (ConcurrentLinkedQueue<Transaction> queue : pendingTxnsByType.values()) {
            queue.clear();
        }
        mempoolSize.set(0);
        return batch;
    }

    public Map<BlockType, List<Transaction>> drainAllByType() {
        return drainAllByType(Integer.MAX_VALUE);
    }

    /**
     * Drains at most {@code maxTotal} transactions (across all type queues).
     * Callers loop until it returns empty: this bounds peak memory to one
     * chunk instead of materializing the whole backlog as parsed objects
     * (O(chunk), not O(backlog) — the difference between a 100MB and a 1GB+
     * drain spike at batch.minTx=50000).
     */
    public Map<BlockType, List<Transaction>> drainAllByType(int maxTotal) {
        Map<BlockType, List<Transaction>> result = new EnumMap<>(BlockType.class);
        java.util.Set<Transaction> drained = java.util.Collections
                .newSetFromMap(new java.util.IdentityHashMap<>());
        int total = 0;
        for (Map.Entry<BlockType, ConcurrentLinkedQueue<Transaction>> entry : pendingTxnsByType.entrySet()) {
            if (total >= maxTotal) {
                break;
            }
            List<Transaction> batch = new ArrayList<>();
            Transaction tx;
            while (total < maxTotal && (tx = entry.getValue().poll()) != null) {
                removeOutpoints(tx);
                batch.add(tx);
                drained.add(tx);
                total++;
            }
            if (!batch.isEmpty()) {
                result.put(entry.getKey(), batch);
            }
        }
        if (!drained.isEmpty()) {
            pendingTxns.removeIf(drained::contains);
            mempoolSize.addAndGet(-drained.size());
        }
        return result;
    }

    private void removeOutpoints(Transaction tx) {
        // Keep the spentOutpoints guard after the tx drains into a batch block.
        // Releasing it at drain time opens a double-spend window: the legit tx's
        // input is no longer chain-spent (not yet confirmed), so an attacker can
        // submit a conflicting tx that passes the mempool check and lands in a
        // second batch block — which then deadlocks beacon confirmation (a
        // beacon referencing both is rejected) or, worse, confirms the wrong
        // spend. The guard stays until the block confirms (the outpoint becomes
        // chain-spent and the chain enforces it) or the node restarts (clear).
        Set<TransactionOutPoint> outpoints = txOutpoints.remove(tx);
    }

    /**
     * Releases the double-spend guard for outpoints whose spend is already
     * chain-committed (UTXO marked spent in the store = confirmed) or that no
     * longer exist. Bounds {@link #spentOutpoints} growth and frees guards for
     * confirmed spends; guards for still-unconfirmed (drained, not yet
     * confirmed) spends are retained to keep the double-spend window closed.
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    public void pruneSpentOutpoints() {
        if (spentOutpoints.isEmpty()) {
            return;
        }
        try {
            net.bigtangle.store.BlockStoreInterface store = storeService.getStore();
            try {
                for (Map.Entry<TransactionOutPoint, Sha256Hash> e : new ArrayList<>(spentOutpoints.entrySet())) {
                    TransactionOutPoint op = e.getKey();
                    try {
                        net.bigtangle.core.UTXO u = store.getTransactionOutput(op.getBlockHash(), op.getTxHash(),
                                op.getIndex());
                        if (u == null || u.isSpent()) {
                            spentOutpoints.remove(op, e.getValue());
                        }
                    } catch (Exception ignore) {
                        // keep the guard on lookup error (fail-closed)
                    }
                }
            } finally {
                store.close();
            }
        } catch (Exception ignore) {
        }
    }

    public int size() {
        return mempoolSize.get();
    }

    /** Non-destructive snapshot of all pending transactions. */
    public List<Transaction> getPending() {
        return new ArrayList<>(pendingTxns);
    }

    public int getTotalSubmitted() {
        return totalSubmitted.get();
    }

    public void clear() {
        pendingTxns.clear();
        pendingTxnsByType.clear();
        spentOutpoints.clear();
        txOutpoints.clear();
        // A full reset must also forget the dedup set: otherwise a deterministic
        // tx re-submitted after the reset (e.g. the fixed-fee tx built from the
        // deterministic genesis coinbase) is silently dropped as a duplicate,
        // and the next block fails the fee gate (test-harness cross-test leak).
        seenTxIds.clear();
        mempoolSize.set(0);
    }

    public Set<TransactionOutPoint> getSpentOutpoints() {
        return Collections.unmodifiableSet(spentOutpoints.keySet());
    }

    public int getSpentOutpointsCount() {
        return spentOutpoints.size();
    }

    public static BlockType getTransactionType(Transaction tx) {
        String dataClassName = tx.getDataClassName();
        if (dataClassName == null) {
            return BlockType.BLOCKTYPE_TRANSFER;
        }
        switch (dataClassName) {
        case "OrderOpen":
            return BlockType.BLOCKTYPE_ORDER_OPEN;
        case "OrderCancelInfo":
            return BlockType.BLOCKTYPE_ORDER_CANCEL;
        case "ContractEventInfo":
            return BlockType.BLOCKTYPE_CONTRACT_EVENT;
        case "ContractEventCancelInfo":
            return BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL;
        case "EVMTransactionInfo": {
            try {
                net.bigtangle.core.EVMTransactionInfo info = new net.bigtangle.core.EVMTransactionInfo()
                        .parseChecked(tx.getData());
                return info.isDeploy() ? BlockType.BLOCKTYPE_EVM_DEPLOY : BlockType.BLOCKTYPE_EVM_CALL;
            } catch (RuntimeException e) {
                return BlockType.BLOCKTYPE_EVM_CALL;
            }
        }
        case "UserSettingDataInfo":
            return BlockType.BLOCKTYPE_USERDATA;
        case "StablecoinPolicy":
            return BlockType.BLOCKTYPE_STABLECOIN_POLICY;
        case "SecurityActionInfo":
            return BlockType.BLOCKTYPE_SECURITY_ACTION;
        case "SecurityClaimInfo":
            return BlockType.BLOCKTYPE_SECURITY_CLAIM;
        case "LayerAnchor":
            // Cross-chain anchors are CROSSTANGLE blocks: without this mapping
            // the tx would be queued as TRANSFER, the block type would be lost
            // on the wire, and L0 would never record the anchor.
            return BlockType.BLOCKTYPE_CROSSTANGLE;
        default:
            return BlockType.BLOCKTYPE_TRANSFER;
        }
    }
}
