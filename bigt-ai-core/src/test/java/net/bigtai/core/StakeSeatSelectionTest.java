package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** Deterministic lease/churn seat-selection rules for the 100B staking plan. */
class StakeSeatSelectionTest {

    private static final BigInteger BIG = BigInteger.valueOf(1_000_000L);

    private static BigInteger big(long wholeBig) {
        return BIG.multiply(BigInteger.valueOf(wholeBig));
    }

    private static byte[] pubkey(int marker) {
        byte[] key = new byte[32];
        key[0] = (byte) (marker >>> 24);
        key[1] = (byte) (marker >>> 16);
        key[2] = (byte) (marker >>> 8);
        key[3] = (byte) marker;
        for (int i = 4; i < key.length; i++) {
            key[i] = (byte) (marker * 31 + i);
        }
        return key;
    }

    private static StakeRecord record(int marker, BigInteger amount, long activated, long leaseEnd) {
        StakeRecord record = new StakeRecord(pubkey(marker), amount, pubkey(marker + 100_000));
        record.setActivatedEpoch(activated);
        record.setLeaseEndEpoch(leaseEnd);
        return record;
    }

    private static String hex(StakeRecord record) {
        return Utils.HEX.encode(record.getPubkey());
    }

    private static Map<String, StakeRecord> byKey(List<StakeRecord> records) {
        Map<String, StakeRecord> map = new HashMap<>();
        for (StakeRecord record : records) {
            assertTrue(map.put(hex(record), record) == null, "one seat per validator");
        }
        return map;
    }

