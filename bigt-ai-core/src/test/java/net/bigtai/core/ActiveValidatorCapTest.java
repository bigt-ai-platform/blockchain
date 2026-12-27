package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * F2 (2026-12-25 review): the shared stake derivation caps the active validator
 * set at the consensus maximum. Extra eligible deposits wait in a deterministic
 * queue and take the next free place; the same rule is used by every consumer.
 */
class ActiveValidatorCapTest {

    private static StakeRecord record(int marker, long activatedEpoch) {
        return record(marker, activatedEpoch, StakeWeights.MIN_STAKE.longValue());
    }

    private static StakeRecord record(int marker, long activatedEpoch, long amount) {
        byte[] pubkey = new byte[32];
        pubkey[0] = (byte) (marker >>> 8);
        pubkey[1] = (byte) marker;
        for (int i = 2; i < pubkey.length; i++) {
            pubkey[i] = (byte) (marker * 31 + i);
        }
        StakeRecord record = new StakeRecord(pubkey, BigInteger.valueOf(amount), null);
        record.setActivatedEpoch(activatedEpoch);
        return record;
    }

    private static Set<String> keys(List<StakeRecord> records) {
        Set<String> keys = new HashSet<>();
        for (StakeRecord record : records) {
            keys.add(Utils.HEX.encode(record.getPubkey()));
        }
        return keys;
    }

    @Test
    void extraEligibleDepositsWaitInADeterministicQueue() {
        int limit = StakeWeights.MAX_ACTIVE_VALIDATORS;
        assertEquals(1024, limit);
        List<StakeRecord> eligible = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            eligible.add(record(i, 0));
        }
        StakeRecord waiter = record(limit, 5);
        eligible.add(waiter);

        List<StakeRecord> active = StakeWeights.capActiveValidators(eligible);
        assertEquals(limit, active.size(), "the active set must be capped exactly at the maximum");
        assertFalse(keys(active).contains(Utils.HEX.encode(waiter.getPubkey())),
                "the later-activated deposit must wait outside the active set");

        // Order of the input must not change the derived set.
        Collections.reverse(eligible);
        assertEquals(keys(active), keys(StakeWeights.capActiveValidators(eligible)),
                "the cap must be deterministic regardless of input order");

        // A place opens: the earliest activation does not lose its place.
        eligible.remove(active.get(0));
        List<StakeRecord> afterExit = StakeWeights.capActiveValidators(eligible);
        assertEquals(limit, afterExit.size());
        assertTrue(keys(afterExit).contains(Utils.HEX.encode(waiter.getPubkey())),
                "an exit activates the next queued validator");

        // A reorg restores the exit: the original set returns deterministically.
        eligible.add(active.get(0));
        assertEquals(keys(active), keys(StakeWeights.capActiveValidators(eligible)),
                "a reorg must restore the same active set on every node");
    }

    @Test
    void tieBreakIsByPublicKeyAndOrderedCanonically() {
        int limit = StakeWeights.MAX_ACTIVE_VALIDATORS;
        List<StakeRecord> eligible = new ArrayList<>();
        for (int i = 0; i <= limit; i++) {
            eligible.add(record(i, 0));
        }
        List<StakeRecord> active = StakeWeights.capActiveValidators(eligible);
        assertEquals(limit, active.size());
        // Returned in public-key order so proposer election is deterministic.
        for (int i = 1; i < active.size(); i++) {
            assertTrue(Utils.HEX.encode(active.get(i - 1).getPubkey())
                    .compareTo(Utils.HEX.encode(active.get(i).getPubkey())) < 0);
        }
        StakeRecord excluded = record(limit, 0);
        assertFalse(keys(active).contains(Utils.HEX.encode(excluded.getPubkey())),
                "at equal activation the highest public key waits");
    }

    @Test
    void zeroWeightValidatorsDoNotHoldPlacesInTheCap() {
        int limit = StakeWeights.MAX_ACTIVE_VALIDATORS;
        List<StakeRecord> eligible = new ArrayList<>();
        for (int i = 0; i < limit - 1; i++) {
            eligible.add(record(i, 0));
        }
        StakeRecord zeroWeight = record(2_000, 0, 0L);
        StakeRecord fundedWaiter = record(2_001, 1, StakeWeights.MIN_STAKE.longValue());
        eligible.add(zeroWeight);
        eligible.add(fundedWaiter);

        List<StakeRecord> active = StakeWeights.capActiveValidators(eligible);
        assertEquals(limit, active.size());
        assertFalse(keys(active).contains(Utils.HEX.encode(zeroWeight.getPubkey())),
                "a zero-weight record must not occupy an active place");
        assertTrue(keys(active).contains(Utils.HEX.encode(fundedWaiter.getPubkey())),
                "the funded queued validator takes the place instead of the zero-weight record");
        assertEquals(limit, BridgeValidatorSetCommitment.fromStakeRecords(active).size(),
                "all selected active records remain in the bridge commitment");
    }
}
