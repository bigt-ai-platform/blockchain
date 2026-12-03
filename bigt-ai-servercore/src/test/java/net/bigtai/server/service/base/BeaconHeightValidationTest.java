package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.server.data.SolidityState;

/**
 * C2/C1 (2026-12-03 review).
 *
 * <p>C2: height is {@code max(parent, parentBranch) + 1} and never negative.
 * One elected beacon with a negative or huge height used to make every
 * following beacon defer, halt user-transaction confirmation and break range
 * sync.
 *
 * <p>C1: a beacon whose elected proposer cannot be proven is still retryable,
 * but the state marks it so it can never receive a reward-chain row.
 */
class BeaconHeightValidationTest {

    @Test
    void aHeightMustFollowItsParentByExactlyOne() {
        assertTrue(ServiceBaseCheck.heightFollowsParent(11, 10));
        assertFalse(ServiceBaseCheck.heightFollowsParent(-5, 10), "a negative height is invalid");
        assertFalse(ServiceBaseCheck.heightFollowsParent(1010, 10), "parent + 1000 is invalid");
        assertFalse(ServiceBaseCheck.heightFollowsParent(10, 10), "reusing the parent height is invalid");
        assertFalse(ServiceBaseCheck.heightFollowsParent(12, 10), "skipping a height is invalid");
    }

    @Test
    void anUnprovenProposerStateForbidsTheRewardRowButStaysRetryable() {
        SolidityState unproven = SolidityState.fromUnprovenProposer(Sha256Hash.of("parent".getBytes()));
        assertFalse(unproven.isBeaconProposerProven());
        assertTrue(unproven.getState() == SolidityState.State.MissingCalculation,
                "the beacon must stay retryable while the election state converges");

        SolidityState ordinary = SolidityState.fromMissingCalculation(Sha256Hash.of("parent".getBytes()));
        assertTrue(ordinary.isBeaconProposerProven(),
                "every other deferred state keeps the existing reward-row behaviour");
    }
}
