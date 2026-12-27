package net.bigtai.server.remote;

import java.math.BigInteger;

/**
 * Economic supply invariant checked by the bridge drill.
 *
 * <p>Every wrapped BIG coin on L1 must be backed by locked collateral in the
 * L0 vault, so L1 wrapped supply must never exceed the vault balance. A burn
 * removes the wrapped amount plus the chain fee from L1 supply; the fee is
 * returned to validators only when the rewarded epoch has at least one
 * eligible voter. An epoch with no eligible voter pays nothing and marks its
 * referenced blocks rewarded ({@code previousEpochRewarded}), so that fee is
 * never returned. The vault-minus-supply gap can therefore stay larger than
 * its settled pre-lock value by at most the L1 fees the drill paid.</p>
 *
 * <p>A gap that grows by more than the fees paid, or a gap that shrinks
 * (supply created without collateral, or collateral lost outside a release),
 * is still a failure.</p>
 */
final class BridgeSupplyInvariant {

    private BridgeSupplyInvariant() {
    }

    /** Settled vault/supply reading: {@code gap = vault - supply}. */
    record Baseline(BigInteger vault, BigInteger supply, BigInteger gap) {
    }

    static Baseline baseline(BigInteger vaultLocked, BigInteger wrappedSupply) {
        return new Baseline(vaultLocked, wrappedSupply,
                gap(vaultLocked, wrappedSupply, "baseline"));
    }

    /**
     * Returns {@code vault - supply}, rejecting an observation where wrapped
     * supply exceeds locked vault collateral.
     */
    static BigInteger gap(BigInteger vaultLocked, BigInteger wrappedSupply, String what) {
        requireNonNegative(vaultLocked, "vault collateral", what);
        requireNonNegative(wrappedSupply, "wrapped supply", what);
        BigInteger gap = vaultLocked.subtract(wrappedSupply);
        if (gap.signum() < 0) {
            throw new AssertionError(what + ": wrapped L1 supply " + wrappedSupply
                    + " exceeds locked L0 vault collateral " + vaultLocked
                    + " by " + gap.negate());
        }
        return gap;
    }

    static void assertBacked(BigInteger vaultLocked, BigInteger wrappedSupply, String what) {
        gap(vaultLocked, wrappedSupply, what);
    }

    /**
     * True when the current observation is within the settled baseline plus
     * the L1 fees the drill paid. Callers still assert the supply is backed so
     * an unbacked mint fails immediately rather than spinning until timeout.
     */
    static boolean withinTolerance(BigInteger baselineGap, BigInteger vaultLocked,
            BigInteger wrappedSupply, BigInteger knownFeesPaid) {
        if (baselineGap == null || vaultLocked == null || wrappedSupply == null
                || knownFeesPaid == null || knownFeesPaid.signum() < 0
                || vaultLocked.signum() < 0 || wrappedSupply.signum() < 0
                || wrappedSupply.compareTo(vaultLocked) > 0) {
            return false;
        }
        BigInteger gap = vaultLocked.subtract(wrappedSupply);
        if (gap.compareTo(baselineGap) < 0) {
            return false;
        }
        BigInteger maxGap = baselineGap.add(knownFeesPaid);
        return gap.compareTo(maxGap) <= 0;
    }

    /**
     * Fails fast on an observation where the gap fell below the settled
     * baseline: wrapped supply was created without collateral or vault
     * collateral left outside a release.
     */
    static void assertGapNotShrunk(BigInteger baselineGap, BigInteger vaultLocked,
            BigInteger wrappedSupply, String what) {
        BigInteger gap = gap(vaultLocked, wrappedSupply, what);
        if (gap.compareTo(baselineGap) < 0) {
            throw new AssertionError(what + ": vault-minus-supply gap shrank from "
                    + baselineGap + " to " + gap
                    + ": unbacked wrapped supply or unaccounted vault collateral");
        }
    }

    /**
     * Final check: wrapped supply stays backed, the vault-minus-supply gap did
     * not shrink, and it grew by no more than {@code knownFeesPaid}.
     */
    static void verifyFinal(BigInteger baselineVault, BigInteger baselineSupply,
            BigInteger finalVault, BigInteger finalSupply, BigInteger knownFeesPaid) {
        if (knownFeesPaid == null || knownFeesPaid.signum() < 0) {
            throw new IllegalArgumentException(
                    "knownFeesPaid must be non-negative: " + knownFeesPaid);
        }
        BigInteger baselineGap = gap(baselineVault, baselineSupply, "baseline");
        BigInteger finalGap = gap(finalVault, finalSupply, "final");
        BigInteger growth = finalGap.subtract(baselineGap);
        if (growth.signum() < 0) {
            throw new AssertionError("vault-minus-supply gap shrank by " + growth.negate()
                    + " (from " + baselineGap + " to " + finalGap
                    + "): unbacked wrapped supply or unaccounted vault collateral");
        }
        if (growth.compareTo(knownFeesPaid) > 0) {
            throw new AssertionError("vault-minus-supply gap grew by " + growth
                    + " (from " + baselineGap + " to " + finalGap + ") but only "
                    + knownFeesPaid + " sat of L1 fees were paid");
        }
    }

    private static void requireNonNegative(BigInteger value, String name, String what) {
        if (value == null || value.signum() < 0) {
            throw new IllegalArgumentException(what + ": " + name + " must be non-negative: "
                    + value);
        }
    }
}
