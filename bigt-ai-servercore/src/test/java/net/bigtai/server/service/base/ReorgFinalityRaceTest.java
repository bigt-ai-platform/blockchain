package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.CasperService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H9 (2026-12-01 review): finality advancement and reorg/unwind must take the
 * SAME lock. Otherwise a reorg can unconfirm a block while finality is being
 * written for it — the finalized anchor then names history the node is actively
 * reverting.
 *
 * <p>The two operations used independent monitors (Casper's checkpoint lock vs.
 * nothing around the unwind). The test holds the finality monitor and asserts
 * that both a finality write and an unwind are serialized behind it.
 */
class ReorgFinalityRaceTest {

    @Test
    void anUnwindCannotRunWhileFinalityHoldsTheChainLock() throws Exception {
        CasperService casper = new CasperService();
        NetworkParameters params = TestParams.get();
        set(casper, "networkParameters", params);
        Object chainLock = finalityLock(casper);
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread finality = new Thread(() -> {
            synchronized (chainLock) {
                held.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "finality-holds-chain-lock");
        finality.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));

        CountDownLatch unwindDone = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        ServiceVerifyReward verifier = new ServiceVerifyReward(mock(ServerConfiguration.class), params,
                null, null);
        Set<BlockWrap> empty = new HashSet<>();
        Thread unwind = new Thread(() -> {
            try {
                verifier.unconfirmBlocksSorted(store, empty, new HashSet<Sha256Hash>());
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                unwindDone.countDown();
            }
        }, "reorg-unwind");
        unwind.start();

        assertFalse(unwindDone.await(250, TimeUnit.MILLISECONDS),
                "a reorg unwind must not run while finality is being written");

        release.countDown();
        assertTrue(unwindDone.await(5, TimeUnit.SECONDS),
                "the unwind proceeds once the finality write releases the shared lock");
        // The empty unwind is a valid no-op; a store/probe failure is not a
        // serialization failure for this test.
        assertFalse(failure.get() instanceof IllegalMonitorStateException,
                "no monitor-ownership error: " + failure.get());
        finality.join(5_000);
    }

    @Test
    void finalityStillSerializesOnTheSameLock() throws Exception {
        CasperService casper = new CasperService();
        set(casper, "networkParameters", TestParams.get());
        Object chainLock = finalityLock(casper);
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (chainLock) {
                held.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "lock-holder");
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));

        CountDownLatch finalityDone = new CountDownLatch(1);
        Thread finality = new Thread(() -> {
            try {
                casper.finalizeCheckpoint(0L, store);
            } catch (Throwable ignored) {
                // serialization is what is under test
            } finally {
                finalityDone.countDown();
            }
        }, "finality-write");
        finality.start();

        assertFalse(finalityDone.await(250, TimeUnit.MILLISECONDS),
                "a finality write must wait for the chain-state lock");
        release.countDown();
        assertTrue(finalityDone.await(5, TimeUnit.SECONDS));
        holder.join(5_000);
    }

    private static Object finalityLock(CasperService casper) throws Exception {
        Field field = CasperService.class.getDeclaredField("checkpointLock");
        field.setAccessible(true);
        return field.get(casper);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
