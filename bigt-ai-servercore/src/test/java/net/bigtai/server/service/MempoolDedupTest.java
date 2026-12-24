package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.TransactionStatus;
import net.bigtai.server.data.TransactionStatusRecord;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.DurableAdmissionStore;

/**
 * Unit tests for mempool re-admission hardening (twin-block incident
 * 2026-09-11: one submit, same tx batched into two TRANSFER blocks).
 * Plain JUnit, no Spring context required.
 */
public class MempoolDedupTest {

    private static final class OrderParams extends TestParams {
        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    }

    private Transaction newTx() {
        Transaction tx = new Transaction(TestParams.get());
        tx.getHash();
        return tx;
    }

    /** Store stub answering getTransactionStatus with a fixed status. */
    private BlockStoreInterface statusStore(TransactionStatus status) {
        return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    if (method.getName().equals("getTransactionStatus")) {
                        return new TransactionStatusRecord((Sha256Hash) args[0], status, null, null, null, 0L,
                                0L);
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    /**
     * A single transaction with thousands of outputs is one indivisible object
     * that bypasses batch block count/byte grouping; reject it at admission so
     * a small validator cannot be forced to materialize a 10–16 MB transaction.
     */
    /** Public validator default: 250 tx per batch block. */
    @Test
    public void testBatchGroupsUseValidatorSize() {
        List<Transaction> txs = new java.util.ArrayList<>();
        for (int i = 0; i < 500; i++) {
            txs.add(newTx());
        }
        List<List<Transaction>> groups = BlockSaveService.groupBySize(txs);
        assertEquals(2, groups.size(), "500 txs at the 250 default must split into two blocks");
        assertEquals(250, groups.get(0).size());
        assertEquals(250, groups.get(1).size());
    }

    @Test
    public void testOversizedTransactionRejected() {
        MempoolService mempool = new MempoolService();
        Transaction tx = newTx();
        tx.setData(new byte[2 * 1024 * 1024]);
        assertThrows(VerificationException.class, () -> mempool.submitTransaction(tx));
        assertEquals(0, mempool.size(), "oversized tx must not be queued");
    }

    @Test
    public void testRequeueSkipsAlreadyPending() {
        MempoolService mempool = new MempoolService();
        Transaction tx = newTx();
        mempool.requeue(List.of(tx));
        assertEquals(1, mempool.size());
        mempool.requeue(List.of(tx));
        assertEquals(1, mempool.size(),
                "requeue must skip an already-pending tx, or it drains twice into twin blocks");
        long copies = mempool.getPending().stream().filter(t -> t.getHash().equals(tx.getHash())).count();
        assertEquals(1, copies);
    }

    /**
     * Regression for the prod tail-drop: the invalidated-block reconciliation
     * usually runs on a manually constructed ServiceBaseCheck/ServiceVerifyReward
     * (outside Spring), whose inherited optional mempool is null. Before the
     * process-wide fallback, such a tx was marked DROPPED and never retried,
     * so a 200-tx burst lost its last 6 txs and the benchmark waited out the
     * full confirm timeout.
     */
    @Test
    public void testInvalidatedBlockRequeuesWithoutSpringInjection() throws Exception {
        MempoolService previous = MempoolService.getProcessInstance();
        RecordingMempool mempool = new RecordingMempool();
        mempool.registerProcessInstance();
        try {
            TestParams params = TestParams.get();
            Block block = new Block(params);
            block.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
            block.setPrevBlockHash(Sha256Hash.ZERO_HASH);
            block.setPrevBranchBlockHash(Sha256Hash.ZERO_HASH);
            Transaction tx = new Transaction(params);
            tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 0, new Script(new byte[] { 0x51 }));
            block.addTransaction(tx);

            BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        if (method.getName().equals("getConfirmedBlockForTransaction")) {
                            return null;
                        }
                        if (method.getName().equals("getTransactionStatus")) {
                            return new TransactionStatusRecord(tx.getHash(), TransactionStatus.BATCHED,
                                    block.getHash(), 1L, null, 0L, 0L);
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });

            // 4-arg constructor = the manual (non-Spring) construction used by
            // the solidify/beacon path; its inherited mempool field is null.
            ServiceVerifyReward service = new ServiceVerifyReward(null, params, null, null);
            service.reconcileInvalidatedBlock(new BlockWrap(block, null, params), store);

            assertEquals(1, mempool.requeued.size(),
                    "orphaned tx must be re-admitted through the process mempool, not marked DROPPED");
            assertEquals(tx.getHash(), mempool.requeued.get(0).getHash());
        } finally {
            MempoolService.setProcessInstanceForTest(previous);
        }
    }

