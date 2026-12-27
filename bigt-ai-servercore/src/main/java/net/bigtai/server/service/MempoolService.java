package net.bigtai.server.service;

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

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.BlockType;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.script.Script;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.EVMTransactionInfo;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.PQKey;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UserSettingDataInfo;
import net.bigtai.params.NetworkParameters;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.server.data.TransactionStatus;
import net.bigtai.server.data.TransactionStatusRecord;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.DurableAdmissionStore;
import net.bigtai.store.DurableAdmissionStore.ActionAdmissionClaim;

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

    /**
     * Matches {@code ServiceBaseCheck.checkSpendpending}: a durable spend-pending
     * claim older than five minutes is stale (its block never confirmed).
     */
    static final long SPEND_PENDING_TIMEOUT_MS = 300_000L;

    @Autowired
    private StoreService storeService;

    @Autowired
    private NetworkParameters networkParameters;

    private final ConcurrentLinkedQueue<Transaction> pendingTxns = new ConcurrentLinkedQueue<>();

    /**
     * M7: a plain {@link EnumMap} mutated with {@code computeIfAbsent} from HTTP,
     * Kafka and gossip threads can lose a queue (the tx is then counted and
     * guarded but never drained). A concurrent map keeps per-type queues
     * creation-safe.
     */
    private final Map<BlockType, ConcurrentLinkedQueue<Transaction>> pendingTxnsByType =
            new java.util.concurrent.ConcurrentHashMap<>();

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

    /** Per-transaction fee-market priority metadata captured at admission. */
    private record FeeInfo(java.math.BigInteger feeSurplus, long weight) {
    }

    private final ConcurrentHashMap<Sha256Hash, FeeInfo> feeInfos = new ConcurrentHashMap<>();

    /** Lightweight fee-market observability counters (non-consensus). */
    private final java.util.concurrent.atomic.LongAdder feeAcceptedCount =
            new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder feeRejectedCount =
            new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder feeEvictedCount =
            new java.util.concurrent.atomic.LongAdder();

    public long getFeeAcceptedCount() {
        return feeAcceptedCount.sum();
    }

    public long getFeeRejectedCount() {
        return feeRejectedCount.sum();
    }

    public long getFeeEvictedCount() {
        return feeEvictedCount.sum();
    }

    @Autowired
    private net.bigtai.server.config.ServerConfiguration serverConfiguration;

    private void checkCapacity() {
        if (serverConfiguration == null) {
            return;
        }
        int max = serverConfiguration.getMempoolMaxTx();
        if (max > 0 && mempoolSize.get() >= max) {
            throw new VerificationException.MempoolFullException(mempoolSize.get(), max);
        }
    }

    private boolean feeMarketActive() {
        return networkParameters != null && networkParameters.isFeeScheduleActive();
    }

    /**
     * Fee-market admission when full: admit a higher-fee-rate transaction by
     * evicting the lowest-fee-rate pending transaction, never a parent of
     * another pending transaction. Legacy chains keep reject-when-full.
     */
    private void checkCapacity(Transaction incoming) {
        if (serverConfiguration == null) {
            return;
        }
        int max = serverConfiguration.getMempoolMaxTx();
        if (max <= 0 || mempoolSize.get() < max) {
            return;
        }
        if (!feeMarketActive()) {
            throw new VerificationException.MempoolFullException(mempoolSize.get(), max);
        }
        if (incoming == null || isDuplicateResubmission(incoming)) {
            throw new VerificationException.MempoolFullException(mempoolSize.get(), max);
        }
        // Never evict a valid pending transaction for an incoming transaction
        // that would fail admission. Validate the incoming tx first (full
        // pool is the rare path, so the extra verification is acceptable).
        try {
            checkBlockTypeAllowed(incoming);
            checkMempoolConflicts(incoming);
            verifyTransaction(incoming);
        } catch (RuntimeException invalidIncoming) {
            feeInfos.remove(incoming.getHash());
            throw invalidIncoming;
        }
        FeeInfo incomingInfo = computeFeeInfoForAdmission(incoming);
        if (incomingInfo == null) {
            feeInfos.remove(incoming.getHash());
            throw new VerificationException.MempoolFullException(mempoolSize.get(), max);
        }
        Transaction victim = lowestFeeRateEvictable();
        if (victim == null) {
            feeInfos.remove(incoming.getHash());
            throw new VerificationException.MempoolFullException(mempoolSize.get(), max);
        }
        FeeInfo victimInfo = feeInfos.get(victim.getHash());
        if (victimInfo == null) {
            feeInfos.remove(incoming.getHash());
            throw new VerificationException.MempoolFullException(mempoolSize.get(), max);
        }
        int cmp = net.bigtai.core.TransactionFeePolicy.compareFeeRate(
                incomingInfo.feeSurplus(), incomingInfo.weight(), incoming.getHash(),
                victimInfo.feeSurplus(), victimInfo.weight(), victim.getHash());
        if (cmp <= 0) {
            feeInfos.remove(incoming.getHash());
            throw new VerificationException.MempoolFullException(mempoolSize.get(), max);
        }
        evictPendingForFee(victim);
        feeEvictedCount.increment();
        log.debug("mempool full: evicted low-fee tx {} for higher-fee tx {}",
                victim.getHash(), incoming.getHash());
    }

    private FeeInfo computeFeeInfoForAdmission(Transaction tx) {
        if (tx == null || !feeMarketActive()) {
            return null;
        }
        BlockStoreInterface store = null;
        try {
            store = storeService == null ? null : storeService.getStore();
            if (store == null) {
                return null;
            }
            java.math.BigInteger bigIn = java.math.BigInteger.ZERO;
            java.math.BigInteger bigOut = java.math.BigInteger.ZERO;
            if (tx.getInputs() != null) {
                for (TransactionInput in : tx.getInputs()) {
                    net.bigtai.core.Coin inValue = null;
                    TransactionOutput connected = in.getOutpoint().getConnectedOutput();
                    if (connected != null) {
                        inValue = connected.getValue();
                    } else {
                        UTXO utxo = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                                in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
                        if (utxo == null) {
                            return null;
                        }
                        inValue = utxo.getValue();
                    }
                    if (inValue != null && inValue.isBIG()) {
                        bigIn = bigIn.add(inValue.getValue());
                    }
                }
            }
            if (tx.getOutputs() != null) {
                for (TransactionOutput out : tx.getOutputs()) {
                    if (out.getValue().isBIG()) {
                        bigOut = bigOut.add(out.getValue().getValue());
                    }
                }
            }
            net.bigtai.core.TransactionFeePolicy.Breakdown b =
                    net.bigtai.core.TransactionFeePolicy.analyze(tx, networkParameters.getFeeSchedule());
            long nextChainlength = confirmedChainlength(store) + 1L;
            java.math.BigInteger surplus = net.bigtai.server.fee.TransactionFeeAccounting.feeSurplus(
                    tx, bigIn, bigOut, networkParameters, nextChainlength);
            return new FeeInfo(surplus, b.weight());
        } catch (Exception unavailable) {
            return null;
        } finally {
            closeQuietly(store);
        }
    }

    private boolean pendingChildDependsOn(Transaction parent) {
        Sha256Hash parentHash = parent.getHash();
        for (Transaction other : pendingTxns) {
            if (other == parent || other.getInputs() == null) {
                continue;
            }
            for (TransactionInput in : other.getInputs()) {
                TransactionOutPoint op = in.getOutpoint();
                if (op != null && parentHash.equals(op.getTxHash())) {
                    return true;
                }
            }
        }
        return false;
    }

    private Transaction lowestFeeRateEvictable() {
        Transaction lowest = null;
        FeeInfo lowestInfo = null;
        for (Transaction pending : pendingTxns) {
            if (pendingChildDependsOn(pending)) {
                continue;
            }
            FeeInfo info = feeInfos.get(pending.getHash());
            if (info == null) {
                continue;
            }
            if (lowest == null || net.bigtai.core.TransactionFeePolicy.compareFeeRate(
                    info.feeSurplus(), info.weight(), pending.getHash(),
                    lowestInfo.feeSurplus(), lowestInfo.weight(), lowest.getHash()) < 0) {
                lowest = pending;
                lowestInfo = info;
            }
        }
        return lowest;
    }

    private void evictPendingForFee(Transaction victim) {
        Sha256Hash hash = victim.getHash();
        if (!removeFromQueues(victim)) {
            return;
        }
        // Make the evicted transaction retryable and remove its pending guards.
        seenTxIds.remove(hash);
        feeInfos.remove(hash);
        releaseOutpoints(victim);
        DurableAdmissionStore durable = null;
        try {
            durable = durableAdmissionStore();
            if (durable != null) {
                releaseReservations(durable, reservationsFor(victim, durable), victim);
                releaseMicroClaim(durable, victim);
            }
        } catch (RuntimeException ignore) {
            // best-effort durable cleanup; eviction still frees the in-memory slot
        } finally {
            if (durable != null) {
                closeQuietly(durable);
            }
        }
    }

    /**
     * M8b: admit every transaction of {@code block} or none of it.
     *
     * <p>The capacity check used to run inside the loop, so a block larger than
     * the remaining capacity queued a prefix and then threw. The caller sees a
     * failure and does not save the block, so the suffix existed nowhere while
     * the prefix's outpoint guards stayed claimed — and a mid-loop conflict
     * throw had the same effect. Capacity is now checked once for the whole
     * block, and a failure rolls the whole accepted prefix back.
     */
    public void submit(Block block) {
        BlockType blockType = block.getBlockType();
        List<Transaction> txs = block.getTransactions();
        if (txs == null || txs.isEmpty()) {
            return;
        }
        int max = serverConfiguration == null ? 0 : serverConfiguration.getMempoolMaxTx();
        if (max > 0) {
            int fresh = 0;
            for (Transaction tx : txs) {
                Sha256Hash hash = tx.getHash();
                if (!seenTxIds.contains(hash) && !inFlightTxIds.contains(hash)) {
                    fresh++;
                }
            }
            if (fresh > 0 && mempoolSize.get() + fresh > max) {
                throw new VerificationException.MempoolFullException(mempoolSize.get(), max);
            }
        }
        ConcurrentLinkedQueue<Transaction> typeQueue = pendingTxnsByType
                .computeIfAbsent(blockType, k -> new ConcurrentLinkedQueue<>());
        List<Transaction> added = new ArrayList<>();
        try {
            for (Transaction tx : txs) {
                // Only fresh txs are queued (see submitTransaction); a tx that
                // is already pending must not be queued again or the drain
                // would batch it twice and create conflicting twin blocks.
                if (checkAndAdd(tx)) {
                    pendingTxns.add(tx);
                    typeQueue.add(tx);
                    added.add(tx);
                }
            }
        } catch (RuntimeException e) {
            for (Transaction tx : added) {
                if (pendingTxns.remove(tx)) {
                    typeQueue.remove(tx);
                    mempoolSize.decrementAndGet();
                }
                releaseOutpoints(tx);
                seenTxIds.remove(tx.getHash());
            }
            throw e;
        }
        if (!added.isEmpty()) {
            mempoolSize.addAndGet(added.size());
            totalSubmitted.addAndGet(added.size());
        }
    }

    /**
     * M2b: transactions evicted at connect because a block included them, kept
     * until that block either confirms (then they are sealed and can be
     * forgotten) or is proven not to be advancing the chain (then they are
     * re-admitted). {@link #evictIncluded} drops the queue entry but
     * deliberately keeps the outpoint guard, so without this record an
     * inclusion by a block that parks or never confirms would leave the
     * transaction in {@code seenTxIds} with its guard held and its UTXO
     * unspent: a client retry is answered as a duplicate, and the transaction
     * is lost until restart.
     */
    private record EvictedInclusion(Transaction tx, Sha256Hash blockHash, long evictedAt) {
    }

    /**
     * How long an inclusion must fail to confirm before the transaction is
     * re-admitted. Kept well above a finality window so a merely slow block is
     * not re-batched into a harmless-but-wasteful twin; mirrors the durable
     * publication lease.
     */
    static long evictedInclusionLeaseMs() {
        return Long.getLong("server.evictedInclusionLeaseMs", 30 * 60 * 1000L);
    }

    /** Bounded so a node that never confirms cannot grow this map forever. */
    private static final int MAX_EVICTED_INCLUSIONS = 20_000;

    private final ConcurrentHashMap<Sha256Hash, EvictedInclusion> evictedInclusions =
            new ConcurrentHashMap<>();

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
        if (feeMarketActive()) {
            try {
                net.bigtai.core.TransactionFeePolicy.analyze(tx, networkParameters.getFeeSchedule());
            } catch (net.bigtai.core.TransactionFeePolicy.InvalidFeeTransaction e) {
                throw new VerificationException.InvalidTransactionException(e.getMessage());
            }
        }
    }

    /**
     * Validate a block's transactions for durable batching WITHOUT enqueueing
     * them. This is the historical admission check used by stores that do not
     * implement {@link DurableAdmissionStore} (L0 and other non-order chains).
     *
     * @return true when at least one fresh transaction was validated; false
     *         when the whole submission was already seen and must be ignored.
     */
    public boolean validateForAdmission(Block block) {
        List<Transaction> txs = block.getTransactions();
        if (txs == null || txs.isEmpty()) {
            return false;
        }
        for (Transaction tx : txs) {
            if (isDuplicateResubmission(tx)) {
                return false;
            }
        }
        for (Transaction tx : txs) {
            checkTransactionSize(tx);
            checkMempoolConflicts(tx);
            verifyTransaction(tx);
        }
        return true;
    }

    /**
     * Validate a block for durable batching, WITHOUT enqueueing or recording
     * admission. Returns null when every transaction was already admitted
     * (idempotent retry); rejects a mixed fresh/duplicate submission. Funding
     * inputs are returned so the caller can reserve them atomically with the
     * durable row.
     */
    public DurableAdmission admitDurable(Block block, BlockStoreInterface store) throws BlockStoreException {
        List<Transaction> txs = block.getTransactions();
        if (txs == null || txs.isEmpty()) {
            return null;
        }
        boolean anySeen = false;
        boolean anyFresh = false;
        boolean anySealed = false;
        boolean anyInFlight = false;
        for (Transaction tx : txs) {
            net.bigtai.server.data.TransactionStatusRecord status = store == null ? null
                    : store.getTransactionStatus(tx.getHash());
            boolean sealed = status != null && isSealed(status.getStatus());
            if (sealed) {
                anySealed = true;
            } else if (inFlightTxIds.contains(tx.getHash())) {
                anyInFlight = true;
            } else if (seenTxIds.contains(tx.getHash())) {
                anySeen = true;
            } else {
                anyFresh = true;
            }
        }
        if (anyInFlight) {
            throw new VerificationException.ConflictPossibleException(
                    "durable submission overlaps a transaction still being admitted");
        }
        if (!anyFresh) {
            // All transactions are already published or admitted: idempotent
            // acknowledgement, no new durable row.
            return null;
        }
        if (anySealed || anySeen) {
            throw new VerificationException.ConflictPossibleException(
                    "durable submission mixes already-admitted and fresh transactions");
        }

        Set<TransactionOutPoint> submissionOutpoints = new HashSet<>();
        List<ReservedInput> reserved = new java.util.ArrayList<>();
        List<Transaction> admitted = new java.util.ArrayList<>();
        for (Transaction tx : txs) {
            checkTransactionSize(tx);
            checkMempoolConflicts(tx);
            List<TransactionInput> inputs = tx.getInputs();
            if (inputs != null) {
                for (TransactionInput in : inputs) {
                    TransactionOutPoint outpoint = in.getOutpoint();
                    if (outpoint == null || outpoint.isCoinBase()) {
                        continue;
                    }
                    if (!submissionOutpoints.add(outpoint)) {
                        throw new VerificationException.ConflictPossibleException(
                                "durable submission spends the same outpoint twice: " + outpoint);
                    }
                    UTXO utxo = store.getTransactionOutput(outpoint.getBlockHash(), outpoint.getTxHash(),
                            outpoint.getIndex());
                    if (utxo == null) {
                        throw new VerificationException("Mempool: UTXO not found for " + outpoint);
                    }
                    if (utxo.isSpent()) {
                        throw new VerificationException.ConflictPossibleException(
                                "Durable double-spend: outpoint " + outpoint + " is already spent");
                    }
                    // A spendpending flag may be this transaction's own durable
                    // reservation from a previous attempt; the conditional claim
                    // in the same DB transaction decides ownership.
                    reserved.add(new ReservedInput(utxo, tx.getHash()));
                }
            }
            verifyTransaction(tx, store);
            admitted.add(tx);
        }
        return new DurableAdmission(admitted, reserved);
    }

    /** Record in-memory admission only after the durable row/inputs are committed. */
    public void recordDurableAdmission(DurableAdmission admission) {
        if (admission == null) {
            return;
        }
        for (Transaction tx : admission.transactions()) {
            seenTxIds.add(tx.getHash());
            finishCheckAndAdd(tx);
        }
    }

    /** Release the in-memory outpoint guards for a vetoed durable admission. */
    public void releaseDurableAdmission(Block block) {
        if (block == null || block.getTransactions() == null) {
            return;
        }
        for (Transaction tx : block.getTransactions()) {
            releaseOutpoints(tx);
        }
    }

    public record ReservedInput(UTXO utxo, Sha256Hash txHash) {
    }

    public record DurableAdmission(List<Transaction> transactions, List<ReservedInput> inputs) {
    }

    /**
     * C-5: a coinbase transaction mints value; it is only valid as the issuance
     * transaction of a TOKEN_CREATION block, never as a free mempool payment.
     */
    private static void rejectCoinbase(Transaction tx) {
        if (tx != null && tx.isCoinBase()) {
            throw new IllegalArgumentException("coinbase transactions are not accepted in the mempool");
        }
    }

    public void submitTransaction(Transaction tx) {
        rejectCoinbase(tx);
        checkTransactionSize(tx);
        checkCapacity(tx);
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
    public boolean reSubmit(Transaction tx, BlockStoreInterface store) {
        if (isPending(tx.getHash())) {
            return false;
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
                return false;
            }
        } catch (Exception e) {
            log.warn("reSubmit status check failed for tx {}, proceeding", tx.getHash(), e);
        }
        return reSubmitUnsealed(tx, store);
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

    private boolean reSubmitUnsealed(Transaction tx, BlockStoreInterface store) {
        DurableAdmissionStore durableStore = store instanceof DurableAdmissionStore durable ? durable : null;
        try {
            if (durableStore != null) {
                // Reorg recovery: reset only a claim whose recorded block is
                // invalidated (or has no evidence). A newer, still-live
                // publication must keep its ownership even while an older
                // branch is being unwound.
                durableStore.resetInvalidatedActionAdmission(tx.getHash());
                String owner = durableStore.claimActionAdmission(tx.getHash(), "MICRO").owner();
                if (!"MICRO".equals(owner)) {
                    return false;
                }
            }
        } catch (BlockStoreException e) {
            throw new VerificationException("Mempool: recovery admission failed", e);
        }
        List<UTXO> reserved = List.of();
        try {
            checkTransactionSize(tx);
            releaseOutpoints(tx);
            if (durableStore != null) {
                checkMempoolConflicts(tx);
                verifyTransaction(tx, store, false, false, true);
                reserved = reserveAdmissionInputs(tx, durableStore, true);
                finishCheckAndAdd(tx);
            } else {
                // M6: claim the outpoints BEFORE verification. This path bypasses
                // seenTxIds on purpose (reorg recovery), so it cannot use
                // admitNonDurable, but the check-then-act race is the same.
                finishCheckAndAdd(tx);
                try {
                    verifyTransaction(tx, store, false, false, true);
                } catch (RuntimeException e) {
                    releaseOutpoints(tx);
                    throw e;
                }
            }
            addToPending(tx);
            // M2b: the transaction is pending again; the inclusion record has
            // served its purpose (explicit invalidation, not the lease timer).
            evictedInclusions.remove(tx.getHash());
            return true;
        } catch (RuntimeException e) {
            releaseReservations(durableStore, reserved, tx);
            releaseAdmission(durableStore, tx, true);
            throw e;
        } catch (BlockStoreException e) {
            releaseReservations(durableStore, reserved, tx);
            releaseAdmission(durableStore, tx, true);
            throw new VerificationException("Mempool: recovery admission failed", e);
        }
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
        for (Transaction tx : txs) {
            rejectCoinbase(tx);
        }
        // ATOMIC ADMISSION: a mid-payload failure (MempoolFull, single
        // conflicting item, ...) previously left the earlier half admitted
        // while clients discarded the WHOLE flush — orphaning spend-pending
        // claims whose transactions existed nowhere else, deadlocking later
        // submissions behind 'already spent by pending' until restart
        // (observed as a permanent ~4000-claim wedge on every max-load run).
        List<Transaction> added = new ArrayList<>();
        boolean ownBatch = false;
        DurableAdmissionStore durableStore = store instanceof DurableAdmissionStore durable ? durable : null;
        try {
            if (durableStore != null && !durableStore.isDatabaseBatchWrite()) {
                // One transaction for the whole payload: the claims and every
                // input reservation commit together. A later rejection rolls
                // back the accepted prefix instead of leaving reservations
                // behind that no queued transaction owns.
                durableStore.beginDatabaseBatchWrite();
                ownBatch = true;
            }
            for (Transaction tx : txs) {
                checkTransactionSize(tx);
                checkCapacity(tx);
                // Only fresh transactions are queued (see submitTransaction);
                // a duplicate in the batch must not be drained twice. Stage
                // the accepted prefix instead of publishing it immediately:
                // the drainer must never see a tx that this batch may still
                // roll back.
                if (checkAndAdd(tx, store)) {
                    added.add(tx);
                }
            }
            if (ownBatch) {
                store.commitDatabaseBatchWrite();
                ownBatch = false;
            }
            for (Transaction t : added) {
                addToPending(t);
            }
        } catch (Exception e) {
            boolean rolledBack = ownBatch;
            if (ownBatch) {
                try {
                    store.abortDatabaseBatchWrite();
                } catch (Exception abortFailure) {
                    log.warn("Failed to abort micro admission batch: {}", abortFailure.getMessage());
                }
                ownBatch = false;
            }
            for (Transaction t : added) {
                if (!removeStagedPending(t)) {
                    releaseOutpoints(t);
                }
                // The accepted prefix must become retryable again: clearing
                // only the queues left seenTxIds and the MICRO admission claim
                // behind, so the client's retry returned "duplicate" without
                // ever being queued or rejected. When this method owns the DB
                // transaction the abort already removed those rows; only the
                // in-memory state needs cleanup.
                seenTxIds.remove(t.getHash());
                if (!rolledBack) {
                    releaseMicroClaim(durableStore, t);
                    releaseReservations(durableStore, reservationsFor(t, durableStore), t);
                }
            }
            if (e instanceof RuntimeException runtimeFailure) {
                throw runtimeFailure;
            }
            throw new VerificationException("Mempool: admission batch failed", e);
        }
    }

    /** Remove a transaction this call staged but never published to the queue. */
    private boolean removeStagedPending(Transaction tx) {
        if (!pendingTxns.remove(tx)) {
            return false;
        }
        ConcurrentLinkedQueue<Transaction> typeQueue = pendingTxnsByType.get(getTransactionType(tx));
        if (typeQueue != null) {
            typeQueue.remove(tx);
        }
        feeInfos.remove(tx.getHash());
        mempoolSize.decrementAndGet();
        releaseOutpoints(tx);
        return true;
    }

    private void releaseMicroClaim(DurableAdmissionStore store, Transaction tx) {
        if (store == null || networkParameters == null || !networkParameters.orderSettlementChain()) {
            return;
        }
        try {
            store.releaseActionAdmission(tx.getHash(), "MICRO");
        } catch (BlockStoreException e) {
            log.warn("Failed to release MICRO admission claim for {}: {}", tx.getHash(), e.getMessage());
        }
    }

    private List<UTXO> reservationsFor(Transaction tx, DurableAdmissionStore store) {
        List<UTXO> reserved = new ArrayList<>();
        if (store == null || tx.getInputs() == null) {
            return reserved;
        }
        for (TransactionInput in : tx.getInputs()) {
            TransactionOutPoint outpoint = in.getOutpoint();
            if (outpoint == null || outpoint.isCoinBase()) {
                continue;
            }
            try {
                UTXO utxo = store.getTransactionOutput(outpoint.getBlockHash(), outpoint.getTxHash(),
                        outpoint.getIndex());
                if (utxo != null) {
                    reserved.add(utxo);
                }
            } catch (BlockStoreException e) {
                log.warn("Failed to look up reservation for {}: {}", outpoint, e.getMessage());
            }
        }
        return reserved;
    }

    /** Rollback helper for atomic admission above. */
    private void removeFromPending(Transaction tx) {
        if (!removeFromQueues(tx)) {
            return; // duplicate no-op that was never queued
        }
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
                // M9: the dedup entry must go with the queue entry, or the
                // client's resubmission is answered as a duplicate that is no
                // longer pending and the transaction is lost for good.
                seenTxIds.remove(tx.getHash());
                removed++;
            }
        }
        if (removed > 0) {
            log.info("evicted {} pending transaction(s) for token {}", removed, tokenid);
        }
        return removed;
    }

    /**
     * M2: drop pending transactions that {@code block} now contains, keeping the
     * outpoint guards (a conflicting spend must still not slip into a twin block
     * before the block confirms).
     *
     * <p>Nothing used to remove a pending tx when another builder — or a
     * re-delivered copy of our own block — included it; only the outpoint guard
     * was pruned at confirmation. A rotated builder then re-batched confirmed
     * transactions into duplicate blocks, and non-builders filled the 4,000-entry
     * cap with transactions that could never be included again.
     */
    public int evictIncluded(Block block) {
        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return 0;
        }
        Set<Sha256Hash> included = new HashSet<>();
        for (Transaction tx : block.getTransactions()) {
            if (tx != null && !tx.isCoinBase()) {
                included.add(tx.getHash());
            }
        }
        if (included.isEmpty()) {
            return 0;
        }
        int removed = 0;
        for (Transaction tx : new ArrayList<>(pendingTxns)) {
            if (included.contains(tx.getHash()) && removeFromQueues(tx)) {
                // M2b: remember the inclusion. The guard stays (see the class
                // comment on spentOutpoints), so the only way this transaction
                // can ever be queued again is this record.
                rememberEvictedInclusion(tx, block.getHash());
                removed++;
            }
        }
        if (removed > 0) {
            log.debug("evicted {} pending transaction(s) already included by block {}", removed, block.getHash());
        }
        return removed;
    }

    private boolean removeFromQueues(Transaction tx) {
        if (!pendingTxns.remove(tx)) {
            return false;
        }
        ConcurrentLinkedQueue<Transaction> typeQueue = pendingTxnsByType.get(getTransactionType(tx));
        if (typeQueue != null) {
            typeQueue.remove(tx);
        }
        feeInfos.remove(tx.getHash());
        mempoolSize.decrementAndGet();
        return true;
    }

    private void rememberEvictedInclusion(Transaction tx, Sha256Hash blockHash) {
        if (evictedInclusions.size() >= MAX_EVICTED_INCLUSIONS) {
            // Drop the oldest entry rather than the newest: the newest is the
            // one most likely to still be waiting for its block.
            Sha256Hash oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<Sha256Hash, EvictedInclusion> e : evictedInclusions.entrySet()) {
                if (e.getValue().evictedAt() < oldestAt) {
                    oldestAt = e.getValue().evictedAt();
                    oldest = e.getKey();
                }
            }
            if (oldest != null) {
                evictedInclusions.remove(oldest);
            }
        }
        evictedInclusions.put(tx.getHash(), new EvictedInclusion(tx, blockHash, System.currentTimeMillis()));
    }

    /** Scheduled entry point for {@link #reconcileEvictedInclusions(BlockStoreInterface, long)}. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    public void reconcileEvictedInclusions() {
        if (evictedInclusions.isEmpty()) {
            return;
        }
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            reconcileEvictedInclusions(store, System.currentTimeMillis());
        } catch (Exception e) {
            log.debug("evicted-inclusion reconciliation skipped: {}", e.getMessage());
        } finally {
            closeQuietly(store);
        }
    }

    /**
     * M2b: re-admit a transaction whose including block never advanced the
     * confirmed chain. An inclusion is forgotten when the transaction confirms
     * somewhere; it is kept while its block is still a live (chainlength &gt; 0)
     * or confirmed block. Only an inclusion older than
     * {@link #evictedInclusionLeaseMs()} whose block is neither is restored, so
     * a slow-but-healthy block is never duplicated.
     *
     * @return number of transactions restored
     */
    int reconcileEvictedInclusions(BlockStoreInterface store, long now) {
        if (store == null || evictedInclusions.isEmpty()) {
            return 0;
        }
        long lease = evictedInclusionLeaseMs();
        int restored = 0;
        for (Map.Entry<Sha256Hash, EvictedInclusion> entry : new ArrayList<>(evictedInclusions.entrySet())) {
            EvictedInclusion inclusion = entry.getValue();
            if (now - inclusion.evictedAt() < lease) {
                continue;
            }
            try {
                if (store.getConfirmedBlockForTransaction(entry.getKey()) != null) {
                    evictedInclusions.remove(entry.getKey(), inclusion);
                    continue;
                }
                net.bigtai.core.BlockEvaluation evaluation = store
                        .getBlockEvaluationsByhashs(inclusion.blockHash());
                if (evaluation != null && evaluation.getSolid() >= 0
                        && (evaluation.isConfirmed() || evaluation.getChainlength() > 0)) {
                    // The including block is still on a live branch; give it
                    // time rather than creating a twin. A block that was
                    // explicitly marked invalid (solid < 0) is dead even if it
                    // still carries a stale chainlength.
                    continue;
                }
                // No longer pending, not confirmed, and its block is not
                // advancing: the guard it left behind must not keep answering
                // client retries as duplicates.
                seenTxIds.remove(entry.getKey());
                evictedInclusions.remove(entry.getKey(), inclusion);
                try {
                    reSubmitFromInvalidBlock(inclusion.tx(), store);
                    restored++;
                    log.debug("restored evicted tx {} after block {} failed to confirm",
                            entry.getKey(), inclusion.blockHash());
                } catch (RuntimeException e) {
                    log.debug("evicted tx {} could not be restored: {}", entry.getKey(), e.getMessage());
                }
            } catch (Exception e) {
                log.debug("evicted-inclusion check failed for {}: {}", entry.getKey(), e.getMessage());
            }
        }
        return restored;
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
            if (feeMarketActive()) {
                FeeInfo info = computeFeeInfoForAdmission(tx);
                if (info != null) {
                    feeInfos.put(tx.getHash(), info);
                }
            }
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
        if (feeMarketActive()) {
            feeAcceptedCount.increment();
        }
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
    /**
     * A PUBLISHED claim means a block carrying the transaction was written. If
     * that block never joined the confirmed chain (a reorg removed it, or the
     * process died before the confirmation sweep), the claim must not block a
     * client retry forever. The claim is reclaimed only after this lease and
     * only while its writing block is not confirmed, so a live action is never
     * admitted a second time.
     */
    static final long PUBLISHED_CLAIM_LEASE_MS = 30 * 60 * 1000L;

    /**
     * Claim (or re-claim) publication ownership for one transaction. A stale
     * PUBLISHED claim from a block that never confirmed is taken over and
     * reported as {@code newlyAcquired}: this call acquired publication
     * ownership, so the caller must insert its queue row / enqueue the payload
     * (an inherited row has no queue entry of its own).
     */
    static ActionAdmissionClaim claimAction(DurableAdmissionStore store, Sha256Hash txHash, String owner)
            throws BlockStoreException {
        ActionAdmissionClaim claim = store.claimActionAdmission(txHash, owner);
        if ("PUBLISHED".equals(claim.owner())) {
            // A legacy claim may not have recorded its publishing block. Adopt
            // it from the transaction status/output rows so a confirmed action
            // is recognised and an invalidated one can be reclaimed.
            store.adoptPublishedBlockFromStatus(txHash);
        }
        // A DROPPED claim was already invalidated by a rollback, so a retry
        // must not wait out the publication lease; only a PUBLISHED claim that
        // has merely aged needs the lease as a guard. Re-adopting a confirmed
        // block still wins because the store restores it to PUBLISHED before
        // considering a retake.
        long maxAgeMs = "DROPPED".equals(claim.owner()) ? 0L : PUBLISHED_CLAIM_LEASE_MS;
        if (("PUBLISHED".equals(claim.owner()) || "DROPPED".equals(claim.owner()))
                && store.reclaimStalePublishedAction(txHash, owner, maxAgeMs)) {
            ActionAdmissionClaim retaken = store.claimActionAdmission(txHash, owner);
            if (owner.equals(retaken.owner())) {
                return new ActionAdmissionClaim(owner, true, retaken.insertTime());
            }
            return retaken;
        }
        if ("DROPPED".equals(claim.owner())) {
            // The store may have restored PUBLISHED because the recorded block
            // was re-adopted while this retry was being considered. Report the
            // persisted owner so the caller does not treat the stale DROPPED
            // snapshot as retryable.
            String current = store.getActionAdmissionOwner(txHash);
            if (current != null && !current.equals(claim.owner())) {
                return new ActionAdmissionClaim(current, false, claim.insertTime());
            }
        }
        return claim;
    }

    /**
     * Admission for chains without durable publication ownership (L0 and every
     * non-ORDER chain).
     *
     * <p><b>M5</b> — the dedup id is recorded only AFTER validation succeeds. It
     * used to be recorded before validation, so a transaction rejected for a
     * transient reason ("UTXO not found", DB error, no fee) was blacklisted for
     * the life of the process: the client's retry was reported as a duplicate and
     * neither queued nor rejected.
     *
     * <p><b>M6</b> — the outpoint guards are claimed atomically BEFORE
     * verification (putIfAbsent, fail closed). The old sequence
     * check({@code containsKey}) → verify → {@code put} let two concurrent
     * submissions of the same spend both pass the check and both queue.
     */
    private boolean admitNonDurable(Transaction tx, BlockStoreInterface sharedStore, boolean requireFee) {
        Sha256Hash hash = tx.getHash();
        if (seenTxIds.contains(hash) || !inFlightTxIds.add(hash)) {
            return false;
        }
        boolean admitted = false;
        try {
            checkBlockTypeAllowed(tx);
            // Claim first: this both arbitrates the outpoints and replaces the
            // separate conflict check (our own entries must not look foreign).
            finishCheckAndAdd(tx);
            if (sharedStore != null) {
                verifyTransaction(tx, sharedStore, requireFee);
            } else {
                verifyTransaction(tx, requireFee);
            }
            admitted = true;
            return true;
        } finally {
            if (admitted) {
                acceptSeen(tx);
            } else {
                abandonSeen(tx);
                releaseOutpoints(tx);
            }
        }
    }

    /**
     * M3: reject a transaction whose block type this chain can never include,
     * at admission. L0 used to accept L1 payload types (ORDER_*, EVM_*, ...),
     * which {@code Layer0Params.getAllowedBlockTypes()} refuses at block level:
     * input-less payloads needed no fee or signature, so ~4,000 of them filled
     * the mempool, every batch save failed with "Block type ... is not allowed"
     * and {@code requeue} re-added them forever. Deterministic, so the caller
     * drops the transaction instead of retrying it.
     */
    private void checkBlockTypeAllowed(Transaction tx) {
        if (networkParameters == null) {
            return;
        }
        java.util.EnumSet<BlockType> allowed = networkParameters.getAllowedBlockTypes();
        if (allowed == null || allowed.isEmpty()) {
            return;
        }
        BlockType blockType = getTransactionType(tx);
        if (!allowed.contains(blockType)) {
            throw new VerificationException.InvalidTransactionException(
                    "Mempool: block type " + blockType + " is not allowed on this chain: " + tx.getHash());
        }
    }

    private boolean checkAndAdd(Transaction tx) {
        DurableAdmissionStore admissionStore = durableAdmissionStore();
        if (admissionStore == null) {
            return admitNonDurable(tx, null, true);
        }
        checkBlockTypeAllowed(tx);
        if (!claimSeen(tx)) {
            closeQuietly(admissionStore);
            return false;
        }
        boolean ownBatch = false;
        boolean claimedMicro = false;
        boolean admitted = false;
        List<UTXO> reserved = List.of();
        try {
            checkMempoolConflicts(tx);
            verifyTransaction(tx);

            // The action claim, every outpoint reservation and the in-memory
            // admission either become visible together or not at all. Without
            // this, a mid-reservation failure could release the claim while
            // another input stayed locked.
            ownBatch = !admissionStore.isDatabaseBatchWrite();
            if (ownBatch) {
                admissionStore.beginDatabaseBatchWrite();
            }
            ActionAdmissionClaim claim = claimAction(admissionStore, tx.getHash(), "MICRO");
            if (!"MICRO".equals(claim.owner())) {
                return false;
            }
            claimedMicro = claim.newlyAcquired();
            if (!claimedMicro && isPending(tx.getHash())) {
                // Another micro submission already accepted this id.
                return false;
            }
            // An existing MICRO claim with no pending copy is a restart
            // recovery: re-enqueue this payload under the same claim.
            reserved = reserveAdmissionInputs(tx, admissionStore, claimedMicro);
            if (ownBatch) {
                admissionStore.commitDatabaseBatchWrite();
                ownBatch = false;
            }

            finishCheckAndAdd(tx);
            acceptSeen(tx);
            admitted = true;
            return true;
        } catch (AlreadyDurablyQueuedException already) {
            return false;
        } catch (RuntimeException e) {
            throw e;
        } catch (BlockStoreException e) {
            throw new VerificationException("Mempool: admission claim failed", e);
        } finally {
            if (ownBatch) {
                try {
                    admissionStore.abortDatabaseBatchWrite();
                } catch (Exception ignore) {
                }
            }
            if (!admitted) {
                abandonSeen(tx);
                // When this call owns the transaction, the abort already
                // removed the claim/reservations. In the nested case the
                // enclosing transaction aborts as the failure propagates, but
                // releasing this call's own claim/reservation here is safe and
                // keeps the in-memory rollback complete.
                if (!ownBatch) {
                    releaseAdmission(admissionStore, tx, claimedMicro);
                    releaseReservations(admissionStore, reserved, tx);
                }
            }
            closeQuietly(admissionStore);
        }
    }

    private boolean checkAndAdd(Transaction tx, BlockStoreInterface sharedStore) {
        boolean durableChain = networkParameters != null && networkParameters.orderSettlementChain();
        DurableAdmissionStore admissionStore = durableChain
                && sharedStore instanceof DurableAdmissionStore durable ? durable : null;
        if (admissionStore == null) {
            return admitNonDurable(tx, sharedStore, true);
        }
        checkBlockTypeAllowed(tx);
        if (!claimSeen(tx)) {
            return false;
        }
        boolean ownBatch = false;
        boolean claimedMicro = false;
        boolean admitted = false;
        List<UTXO> reserved = List.of();
        try {
            checkMempoolConflicts(tx);
            verifyTransaction(tx, sharedStore, true, true);

            ownBatch = !admissionStore.isDatabaseBatchWrite();
            if (ownBatch) {
                admissionStore.beginDatabaseBatchWrite();
            }
            ActionAdmissionClaim claim = claimAction(admissionStore, tx.getHash(), "MICRO");
            if (!"MICRO".equals(claim.owner())) {
                return false;
            }
            claimedMicro = claim.newlyAcquired();
            if (!claimedMicro && isPending(tx.getHash())) {
                abandonSeen(tx);
                return false;
            }
            // An existing MICRO claim with no pending copy is a restart
            // recovery: re-enqueue this payload under the same claim.
            reserved = reserveAdmissionInputs(tx, admissionStore, claimedMicro);
            if (ownBatch) {
                admissionStore.commitDatabaseBatchWrite();
                ownBatch = false;
            }

            finishCheckAndAdd(tx);
            acceptSeen(tx);
            admitted = true;
            return true;
        } catch (AlreadyDurablyQueuedException already) {
            return false;
        } catch (RuntimeException e) {
            throw e;
        } catch (BlockStoreException e) {
            throw new VerificationException("Mempool: admission claim failed", e);
        } finally {
            if (ownBatch) {
                try {
                    admissionStore.abortDatabaseBatchWrite();
                } catch (Exception ignore) {
                }
            }
            if (!admitted) {
                abandonSeen(tx);
                if (!ownBatch) {
                    releaseAdmission(admissionStore, tx, claimedMicro);
                    releaseReservations(admissionStore, reserved, tx);
                }
            }
        }
    }

    /**
     * The durable store for the current chain, or null when this deployment
     * does not persist publication ownership (L0 and other non-order chains).
     * Opening the candidate here is what lets the dedup ordering be chosen
     * before validation; a non-durable candidate is closed immediately.
     */
    private DurableAdmissionStore durableAdmissionStore() {
        if (networkParameters == null || !networkParameters.orderSettlementChain()) {
            return null;
        }
        BlockStoreInterface candidate;
        try {
            candidate = storeService.getStore();
        } catch (Exception e) {
            throw new VerificationException("Mempool: cannot open store for verification");
        }
        if (candidate instanceof DurableAdmissionStore durable) {
            return durable;
        }
        closeQuietly(candidate);
        return null;
    }

    private static void closeQuietly(BlockStoreInterface store) {
        if (store == null) {
            return;
        }
        try {
            store.close();
        } catch (Exception ignore) {
        }
    }

    /**
     * Reserve every funding outpoint in the shared database, using the same
     * owner-checked conditional update as durable admission. The process-local
     * {@code spentOutpoints} map is only a fast pre-check: it cannot arbitrate
     * two transactions in one process, nor a micro and a durable caller on
     * separate connections. The database row is the authority.
     *
     * @param newlyClaimedAction whether this admission acquired the action
     *            claim; only then may a failure release the reservations (a
     *            restart recovery keeps the reservation its earlier attempt
     *            committed).
     */
    List<UTXO> reserveAdmissionInputs(Transaction tx, DurableAdmissionStore store, boolean newlyClaimedAction)
            throws BlockStoreException {
        if (store == null) {
            return List.of();
        }
        List<UTXO> claimed = new ArrayList<>();
        List<TransactionInput> inputs = tx.getInputs();
        if (inputs == null) {
            return claimed;
        }
        for (TransactionInput in : inputs) {
            TransactionOutPoint outpoint = in.getOutpoint();
            if (outpoint == null || outpoint.isCoinBase()) {
                continue;
            }
            UTXO utxo = store.getTransactionOutput(outpoint.getBlockHash(), outpoint.getTxHash(),
                    outpoint.getIndex());
            if (utxo == null) {
                releaseReservations(store, claimed, tx, newlyClaimedAction);
                throw new VerificationException("Mempool: UTXO not found for " + outpoint);
            }
            if (utxo.isSpent()) {
                releaseReservations(store, claimed, tx, newlyClaimedAction);
                throw new VerificationException.ConflictPossibleException(
                        "Mempool double-spend: outpoint " + outpoint + " is already spent");
            }
            if (!store.claimTransactionOutputSpendPending(utxo, tx.getHash())) {
                releaseReservations(store, claimed, tx, newlyClaimedAction);
                throw new VerificationException.ConflictPossibleException(
                        "Mempool double-spend: outpoint " + outpoint + " is reserved by another transaction");
            }
            claimed.add(utxo);
        }
        return claimed;
    }

    private static void releaseReservations(DurableAdmissionStore store, List<UTXO> reserved, Transaction tx) {
        releaseReservations(store, reserved, tx, true);
    }

    private static void releaseReservations(DurableAdmissionStore store, List<UTXO> reserved, Transaction tx,
            boolean owned) {
        if (!owned || store == null || reserved == null || reserved.isEmpty()) {
            return;
        }
        for (UTXO utxo : reserved) {
            try {
                store.releaseTransactionOutputSpendPending(utxo, tx.getHash());
            } catch (BlockStoreException e) {
                log.warn("Failed to release outpoint reservation for {}: {}", tx.getHash(), e.getMessage());
            }
        }
    }

    private void releaseAdmission(DurableAdmissionStore store, Transaction tx, boolean claimedMicro) {
        if (!claimedMicro || store == null || networkParameters == null
                || !networkParameters.orderSettlementChain()) {
            return;
        }
        try {
            store.releaseActionAdmission(tx.getHash(), "MICRO");
        } catch (BlockStoreException e) {
            log.warn("Failed to release MICRO admission claim for {}: {}", tx.getHash(), e.getMessage());
        }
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
    /** Validation currently in progress; NOT evidence of successful admission. */
    private final java.util.Set<Sha256Hash> inFlightTxIds = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<>());

    private boolean claimSeen(Transaction tx) {
        Sha256Hash hash = tx.getHash();
        if (seenTxIds.contains(hash) || !inFlightTxIds.add(hash)) {
            return false;
        }
        return true;
    }

    private boolean isDuplicateResubmission(Transaction tx) {
        return seenTxIds.contains(tx.getHash());
    }

    private void acceptSeen(Transaction tx) {
        Sha256Hash hash = tx.getHash();
        inFlightTxIds.remove(hash);
        seenTxIds.add(hash);
        if (seenTxIds.size() > 100_000) {
            seenTxIds.clear();
            seenTxIds.add(hash);
        }
    }

    private void abandonSeen(Transaction tx) {
        inFlightTxIds.remove(tx.getHash());
        feeInfos.remove(tx.getHash());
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

    /**
     * Records the accepted tx's outpoints in the mempool conflict maps.
     *
     * <p>Always fail-closed: with 4,000 slots and several intake threads (HTTP,
     * Kafka, gossip) a plain {@code put} let two submissions of the same spend
     * both pass their conflict check and both queue (M6). The caller claims the
     * outpoints BEFORE verification and releases them on failure, so the
     * check-then-act window is closed rather than merely narrowed.
     */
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
            Sha256Hash existing = spentOutpoints.putIfAbsent(outpoint, tx.getHash());
            if (existing != null && !existing.equals(tx.getHash())) {
                for (TransactionOutPoint added : outpoints) {
                    spentOutpoints.remove(added, tx.getHash());
                }
                throw new VerificationException.ConflictPossibleException(
                        "Mempool double-spend: outpoint " + outpoint + " already spent by pending tx");
            }
        }
        if (!outpoints.isEmpty()) {
            txOutpoints.put(tx, outpoints);
        }
    }

    private void verifyTransaction(Transaction tx) {
        verifyTransaction(tx, true);
    }

    /**
     * Verify {@code tx}, opening a pooled store only when it actually has
     * spendable inputs (orders, coinbase-like transactions never touch the DB).
     *
     * @param requireFee see {@link #verifyTransaction(Transaction, BlockStoreInterface, boolean)}
     */
    private void verifyTransaction(Transaction tx, boolean requireFee) {
        if (!hasSpendableInput(tx)) {
            verifyTransaction(tx, null, requireFee);
            return;
        }
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
        } catch (Exception e) {
            throw new VerificationException("Mempool: cannot open store for verification");
        }
        try {
            verifyTransaction(tx, store, requireFee, true);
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
    @SuppressWarnings("serial")
    private static final class AlreadyDurablyQueuedException extends VerificationException {
        AlreadyDurablyQueuedException() {
            super("transaction already owns a durable batch reservation");
        }
    }

    private void verifyTransaction(Transaction tx, BlockStoreInterface sharedStore, boolean requireFee) {
        verifyTransaction(tx, sharedStore, requireFee, false, false);
    }

    private void verifyTransaction(Transaction tx, BlockStoreInterface sharedStore, boolean requireFee,
            boolean ownReservationIsDuplicate) {
        verifyTransaction(tx, sharedStore, requireFee, ownReservationIsDuplicate, false);
    }

    /**
     * @param allowUnattributedSpendPending true only on block-orphan recovery
     *            paths: the transaction's own input was marked spend-pending by
     *            the batch block now being recovered, but a non-durable store
     *            (and F7 connect-time marks) records no owning transaction hash
     *            to distinguish it from a stranger's claim.
     */
    private void verifyTransaction(Transaction tx, BlockStoreInterface sharedStore, boolean requireFee,
            boolean ownReservationIsDuplicate, boolean allowUnattributedSpendPending) {
        tx.verify();
        // Coinbase-like transactions mint value by protocol design; their value
        // conservation is validated by the reward solidity checks, not here.
        if (tx.isCoinBase()) {
            return;
        }
        List<TransactionInput> inputs = tx.getInputs();

        Map<String, net.bigtai.core.Coin> valueIn = new HashMap<>();
        Map<String, net.bigtai.core.Coin> valueOut = new HashMap<>();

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
                } catch (net.bigtai.exception.BlockStoreException e) {
                    throw new VerificationException("Mempool: UTXO lookup failed for " + outpoint, e);
                }
                if (utxo == null) {
                    throw new VerificationException("Mempool: UTXO not found for " + outpoint);
                }
                // C6: the same bonded-output rule the block check applies (see
                // StakeService.isGuardedBondOutput), so admission is never weaker
                // than validation.
                try {
                    if (networkParameters != null && net.bigtai.server.service.StakeService.isGuardedBondOutput(
                            outpoint.getBlockHash(), outpoint.getTxHash(), outpoint.getIndex(), sharedStore,
                            networkParameters.getSlotsPerEpoch())) {
                        throw new VerificationException.InvalidTransactionException(
                                "Mempool: cannot spend a bonded stake output: " + outpoint);
                    }
                } catch (net.bigtai.exception.BlockStoreException e) {
                    throw new VerificationException("Mempool: stake bond lookup failed", e);
                }
                // M4: the bonded-stake guard the block check applies. Spending a
                // bonded deposit (index 0) or its slashing refund bypasses the
                // withdrawal delay; the mempool used to admit it and only the
                // block check refused it.
                if ((outpoint.getIndex() == 0
                        || outpoint.getIndex() == net.bigtai.server.service.StakeService.SLASHING_REFUND_OUTPUT_INDEX)) {
                    try {
                        if (sharedStore.getStakeDepositByOutput(outpoint.getBlockHash(),
                                outpoint.getTxHash()) != null) {
                            throw new VerificationException.InvalidTransactionException(
                                    "Mempool: cannot spend a bonded stake output: " + outpoint);
                        }
                    } catch (net.bigtai.exception.BlockStoreException e) {
                        throw new VerificationException("Mempool: stake deposit lookup failed", e);
                    }
                }
                // M4: the burned-address rule, same as the block check.
                if (ServiceBaseCheck.isBurnedAddress(utxo.getAddress(), confirmedChainlength(sharedStore))) {
                    throw new VerificationException.InvalidTransactionException(
                            "Mempool: source address is burned: " + utxo.getAddress());
                }
                if (utxo.isSpent()) {
                    // M1: L0 never takes the durable path, so the spendpending
                    // guard below is ORDER-only. Without this check a replay of an
                    // already-CONFIRMED spend was admitted (no fee paid), batched,
                    // parked by conflict detection, and re-queued with its
                    // batch-mates every slot — a livelock. Deterministic, so the
                    // caller must drop it rather than retry.
                    throw new VerificationException.ConflictPossibleException(
                            "Mempool: outpoint already spent on chain: " + outpoint
                                    + (utxo.getSpenderBlockHash() != null
                                            ? " by " + utxo.getSpenderBlockHash()
                                            : ""));
                }
                inputUtxos.set(index, utxo);
                if (utxo.isSpendPending()) {
                    // Same timeout the wallet/validator checkSpendpending uses:
                    // a pending claim whose spender never confirmed must not
                    // hide the outpoint forever.
                    long pendingTime = utxo.getSpendPendingTime();
                    boolean expired = pendingTime > 0
                            && System.currentTimeMillis() - pendingTime > SPEND_PENDING_TIMEOUT_MS;
                    if (sharedStore instanceof DurableAdmissionStore durableStore) {
                        Sha256Hash owner;
                        try {
                            owner = durableStore.getSpendPendingTxHash(utxo);
                        } catch (BlockStoreException e) {
                            throw new VerificationException(
                                    "Mempool: outpoint reservation lookup failed", e);
                        }
                        if (owner == null) {
                            if (!expired && !allowUnattributedSpendPending) {
                                throw new VerificationException.ConflictPossibleException(
                                        "Mempool: outpoint has a live spend-pending claim: "
                                                + outpoint);
                            }
                        } else if (!owner.equals(tx.getHash())) {
                            throw new VerificationException.ConflictPossibleException(
                                    "Durable outpoint reservation belongs to another transaction: "
                                            + outpoint);
                        } else if (ownReservationIsDuplicate) {
                            // A persisted spendpending owner alone does not prove
                            // the DURABLE queue owns publication: after a restart
                            // the in-memory MICRO queue is empty while the row and
                            // its reservation survive. Consult the action owner
                            // first; only DURABLE/PUBLISHED (or a claim-less legacy
                            // reservation) is the batcher's duplicate. A MICRO
                            // claim is this transaction's own restart recovery and
                            // must be re-enqueued with the existing reservation.
                            String actionOwner;
                            try {
                                actionOwner = durableStore.getActionAdmissionOwner(tx.getHash());
                            } catch (BlockStoreException e) {
                                throw new VerificationException(
                                        "Mempool: outpoint reservation owner lookup failed", e);
                            }
                            if (!"MICRO".equals(actionOwner)) {
                                throw new AlreadyDurablyQueuedException();
                            }
                        }
                    } else if (!expired && !allowUnattributedSpendPending) {
                        // A remotely connected unconfirmed block spends its
                        // inputs as well; a conflicting mempool transaction
                        // must not be admitted against a live claim.
                        throw new VerificationException.ConflictPossibleException(
                                "Mempool: outpoint has a live spend-pending claim: " + outpoint);
                    }
                }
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
        for (Map.Entry<String, net.bigtai.core.Coin> entry : valueOut.entrySet()) {
            net.bigtai.core.Coin inVal = valueIn.get(entry.getKey());
            if (inVal == null) {
                throw new VerificationException.InvalidTransactionException(
                        "Transaction input and output values do not match");
            }
            if (!feeMarketActive() && entry.getValue().isBIG() && !feePaid) {
                if (inVal.compareTo(entry.getValue().add(new net.bigtai.core.Coin(
                        defaultFee(), net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID))) >= 0) {
                    feePaid = true;
                }
            }
            if (inVal.compareTo(entry.getValue()) < 0) {
                throw new VerificationException.InvalidTransactionException(
                        "Transaction input and output values do not match");
            }
        }
        if (feeMarketActive()) {
            net.bigtai.core.FeeSchedule schedule = networkParameters.getFeeSchedule();
            net.bigtai.core.TransactionFeePolicy.Breakdown breakdown;
            try {
                breakdown = net.bigtai.core.TransactionFeePolicy.analyze(tx, schedule);
            } catch (net.bigtai.core.TransactionFeePolicy.InvalidFeeTransaction e) {
                throw new VerificationException.InvalidTransactionException(e.getMessage());
            }
            net.bigtai.core.Coin bigInput = valueIn.get(NetworkParameters.BIGT_AI_TOKENID_STRING);
            net.bigtai.core.Coin bigOutput = valueOut.get(NetworkParameters.BIGT_AI_TOKENID_STRING);
            long settlementChainlength = sharedStore == null ? 0L
                    : Math.max(0L, confirmedChainlength(sharedStore) + 1L);
            java.math.BigInteger feeSurplus = net.bigtai.server.fee.TransactionFeeAccounting.feeSurplus(
                    tx,
                    bigInput == null ? java.math.BigInteger.ZERO : bigInput.getValue(),
                    bigOutput == null ? java.math.BigInteger.ZERO : bigOutput.getValue(),
                    networkParameters, settlementChainlength);
            feeInfos.put(tx.getHash(), new FeeInfo(feeSurplus, breakdown.weight()));
            boolean protocolExempt = net.bigtai.server.fee.FeeExemption
                    .isProtocolExemptForAdmission(getTransactionType(tx), tx);
            if (requireFee && !protocolExempt
                    && feeSurplus.compareTo(breakdown.requiredFee()) < 0) {
                feeRejectedCount.increment();
                log.debug("fee-market reject: tx={} required={} paid={} weight={}",
                        tx.getHash(), breakdown.requiredFee(), feeSurplus, breakdown.weight());
                throw new VerificationException.NoFeeException(
                        "required fee " + breakdown.requiredFee() + " (base "
                                + breakdown.baseFee() + " + weight " + breakdown.weightFee()
                                + " for billableWeight " + breakdown.billableWeight()
                                + "), paid " + feeSurplus + " tx " + tx.getHash());
            }

        } else {
            if (!feePaid) {
                net.bigtai.core.Coin bigInput = valueIn.get(NetworkParameters.BIGT_AI_TOKENID_STRING);
                net.bigtai.core.Coin bigOutput = valueOut.get(NetworkParameters.BIGT_AI_TOKENID_STRING);
                if (bigOutput == null && bigInput != null
                        && bigInput.compareTo(new net.bigtai.core.Coin(
                                defaultFee(), net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID)) >= 0) {
                    feePaid = true;
                }
            }
            verifyPredictionFeeSplit(tx, valueIn, valueOut, sharedStore);
            if (requireFee && !feePaid && valueIn.containsKey(NetworkParameters.BIGT_AI_TOKENID_STRING)) {
                log.debug("NoFeeException reject: tx={} inputs={} valueIn={} valueOut={}",
                        tx.getHash(), inputs == null ? 0 : inputs.size(), valueIn, valueOut);
                throw new VerificationException.NoFeeException(new net.bigtai.core.Coin(
                        defaultFee(), net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID).toString());
            }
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
                if (!net.bigtai.server.stablecoin.StablecoinTransferHandler
                        .isTransactionEligible(tx, inputUtxos, sharedStore, networkParameters)) {
                    throw new VerificationException.InvalidTransactionException(
                            "Transaction violates the stablecoin policy: " + tx.getHash());
                }
            } catch (net.bigtai.exception.BlockStoreException e) {
                throw new VerificationException("Mempool: stablecoin policy lookup failed", e);
            }
        }
    }

    /**
     * Confirmed reward chainlength, used for the height-gated admission rules
     * (burned addresses activate at a chain height). Falls back to 0 when the
     * store cannot answer, so admission never fails for bookkeeping reasons.
     */
    private static long confirmedChainlength(BlockStoreInterface store) {
        try {
            net.bigtai.core.TXReward tip = store.getMaxConfirmedReward();
            return tip == null ? 0L : tip.getChainLength();
        } catch (Exception e) {
            return 0L;
        }
    }

    private static boolean hasNonBigToken(Map<String, net.bigtai.core.Coin> valueIn,            Map<String, net.bigtai.core.Coin> valueOut) {
        for (String tokenid : valueIn.keySet()) {
            if (!NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenid)) {
                return true;
            }
        }
        for (String tokenid : valueOut.keySet()) {
            if (!NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenid)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A prediction event that declares BIG collateral attaches its native fee
     * to the same burn. Admission must split the verified BIG burn into the
     * declared collateral plus the fee, instead of counting the collateral as
     * fee payment. Below activation the historical admission verdict is kept.
     */
    private void verifyPredictionFeeSplit(Transaction tx, Map<String, net.bigtai.core.Coin> valueIn,
            Map<String, net.bigtai.core.Coin> valueOut, BlockStoreInterface store) {
        if (networkParameters == null || !networkParameters.orderSettlementChain() || tx.getData() == null
                || !"ContractEventInfo".equals(tx.getDataClassName())) {
            return;
        }
        if (!hardenedPredictionAdmission(store)) {
            return;
        }
        ContractEventInfo info;
        try {
            info = new ContractEventInfo().parseChecked(tx.getData());
        } catch (IOException | RuntimeException malformed) {
            // The type-specific validator owns malformed payload rejection.
            return;
        }
        if (!NetworkParameters.BIGT_AI_TOKENID_STRING.equals(info.getOfferTokenid())
                || info.getOfferValue() == null || info.getOfferValue().signum() <= 0) {
            return;
        }
        String big = NetworkParameters.BIGT_AI_TOKENID_STRING;
        net.bigtai.core.Coin input = valueIn.get(big);
        net.bigtai.core.Coin output = valueOut.get(big);
        java.math.BigInteger netBurn = (input == null ? java.math.BigInteger.ZERO : input.getValue())
                .subtract(output == null ? java.math.BigInteger.ZERO : output.getValue());
        java.math.BigInteger declared = info.getOfferValue();
        if (netBurn.compareTo(declared) < 0) {
            throw new VerificationException.InvalidTransactionDataException(
                    "prediction BIG collateral exceeds the verified burn: declared " + declared + " burn "
                            + netBurn);
        }
        java.math.BigInteger required = declared.add(
                java.math.BigInteger.valueOf(defaultFee()));
        if (netBurn.compareTo(required) < 0) {
            throw new VerificationException.NoFeeException(
                    "prediction BIG collateral must leave the attached fee: burn " + netBurn + " collateral "
                            + declared + " required " + required);
        }
    }

    /** Hardening decision at the next settlement height, not a stale head. */
    private boolean hardenedPredictionAdmission(BlockStoreInterface store) {
        try {
            long nextChainlength = 0;
            if (store != null) {
                net.bigtai.core.TXReward head = store.getMaxConfirmedReward();
                if (head != null) {
                    nextChainlength = Math.max(0, head.getChainLength() + 1);
                }
            }
            return networkParameters.isHardeningActive(nextChainlength);
        } catch (Exception unavailable) {
            // Never turn an admission read failure into a consensus rule; the
            // executor still applies the beacon-height split at settlement.
            return networkParameters.isHardeningActive(0);
        }
    }

    private void verifyTransactionData(Transaction tx) {
        String dataClassName = tx.getDataClassName();
        if (dataClassName == null || tx.getData() == null) {
            return;
        }
        for (TransactionDataValidator validator : TransactionDataValidatorRegistry.validators()) {
            if (validator.supports(dataClassName)) {
                validator.validate(tx);
                return;
            }
        }
        switch (dataClassName) {
        case "UserSettingDataInfo":
            verifyUserSettingData(tx);
            break;
        default:
            break;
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
        if (feeMarketActive()) {
            return drainAllByTypeFeeOrdered(maxTotal);
        }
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

    /**
     * Fee-market selection: pending transactions are ordered by fee surplus
     * per weight (integer cross-multiplication, txid tie-break) and drained
     * highest-rate first. Results remain grouped by block type so later
     * per-type grouping and policy checks are unchanged.
     */
    private Map<BlockType, List<Transaction>> drainAllByTypeFeeOrdered(int maxTotal) {
        Map<BlockType, List<Transaction>> result = new EnumMap<>(BlockType.class);
        List<Transaction> candidates = new ArrayList<>(pendingTxns);
        candidates.sort((a, b) -> {
            FeeInfo ai = feeInfos.get(a.getHash());
            FeeInfo bi = feeInfos.get(b.getHash());
            long aw = ai == null ? 1L : ai.weight();
            long bw = bi == null ? 1L : bi.weight();
            java.math.BigInteger as = ai == null ? java.math.BigInteger.ZERO : ai.feeSurplus();
            java.math.BigInteger bs = bi == null ? java.math.BigInteger.ZERO : bi.feeSurplus();
            // compareFeeRate > 0 means a has higher priority; List.sort expects
            // a negative result to place a before b.
            return -net.bigtai.core.TransactionFeePolicy.compareFeeRate(
                    as, aw, a.getHash(), bs, bw, b.getHash());
        });
        int total = 0;
        for (Transaction tx : candidates) {
            if (total >= maxTotal) {
                break;
            }
            BlockType type = getTransactionType(tx);
            ConcurrentLinkedQueue<Transaction> typeQueue = pendingTxnsByType.get(type);
            if (!pendingTxns.remove(tx)) {
                continue;
            }
            if (typeQueue != null) {
                typeQueue.remove(tx);
            }
            feeInfos.remove(tx.getHash());
            removeOutpoints(tx);
            result.computeIfAbsent(type, k -> new ArrayList<>()).add(tx);
            mempoolSize.decrementAndGet();
            total++;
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
            net.bigtai.store.BlockStoreInterface store = storeService.getStore();
            try {
                for (Map.Entry<TransactionOutPoint, Sha256Hash> e : new ArrayList<>(spentOutpoints.entrySet())) {
                    TransactionOutPoint op = e.getKey();
                    try {
                        net.bigtai.core.UTXO u = store.getTransactionOutput(op.getBlockHash(), op.getTxHash(),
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

    /** 2026-12-21 item 10: the chain fee; manual/test mempools have no params. */
    private long defaultFee() {
        return networkParameters != null ? networkParameters.getDefaultFee()
                : net.bigtai.core.Coin.FEE_DEFAULT.getValue().longValue();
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
        feeInfos.clear();
        spentOutpoints.clear();
        txOutpoints.clear();
        // A full reset must also forget the dedup set: otherwise a deterministic
        // tx re-submitted after the reset (e.g. the fixed-fee tx built from the
        // deterministic genesis coinbase) is silently dropped as a duplicate,
        // and the next block fails the fee gate (test-harness cross-test leak).
        seenTxIds.clear();
        evictedInclusions.clear();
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
                net.bigtai.core.EVMTransactionInfo info = new net.bigtai.core.EVMTransactionInfo()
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
        case "BridgeBurnInfo":
            // C1/H3: L1 bridge burns are CROSSTANGLE value messages (the input
            // token value is destroyed and the burn is later anchored to L0).
            return BlockType.BLOCKTYPE_CROSSTANGLE;
        default:
            return BlockType.BLOCKTYPE_TRANSFER;
        }
    }
}
