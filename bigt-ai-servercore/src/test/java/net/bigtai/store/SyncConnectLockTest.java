package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import net.bigtai.server.data.LockObject;

/**
 * K3 (2026-12-07 review): the sync worker's connect pass mutates the confirmed
 * reward chain and must run under the SAME chain lock as the update loop.
 *
 * <p>Before the fix the sync path held only its own {@code sync} row, so a sync
 * connect and the chain driver could both confirm a sibling beacon at one
 * chainlength; {@code descendsFrom} assumes a single path. The test drives the
 * serializer directly: while one pass holds the chain lock, a simulated sync
 * connect must not enter.
 */
class SyncConnectLockTest {

    private static final String LOCK = BlockStoreService.CHAIN_LOCK_ID;

    @Test
    void aSyncConnectCannotRunBesideTheChainDriver() throws Exception {
        FakeLockStore store = new FakeLockStore();
        CountDownLatch driverInside = new CountDownLatch(1);
        CountDownLatch releaseDriver = new CountDownLatch(1);
        AtomicBoolean syncConnectRan = new AtomicBoolean(false);
        AtomicBoolean driverRan = new AtomicBoolean(false);

        Thread driver = new Thread(() -> {
            try {
                BlockStoreService.runWithChainLock(store.proxy(), LOCK,
                        BlockStoreService.CHAIN_LOCK_LEASE_MS, () -> {
                            driverRan.set(true);
                            driverInside.countDown();
                            try {
                                releaseDriver.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        });
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, "chain-driver");
        driver.start();
        assertTrue(driverInside.await(5, TimeUnit.SECONDS), "the driver takes the lock");

        BlockStoreService.runWithChainLock(store.proxy(), LOCK,
                BlockStoreService.CHAIN_LOCK_LEASE_MS,
                () -> syncConnectRan.set(true));

        assertFalse(syncConnectRan.get(), "a sync connect must be excluded while the driver owns the chain");
        assertTrue(driverRan.get());

        releaseDriver.countDown();
        driver.join(10_000);

        BlockStoreService.runWithChainLock(store.proxy(), LOCK,
                BlockStoreService.CHAIN_LOCK_LEASE_MS,
                () -> syncConnectRan.set(true));
        assertTrue(syncConnectRan.get(), "after the driver releases, the sync connect can run");
    }

    private static final class FakeLockStore implements InvocationHandler {
        private final Map<String, LockObject> rows = new HashMap<>();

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
