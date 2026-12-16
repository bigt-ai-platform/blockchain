package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.server.data.LockObject;

/**
 * K2 (2026-12-07 review): a leftover chain-lock row must not stop the chain for
 * hours.
 *
 * <p>The persisted lease used to be six hours and was never cleared at startup.
 * After a kill -9 / OOM / docker stop the {@code chain} row survived, every
 * pass returned silently, and a mesh restarted together stalled. The lease is
 * now short (one minute) and a failed release expires the row in place so the
 * very next pass recovers it.
 */
class ChainLockCrashRecoveryTest {

    private static final String LOCK = BlockStoreService.CHAIN_LOCK_ID;

    @Test
    void theLeaseIsShortEnoughForACrashDrill() {
        assertTrue(BlockStoreService.CHAIN_LOCK_LEASE_MS <= 120_000L,
                "a crashed owner must be recoverable within the two-minute drill bound");
        assertTrue(BlockStoreService.CHAIN_LOCK_RENEW_MS * 2 < BlockStoreService.CHAIN_LOCK_LEASE_MS,
                "the heartbeat must renew well before the lease expires");
    }

    @Test
    void aLeftoverRowWithNoLiveOwnerDoesNotBlockTheNextPass() throws Exception {
        FakeLockStore store = new FakeLockStore();
        // The previous process died; its last renewal is now older than a lease.
        store.put(LOCK, new LockObject(LOCK,
                System.currentTimeMillis() - BlockStoreService.CHAIN_LOCK_LEASE_MS - 5_000L));
        AtomicBoolean ran = new AtomicBoolean(false);

        BlockStoreService.runWithChainLock(store.proxy(), LOCK,
                BlockStoreService.CHAIN_LOCK_LEASE_MS, () -> ran.set(true));

        assertTrue(ran.get(), "a dead owner's lease is reaped");
        assertNull(store.row(LOCK), "the new owner releases its own row");
    }

    @Test
    void aFailedReleaseExpiresTheRowForTheNextPass() throws Exception {
        FakeLockStore store = new FakeLockStore();
        store.failDelete = true;
        AtomicBoolean ran = new AtomicBoolean(false);

        BlockStoreService.runWithChainLock(store.proxy(), LOCK,
                BlockStoreService.CHAIN_LOCK_LEASE_MS, () -> ran.set(true));

        assertTrue(ran.get());
        // The delete failed, so the release had to neutralize the row.
        LockObject leftover = store.row(LOCK);
        if (leftover != null) {
            assertEquals(0L, leftover.getLocktime().longValue(),
                    "a failed delete must expire the row instead of leaving a live lease");
        }

        store.failDelete = false;
        AtomicBoolean second = new AtomicBoolean(false);
        BlockStoreService.runWithChainLock(store.proxy(), LOCK,
                BlockStoreService.CHAIN_LOCK_LEASE_MS, () -> second.set(true));
        assertTrue(second.get(), "the next pass is not blocked by the failed release");
    }

    @Test
    void temporarySqlStatesAreRetryableButAVerificationFailureIsNot() {
        assertTrue(BlockStoreService.isRetryableStoreFailure(
                new net.bigtai.exception.BlockStoreException(
                        new java.sql.SQLException("connection lost", "08006"))));
        assertTrue(BlockStoreService.isRetryableStoreFailure(
                new net.bigtai.exception.BlockStoreException(
                        new java.sql.SQLException("deadlock", "40P01"))));
        assertTrue(BlockStoreService.isRetryableStoreFailure(
                new net.bigtai.exception.BlockStoreException(
                        new java.sql.SQLException("timeout", "57014"))));
        assertFalse(BlockStoreService.isRetryableStoreFailure(
                new net.bigtai.exception.BlockStoreException(
                        new java.sql.SQLException("bad block", "23514"))));
    }

    /**
     * FC-3 (2026-12-05 review): after a swallowed lock timeout the next
     * statement fails with 25P02 and no 55P03 cause. That must keep the winning
     * beacon queued, not archive it.
     */
    @Test
    void anAbortedTransactionAfterASwallowedLockTimeoutIsDeferred() {
        assertEquals(BlockStoreService.ConnectFailureDisposition.DEFER,
                BlockStoreService.connectFailureDisposition(new net.bigtai.exception.BlockStoreException(
                        new java.sql.SQLException("current transaction is aborted", "25P02"))));
        assertEquals(BlockStoreService.ConnectFailureDisposition.DEFER,
                BlockStoreService.connectFailureDisposition(new net.bigtai.exception.BlockStoreException(
                        new java.sql.SQLException("lock timeout", "55P03"))));
    }

    @Test
    void aCommitAfterAnotherOwnerReapsTheLeaseIsRefused() throws Exception {
        FakeLockStore store = new FakeLockStore();
        BlockStoreInterface proxy = store.proxy();

        org.junit.jupiter.api.Assertions.assertThrows(
                BlockStoreService.ChainLockLostException.class,
                () -> BlockStoreService.runWithChainLock(proxy, LOCK,
                        BlockStoreService.CHAIN_LOCK_LEASE_MS, () -> proxy, () -> {
                            // Two missed heartbeats: another driver reaps the row
                            // and publishes its own token while this pass is still
                            // connecting.
                            store.put(LOCK, new LockObject(LOCK,
                                    System.currentTimeMillis() + 10_000L));
                            BlockStoreService.assertChainLockStillHeld(proxy, LOCK);
                        }),
                "a stale owner must be refused at the commit fence");
    }

