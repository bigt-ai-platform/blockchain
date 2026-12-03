package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import net.bigtai.server.data.LockObject;

/**
 * R4 (2026-12-04 review): the chain-lock lease was never renewed. A cold
 * initial sync holds the lock for its whole body (hours), so the row aged past
 * {@code CHAIN_LOCK_TIME_MS} and a second driver could take it while the first
 * was still connecting — two connect passes racing one reconcile.
 *
 * <p>Also, a stale takeover used delete-then-insert: two drivers could both
 * decide the row was stale, the second delete removing the first's fresh row.
 * The takeover is now a compare-and-swap, and a held lease is renewed per page.
 */
class ChainLockLeaseTest {

    private static final String LOCK = BlockStoreService.CHAIN_LOCK_ID;

    @Test
    void aRenewedLeaseCannotBeTakenByASecondDriver() throws Exception {
        FakeStore store = new FakeStore();
        long leaseMs = 1_000L;
        ExecutorService holder = Executors.newSingleThreadExecutor();

        long token = holder.submit(() -> {
            long t = BlockStoreService.acquireChainLockToken(store.proxy(), LOCK, leaseMs);
            assertTrue(t >= 0);
            assertTrue(BlockStoreService.renewChainLock(store.proxy(), LOCK),
                    "the holder must be able to renew its own lease");
            return t;
        }).get();

        // A second driver, on another thread, must see the RENEWED row as live.
        ExecutorService second = Executors.newSingleThreadExecutor();
        long other = second.submit(
                () -> BlockStoreService.acquireChainLockToken(store.proxy(), LOCK, leaseMs)).get();
        assertEquals(-1L, other, "a renewed lease must not be stealable");
        second.shutdownNow();

        // Releasing from the holder removes the row even though the token
        // advanced on renewal.
        holder.submit(() -> BlockStoreService.releaseChainLock(store.proxy(), LOCK, token)).get();
        holder.shutdown();
        holder.awaitTermination(5, TimeUnit.SECONDS);
        assertNull(store.row, "a renewed lease must still be released by its owner");
    }

    @Test
    void aStaleLeaseIsTakenOverByCompareAndSwapOnlyOnce() throws Exception {
        FakeStore store = new FakeStore();
        store.row = new LockObject(LOCK, System.currentTimeMillis() - 10_000L);

        ExecutorService firstDriver = Executors.newSingleThreadExecutor();
        long first = firstDriver.submit(
                () -> BlockStoreService.acquireChainLockToken(store.proxy(), LOCK, 1_000L)).get();
        assertTrue(first >= 0, "the stale row is taken over");

        // A competing driver now sees a LIVE row: its CAS would target the old
        // token and must lose, it must not delete the winner's row.
        ExecutorService secondDriver = Executors.newSingleThreadExecutor();
        long second = secondDriver.submit(
                () -> BlockStoreService.acquireChainLockToken(store.proxy(), LOCK, 1_000L)).get();
        assertEquals(-1L, second, "only one takeover can win");
        assertEquals(Long.valueOf(first), store.row.getLocktime());

        firstDriver.submit(() -> BlockStoreService.releaseChainLock(store.proxy(), LOCK, first)).get();
        firstDriver.shutdown();
        secondDriver.shutdownNow();
    }

    private static final class FakeStore implements InvocationHandler {
        LockObject row;
        int inserts;
        int deletes;
        int casAttempts;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "selectLockobject":
                    return row;
                case "insertLockobject":
                    inserts++;
                    if (row != null) {
                        throw new IllegalStateException("duplicate lock row");
                    }
                    row = (LockObject) args[0];
                    return null;
                case "deleteLockobject":
                    deletes++;
                    row = null;
                    return null;
                case "updateLockobject":
                    casAttempts++;
                    long expected = (Long) args[1];
                    long updated = (Long) args[2];
                    if (row == null || row.getLocktime() == null || row.getLocktime() != expected) {
                        return false;
                    }
                    row = new LockObject((String) args[0], updated);
                    return true;
                default:
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return 0L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == List.class) {
                        return new ArrayList<>();
                    }
                    if (method.getReturnType() == Set.class) {
                        return new HashSet<>();
                    }
                    if (method.getReturnType() == Map.class) {
                        return new HashMap<>();
                    }
                    return null;
            }
        }
    }
}