    private static List<StakeRecord> fullSet(int count, long amountBig, long leaseEnd) {
        List<StakeRecord> records = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            records.add(record(i + 1, big(amountBig), 0, leaseEnd));
        }
        return records;
    }

    @Test
    void bootstrapStaggersLeasesUniformlyCapsSeatsAndExcludesIneligible() {
        List<StakeRecord> eligible = new ArrayList<>();
        for (int i = 0; i < StakeWeights.MAX_ACTIVE_VALIDATORS + 76; i++) {
            eligible.add(record(i + 1, StakeWeights.MIN_STAKE, 0, -1));
        }
        StakeRecord dust = record(5_000_001, StakeWeights.MIN_STAKE.subtract(BigInteger.ONE), 0, -1);
        StakeRecord future = record(5_000_002, big(10_000_000), 5, -1);
        StakeRecord slashed = record(5_000_003, big(10_000_000), 0, -1);
        slashed.setSlashed(true);
        eligible.add(dust);
        eligible.add(future);
        eligible.add(slashed);

        List<StakeRecord> seated = StakeWeights.bootstrapSeats(0, eligible);
        assertEquals(StakeWeights.MAX_ACTIVE_VALIDATORS, seated.size());
        Set<String> keys = new HashSet<>();
        Map<Long, Integer> perLease = new HashMap<>();
        for (int i = 0; i < seated.size(); i++) {
            StakeRecord seat = seated.get(i);
            assertTrue(keys.add(hex(seat)));
            perLease.merge(seat.getLeaseEndEpoch(), 1, Integer::sum);
            if (i > 0) {
                assertTrue(Utils.HEX.encode(seated.get(i - 1).getPubkey())
                        .compareTo(hex(seat)) < 0, "canonical pubkey order");
            }
        }
        assertFalse(keys.contains(hex(dust)), "bond below M cannot hold a seat");
        assertFalse(keys.contains(hex(future)), "activation delay excludes the validator");
        assertFalse(keys.contains(hex(slashed)), "slashed validator excluded");
        assertEquals(StakeWeights.SEAT_LEASE_EPOCHS, perLease.size());
        for (int lease = 1; lease <= StakeWeights.SEAT_LEASE_EPOCHS; lease++) {
            assertEquals(StakeWeights.MAX_ACTIVE_VALIDATORS / StakeWeights.SEAT_LEASE_EPOCHS,
                    perLease.get((long) lease).intValue(), "lease " + lease + " must be uniform");
        }

        // A short set whose rank count is not divisible by the lease still
        // staggers without gaps: leases 1..256, then 1..44 again.
        List<StakeRecord> shortSet = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            shortSet.add(record(i + 1, StakeWeights.MIN_STAKE, 0, -1));
        }
        List<StakeRecord> shortSeated = StakeWeights.bootstrapSeats(0, shortSet);
        assertEquals(300, shortSeated.size());
        Map<Long, Integer> shortLeases = new HashMap<>();
        for (StakeRecord seat : shortSeated) {
            shortLeases.merge(seat.getLeaseEndEpoch(), 1, Integer::sum);
        }
        assertEquals(256, shortLeases.size());
        for (int lease = 1; lease <= 256; lease++) {
            assertEquals(lease <= 44 ? 2 : 1, shortLeases.get((long) lease).intValue());
        }
    }

    @Test
    void bootstrapMergesDuplicateIdentityIntoOneSeat() {
        List<StakeRecord> records = new ArrayList<>();
        records.add(record(7, big(600_000), 0, -1));
        records.add(record(7, big(600_000), 0, -1));
        List<StakeRecord> seated = StakeWeights.bootstrapSeats(0, records);
        assertEquals(1, seated.size(), "duplicate pubkey is one validator");
        assertEquals(big(1_200_000), seated.get(0).getAmount());
        assertEquals(1, StakeWeights.capActiveValidators(records).size());
    }

    @Test
    void expiredLeaseRenewsAndChallengerMustBeatFivePercentStrictly() {
        List<StakeRecord> previous = fullSet(StakeWeights.MAX_ACTIVE_VALIDATORS, 10_000_000L, 10L);
        List<StakeRecord> eligible = new ArrayList<>(previous);

        // Exactly +5% does not win (integer comparison is strict).
        StakeRecord exactlyFive = record(9_000_001, big(10_500_000), 0, -1);
        eligible.add(exactlyFive);
        List<StakeRecord> noWin = StakeWeights.deriveSeats(10, previous, eligible);
        assertEquals(StakeWeights.MAX_ACTIVE_VALIDATORS, noWin.size());
        assertFalse(byKey(noWin).containsKey(hex(exactlyFive)));
        for (StakeRecord incumbent : noWin) {
            assertEquals(10L + StakeWeights.SEAT_LEASE_EPOCHS, incumbent.getLeaseEndEpoch(),
                    "expired incumbents renew at the exact boundary");
        }

        // One base unit above +5% wins, and the winner keeps actual weight.
        StakeRecord aboveFive = record(9_000_002,
                big(10_500_000).add(BigInteger.ONE), 0, -1);
        eligible = new ArrayList<>(previous);
        eligible.add(aboveFive);
        List<StakeRecord> win = StakeWeights.deriveSeats(10, previous, eligible);
        Map<String, StakeRecord> won = byKey(win);
        StakeRecord winner = won.get(hex(aboveFive));
        assertNotNull(winner, "strictly >5% challenger displaces an expired incumbent");
        assertEquals(big(10_500_000).add(BigInteger.ONE), winner.getAmount());
        assertEquals(10L + StakeWeights.SEAT_LEASE_EPOCHS, winner.getLeaseEndEpoch());
        assertEquals(StakeWeights.effectiveBalance(aboveFive),
                StakeWeights.effectiveBalance(winner),
                "hysteresis is ranking-only and never inflates weight");
        assertEquals(StakeWeights.MAX_ACTIVE_VALIDATORS, win.size());
        assertEquals(StakeWeights.MAX_ACTIVE_VALIDATORS - 1,
                won.size() - 1, "exactly one incumbent is displaced");
    }

    @Test
    void churnBudgetCapsChangesAtFourAndUsesGraceLease() {
        List<StakeRecord> previous = fullSet(StakeWeights.MAX_ACTIVE_VALIDATORS, 2_000_000L, 10L);
        List<StakeRecord> eligible = new ArrayList<>(previous);
        List<StakeRecord> challengers = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            StakeRecord challenger = record(20_000_000 + i, big(10_000_000), 0, -1);
            challengers.add(challenger);
            eligible.add(challenger);
        }
        List<StakeRecord> after = StakeWeights.deriveSeats(10, previous, eligible);
        assertEquals(StakeWeights.MAX_ACTIVE_VALIDATORS, after.size());
        Map<String, StakeRecord> seated = byKey(after);
        int entrants = 0;
        for (StakeRecord challenger : challengers) {
            if (seated.containsKey(hex(challenger))) {
                entrants++;
            }
        }
        assertEquals(StakeWeights.churnLimit(StakeWeights.MAX_ACTIVE_VALIDATORS), entrants,
                "at most four seat changes per epoch");
        int grace = 0;
        for (StakeRecord incumbent : previous) {
            StakeRecord kept = seated.get(hex(incumbent));
            if (kept != null && kept.getLeaseEndEpoch() == 11L) {
                grace++;
            }
        }
        assertEquals(StakeWeights.MAX_ACTIVE_VALIDATORS - entrants, grace,
                "incumbents that outlast the churn budget stay one grace epoch");
    }

    @Test
    void vacanciesFillBeforeExpiredLeases() {
        List<StakeRecord> previous = new ArrayList<>();
        for (int i = 0; i < StakeWeights.MAX_ACTIVE_VALIDATORS - 1; i++) {
            previous.add(record(i + 1, big(2_000_000), 0, i == 0 ? 10L : 1_000L));
        }
        StakeRecord challenger = record(30_000_001, big(20_000_000), 0, -1);
        List<StakeRecord> eligible = new ArrayList<>(previous);
        eligible.add(challenger);

        List<StakeRecord> after = StakeWeights.deriveSeats(10, previous, eligible);
        Map<String, StakeRecord> seated = byKey(after);
        assertEquals(StakeWeights.MAX_ACTIVE_VALIDATORS, after.size());
        assertTrue(seated.containsKey(hex(challenger)),
                "free seat is filled by the top pool candidate");
        assertEquals(10L + StakeWeights.SEAT_LEASE_EPOCHS,
                seated.get(hex(previous.get(0))).getLeaseEndEpoch(),
                "expired incumbent is renewed once the pool is empty");
    }

    @Test
    void mandatoryRemovalsAndDisplacedIncumbentReelectionAreDeterministic() {
        List<StakeRecord> previous = fullSet(StakeWeights.MAX_ACTIVE_VALIDATORS, 3_000_000L, 1_000L);
        StakeRecord a = previous.get(0);
        a.setAmount(big(5_000_000));
        a.setLeaseEndEpoch(10L);
        StakeRecord c = previous.get(1);
        c.setAmount(big(4_000_000));
        c.setLeaseEndEpoch(12L);
        StakeRecord removed = previous.get(2);
        removed.setLeaseEndEpoch(10L);
        StakeRecord exit = copy(removed);
        exit.setExiting(true);
        removed.setExiting(false); // previous seat row is still the old state

        StakeRecord newcomer = record(40_000_001, big(10_000_000), 0, -1);
        StakeRecord newcomer2 = record(40_000_002, big(8_000_000), 0, -1);
        List<StakeRecord> eligible = new ArrayList<>();
        for (StakeRecord r : previous) {
            eligible.add(r == removed ? exit : copy(r));
        }
        eligible.add(newcomer);
        eligible.add(newcomer2);

        List<StakeRecord> epoch10 = StakeWeights.deriveSeats(10, previous, eligible);
        Map<String, StakeRecord> seated10 = byKey(epoch10);
        assertFalse(seated10.containsKey(hex(removed)), "exited validator is removed");
        assertTrue(seated10.containsKey(hex(newcomer)), "vacancy filled by best entrant");
        assertTrue(seated10.containsKey(hex(newcomer2)));
        assertFalse(seated10.containsKey(hex(a)), "lower expired incumbent is displaced by newcomer2");
        assertTrue(seated10.containsKey(hex(c)));

        // Epoch 11: displaced A is eligible again, but no seat is free/expired.
        List<StakeRecord> epoch11 = StakeWeights.deriveSeats(11, epoch10, eligible);
        assertFalse(byKey(epoch11).containsKey(hex(a)));

        // Epoch 12: C expires and A (5M) beats C (4M) by more than 5%.
        List<StakeRecord> epoch12 = StakeWeights.deriveSeats(12, epoch11, eligible);
        Map<String, StakeRecord> seated12 = byKey(epoch12);
        assertTrue(seated12.containsKey(hex(a)), "displaced incumbent can re-enter later");
        assertFalse(seated12.containsKey(hex(c)));
        assertEquals(12L + StakeWeights.SEAT_LEASE_EPOCHS,
                seated12.get(hex(a)).getLeaseEndEpoch());
    }

    @Test
    void maxCapHysteresisArithmeticDoesNotOverflow() {
        StakeRecord incumbent = record(50_000_001, StakeWeights.MAX_EFFECTIVE_BALANCE, 0, 10L);
        StakeRecord equalCap = record(50_000_002, StakeWeights.MAX_EFFECTIVE_BALANCE, 0, -1);
        assertFalse(StakeWeights.beatsIncumbent(equalCap, incumbent));
        assertEquals(BigInteger.ZERO, equalCap.getAmount().subtract(StakeWeights.MAX_EFFECTIVE_BALANCE));
        assertEquals(4, StakeWeights.churnLimit(1_024));
        assertEquals(4, StakeWeights.churnLimit(10));
        assertEquals(big(1_000_000), StakeWeights.MIN_STAKE);
        assertEquals(big(32_000_000), StakeWeights.MAX_EFFECTIVE_BALANCE);
    }

    private static StakeRecord copy(StakeRecord source) {
        StakeRecord copy = new StakeRecord(source.getPubkey(), source.getAmount(),
                source.getWithdrawalCredentials());
        copy.setActivatedEpoch(source.getActivatedEpoch());
        copy.setSlashed(source.isSlashed());
        copy.setExiting(source.isExiting());
        copy.setWithdrawableEpoch(source.getWithdrawableEpoch());
        copy.setBlockHash(source.getBlockHash());
        copy.setTxHash(source.getTxHash());
        copy.setRandaoCommitment(source.getRandaoCommitment());
        copy.setLeaseEndEpoch(source.getLeaseEndEpoch());
        return copy;
    }
}
