package net.bigtai.server.service.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * F-11 (2026-11-29 review): finality used to be evaluated exactly once per
 * chain epoch. A vote included later could never justify its epoch. The retry
 * window must cover the recent completed epochs and never go negative.
 */
class FinalityRetryWindowTest {

    @Test
    void retriesTheWholeAttestationLookbackWindow() {
        // The retry window MUST cover every epoch finalizeCheckpoint still counts
        // votes over, or a vote included late in the lookback can never justify.
        assertEquals(net.bigtai.server.service.CasperService.ATTESTATION_LOOKBACK_EPOCHS,
                SlotTickService.FINALITY_RETRY_EPOCHS);
        // M2 (2026-12-04 review): OLDEST FIRST. Justifying a newer epoch first
        // makes the older one permanently ineligible (its source must be
        // strictly older than the target).
        assertEquals(List.of(4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L, 13L),
                SlotTickService.finalityRetryEpochs(15));
        assertEquals(List.of(0L, 1L, 2L, 3L), SlotTickService.finalityRetryEpochs(5));
        assertEquals(List.of(0L), SlotTickService.finalityRetryEpochs(2));
    }

    @Test
    void neverReturnsNegativeEpochs() {
        assertTrue(SlotTickService.finalityRetryEpochs(0).isEmpty());
        assertTrue(SlotTickService.finalityRetryEpochs(1).isEmpty());
        assertTrue(SlotTickService.finalityRetryEpochs(2).stream().allMatch(e -> e >= 0));
    }
}