    @Test
    public void partiallyRejectedMicroBatchReleasesTheAcceptedPrefix() throws Exception {
        OrderParams params = new OrderParams();
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);
        when(store.claimActionAdmission(any(), eq("MICRO")))
                .thenReturn(new net.bigtai.store.DurableAdmissionStore.ActionAdmissionClaim("MICRO", true, 1L));

        MempoolService mempool = new MempoolService();
        setMempoolField(mempool, "networkParameters", params);
        StoreService storeService = mock(StoreService.class);
        when(storeService.getStore()).thenReturn(store);
        setMempoolField(mempool, "storeService", storeService);

        Transaction valid = newTx();
        valid.setData("valid-prefix".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Transaction rejected = newTx();
        rejected.setData(new byte[2 * 1024 * 1024]);

        assertThrows(VerificationException.class,
                () -> mempool.submitTransactions(List.of(valid, rejected), store));
        assertEquals(0, mempool.size(), "the accepted prefix is removed with the rejected item");
        // The whole payload owned one database transaction, so the abort
        // already removed the claim/reservation rows; a second release would
        // be redundant (and could race a fresh claimant).
        verify(store, org.mockito.Mockito.never()).releaseActionAdmission(valid.getHash(), "MICRO");
        verify(store).abortDatabaseBatchWrite();

        // Without clearing seenTxIds and the claim, this retry would be
        // silently dropped as a duplicate that is no longer queued.
        mempool.submitTransactions(List.of(valid), store);
        assertEquals(1, mempool.size(), "the valid prefix is retryable in the same process");
    }

    /**
     * M5: an L0 transaction rejected by validation is NOT recorded as seen, so a
     * retry is re-validated instead of being answered as a duplicate that was
     * never queued. Before the fix the id was recorded before validation, so a
     * transaction rejected for a transient reason ("UTXO not found", DB error)
     * was blacklisted for the life of the process and the client's retry was
     * silently swallowed.
     */
    @Test
    public void rejectedL0TransactionIsRetryable() {
        MempoolService mempool = new MempoolService();
        Transaction rejected = newTx();
        rejected.addOutput(new Coin(java.math.BigInteger.ONE,
                Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)), new Script(new byte[] {}));

