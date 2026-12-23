package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/**
 * 2026-12-22 review R-1: the unauthenticated gossip listener must bound the
 * aggregate in-flight frame bytes (not only one frame) and must bound a Kafka
 * advert before JSON parsing or list conversion.
 */
class GossipFrameBudgetTest {

    @Test
    void anOversizedKafkaAdvertIsRejectedBeforeParsing() {
        int advertMax = GossipProtocol.maxFrameBytesFor(GossipProtocol.MSG_KAFKA_ADVERT);
        assertTrue(advertMax > 0 && advertMax <= 64 * 1024,
                "a Kafka advert frame must have a small pre-parse cap, was " + advertMax);

        int blockMax = GossipProtocol.maxFrameBytesFor(GossipProtocol.MSG_BLOCK);
        assertTrue(blockMax > advertMax,
                "an ordinary block frame must remain within the reward-block bound");
        assertTrue(GossipProtocol.frameLengthAllowed(GossipProtocol.MSG_KAFKA_ADVERT, advertMax),
                "a normal advert is accepted");
        assertFalse(GossipProtocol.frameLengthAllowed(GossipProtocol.MSG_KAFKA_ADVERT, advertMax + 1),
                "an advert above the cap is rejected before allocation/JSON parsing");
        assertTrue(GossipProtocol.frameLengthAllowed(GossipProtocol.MSG_BLOCK, blockMax),
                "a reward-sized block frame is still accepted");
        assertFalse(GossipProtocol.frameLengthAllowed(GossipProtocol.MSG_BLOCK, blockMax + 1),
                "a block frame above the reward-block bound is rejected");
    }

    @Test
    void concurrentInFlightFramesCannotExceedTheConfiguredBudget() throws Exception {
        GossipProtocol gossip = new GossipProtocol();
        gossip.setMaxInflightFrameBytes(1_000L);
        assertTrue(gossip.acquireFrameBudget(600), "the first frame fits");
        assertEquals(600L, gossip.inflightFrameBytes());
        assertFalse(gossip.acquireFrameBudget(600),
                "a second frame that would exceed the aggregate budget is rejected");
        assertTrue(gossip.acquireFrameBudget(400), "the remaining budget is usable");
        assertFalse(gossip.acquireFrameBudget(1), "the budget is now exhausted");
        gossip.releaseFrameBudget(600);
        assertTrue(gossip.acquireFrameBudget(600), "releasing a frame restores capacity");
        gossip.releaseFrameBudget(1000);

        // Hammer the primitive concurrently: the sum admitted must never exceed
        // the configured budget.
        GossipProtocol concurrent = new GossipProtocol();
        concurrent.setMaxInflightFrameBytes(2_000L);
        int threads = 16;
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger admitted = new AtomicInteger();
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    start.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (concurrent.acquireFrameBudget(300)) {
                    admitted.incrementAndGet();
                }
            });
            workers.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : workers) {
            t.join(5_000L);
        }
        assertTrue(admitted.get() <= 6,
                "at most floor(2000/300) concurrent frames may be admitted, was " + admitted.get());
        assertTrue(concurrent.inflightFrameBytes() <= 2_000L,
                "in-flight bytes never exceed the configured budget");
    }
}
