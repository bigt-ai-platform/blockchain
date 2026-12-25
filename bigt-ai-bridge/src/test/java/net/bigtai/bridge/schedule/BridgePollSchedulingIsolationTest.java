package net.bigtai.bridge.schedule;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * Finding 2 acceptance: while an L1 bridge poll blocks on a never-replying L0
 * endpoint, scheduler-driven work such as slot ticks and fork-choice sync on
 * the default scheduler thread must keep running.
 */
class BridgePollSchedulingIsolationTest {

    public static class ScheduledProbe {
        static final AtomicInteger bridgeStarts = new AtomicInteger();
        static final AtomicInteger defaultSchedulerTicks = new AtomicInteger();
        static final CountDownLatch bridgeStarted = new CountDownLatch(1);
        static final CountDownLatch releaseBridge = new CountDownLatch(1);

        @Async("bridgePollExecutor")
        @Scheduled(fixedDelay = 50)
        public void bridgePoll() {
            bridgeStarts.incrementAndGet();
            bridgeStarted.countDown();
            try {
                releaseBridge.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        @Scheduled(fixedDelay = 50)
        public void slotOrForkChoiceTick() {
            defaultSchedulerTicks.incrementAndGet();
        }
    }

    @Configuration
    @EnableScheduling
    @EnableAsync
    static class TestConfig {
        @Bean
        NetworkParameters networkParameters() {
            return new TestParams();
        }

        @Bean
        ScheduledProbe scheduledProbe() {
            return new ScheduledProbe();
        }
    }

    @Test
    void blockingBridgePollDoesNotStopDefaultSchedulerTicks() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(TestConfig.class, BridgePollExecutorConfiguration.class);
            context.refresh();
            try {
                assertTrue(ScheduledProbe.bridgeStarted.await(5, TimeUnit.SECONDS),
                        "the async bridge poll must start on the dedicated executor");
                int before = ScheduledProbe.defaultSchedulerTicks.get();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (ScheduledProbe.defaultSchedulerTicks.get() <= before
                        && System.nanoTime() < deadline) {
                    Thread.sleep(25);
                }
                assertTrue(ScheduledProbe.defaultSchedulerTicks.get() > before,
                        "default scheduler ticks (slot / fork-choice) must keep running while "
                                + "the bridge poll is blocked on an unresponsive L0 endpoint");
            } finally {
                ScheduledProbe.releaseBridge.countDown();
            }
        }
    }
}
