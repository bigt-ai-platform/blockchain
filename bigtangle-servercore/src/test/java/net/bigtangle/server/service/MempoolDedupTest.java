package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Proxy;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.Transaction;
import net.bigtangle.params.TestParams;
import net.bigtangle.server.data.TransactionStatus;
import net.bigtangle.server.data.TransactionStatusRecord;
import net.bigtangle.store.BlockStoreInterface;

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

    @Test
    public void testReSubmitRefusesSealedTx() throws Exception {
        MempoolService mempool = new MempoolService();
        Transaction tx = newTx();
        // Sealed in a live block (BATCHED, not dropped): must be refused.
        mempool.reSubmit(tx, statusStore(TransactionStatus.BATCHED));
        assertEquals(0, mempool.size());
        assertTrue(mempool.getPending().isEmpty());
        // Dropped by a reorg: recovery must re-admit.
        mempool.reSubmit(tx, statusStore(TransactionStatus.DROPPED));
        assertEquals(1, mempool.size());
        assertEquals(tx.getHash(), mempool.getPending().get(0).getHash());
    }
}