        assertThrows(VerificationException.class, () -> mempool.submitTransaction(rejected));
        // The retry must report the REAL error again, not a silent duplicate.
        assertThrows(VerificationException.class, () -> mempool.submitTransaction(rejected),
                "a rejected L0 transaction must be re-validated on retry, not answered as a duplicate");
        assertEquals(0, mempool.size());
    }

    /**
     * M6: the process-local outpoint claim is fail-closed for every store. A
     * conflict check followed by a plain {@code put} let two concurrent
     * submissions of the same spend both queue; the second claim now loses the
     * race instead of silently stealing the outpoint.
     */
    @Test
    public void nonDurableOutpointClaimIsFailClosed() throws Throwable {
        MempoolService mempool = new MempoolService();
        Transaction first = newTx();
        Transaction second = newTx();
        first.setData("first-spend".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        second.setData("second-spend".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Sha256Hash blockHash = Sha256Hash.of("funding-block".getBytes());
        Sha256Hash fundingTx = Sha256Hash.of("funding-tx".getBytes());
        Script script = new Script(new byte[] {});
        first.addInput(blockHash, fundingTx, 0, script);
        second.addInput(blockHash, fundingTx, 0, script);

        finishCheckAndAdd(mempool, first);
        assertThrows(VerificationException.ConflictPossibleException.class,
                () -> finishCheckAndAdd(mempool, second),
                "the second spend of a claimed outpoint must lose the race");

        Map<net.bigtai.core.TransactionOutPoint, Sha256Hash> spent = spentOutpoints(mempool);
        assertEquals(first.getHash(), spent.get(first.getInputs().get(0).getOutpoint()),
                "the first claimant keeps the outpoint");
    }

    private static void finishCheckAndAdd(MempoolService mempool, Transaction tx) throws Throwable {
        java.lang.reflect.Method method = MempoolService.class.getDeclaredMethod("finishCheckAndAdd",
                Transaction.class);
        method.setAccessible(true);
        try {
            method.invoke(mempool, tx);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<net.bigtai.core.TransactionOutPoint, Sha256Hash> spentOutpoints(MempoolService mempool)
            throws Exception {
        java.lang.reflect.Field field = MempoolService.class.getDeclaredField("spentOutpoints");
        field.setAccessible(true);
        return (Map<net.bigtai.core.TransactionOutPoint, Sha256Hash>) field.get(mempool);
    }

    @Test
    public void microAdmissionReservesTheOutpointInTheDatabase() throws Exception {
        OrderParams params = new OrderParams();
        Sha256Hash blockHash = Sha256Hash.of("funding-block".getBytes());
        Sha256Hash fundingTx = Sha256Hash.of("funding-tx".getBytes());
        Script script = new Script(new byte[] {});
        UTXO utxo = new UTXO(fundingTx, 0, new Coin(java.math.BigInteger.TEN,
                Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)), false, script, "addr", blockHash,
                "", null, NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);

        boolean[] reserved = { false };
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);
        when(store.getTransactionOutput(eq(blockHash), eq(fundingTx), eq(0L))).thenReturn(utxo);
        when(store.claimTransactionOutputSpendPending(any(UTXO.class), any())).thenAnswer(inv -> {
            if (reserved[0]) {
                return false;
            }
            reserved[0] = true;
            return true;
        });

        MempoolService mempool = new MempoolService();
        setMempoolField(mempool, "networkParameters", params);

        Transaction first = new Transaction(params);
        first.addInput(blockHash, fundingTx, 0, script);
        Transaction competitor = new Transaction(params);
        competitor.addInput(blockHash, fundingTx, 0, script);

        assertEquals(1, mempool.reserveAdmissionInputs(first, store, true).size());
        assertThrows(VerificationException.ConflictPossibleException.class,
                () -> mempool.reserveAdmissionInputs(competitor, store, true),
                "two different transactions must not both own the funded outpoint");
    }

    private static void setMempoolField(MempoolService mempool, String name, Object value) throws Exception {
        java.lang.reflect.Field field = MempoolService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(mempool, value);
    }

    /**
     * M8b: a block admission must be all-or-nothing. The capacity check used to
     * run per transaction inside the loop, so a block that no longer fit queued
     * a prefix and threw; the caller dropped the block, leaving the prefix's
     * outpoint guards claimed and its suffix lost.
     */
    @Test
    public void blockAdmissionRejectsAtomicallyWhenCapacityIsShort() throws Exception {
        MempoolService mempool = new MempoolService();
        net.bigtai.server.config.ServerConfiguration configuration = mock(
                net.bigtai.server.config.ServerConfiguration.class);
        when(configuration.getMempoolMaxTx()).thenReturn(1);
        setMempoolField(mempool, "serverConfiguration", configuration);

        Block block = new Block(TestParams.get());
        block.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        block.addTransaction(newTx());
        Transaction second = newTx();
        second.setData("second-block-tx".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        block.addTransaction(second);

        assertThrows(VerificationException.MempoolFullException.class,
                () -> mempool.submit(block),
                "a block that does not fit must be rejected before any tx is queued");
        assertEquals(0, mempool.size(), "partial block admission must leave no residue");
        assertTrue(mempool.getSpentOutpoints().isEmpty());
    }

    /**
     * L1: when a drained window spans several blocks and one save fails, only
     * the failed block's transactions may be re-queued. The siblings are
     * already persisted; re-queueing them produced twin blocks.
     */
    @Test
    public void partialBatchSaveRequeuesOnlyTheFailedGroup() {
        RecordingMempool mempool = new RecordingMempool();
        Transaction savedSibling = newTx();
        Transaction failed = newTx();
        savedSibling.setData("saved-sibling".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        failed.setData("failed-group".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        BlockSaveService.PartialBatchException failure = new BlockSaveService.PartialBatchException(
                new IllegalStateException("save failed"), List.of(failed), 1);
        BlockSaveService.requeueFailed(mempool, failure, List.of(savedSibling, failed));

        assertEquals(1, mempool.requeued.size());
        assertEquals(failed.getHash(), mempool.requeued.get(0).getHash());
        assertEquals(1, BlockSaveService.savedCount(failure, 2));
    }

    /**
     * M2b: an inclusion that never confirms must not strand the transaction.
     * Eviction keeps the outpoint guard on purpose (so a conflicting spend
     * cannot slip in), which makes the eviction record the only route back into
     * the pool.
     */
    @Test
    public void evictedTxWhoseBlockNeverConfirmsIsRestored() throws Exception {
        MempoolService mempool = new MempoolService();
        Sha256Hash fundingBlock = Sha256Hash.of("m2b-funding-block".getBytes());
        Sha256Hash fundingTx = Sha256Hash.of("m2b-funding-tx".getBytes());
        Script script = new Script(new byte[] { 0x51 });
        Transaction tx = new Transaction(TestParams.get());
        tx.addInput(fundingBlock, fundingTx, 0, new Script(new byte[] {}));
        tx.addOutput(new Coin(java.math.BigInteger.valueOf(900),
                Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)), script);
        mempool.requeue(List.of(tx));
        assertEquals(1, mempool.size());

        Block block = new Block(TestParams.get());
        block.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        block.setPrevBlockHash(Sha256Hash.ZERO_HASH);
        block.setPrevBranchBlockHash(Sha256Hash.ZERO_HASH);
        block.addTransaction(tx);
        assertEquals(1, mempool.evictIncluded(block));
        assertEquals(0, mempool.size());
        assertFalse(mempool.getSpentOutpoints().isEmpty(), "the guard stays until confirmation");

        UTXO funded = new UTXO(fundingTx, 0,
                new Coin(java.math.BigInteger.valueOf(1000),
                        Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)),
                false, script, "m2b-address", fundingBlock, "", null,
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);
        net.bigtai.core.BlockEvaluation parked = mock(net.bigtai.core.BlockEvaluation.class);
        when(parked.isConfirmed()).thenReturn(false);
        when(parked.getChainlength()).thenReturn(0L);
        BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                    case "getConfirmedBlockForTransaction":
                        return null;
                    case "getBlockEvaluationsByhashs":
                        return parked;
                    case "getTransactionOutput":
                        return funded;
                    case "getStakeDepositByOutput":
                        return null;
                    case "getMaxConfirmedReward":
                        return null;
                    default:
                        throw new UnsupportedOperationException(method.getName());
                    }
                });

        long now = System.currentTimeMillis() + MempoolService.evictedInclusionLeaseMs() + 1;
        assertEquals(1, mempool.reconcileEvictedInclusions(store, now),
                "a tx whose including block never confirms must be re-admitted");
        assertEquals(1, mempool.size());
        assertEquals(tx.getHash(), mempool.getPending().get(0).getHash());
    }

    /** A confirmed inclusion is sealed, not restored. */
    @Test
    public void evictedTxThatConfirmsIsNotRestored() throws Exception {
        MempoolService mempool = new MempoolService();
        Transaction tx = newTx();
        mempool.requeue(List.of(tx));
        Block block = new Block(TestParams.get());
        block.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        block.setPrevBlockHash(Sha256Hash.ZERO_HASH);
        block.setPrevBranchBlockHash(Sha256Hash.ZERO_HASH);
        block.addTransaction(tx);
        mempool.evictIncluded(block);

        BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("getConfirmedBlockForTransaction")) {
                        return block.getHash();
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

        long now = System.currentTimeMillis() + MempoolService.evictedInclusionLeaseMs() + 1;
        assertEquals(0, mempool.reconcileEvictedInclusions(store, now));
        assertEquals(0, mempool.size());
    }

    private static final class RecordingMempool extends MempoolService {
        private final List<Transaction> requeued = new java.util.ArrayList<>();

        @Override
        public void requeue(java.util.Collection<Transaction> txs) {
            requeued.addAll(txs);
        }

        @Override
        public void reSubmitFromInvalidBlock(Transaction tx, BlockStoreInterface store) {
            requeued.add(tx);
        }
    }

    @Test
    public void testReSubmitRefusesSealedTx() throws Exception {
        MempoolService mempool = new MempoolService();
        Transaction tx = newTx();
        // Sealed in a live block (BATCHED, not dropped): must be refused.
        assertFalse(mempool.reSubmit(tx, statusStore(TransactionStatus.BATCHED)),
                "a refused re-admission must report failure so callers do not relabel it MEMPOOL");
        assertEquals(0, mempool.size());
        assertTrue(mempool.getPending().isEmpty());
        // Dropped by a reorg: recovery must re-admit.
        assertTrue(mempool.reSubmit(tx, statusStore(TransactionStatus.DROPPED)),
                "an accepted re-admission reports success");
        assertEquals(1, mempool.size());
        assertEquals(tx.getHash(), mempool.getPending().get(0).getHash());
    }

    @Test
    public void mixedDurableSubmissionDoesNotMarkItsFreshTransactionSeen() throws Exception {
        MempoolService mempool = new MempoolService();
        Transaction first = newTx();
        Transaction second = newTx();
        Transaction fresh = newTx();
        first.setData("durable-first".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        second.setData("durable-second".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        fresh.setData("durable-fresh".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Block initial = Block.setBlock7(TestParams.get(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        initial.addTransaction(first);
        initial.addTransaction(second);
        MempoolService.DurableAdmission admitted = mempool.admitDurable(initial, null);
        assertNotNull(admitted);
        mempool.recordDurableAdmission(admitted);

        Block mixed = Block.setBlock7(TestParams.get(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        mixed.addTransaction(first);
        mixed.addTransaction(fresh);
        assertThrows(VerificationException.ConflictPossibleException.class,
                () -> mempool.admitDurable(mixed, null));

        Block freshOnly = Block.setBlock7(TestParams.get(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        freshOnly.addTransaction(fresh);
        assertNotNull(mempool.admitDurable(freshOnly, null),
                "the fresh tx from a rejected mixed submission must remain admissible");
    }

    /**
     * M4: admission must apply the block rule that a bonded stake output (a
     * deposit at index 0, or its slashing refund) cannot be spent before the
     * withdrawal delay. The mempool admitted it; only the block check refused it,
     * so the producer built a block its peers reject.
     */
    @Test
    public void bondedStakeOutputIsRejectedAtAdmission() throws Exception {
        MempoolService mempool = bondedStoreMempool(true, "1NotBurned1111111111111111111111111111",
                0L);
        Transaction tx = newTx();
        tx.addInput(Sha256Hash.of("stake-block".getBytes()), Sha256Hash.of("stake-tx".getBytes()), 0,
                new Script(new byte[] { 0x51 }));
        tx.addOutput(new Coin(java.math.BigInteger.valueOf(1000),
                Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)), new Script(new byte[] { 0x51 }));

        VerificationException.InvalidTransactionException rejected = assertThrows(
                VerificationException.InvalidTransactionException.class,
                () -> mempool.submitTransaction(tx),
                "a bonded stake output must not be spendable through the mempool");
        assertTrue(rejected.getMessage() != null && rejected.getMessage().contains("bonded"),
                "rejection must name the bonded output, got: " + rejected.getMessage());
    }

    /**
     * M4: admission must apply the burned-address rule too. The address list is
     * height-gated, so the confirmed chainlength decides it.
     */
    @Test
    public void burnedSourceAddressIsRejectedAtAdmission() throws Exception {
        // 1ACA4... is locked from chain 552648 (see BurnedAddress.init()).
        MempoolService mempool = bondedStoreMempool(false, "1ACA4Yt4YYwCxiVDR2SpcYN7XuvAeCGU7s",
                600_000L);
        Transaction tx = newTx();
        tx.addInput(Sha256Hash.of("burned-block".getBytes()), Sha256Hash.of("burned-tx".getBytes()), 0,
                new Script(new byte[] { 0x51 }));
        tx.addOutput(new Coin(java.math.BigInteger.valueOf(1000),
                Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)), new Script(new byte[] { 0x51 }));

        VerificationException.InvalidTransactionException rejected = assertThrows(
                VerificationException.InvalidTransactionException.class,
                () -> mempool.submitTransaction(tx),
                "a spend from a burned address must be refused at admission");
        assertTrue(rejected.getMessage() != null && rejected.getMessage().contains("burned"),
                "rejection must name the burned address, got: " + rejected.getMessage());
    }

    /** Mempool whose UTXO row is funded and optionally registered as a bond. */
    private MempoolService bondedStoreMempool(boolean bonded, String utxoAddress, long confirmedChainlength)
            throws Exception {
        Sha256Hash blockHash = Sha256Hash.of((bonded ? "stake-block" : "burned-block").getBytes());
        Sha256Hash txHash = Sha256Hash.of((bonded ? "stake-tx" : "burned-tx").getBytes());
        Script script = new Script(new byte[] { 0x51 });
        UTXO utxo = new UTXO(txHash, 0,
                new Coin(java.math.BigInteger.valueOf(10_000), Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)),
                false, script, utxoAddress, blockHash, "", null,
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(eq(blockHash), eq(txHash), eq(0L))).thenReturn(utxo);
        net.bigtai.core.TXReward tip = mock(net.bigtai.core.TXReward.class);
        when(tip.getChainLength()).thenReturn(confirmedChainlength);
        when(store.getMaxConfirmedReward()).thenReturn(tip);
        if (bonded) {
            when(store.getStakeDepositByOutput(eq(blockHash), eq(txHash)))
                    .thenReturn(new net.bigtai.core.StakeRecord(new byte[] { 0x01 },
                            net.bigtai.server.service.StakeService.MIN_STAKE, new byte[] { 0x02 }));
        }

        MempoolService mempool = new MempoolService();
        StoreService storeService = mock(StoreService.class);
        when(storeService.getStore()).thenReturn(store);
        setMempoolField(mempool, "storeService", storeService);
        return mempool;
    }

    /** C-5: a coinbase transaction must never enter the mempool. */
    @Test
    void coinbaseTransactionsAreRejectedAtAdmission() {
        MempoolService mempool = new MempoolService();
        Transaction tx = new Transaction(TestParams.get());
        tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, -1,
                new Script(new byte[] { 0x51 }));
        assertTrue(tx.isCoinBase(), "precondition: the transaction is a coinbase");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> mempool.submitTransaction(tx));
        assertTrue(e.getMessage().contains("coinbase"), e.getMessage());
    }

    /**
     * F7: a remotely connected unconfirmed block marks its inputs spend-pending;
     * a conflicting mempool transaction must be rejected against that live claim.
     */
    @Test
    void conflictingSpendAgainstConnectedSpendPendingOutputIsRejected() throws Exception {
        Sha256Hash blockHash = Sha256Hash.of("remote-unconfirmed-block".getBytes());
        Sha256Hash txHash = Sha256Hash.of("remote-unconfirmed-tx".getBytes());
        Script script = new Script(new byte[] { 0x51 });
        UTXO utxo = new UTXO(txHash, 0,
                new Coin(java.math.BigInteger.valueOf(10_000),
                        Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)),
                false, script, "1NotBurned1111111111111111111111111111", blockHash, "", null,
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);
        utxo.setSpendPending(true);
        utxo.setSpendPendingTime(System.currentTimeMillis());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(eq(blockHash), eq(txHash), eq(0L))).thenReturn(utxo);
        net.bigtai.core.TXReward tip = mock(net.bigtai.core.TXReward.class);
        when(tip.getChainLength()).thenReturn(0L);
        when(store.getMaxConfirmedReward()).thenReturn(tip);

        MempoolService mempool = new MempoolService();
        StoreService storeService = mock(StoreService.class);
        when(storeService.getStore()).thenReturn(store);
        setMempoolField(mempool, "storeService", storeService);

        Transaction tx = new Transaction(TestParams.get());
        tx.addInput(blockHash, txHash, 0, script);
        tx.addOutput(new Coin(java.math.BigInteger.valueOf(1000),
                Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)), script);

        VerificationException.ConflictPossibleException rejected = assertThrows(
                VerificationException.ConflictPossibleException.class,
                () -> mempool.submitTransaction(tx),
                "a conflicting spend of a remotely connected unconfirmed output must be rejected");
        assertTrue(rejected.getMessage() != null && rejected.getMessage().contains("spend-pending"),
                "rejection must identify the spend-pending claim, got: " + rejected.getMessage());
        assertEquals(0, mempool.size());
    }
}
