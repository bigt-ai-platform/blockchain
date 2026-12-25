package net.bigtai.bridge.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import net.bigtai.layer0.params.Layer0TestParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * Finding 2 (2026-12-25 bridge review): L1 bridge polling must run on its own
 * single-flight executor so a hanging L0 endpoint cannot occupy Spring's shared
 * {@code @Scheduled} thread (which also runs slot ticks and fork-choice sync).
 * L0 scheduling must stay unchanged, so the same bean is synchronous there.
 */
class BridgePollExecutorConfigurationTest {

    private static ObjectProvider<NetworkParameters> provider(NetworkParameters params) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("networkParameters", params);
        return factory.getBeanProvider(NetworkParameters.class);
    }

    @Test
    void l1ExecutorIsDedicatedAsyncSingleFlightAndL0StaysInline() throws Exception {
        BridgePollExecutorConfiguration config = new BridgePollExecutorConfiguration();

        java.util.concurrent.Executor l1 = config.bridgePollExecutor(provider(new TestParams()));
        ThreadPoolTaskExecutor pool = assertInstanceOf(ThreadPoolTaskExecutor.class, l1);
        pool.initialize();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> workerThread = new AtomicReference<>();
        AtomicBoolean secondRan = new AtomicBoolean(false);
        AtomicBoolean latestRan = new AtomicBoolean(false);
        try {
            pool.execute(() -> {
                workerThread.set(Thread.currentThread());
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(started.await(2, TimeUnit.SECONDS),
                    "the polling worker must start");
            pool.execute(() -> secondRan.set(true));
            pool.execute(() -> latestRan.set(true));
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!latestRan.get() && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertTrue(latestRan.get(), "the newest queued poll must run");
            assertTrue(secondRan.get() == false,
                    "the single-slot latest-wins queue drops the stale queued poll");
            assertNotNull(workerThread.get());
            assertTrue(workerThread.get().getName().startsWith("bridge-poll-"),
                    "bridge polling must run on its own thread, not the scheduler/default thread");
            assertTrue(workerThread.get().isDaemon());
        } finally {
            release.countDown();
            pool.shutdown();
        }

        java.util.concurrent.Executor l0 = config.bridgePollExecutor(
                provider(new Layer0TestParams()));
        assertInstanceOf(SyncTaskExecutor.class, l0,
                "L0 must keep running bridge schedules inline on the existing scheduler thread");
        AtomicReference<Thread> l0Thread = new AtomicReference<>();
        l0.execute(() -> l0Thread.set(Thread.currentThread()));
        assertEquals(Thread.currentThread(), l0Thread.get());
    }

    @Test
    void onlyL1BridgePollingMethodsUseTheDedicatedExecutor() throws Exception {
        for (Class<?> type : java.util.List.of(AnchorWatcherService.class,
                AnchorPostService.class, PegInWatcherService.class)) {
            java.lang.reflect.Method method;
            if (type == AnchorWatcherService.class) {
                method = type.getDeclaredMethod("watchAnchors");
            } else if (type == AnchorPostService.class) {
                method = type.getDeclaredMethod("postAnchor");
            } else {
                method = type.getDeclaredMethod("pollPegIns");
            }
            Async async = method.getAnnotation(Async.class);
            assertNotNull(async, type.getSimpleName() + " polling must be @Async");
            assertEquals("bridgePollExecutor", async.value());
        }
        java.lang.reflect.Method l0Poll = PegOutRetryService.class
                .getDeclaredMethod("retryPendingPegOuts");
        assertNull(l0Poll.getAnnotation(Async.class),
                "L0 peg-out retry scheduling must remain unchanged");
    }
}
