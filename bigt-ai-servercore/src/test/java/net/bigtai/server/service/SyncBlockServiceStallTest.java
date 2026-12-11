package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The sync worker's stall guard: a cycle that hangs on a peer fetch never
 * reaches its finally, so the {@code syncRunning} flag would pin the worker for
 * the life of the JVM (observed as a node frozen 1400 blocks back until a
 * restart). The watchdog abandons such a cycle — these are its boundaries.
 */
class SyncBlockServiceStallTest {

    private static final long STALL = 600_000L;

    @Test
    void freshCycleIsNotStalled() {
        long now = 1_000_000L;
        assertFalse(SyncBlockService.isStalled(now, now, now, STALL));
    }

    @Test
    void cycleThatKeepsBeatingIsNotStalled() {
        long now = 5_000_000L;
        assertFalse(SyncBlockService.isStalled(now, now - STALL * 10, now - 1_000L, STALL));
    }

    @Test
    void cycleWithoutProgressBeyondTheBudgetIsStalled() {
        long now = 5_000_000L;
        assertTrue(SyncBlockService.isStalled(now, now - STALL * 2, now - STALL - 1, STALL));
    }

    /**
     * The replacement cycle owns the running flag: a cancelled worker's late
     * finally must not clear it, or the next tick would start a second worker
     * alongside the replacement.
     */
    @Test
    void aReplacedWorkersFinallyDoesNotOwnTheCycle() {
        assertTrue(SyncBlockService.isCurrentCycle(7L, 7L));
        assertFalse(SyncBlockService.isCurrentCycle(7L, 8L), "cancelled worker is stale");
    }

    @Test
    void noCycleInFlightIsNeverStalled() {
        long now = 5_000_000L;
        assertFalse(SyncBlockService.isStalled(now, 0, now - STALL * 2, STALL), "not started");
        assertFalse(SyncBlockService.isStalled(now, now - STALL * 2, 0, STALL), "no heartbeat yet");
    }
}
