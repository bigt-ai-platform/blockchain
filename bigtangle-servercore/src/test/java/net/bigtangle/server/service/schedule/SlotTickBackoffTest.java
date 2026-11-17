package net.bigtangle.server.service.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/**
 * Regression for the 2026-11-17 L0 halt: the failure backoff returned without
 * advancing its counter, so reaching the limit disabled the duty tick forever.
 * A transient store error (the missing refund_lock column) therefore stopped
 * beacon production mesh-wide even after the schema was repaired.
 */
public class SlotTickBackoffTest {

    @Test
    public void backoffWindowIsReachableAndResets() {
        AtomicLong failures = new AtomicLong(5); // at the limit after 5 real failures

        for (int i = 0; i < 10; i++) {
            assertFalse(SlotTickService.shouldRunAfterFailures(failures),
                    "tick " + i + " must be skipped while backing off");
        }
        assertEquals(15, failures.get());

        assertTrue(SlotTickService.shouldRunAfterFailures(failures),
                "the duty tick must retry once the backoff window has elapsed");
        assertEquals(0, failures.get(), "a retry resets the failure counter");
        assertTrue(SlotTickService.shouldRunAfterFailures(failures));
    }

    @Test
    public void belowLimitRunsNormally() {
        AtomicLong fresh = new AtomicLong(0);
        assertTrue(SlotTickService.shouldRunAfterFailures(fresh));
        assertEquals(0, fresh.get());

        AtomicLong nearly = new AtomicLong(4);
        assertTrue(SlotTickService.shouldRunAfterFailures(nearly));
        assertEquals(4, nearly.get());
    }
}
