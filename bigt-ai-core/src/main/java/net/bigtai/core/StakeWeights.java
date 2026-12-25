package net.bigtai.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * Canonical stake weight rules shared by consensus finality and bridge
 * light-client validator-set commitments. Keeping one implementation prevents
 * a light client from weighting a validator differently from the source
 * chain's own PoS supermajority.
 */
public final class StakeWeights {

    public static final BigInteger MIN_STAKE = BigInteger.valueOf(32_000_000_000L);
    /** Bounded influence per validator (32 BIG base units). */
    public static final BigInteger MAX_EFFECTIVE_BALANCE = MIN_STAKE;
    /**
     * H2/F2 (2026-12-25 review): ONE shared active-validator maximum. A
     * validator set larger than this has no valid bridge commitment and
     * cannot be certified, so the shared stake derivation caps the active set.
     */
    public static final int MAX_ACTIVE_VALIDATORS = BridgeValidatorSetCommitment.MAX_VALIDATORS;

    private StakeWeights() {
    }

    public static BigInteger effectiveBalance(BigInteger amount) {
        if (amount == null || amount.signum() <= 0) {
            return BigInteger.ZERO;
        }
        return amount.min(MAX_EFFECTIVE_BALANCE);
    }

    public static BigInteger effectiveBalance(StakeRecord record) {
        return record == null ? BigInteger.ZERO : effectiveBalance(record.getAmount());
    }

    /**
     * F2: deterministic active-set cap. When more than
     * {@link #MAX_ACTIVE_VALIDATORS} deposits are eligible to be active, the
     * earliest-activated keys keep their places (ties broken by public key) and
     * the rest wait in that deterministic queue. Every consumer of the shared
     * stake derivation (proposer election, finality weights, rewards, slashing
     * correlation and bridge commitments) therefore sees the SAME capped set.
     *
     * <p>The returned list is ordered by public key, the canonical order used
     * by proposer selection. Entries beyond the cap are not returned; when an
     * active validator exits or is slashed it drops out of the eligible list
     * and the next queued validator takes the free place on every node.</p>
     */
    public static List<StakeRecord> capActiveValidators(Collection<StakeRecord> records) {
        if (records == null || records.isEmpty()) {
            return new ArrayList<>();
        }
        List<StakeRecord> sorted = new ArrayList<>(records.size());
        for (StakeRecord record : records) {
            // F2 follow-up (2026-12-25 review): a record with no positive
            // effective balance must never occupy one of the 64 active places.
            // The bridge commitment drops zero-weight entries, so keeping them
            // here could shrink or even empty the committed set while funded
            // validators wait in the queue.
            if (record != null && effectiveBalance(record).signum() > 0) {
                sorted.add(record);
            }
        }
        sorted.sort(Comparator
                .comparingLong(StakeRecord::getActivatedEpoch)
                .thenComparing(StakeWeights::pubkeyHex));
        if (sorted.size() > MAX_ACTIVE_VALIDATORS) {
            sorted = new ArrayList<>(sorted.subList(0, MAX_ACTIVE_VALIDATORS));
        }
        sorted.sort(Comparator.comparing(StakeWeights::pubkeyHex));
        return sorted;
    }

    private static String pubkeyHex(StakeRecord record) {
        return record == null || record.getPubkey() == null ? ""
                : Utils.HEX.encode(record.getPubkey());
    }
}
