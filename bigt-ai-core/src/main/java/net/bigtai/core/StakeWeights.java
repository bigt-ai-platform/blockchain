package net.bigtai.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Canonical stake weight and active-seat rules shared by consensus finality,
 * proposer election, rewards, slashing correlation and bridge commitments.
 *
 * <p>The 100B fixed-supply parameter set is:
 * <ul>
 *   <li>{@link #MAX_ACTIVE_VALIDATORS} = 1,024 seats,</li>
 *   <li>{@link #MIN_STAKE} = 1,000,000 BIG,</li>
 *   <li>{@link #MAX_EFFECTIVE_BALANCE} = 32,000,000 BIG,</li>
 *   <li>{@link #SEAT_LEASE_EPOCHS} = 256 epochs,</li>
 *   <li>{@link #HYSTERESIS_BPS} = 500 (5% ranking-only protection),</li>
 *   <li>per-epoch seat churn = max(4, active / 65536) = 4.</li>
 * </ul>
 *
 * <p>Seat selection is a deterministic state machine over the previous
 * epoch's frozen seat list and the eligible stake records at the epoch anchor.
 * All arithmetic is integer (BigInteger) and the returned list is ordered by
 * public key, the canonical order consumed by proposer selection and bridge
 * commitments. One validator (by public key) can hold at most one seat.
 */
public final class StakeWeights {

    /** 1,000,000 BIG at 6 decimals. */
    public static final BigInteger MIN_STAKE = BigInteger.valueOf(1_000_000L)
            .multiply(BigInteger.valueOf(1_000_000L));
    /** 32,000,000 BIG at 6 decimals. */
    public static final BigInteger MAX_EFFECTIVE_BALANCE = BigInteger.valueOf(32_000_000L)
            .multiply(BigInteger.valueOf(1_000_000L));
    /** Consensus active-seat maximum, independent of any bridge certificate cap. */
    public static final int MAX_ACTIVE_VALIDATORS = 1_024;
    /** Chain-epoch seat lease length (never wall-clock time). */
    public static final long SEAT_LEASE_EPOCHS = 256;
    /** Ranking-only incumbent hysteresis in basis points (500 = 5%). */
    public static final int HYSTERESIS_BPS = 500;
    /** Minimum validator-set join/leave churn per epoch. */
    public static final int MIN_PER_EPOCH_CHURN_LIMIT = 4;
    /** Join/leave churn quotient. */
    public static final int CHURN_LIMIT_QUOTIENT = 65_536;

    private static final BigInteger BPS_DENOMINATOR = BigInteger.valueOf(10_000L);
    private static final BigInteger INCUMBENT_SCORE_SCALE =
            BigInteger.valueOf(10_000L + HYSTERESIS_BPS);

    private StakeWeights() {
    }

    /** Effective balance capped at C. Eligibility (bond >= M) is separate. */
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
     * Effective weight of a validator that is eligible for a seat at
     * {@code epoch}: bond >= M, not slashed/exiting/refund-lock, activated by
     * the epoch, and effective balance >= M.
     */
    public static BigInteger eligibleEffectiveBalance(StakeRecord record, long epoch) {
        if (record == null || record.isRefundLock() || record.isSlashed() || record.isExiting()
                || record.getAmount() == null || record.getAmount().compareTo(MIN_STAKE) < 0) {
            return BigInteger.ZERO;
        }
        if (record.getActivatedEpoch() < 0 || record.getActivatedEpoch() > epoch) {
            return BigInteger.ZERO;
        }
        BigInteger effective = effectiveBalance(record);
        return effective.compareTo(MIN_STAKE) < 0 ? BigInteger.ZERO : effective;
    }

    /** One shared validator-set churn bound: max(4, active / 65536). */
    public static int churnLimit(int activeValidators) {
        return Math.max(MIN_PER_EPOCH_CHURN_LIMIT,
                Math.max(0, activeValidators) / CHURN_LIMIT_QUOTIENT);
    }

    /**
     * Stateless stake-ranked fallback used before the first frozen seat
     * snapshot and by bootstrap/evidence paths that have no prior seat list.
     *
     * <p>Deposits with a positive effective balance are ranked by
     * {@code (effective desc, activatedEpoch asc, pubkey asc)}, truncated to
     * {@link #MAX_ACTIVE_VALIDATORS}, and returned in public-key order. This
     * replaces the old FIFO {@code (activatedEpoch, pubkey)} capture rule.
     */
    public static List<StakeRecord> capActiveValidators(Collection<StakeRecord> records) {
        List<StakeRecord> canonical = canonicalByPubkey(records);
        List<StakeRecord> ranked = new ArrayList<>(canonical.size());
        for (StakeRecord record : canonical) {
            if (record.getAmount() != null && record.getAmount().compareTo(MIN_STAKE) >= 0
                    && effectiveBalance(record).signum() > 0) {
                ranked.add(record);
            }
        }
        ranked.sort(CHALLENGER_RANK);
        if (ranked.size() > MAX_ACTIVE_VALIDATORS) {
            ranked = new ArrayList<>(ranked.subList(0, MAX_ACTIVE_VALIDATORS));
        }
        ranked.sort(StakeWeights::comparePubkey);
        return ranked;
    }

    /**
     * Epoch-0/bootstrap seat assignment. Eligible validators are ranked by
     * {@code (effective desc, activatedEpoch asc, pubkey asc)} and the top N
     * receive staggered leases {@code 1 + (rank mod LEASE)} (offset by the
     * bootstrap epoch for a later cold start), so expiries are uniform.
     */
    public static List<StakeRecord> bootstrapSeats(long epoch, Collection<StakeRecord> records) {
        long baseEpoch = Math.max(0L, epoch);
        List<StakeRecord> eligible = eligibleForSeat(records, baseEpoch);
        eligible.sort(CHALLENGER_RANK);
        int n = Math.min(MAX_ACTIVE_VALIDATORS, eligible.size());
        List<StakeRecord> seated = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            StakeRecord seat = copyOf(eligible.get(i));
            seat.setLeaseEndEpoch(baseEpoch + 1L + (i % SEAT_LEASE_EPOCHS));
            seated.add(seat);
        }
        seated.sort(StakeWeights::comparePubkey);
        return seated;
    }

    /**
     * Deterministic epoch seat transition.
     *
     * <p>Inputs are the previous epoch's seat list (carrying
     * {@code leaseEndEpoch}) and the stake facts at the epoch anchor. The
     * result is the frozen seat set for {@code epoch}, ordered by public key.
     * Mandatory removals (exit/slash/below M) create vacancies that are filled
     * before expired leases are evaluated. Expired incumbents need a challenger
     * strictly above their effective balance by more than
     * {@link #HYSTERESIS_BPS}; churn is bounded by
     * {@link #churnLimit(int)} over the maximum set size. A displaced
     * incumbent is not exited and returns to the candidate pool in a later
     * epoch.
     */
    public static List<StakeRecord> deriveSeats(long epoch, Collection<StakeRecord> previousSeats,
            Collection<StakeRecord> eligibleRecords) {
        Map<String, StakeRecord> eligible = new TreeMap<>();
        for (StakeRecord record : eligibleForSeat(eligibleRecords, epoch)) {
            eligible.put(pubkeyHex(record), record);
        }

        Map<String, Seat> active = new TreeMap<>();
        if (previousSeats != null) {
            for (StakeRecord prev : previousSeats) {
                if (prev == null || prev.getPubkey() == null || prev.getPubkey().length == 0) {
                    continue;
                }
                String key = pubkeyHex(prev);
                StakeRecord current = eligible.get(key);
                if (current == null || active.containsKey(key)) {
                    continue; // exit, slash, below M or duplicate previous seat
                }
                long lease = prev.getLeaseEndEpoch();
                if (lease < 0) {
                    // A legacy snapshot without lease state is treated as an
                    // expired incumbent, never as a lifetime appointment.
                    lease = epoch;
                }
                active.put(key, new Seat(copyOf(current), lease));
            }
        }

        Set<String> displaced = new HashSet<>();
        Set<String> poolKeys = new HashSet<>(eligible.keySet());
        poolKeys.removeAll(active.keySet());

        int budget = churnLimit(MAX_ACTIVE_VALIDATORS);

        // Priority 1: fill empty/free seats (including seats below N from
        // bootstrap or immediate exit/slash/below-M removals).
        while (active.size() < MAX_ACTIVE_VALIDATORS && budget > 0) {
            StakeRecord challenger = bestChallenger(eligible, poolKeys, displaced);
            if (challenger == null) {
                break;
            }
            String key = pubkeyHex(challenger);
            StakeRecord seat = copyOf(challenger);
            seat.setLeaseEndEpoch(epoch + SEAT_LEASE_EPOCHS);
            active.put(key, new Seat(seat, seat.getLeaseEndEpoch()));
            poolKeys.remove(key);
            budget--;
        }

        // Priority 2: process expired leases in canonical lease order.
        List<Seat> expired = new ArrayList<>();
        for (Seat seat : active.values()) {
            if (seat.leaseEndEpoch <= epoch) {
                expired.add(seat);
            }
        }
        expired.sort(Comparator.comparingLong((Seat s) -> s.leaseEndEpoch)
                .thenComparing(s -> pubkeyHex(s.record)));

        for (Seat seat : expired) {
            String incumbentKey = pubkeyHex(seat.record);
            StakeRecord incumbent = active.get(incumbentKey).record;
            StakeRecord challenger = bestChallenger(eligible, poolKeys, displaced);
            if (challenger != null && beatsIncumbent(challenger, incumbent)) {
                if (budget > 0) {
                    active.remove(incumbentKey);
                    displaced.add(incumbentKey);
                    String challengerKey = pubkeyHex(challenger);
                    StakeRecord replacement = copyOf(challenger);
                    replacement.setLeaseEndEpoch(epoch + SEAT_LEASE_EPOCHS);
                    active.put(challengerKey, new Seat(replacement, replacement.getLeaseEndEpoch()));
                    poolKeys.remove(challengerKey);
                    budget--;
                } else {
                    // Grace: keep the incumbent for one more epoch, consuming
                    // no churn. The challenger gets a fresh look next epoch.
                    seat.leaseEndEpoch = epoch + 1L;
                    incumbent.setLeaseEndEpoch(seat.leaseEndEpoch);
                }
            } else {
                seat.leaseEndEpoch = epoch + SEAT_LEASE_EPOCHS;
                incumbent.setLeaseEndEpoch(seat.leaseEndEpoch);
            }
        }

        List<StakeRecord> result = new ArrayList<>(active.size());
        for (Seat seat : active.values()) {
            result.add(copyOf(seat.record));
        }
        result.sort(StakeWeights::comparePubkey);
        return result;
    }

    /** Ranking-only hysteresis test: challenger must exceed incumbent by > 5%. */
    public static boolean beatsIncumbent(StakeRecord challenger, StakeRecord incumbent) {
        if (challenger == null || incumbent == null) {
            return false;
        }
        BigInteger challengerScore = effectiveBalance(challenger).multiply(BPS_DENOMINATOR);
        BigInteger incumbentScore = effectiveBalance(incumbent).multiply(INCUMBENT_SCORE_SCALE);
        return challengerScore.compareTo(incumbentScore) > 0;
    }

    /** Canonical challenger order: effective desc, activation asc, pubkey asc. */
    private static final Comparator<StakeRecord> CHALLENGER_RANK = (left, right) -> {
        int cmp = effectiveBalance(right).compareTo(effectiveBalance(left));
        if (cmp != 0) {
            return cmp;
        }
        cmp = Long.compare(left.getActivatedEpoch(), right.getActivatedEpoch());
        if (cmp != 0) {
            return cmp;
        }
        return comparePubkey(left, right);
    };

    private static StakeRecord bestChallenger(Map<String, StakeRecord> eligible, Set<String> poolKeys,
            Set<String> displaced) {
        StakeRecord best = null;
        for (String key : poolKeys) {
            if (displaced.contains(key)) {
                continue;
            }
            StakeRecord candidate = eligible.get(key);
            if (candidate == null) {
                continue;
            }
            if (best == null || CHALLENGER_RANK.compare(candidate, best) < 0) {
                best = candidate;
            }
        }
        return best;
    }

    private static List<StakeRecord> eligibleForSeat(Collection<StakeRecord> records, long epoch) {
        List<StakeRecord> eligible = new ArrayList<>();
        for (StakeRecord record : canonicalByPubkey(records)) {
            if (eligibleEffectiveBalance(record, epoch).signum() > 0) {
                eligible.add(record);
            }
        }
        return eligible;
    }

    /**
     * Canonicalize by validator identity (public key bytes): duplicate rows
     * merge into one validator (amounts summed, lifecycle flags ORed), so a
     * duplicate row can never hold a second seat. One seat per validator.
     */
    private static List<StakeRecord> canonicalByPubkey(Collection<StakeRecord> records) {
        TreeMap<String, List<StakeRecord>> byKey = new TreeMap<>();
        if (records != null) {
            for (StakeRecord record : records) {
                if (record == null || record.isRefundLock() || record.getPubkey() == null
                        || record.getPubkey().length == 0) {
                    continue;
                }
                byKey.computeIfAbsent(pubkeyHex(record), k -> new ArrayList<>()).add(record);
            }
        }
        List<StakeRecord> canonical = new ArrayList<>(byKey.size());
        for (List<StakeRecord> group : byKey.values()) {
            if (group.size() == 1) {
                // Keep the caller's record for a unique validator so existing
                // object-identity consumers (store rows, fixture removal) keep
                // working; merging duplicates creates a fresh canonical row.
                canonical.add(group.get(0));
                continue;
            }
            group.sort(Comparator.comparingLong(StakeRecord::getActivatedEpoch)
                    .thenComparing(r -> r.getBlockHash() == null ? "" : r.getBlockHash().toString()));
            StakeRecord base = group.get(0);
            StakeRecord merged = copyOf(base);
            BigInteger amount = BigInteger.ZERO;
            long activated = Long.MAX_VALUE;
            boolean slashed = false;
            boolean exiting = false;
            boolean refundLock = false;
            long withdrawable = -1L;
            for (StakeRecord r : group) {
                if (r.getAmount() != null) {
                    amount = amount.add(r.getAmount());
                }
                if (r.getActivatedEpoch() >= 0) {
                    activated = Math.min(activated, r.getActivatedEpoch());
                }
                slashed |= r.isSlashed();
                exiting |= r.isExiting();
                refundLock |= r.isRefundLock();
                withdrawable = Math.max(withdrawable, r.getWithdrawableEpoch());
            }
            merged.setAmount(amount);
            merged.setActivatedEpoch(activated == Long.MAX_VALUE ? -1L : activated);
            merged.setSlashed(slashed);
            merged.setExiting(exiting);
            merged.setRefundLock(refundLock);
            merged.setWithdrawableEpoch(withdrawable);
            canonical.add(merged);
        }
        return canonical;
    }

    private static StakeRecord copyOf(StakeRecord source) {
        StakeRecord copy = new StakeRecord(source.getPubkey(),
                source.getAmount() == null ? BigInteger.ZERO : source.getAmount(),
                source.getWithdrawalCredentials());
        copy.setActivatedEpoch(source.getActivatedEpoch());
        copy.setSlashed(source.isSlashed());
        copy.setExiting(source.isExiting());
        copy.setWithdrawableEpoch(source.getWithdrawableEpoch());
        copy.setRefundLock(source.isRefundLock());
        copy.setRandaoCommitment(source.getRandaoCommitment() == null ? null
                : source.getRandaoCommitment().clone());
        copy.setBlockHash(source.getBlockHash());
        copy.setTxHash(source.getTxHash());
        copy.setLeaseEndEpoch(source.getLeaseEndEpoch());
        return copy;
    }

    private static int comparePubkey(StakeRecord left, StakeRecord right) {
        return compareBytes(left == null ? null : left.getPubkey(),
                right == null ? null : right.getPubkey());
    }

    private static int compareBytes(byte[] left, byte[] right) {
        if (left == null) {
            return right == null ? 0 : -1;
        }
        if (right == null) {
            return 1;
        }
        int limit = Math.min(left.length, right.length);
        for (int i = 0; i < limit; i++) {
            int cmp = Integer.compare(left[i] & 0xff, right[i] & 0xff);
            if (cmp != 0) {
                return cmp;
            }
        }
        return Integer.compare(left.length, right.length);
    }

    private static String pubkeyHex(StakeRecord record) {
        return record == null || record.getPubkey() == null ? ""
                : Utils.HEX.encode(record.getPubkey());
    }

    private static final class Seat {
        private final StakeRecord record;
        private long leaseEndEpoch;

        private Seat(StakeRecord record, long leaseEndEpoch) {
            this.record = record;
            this.leaseEndEpoch = leaseEndEpoch;
        }
    }
}
