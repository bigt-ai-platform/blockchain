package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.server.service.base.L0ConsensusFixGate;

/**
 * F-01 (2026-11-29 review): Casper requires MORE than 2/3 of the active stake.
 * The deployed legacy comparison is {@code voted >= floor(2T/3)}, which accepts
 * exactly 2/3 and rounds the bar down. Both verdicts are pinned here so the
 * strict rule can be enabled without changing replay of pre-activation history.
 */
class CasperServiceStrictThresholdTest {

    @AfterEach
    void clearGate() {
        System.clearProperty(L0ConsensusFixGate.STRICT_FINALITY_EPOCH_PROPERTY);
    }

    @Test
    void strictRequiresMoreThanTwoThirds() {
        assertFalse(vote(2, 3, true), "3 equal validators, 2 votes is exactly 2/3");
        assertTrue(vote(3, 3, true));
        assertFalse(vote(66, 100, true), "66/100 is below 2/3");
        assertTrue(vote(67, 100, true));
        assertFalse(vote(4, 6, true), "4/6 is exactly 2/3");
        assertTrue(vote(5, 6, true));
        assertFalse(vote(0, 1, true), "zero votes never certify");
        assertFalse(vote(1, 2, true), "1/2 is below 2/3");
    }

    @Test
    void legacyRuleIsPreservedByteForByte() {
        // Exactly the old `voted >= total*2/3` arithmetic, including its
        // rounding-down and tiny-set behaviour.
        assertTrue(vote(2, 3, false));
        assertTrue(vote(66, 100, false));
        assertTrue(vote(0, 1, false), "T=1 threshold was 0");
        assertTrue(vote(1, 2, false), "T=2 threshold was 1");
        assertFalse(vote(0, 2, false));
        assertFalse(vote(0, 0, false));
    }

    @Test
    void gateDefaultsToLegacyAndActivatesAtItsEpoch() {
        assertFalse(L0ConsensusFixGate.strictFinalityActive(0),
                "unset gate must keep the deployed rule");
        System.setProperty(L0ConsensusFixGate.STRICT_FINALITY_EPOCH_PROPERTY, "10");
        assertFalse(L0ConsensusFixGate.strictFinalityActive(9));
        assertTrue(L0ConsensusFixGate.strictFinalityActive(10));
        System.setProperty(L0ConsensusFixGate.STRICT_FINALITY_EPOCH_PROPERTY, "-1");
        assertFalse(L0ConsensusFixGate.strictFinalityActive(1_000_000));
    }

    private static boolean vote(long voted, long total, boolean strict) {
        return CasperService.isSupermajority(BigInteger.valueOf(voted), BigInteger.valueOf(total), strict);
    }
}
