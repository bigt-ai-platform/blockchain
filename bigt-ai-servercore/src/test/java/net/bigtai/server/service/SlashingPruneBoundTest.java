package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * High item 7 (2026-12-19 review): a vote is accepted up to
 * {@link CasperService#FAR_FUTURE_TARGET_SLACK_EPOCHS} ahead of the chain, but
 * history was pruned only {@code SLASHING_LOOKBACK_EPOCHS} (8) behind the
 * newest vote. One allowed far-future vote therefore pushed the cut to
 * {@code chain - 2} and deleted a conflicting pair that could still be
 * evaluated. The retained window must cover acceptance slack + lookback.
 */
class SlashingPruneBoundTest {

    private static final long SLACK = CasperService.FAR_FUTURE_TARGET_SLACK_EPOCHS;

    @Test
    void aFarFutureVoteCannotShrinkHistoryPastTheEvaluationWindow() {
        long chainEpoch = 1_000L;
        long farthestAccepted = chainEpoch + SLACK;
        long cut = SlashingService.pruneCutEpoch(farthestAccepted);
        assertTrue(cut <= chainEpoch - 8,
                "cut " + cut + " must stay at or below the 8-epoch evaluation window");
    }

    @Test
    void anOrdinaryVoteKeepsItsAgeWindow() {
        long cut = SlashingService.pruneCutEpoch(100L);
        assertTrue(cut <= 100L - 8, "the ordinary lookback is still honoured");
    }

    @Test
    void slackIsAtLeastTheLookback() {
        assertTrue(SLACK >= 8, "acceptance slack must cover the slashing lookback");
    }
}
