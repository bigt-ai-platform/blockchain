package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * C-2 (2026-12-04 review): finality safety was vacuous because the declared
 * source epoch was not tied to the source block, and surround votes were never
 * slashable. The first half of the rule — the tie — is enforced in the vote
 * count: a vote whose declared source epoch disagrees with the source block's
 * chain epoch does not count.
 */
class FfgAccountableSafetyTest {

    @Test
    void aDeclaredSourceEpochMustMatchTheSourceBlock() {
        assertTrue(CasperService.sourceEpochMatches(3L, 3L));
        assertFalse(CasperService.sourceEpochMatches(3L, 2L),
                "a vote may not claim a source epoch its source block does not have");
        assertFalse(CasperService.sourceEpochMatches(3L, 4L));
    }

    @Test
    void anUnderivableSourceIsNotSilentlyRejected() {
        assertTrue(CasperService.sourceEpochMatches(3L, -1L),
                "a node that cannot place the source must defer, not invent a mismatch");
    }
}
