package net.bigtai.server.remote;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

/**
 * The bridge drill must tolerate a burn fee that the L1 epoch reward could not
 * pay out (an epoch with no eligible voter), while still rejecting unbacked
 * wrapped supply and any gap growth beyond the fees the drill actually paid.
 */
class BridgeSupplyInvariantTest {

    private static BigInteger big(long value) {
        return BigInteger.valueOf(value);
    }

    @Test
    void returnedFeeKeepsSupplyEqualToVault() {
        assertDoesNotThrow(() -> BridgeSupplyInvariant.verifyFinal(
                big(1_000), big(1_000), big(1_000), big(1_000), big(1_000)));
    }

    @Test
    void lostFeeLeavesSupplyBelowVaultByTheFee() {
        assertDoesNotThrow(() -> BridgeSupplyInvariant.verifyFinal(
                big(1_000), big(1_000), big(1_000), big(500), big(500)));
    }

    @Test
    void priorLostFeeGapIsPreserved() {
        assertDoesNotThrow(() -> BridgeSupplyInvariant.verifyFinal(
                big(2_000), big(1_500), big(2_000), big(1_500), big(500)));
    }

    @Test
    void priorLostFeeGapPlusANewLostFeeWithinThePaidFeesPasses() {
        assertDoesNotThrow(() -> BridgeSupplyInvariant.verifyFinal(
                big(2_000), big(1_500), big(2_000), big(1_100), big(400)));
    }

    @Test
    void gapGrowthBeyondTheFeesPaidFails() {
        AssertionError error = assertThrows(AssertionError.class,
                () -> BridgeSupplyInvariant.verifyFinal(
                        big(1_000), big(1_000), big(1_000), big(400), big(500)));
        assertTrue(error.getMessage().contains("only 500 sat of L1 fees were paid"),
                error.getMessage());
    }

    @Test
    void unbackedMintAboveTheVaultBalanceFails() {
        AssertionError error = assertThrows(AssertionError.class,
                () -> BridgeSupplyInvariant.verifyFinal(
                        big(1_000), big(1_000), big(1_000), big(1_500), big(1_000)));
        assertTrue(error.getMessage().contains("exceeds locked L0 vault collateral"),
                error.getMessage());
    }

    @Test
    void unbackedMintThatOnlyShrinksAPriorGapStillFails() {
        AssertionError error = assertThrows(AssertionError.class,
                () -> BridgeSupplyInvariant.verifyFinal(
                        big(2_000), big(1_000), big(2_000), big(1_500), big(0)));
        assertTrue(error.getMessage().contains("gap shrank by 500"), error.getMessage());
    }

    @Test
    void anUnbackedBaselineIsRejected() {
        AssertionError error = assertThrows(AssertionError.class,
                () -> BridgeSupplyInvariant.baseline(big(1_000), big(1_200)));
        assertTrue(error.getMessage().contains("baseline"), error.getMessage());
    }

    @Test
    void negativeFeesPaidAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> BridgeSupplyInvariant.verifyFinal(
                        big(1_000), big(1_000), big(1_000), big(1_000), big(-1)));
    }

    @Test
    void withinToleranceAllowsOnlyBackedSupplyUpToBaselinePlusPaidFees() {
        assertTrue(BridgeSupplyInvariant.withinTolerance(big(100), big(1_000), big(900), big(0)));
        assertTrue(BridgeSupplyInvariant.withinTolerance(big(100), big(1_000), big(500), big(400)));
        assertFalse(BridgeSupplyInvariant.withinTolerance(big(100), big(1_000), big(499), big(400)),
                "gap grew beyond the fees paid");
        assertFalse(BridgeSupplyInvariant.withinTolerance(big(100), big(1_000), big(1_000), big(400)),
                "gap shrank below the settled baseline");
        assertFalse(BridgeSupplyInvariant.withinTolerance(big(100), big(1_000), big(1_001), big(400)),
                "wrapped supply exceeds the vault balance");
    }
}
