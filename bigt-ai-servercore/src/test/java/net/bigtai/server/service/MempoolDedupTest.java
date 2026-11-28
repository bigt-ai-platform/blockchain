package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Proxy;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.TransactionStatus;
import net.bigtai.server.data.TransactionStatusRecord;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.BlockStoreInterface;

/**
 * Unit tests for mempool re-admission hardening (twin-block incident
 * 2026-09-11: one submit, same tx batched into two TRANSFER blocks).
 * Plain JUnit, no Spring context required.
 */
public class MempoolDedupTest {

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

    private static final class RecordingMempool extends MempoolService {
        private final List<Transaction> requeued = new java.util.ArrayList<>();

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
}
