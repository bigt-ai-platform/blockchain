package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

/**
 * F-01 (2026-11-29 review): Casper requires MORE than 2/3 of the active stake.
 * The old {@code voted >= floor(2T/3)} comparison accepted exactly 2/3 and
 * rounded the bar down; the strict rule is now unconditional.
 */
class CasperServiceStrictThresholdTest {

    @Test
    void strictRequiresMoreThanTwoThirds() {
        assertFalse(vote(2, 3), "3 equal validators, 2 votes is exactly 2/3");
        assertTrue(vote(3, 3));
        assertFalse(vote(66, 100), "66/100 is below 2/3");
        assertTrue(vote(67, 100));
        assertFalse(vote(4, 6), "4/6 is exactly 2/3");
        assertTrue(vote(5, 6));
        assertFalse(vote(0, 1), "zero votes never certify");
        assertFalse(vote(1, 2), "1/2 is below 2/3");
        assertFalse(vote(0, 0), "an empty validator set cannot certify");
    }

    private static boolean vote(long voted, long total) {
        return CasperService.isSupermajority(BigInteger.valueOf(voted), BigInteger.valueOf(total));
    }
}
