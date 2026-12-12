package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Phase 6c part 1: the pure inactivity-leak arithmetic shared by the apply path
 * and the future branch reader. These pin the shipped formula exactly.
 */
class InactivityLeakMathTest {

    @Test
    void delayIsNormalizedToCanonicalThirtyTwoSlotEpochs() {
        assertEquals(10L, InactivityLeakMath.delayCanonical(10, 32));
        assertEquals(2L, InactivityLeakMath.delayCanonical(10, 8));
        assertEquals(0L, InactivityLeakMath.delayCanonical(0, 32));
        assertEquals(0L, InactivityLeakMath.delayCanonical(10, 0));
    }

    @Test
    void divisorIsTheShippedQuadratic() {
        assertEquals(64L, InactivityLeakMath.divisor(0));
        assertEquals(65L, InactivityLeakMath.divisor(1));
        assertEquals(128L, InactivityLeakMath.divisor(8));
    }

    @Test
    void deltaMatchesTheIntegerFormulaAndNeverGoesNegative() {
        // 1000 * 64 / 65 = 984 (integer), so the leak is 16.
        assertEquals(new BigInteger("16"), InactivityLeakMath.delta(BigInteger.valueOf(1000), 1));
        // 64 * 64 / 128 = 32, leak 32.
        assertEquals(new BigInteger("32"), InactivityLeakMath.delta(BigInteger.valueOf(64), 8));
        assertEquals(BigInteger.ZERO, InactivityLeakMath.delta(BigInteger.valueOf(1000), 0));
        assertEquals(BigInteger.ZERO, InactivityLeakMath.delta(BigInteger.ZERO, 4));
        assertEquals(BigInteger.ZERO, InactivityLeakMath.delta(null, 4));
    }

    /**
     * High 9 (2026-12-19 review): the leak is applied once per CHAIN epoch. With
     * 8-slot epochs there are four times as many epochs per canonical period, so
     * the same per-epoch factor drained four times faster in wall time. The
     * per-epoch delta is scaled by slotsPerEpoch/32.
     */
    @Test
    void anEightSlotEpochLeaksAQuarterOfACanonicalEpoch() {
        BigInteger pre = BigInteger.valueOf(1_000_000);
        BigInteger canonical = InactivityLeakMath.delta(pre, 2, 32);
        BigInteger shortEpoch = InactivityLeakMath.delta(pre, 2, 8);
        assertEquals(canonical.multiply(BigInteger.valueOf(8))
                .divide(BigInteger.valueOf(32)), shortEpoch,
                "a short epoch must leak proportionally less");
        assertTrue(shortEpoch.compareTo(canonical) < 0);
    }

    @Test
    void eightShortEpochsDrainLikeTwoCanonicalEpochs() {
        BigInteger pre = BigInteger.valueOf(1_000_000);
        BigInteger canonical = pre;
        for (int i = 0; i < 2; i++) {
            canonical = canonical.subtract(InactivityLeakMath.delta(canonical, 2, 32));
        }
        BigInteger shortEpochs = pre;
        for (int i = 0; i < 8; i++) {
            shortEpochs = shortEpochs.subtract(InactivityLeakMath.delta(shortEpochs, 2, 8));
        }
        double drift = Math.abs(canonical.doubleValue() - shortEpochs.doubleValue())
                / Math.max(1.0, pre.doubleValue());
        assertTrue(drift < 0.01,
                "same wall time must drain within 1%: canonical=" + canonical + " short=" + shortEpochs);
    }

    @Test
    void votersAreSkippedAndZeroDeltasAreNotRecorded() {
        Map<String, BigInteger> basis = new java.util.HashMap<>();
        basis.put("voter", BigInteger.valueOf(1000));
        basis.put("silent", BigInteger.valueOf(1000));
        basis.put("zero", BigInteger.ZERO);

        Map<String, BigInteger> deltas = InactivityLeakMath.deltas(basis, Set.of("voter"), 1);
        assertEquals(new BigInteger("16"), deltas.get("silent"));
        assertTrue(!deltas.containsKey("voter"), "a voter is not leaked");
        assertTrue(!deltas.containsKey("zero"), "a zero weight has no reduction");
    }
}
