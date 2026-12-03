package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;

/**
 * F2 (2026-12-04 review): the slashing-refund time lock was derived from this
 * node's own {@code confirmed} flag. A node that had not confirmed the
 * slashing container computed {@code Long.MAX_VALUE} and rejected a valid
 * spend permanently instead of waiting.
 *
 * <p>The release epoch is now a pure function of the container's chain
 * position; an unknown position is {@code -1} (defer), never an infinite lock.
 */
class SlashingRefundReleaseEpochTest {

    @Test
    void aKnownPositionYieldsTheWithdrawableEpoch() {
        long spe = TestParams.get().getSlotsPerEpoch();
        long release = StakeService.slashingRefundReleaseEpoch(3 * spe + 1, spe);
        assertEquals(3 + StakeService.withdrawalDelayEpochs(spe), release);
    }

    @Test
    void anUnknownPositionIsADeferSignalNotAnInfiniteLock() {
        long spe = TestParams.get().getSlotsPerEpoch();
        assertEquals(-1L, StakeService.slashingRefundReleaseEpoch(-1L, spe),
                "an unconfirmed container must defer, not lock to MAX_VALUE");
        assertEquals(-1L, StakeService.slashingRefundReleaseEpoch(10L, 0L));
        assertTrue(StakeService.withdrawalDelayEpochs(spe) > 0);
    }
}
