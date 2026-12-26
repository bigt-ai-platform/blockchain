package net.bigtai.server.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import net.bigtai.exception.ServerErrorException;

/**
 * The drill's second {@code getBridgeProof} call (the head proof) follows the
 * burn proof immediately and lands inside the L1 server's 250 ms per-caller
 * throttle window, which answers 429. The drill must retry that one error,
 * keep the same target epoch, and fail fast on every other error.
 */
class BridgeProofRetryTest {

    private static ServerErrorException error(int code) {
        return new ServerErrorException(code, "http://l1/getBridgeProof", "server error " + code);
    }

    @Test
    void retries429ThenReturnsTheHeadProofWithTheSameRequest() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        AtomicLong clock = new AtomicLong(1_000L);
        List<Object> targetEpochs = new ArrayList<>();
        String result = BridgeProofRetry.on429(() -> {
            int call = calls.incrementAndGet();
            targetEpochs.add(42L);
            if (call == 1) {
                throw error(429);
            }
            return "head-proof";
        }, 60_000L, BridgeProofRetry.RETRY_DELAY_MS,
                millis -> {
                    sleeps.add(millis);
                    clock.addAndGet(millis);
                }, clock::get);

        assertEquals("head-proof", result);
        assertEquals(2, calls.get());
        assertEquals(List.of(42L, 42L), targetEpochs,
                "the retry must keep the same target epoch");
        assertEquals(List.of(BridgeProofRetry.RETRY_DELAY_MS), sleeps);
        assertTrue(sleeps.get(0) > 250L,
                "the retry delay must exceed the 250 ms server throttle window");
    }

    @Test
    void non429ErrorsFailImmediatelyWithoutSleeping() {
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        AtomicLong clock = new AtomicLong(1_000L);
        ServerErrorException failure = assertThrows(ServerErrorException.class,
                () -> BridgeProofRetry.on429(() -> {
                    calls.incrementAndGet();
                    throw error(404);
                }, 60_000L, BridgeProofRetry.RETRY_DELAY_MS,
                        millis -> {
                            sleeps.add(millis);
                            clock.addAndGet(millis);
                        }, clock::get));

        assertEquals(404, failure.getCode());
        assertEquals(1, calls.get());
        assertTrue(sleeps.isEmpty(), "a non-429 error must not sleep or retry");
    }

    @Test
    void stopsRetryingWhenTheTimeLimitIsReached() {
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        AtomicLong clock = new AtomicLong(1_000L);
        ServerErrorException failure = assertThrows(ServerErrorException.class,
                () -> BridgeProofRetry.on429(() -> {
                    calls.incrementAndGet();
                    throw error(429);
                }, 1_000L, BridgeProofRetry.RETRY_DELAY_MS,
                        millis -> {
                            sleeps.add(millis);
                            clock.addAndGet(millis);
                        }, clock::get));

        assertEquals(429, failure.getCode());
        assertEquals(3, calls.get(),
                "one initial call plus the retries that fit inside the time limit");
        assertEquals(List.of(500L, 500L), sleeps);
    }

    @Test
    void rejectsARetryDelayInsideTheThrottleWindow() {
        assertThrows(IllegalArgumentException.class,
                () -> BridgeProofRetry.on429(() -> "never", 60_000L, 250L,
                        millis -> {
                        }, () -> 0L));
    }
}
