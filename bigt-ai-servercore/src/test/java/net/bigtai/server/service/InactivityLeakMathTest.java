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
