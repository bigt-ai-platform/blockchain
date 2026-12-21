package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

/**
 * C4 (review: consensus critic): the read-only getOptimisticFinality diagnostic
 * reported {@code supermajority} with {@code >= 2/3}, while consensus
 * justification/finalization uses the strict Casper rule
 * {@code 3 * voted > 2 * total}. At exactly 2/3 the diagnostic must agree with
 * consensus and report false.
 */
class OptimisticFinalitySupermajorityTest {

    @Test
    void exactlyTwoThirdsIsNotSupermajority() {
        assertFalse(DispatcherController.hasStrictSupermajority(
                        BigInteger.valueOf(2), BigInteger.valueOf(3)),
                "2 of 3 is exactly 2/3 and must not report supermajority");
        assertFalse(DispatcherController.hasStrictSupermajority(
                        BigInteger.valueOf(20), BigInteger.valueOf(30)),
                "any exact 2/3 ratio must report false");
        assertFalse(DispatcherController.hasStrictSupermajority(
                        BigInteger.valueOf(3), BigInteger.valueOf(5)),
                "3 of 5 is 60% and must report false");
    }

    @Test
    void strictlyAboveTwoThirdsIsSupermajority() {
        assertTrue(DispatcherController.hasStrictSupermajority(
                        BigInteger.valueOf(3), BigInteger.valueOf(4)),
                "3 of 4 is above 2/3");
        assertTrue(DispatcherController.hasStrictSupermajority(
                        BigInteger.valueOf(5), BigInteger.valueOf(5)),
                "unanimous weight is a supermajority");
    }

    @Test
    void zeroOrNegativeTotalNeverClaimsSupermajority() {
        assertFalse(DispatcherController.hasStrictSupermajority(BigInteger.ZERO, BigInteger.ZERO));
        assertFalse(DispatcherController.hasStrictSupermajority(BigInteger.ONE, BigInteger.valueOf(-3)));
        assertFalse(DispatcherController.hasStrictSupermajority(null, BigInteger.TEN));
    }
}
