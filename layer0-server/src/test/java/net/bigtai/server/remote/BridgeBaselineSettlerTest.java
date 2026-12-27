package net.bigtai.server.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

/**
 * The pre-lock supply baseline must not settle on one unchanged reading when a
 * missed epoch-start beacon can still make an older L1 fee eligible for a later
 * payout.
 */
class BridgeBaselineSettlerTest {

    private static BigInteger big(long value) {
        return BigInteger.valueOf(value);
    }

    @Test
    void oneUnchangedFinalizedEpochIsNotEnoughEvenWithAnEpochStartBeacon() {
        BridgeBaselineSettler settler = new BridgeBaselineSettler(
                big(1_000), big(1_000), 10, 20, 100, 3);
        settler.markEpochStartBeacon(101);

        assertFalse(settler.observe(11, 21, big(1_000), big(1_000), 102),
                "one unchanged epoch is the old false-settling bug");
        assertFalse(settler.observe(12, 22, big(1_000), big(1_000), 103),
                "two unchanged epochs are still below the configured several-epoch window");
        assertTrue(settler.observe(13, 23, big(1_000), big(1_000), 104),
                "several unchanged epochs with an epoch-start beacon settle the baseline");
        assertEquals(3, settler.stableL1Epochs());
    }

    @Test
    void severalUnchangedEpochsWithoutAConfirmedEpochStartBeaconDoNotSettle() {
        BridgeBaselineSettler settler = new BridgeBaselineSettler(
                big(1_000), big(1_000), 10, 20, 100, 3);

        assertFalse(settler.observe(11, 21, big(1_000), big(1_000), 102));
        assertFalse(settler.observe(12, 22, big(1_000), big(1_000), 103));
        assertFalse(settler.observe(13, 23, big(1_000), big(1_000), 104));
        assertFalse(settler.observe(14, 24, big(1_000), big(1_000), 105),
                "without an epoch-start beacon, deferred fees are still unsettled");

        settler.markEpochStartBeacon(106);
        assertTrue(settler.observe(15, 25, big(1_000), big(1_000), 107),
                "a confirmed epoch-start beacon after the baseline allows settling");
    }

    @Test
    void delayedFeePayoutReplacesTheBaselineAndRestartsTheWindow() {
        // Before the delayed validator payout: vault 2000, supply 1500, gap 500.
        BridgeBaselineSettler settler = new BridgeBaselineSettler(
                big(2_000), big(1_500), 10, 20, 100, 3);
        settler.markEpochStartBeacon(101);
        assertFalse(settler.observe(11, 21, big(2_000), big(1_500), 102));
        assertFalse(settler.observe(12, 22, big(2_000), big(1_500), 103));

        // The delayed fee payout mints 400 to the validator, shrinking the gap
        // from 500 to 100. The baseline must move with it, not fail later.
        assertFalse(settler.observe(13, 23, big(2_000), big(1_900), 104),
                "a changed reading must restart baseline settling");
        assertEquals(0, settler.stableL1Epochs());
        assertEquals(big(2_000), settler.baseline().vault());
        assertEquals(big(1_900), settler.baseline().supply());
        assertEquals(big(100), settler.baseline().gap());
        assertEquals(104, settler.baselineL1ChainLength());

        assertFalse(settler.observe(14, 24, big(2_000), big(1_900), 105),
                "the old epoch-start beacon is before the new baseline chainlength");
        assertFalse(settler.observe(15, 25, big(2_000), big(1_900), 106));
        settler.markEpochStartBeacon(107);
        assertTrue(settler.observe(16, 26, big(2_000), big(1_900), 108));
    }

    @Test
    void rejectsAnUnbackedBaselineImmediately() {
        AssertionError error = assertThrows(AssertionError.class,
                () -> new BridgeBaselineSettler(big(1_000), big(1_200), 10, 20, 100, 3));
        assertTrue(error.getMessage().contains("exceeds locked L0 vault collateral"),
                error.getMessage());
    }

    @Test
    void requiresSeveralEpochsToBeConfigured() {
        assertThrows(IllegalArgumentException.class,
                () -> new BridgeBaselineSettler(big(1_000), big(1_000), 10, 20, 100, 1));
    }
}