    @Test
    void aLostLeaseAbortsTheWholeConnectPass() {
        assertEquals(BlockStoreService.ConnectFailureDisposition.ABORT_PASS,
                BlockStoreService.connectFailureDisposition(
                        new BlockStoreService.ChainLockLostException("reaped")),
                "a lost lease must stop the pass, not archive the queued winner");
        assertEquals(BlockStoreService.ConnectFailureDisposition.DEFER,
                BlockStoreService.connectFailureDisposition(
                        new net.bigtai.server.data.TransientCheckException("read failed")),
                "a transient read keeps the row queued");
        assertEquals(BlockStoreService.ConnectFailureDisposition.DEFER,
                BlockStoreService.connectFailureDisposition(new net.bigtai.exception.BlockStoreException(
                        new java.sql.SQLException("connection lost", "08006"))),
                "a dropped connection keeps the row queued");
        assertEquals(BlockStoreService.ConnectFailureDisposition.DEFER,
                BlockStoreService.connectFailureDisposition(
                        new net.bigtai.exception.BlockStoreException(
                                new java.sql.SQLException("constraint", "23514"))),
                "a plain checked store failure must keep the row queued");
        assertEquals(BlockStoreService.ConnectFailureDisposition.ARCHIVE,
                BlockStoreService.connectFailureDisposition(
                        new net.bigtai.exception.BlockInvalidException("invalid block")),
                "only an explicit deterministic verdict may archive the row");
        // H-7: the disposition must inspect the cause chain, not only the
        // wrapper. A wrapped lock-loss aborts; a wrapped transient defers.
        assertEquals(BlockStoreService.ConnectFailureDisposition.ABORT_PASS,
                BlockStoreService.connectFailureDisposition(new RuntimeException(
                        new BlockStoreService.ChainLockLostException("wrapped reaped"))),
                "a wrapped lock-loss must still abort the pass");
        assertEquals(BlockStoreService.ConnectFailureDisposition.DEFER,
                BlockStoreService.connectFailureDisposition(new RuntimeException(
                        new net.bigtai.server.data.TransientCheckException("wrapped read"))),
                "a wrapped transient must still keep the row queued");
    }

    @Test
    void anInTransactionFenceAlsoRefusesAReapedLease() throws Exception {
        FakeLockStore store = new FakeLockStore();
        BlockStoreInterface proxy = store.proxy();
        org.junit.jupiter.api.Assertions.assertThrows(
                BlockStoreService.ChainLockLostException.class,
                () -> BlockStoreService.runWithChainLock(proxy, LOCK,
                        BlockStoreService.CHAIN_LOCK_LEASE_MS, () -> proxy, () -> {
                            store.put(LOCK, new LockObject(LOCK,
                                    System.currentTimeMillis() + 10_000L));
                            BlockStoreService.assertChainLockStillHeldInTransaction(proxy, LOCK);
                        }),
                "the commit fence must lock/read the row in the committing transaction");
    }

    @Test
    void aLiveRowStillSerialisesTwoPasses() throws Exception {
        FakeLockStore store = new FakeLockStore();
        AtomicInteger entries = new AtomicInteger();
        BlockStoreService.runWithChainLock(store.proxy(), LOCK,
                BlockStoreService.CHAIN_LOCK_LEASE_MS, () -> {
                    entries.incrementAndGet();
                    // Simulate a competing process while this pass is running.
                    // The timestamp must differ from the owner's token (the
                    // token is the acquisition millisecond).
                    store.put(LOCK, new LockObject(LOCK, System.currentTimeMillis() + 1_000L));
                });
        // The action replaced the row; the release cannot own it any more.
        // A second pass sees a live row and must skip.
        AtomicBoolean ran = new AtomicBoolean(false);
        BlockStoreService.runWithChainLock(store.proxy(), LOCK,
                BlockStoreService.CHAIN_LOCK_LEASE_MS, () -> ran.set(true));
        assertEquals(1, entries.get());
        assertTrue(!ran.get(), "a live lease must not be stolen");
    }

    /** Lock table plus a delete that can be made to fail once. */
    private static final class FakeLockStore implements InvocationHandler {
        private final Map<String, LockObject> rows = new HashMap<>();
        boolean failDelete;

        synchronized LockObject row(String id) {
            return rows.get(id);
        }

        synchronized void put(String id, LockObject row) {
            rows.put(id, row);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public synchronized Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "selectLockobject":
                    return rows.get((String) args[0]);
                case "insertLockobject": {
                    LockObject row = (LockObject) args[0];
                    rows.put(row.getLockobjectid(), row);
                    return null;
                }
                case "updateLockobject": {
                    String id = (String) args[0];
                    long expected = (Long) args[1];
                    long updated = (Long) args[2];
                    LockObject row = rows.get(id);
                    if (row == null || row.getLocktime() == null
                            || row.getLocktime().longValue() != expected) {
                        return false;
                    }
                    rows.put(id, new LockObject(id, updated));
                    return true;
                }
                case "deleteLockobject":
                    if (failDelete) {
                        throw new IllegalStateException("simulated delete failure");
                    }
                    rows.remove((String) args[0]);
                    return null;
                case "toString":
                    return "FakeLockStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }
}
