package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Phase 6c (2026-12-13 review), part 1: the pure inactivity-leak arithmetic.
 *
 * <p>
 * Extracted from {@link CasperService#applyInactivityLeak} so the apply path and
 * a future branch reader share ONE formula. This class is side-effect free: it
 * takes the epoch-boundary basis and the epoch's voter set and returns the
 * nominal reduction per validator. The apply path still owns the basis
 * snapshot, the {@code pending_}/{@code applied_}/{@code delta_} recovery, the
 * bond swap and the snapshot invalidation.
 *
 * <p>
 * The formula is the shipped one:
 * {@code reduced = pre * D / (D + delayCanonical^2)}, and the leak is
 * {@code pre - reduced}. {@code delayCanonical} normalizes the wall-time delay
 * to 32-slot epochs so the quadratic drain keeps its shape at any epoch length.
 */
public final class InactivityLeakMath {

    private InactivityLeakMath() {
    }

    /** Normalize the finality delay to canonical 32-slot epochs. */
    public static long delayCanonical(long delayEpochs, long slotsPerEpoch) {
        if (delayEpochs <= 0 || slotsPerEpoch <= 0) {
            return 0L;
        }
        return delayEpochs * slotsPerEpoch / CasperService.CANONICAL_SLOTS_PER_EPOCH;
    }

    /** The quadratic denominator {@code D + delayCanonical^2}. */
    public static long divisor(long delayCanonical) {
        return CasperService.INACTIVITY_LEAK_DIVISOR + delayCanonical * delayCanonical;
    }

    /**
     * The nominal reduction of {@code pre} at {@code delayCanonical}, or zero
     * when there is nothing to reduce. Never negative.
     */
    public static BigInteger delta(BigInteger pre, long delayCanonical) {
        if (pre == null || pre.signum() <= 0) {
            return BigInteger.ZERO;
        }
        BigInteger reduced = pre
                .multiply(BigInteger.valueOf(CasperService.INACTIVITY_LEAK_DIVISOR))
                .divide(BigInteger.valueOf(divisor(delayCanonical)));
        BigInteger delta = pre.subtract(reduced);
        return delta.signum() > 0 ? delta : BigInteger.ZERO;
    }

    /**
     * The nominal delta for every non-voter in the basis. Voters (validators
     * that attested in the epoch) are skipped; a zero delta is not recorded.
     */
    public static Map<String, BigInteger> deltas(Map<String, BigInteger> basis, Set<String> voters,
            long delayCanonical) {
        Map<String, BigInteger> out = new HashMap<>();
        if (basis == null || basis.isEmpty()) {
            return out;
        }
        for (Map.Entry<String, BigInteger> entry : basis.entrySet()) {
            if (voters != null && voters.contains(entry.getKey())) {
                continue;
            }
            BigInteger delta = delta(entry.getValue(), delayCanonical);
            if (delta.signum() > 0) {
                out.put(entry.getKey(), delta);
            }
        }
        return out;
    }
}
