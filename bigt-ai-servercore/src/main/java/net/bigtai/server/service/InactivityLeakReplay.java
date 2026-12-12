package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Phase 6c part 2 (2026-12-14 review, N26): bounded leak compounding.
 *
 * <p>
 * The apply path reduces a validator once per stalled epoch
 * ({@link InactivityLeakMath}). A reader that derives validators from a branch
 * this node never confirmed has no local {@code delta_} rows, so it must replay
 * the same reductions. This class owns only the deterministic part:
 *
 * <ul>
 * <li>epochs are applied in ascending order;</li>
 * <li>each epoch's basis/voters are supplied by the caller, who derives them
 * from the branch (the fold + included attestations + finality);</li>
 * <li>the reduction compounds and is floored at zero.</li>
 * </ul>
 *
 * <p>
 * It is intentionally NOT wired into the live reader: the fold-first reader is
 * switched off (decision 3), so the live path has no branch-only validators to
 * reduce. Wiring it is part of re-enabling the fold after N3/N10-N15.
 */
public final class InactivityLeakReplay {

    /**
     * One stalled epoch: its branch-derived basis, voter set and finality delay.
     * {@code delayEpochs} is {@code epoch - finalizedEpoch}.
     */
    public record EpochLeak(long epoch, Map<String, BigInteger> basis, Set<String> voters, long delayEpochs,
            long slotsPerEpoch) {
    }

    private InactivityLeakReplay() {
    }

    /**
     * Applies every epoch's non-voter reduction to {@code amounts}, in epoch
     * order, and returns the reduced map. Validators absent from an epoch's basis
     * are not reduced by that epoch. A missing amount is treated as zero and
     * never goes negative.
     */
    public static Map<String, BigInteger> reduce(Map<String, BigInteger> amounts, List<EpochLeak> leaks) {
        Map<String, BigInteger> out = new java.util.HashMap<>();
        if (amounts != null) {
            for (Map.Entry<String, BigInteger> e : amounts.entrySet()) {
                if (e.getKey() != null) {
                    out.put(e.getKey(), e.getValue() == null ? BigInteger.ZERO : e.getValue());
                }
            }
        }
        if (leaks == null || leaks.isEmpty() || out.isEmpty()) {
            return out;
        }
        List<EpochLeak> ordered = new ArrayList<>(leaks);
        ordered.sort(Comparator.comparingLong(EpochLeak::epoch));
        long lastEpoch = Long.MIN_VALUE;
        for (EpochLeak leak : ordered) {
            if (leak == null) {
                continue;
            }
            if (leak.epoch() == lastEpoch) {
                // One leak per epoch; a duplicate is a caller bug, not a second
                // reduction. Fail closed by skipping it.
                continue;
            }
            lastEpoch = leak.epoch();
            long delayCanonical = InactivityLeakMath.delayCanonical(leak.delayEpochs(), leak.slotsPerEpoch());
            Map<String, BigInteger> deltas = InactivityLeakMath.deltas(leak.basis(), leak.voters(),
                    delayCanonical, leak.slotsPerEpoch());
            for (Map.Entry<String, BigInteger> d : deltas.entrySet()) {
                BigInteger current = out.get(d.getKey());
                if (current == null) {
                    continue; // not a validator on this read
                }
                BigInteger reduced = current.subtract(d.getValue());
                out.put(d.getKey(), reduced.signum() < 0 ? BigInteger.ZERO : reduced);
            }
        }
        return out;
    }
}
