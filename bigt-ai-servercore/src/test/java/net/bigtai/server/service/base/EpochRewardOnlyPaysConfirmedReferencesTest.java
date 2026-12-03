package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

/**
 * F1 (2026-12-04 review): the epoch beacon paid fees for every block it named,
 * but the confirm-time conflict gate can drop a reference. The fee for a
 * dropped block was minted with nothing behind it. Confirmation now re-checks
 * the payout against the accepted set and refuses a mismatch.
 */
class EpochRewardOnlyPaysConfirmedReferencesTest {

    @Test
    void aPayoutForMoreThanTheAcceptedSetIsRejected() {
        assertFalse(ServiceVerifyReward.rewardMatchesAccepted(
                BigInteger.valueOf(10), BigInteger.valueOf(8)),
                "the beacon may not pay fees for a dropped reference");
    }

    @Test
    void aPayoutForTheAcceptedSetIsAccepted() {
        assertTrue(ServiceVerifyReward.rewardMatchesAccepted(
                BigInteger.valueOf(8), BigInteger.valueOf(8)));
        assertTrue(ServiceVerifyReward.rewardMatchesAccepted(BigInteger.ZERO, BigInteger.ZERO));
    }
}
