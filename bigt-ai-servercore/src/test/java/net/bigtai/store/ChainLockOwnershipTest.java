package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import net.bigtai.server.data.LockObject;

/**
 * H8 (2026-12-01 review): the persisted chain lock belongs to the operation
 * that took it.
 *
 * <p>The old release trusted only a thread-local depth: a driver whose lease
 * had been reaped and replaced by another node still deleted the NEW owner's
 * row. A stale row timestamped in the future could also never expire —
 * {@code locktime < now - lease} is false forever — so a crashed/skewed holder
 * wedged every pass.
 *
 * <p>The lock now carries an owner token (the lease timestamp this call wrote).
 * Release only deletes the row when that token is still the stored owner, and
 * an impossible future timestamp is treated as corrupt and reaped.
 */
class ChainLockOwnershipTest {

    @Test
    void aReapedHoldersReleaseDoesNotDeleteTheNewOwnersRow() throws Exception {
        FakeLockStore store = new FakeLockStore();
        String id = "chain";

        assertTrue(BlockStoreService.acquireChainLock(store.proxy(), id, 0L),
                "the first operation acquires the lock");
        LockObject aRow = store.row(id);

        // The stalled holder's lease is reaped by another operation on another
        // thread (not reentrant with A), writing a new lease timestamp.
        AtomicBoolean acquired = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            try {
                acquired.set(BlockStoreService.acquireChainLock(store.proxy(), id, -1L));
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                done.countDown();
            }
        }, "chain-lock-second-owner");
        other.start();
        assertTrue(done.await(5, TimeUnit.SECONDS), "the second owner must not block");
        other.join(5_000);
        assertNull(failure.get(), "second acquisition failed: " + failure.get());
        assertTrue(acquired.get(), "the reaped lease is taken over");
        LockObject bRow = store.row(id);
        assertNotNull(bRow);
        assertFalse(bRow.getLocktime().equals(aRow.getLocktime()),
                "the new owner writes its own lease timestamp");

        // A's late release must not delete the row the new owner holds.
        BlockStoreService.releaseChainLock(store.proxy(), id);

        LockObject after = store.row(id);
        assertNotNull(after, "a reaped holder's late release must not delete the new owner's row");
        assertEquals(bRow.getLocktime(), after.getLocktime());
    }

    @Test
    void aFutureDatedRowCannotWedgeProgressForever() throws Exception {
        FakeLockStore store = new FakeLockStore();
        String id = "chain";
        // Clock skew/corruption wrote a lease far in the future. It can never
        // satisfy "older than now - lease", so the old driver skipped forever.
        store.put(id, new LockObject(id, System.currentTimeMillis() + 10L * 365 * 24 * 3600 * 1000));

        boolean acquired = BlockStoreService.acquireChainLock(store.proxy(), id,
                BlockStoreService.CHAIN_LOCK_TIME_MS);

        assertTrue(acquired, "an impossible future lease must be reaped, not trusted forever");
        assertNotNull(store.row(id), "the new owner holds the row");
        BlockStoreService.releaseChainLock(store.proxy(), id);
        assertNull(store.row(id));
    }

    /** Control: a driver that did not take the lock never deletes the owner's row. */
    @Test
    void aForeignThreadCannotReleaseTheOwnersLock() throws Exception {
        FakeLockStore store = new FakeLockStore();
        String id = "chain";
        assertTrue(BlockStoreService.acquireChainLock(store.proxy(), id,
                BlockStoreService.CHAIN_LOCK_TIME_MS));
        try {
            AtomicReference<LockObject> seen = new AtomicReference<>();
            Thread other = new Thread(() -> {
                BlockStoreService.releaseChainLock(store.proxy(), id);
                seen.set(store.row(id));
            }, "chain-lock-foreign-release");
            other.start();
            other.join(5_000);
            assertNotNull(seen.get(), "a foreign thread must not release another operation's lock");
        } finally {
            BlockStoreService.releaseChainLock(store.proxy(), id);
        }
    }

    /** Minimal lockobject table: select/insert/delete by id. */
    private static final class FakeLockStore implements InvocationHandler {
        private final Map<String, LockObject> rows = new HashMap<>();

        synchronized LockObject row(String id) {
            return rows.get(id);
        }

        synchronized void put(String id, LockObject row) {
            rows.put(id, row);
        }

        net.bigtai.store.BlockStoreInterface proxy() {
            return (net.bigtai.store.BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { net.bigtai.store.BlockStoreInterface.class },
                    this);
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
                case "deleteLockobject":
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
