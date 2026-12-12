package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.PQKey;
import net.bigtai.core.Utils;

/**
 * High 10 (2026-12-19 review): an honest validator is assigned one slot per
 * epoch; its vote can carry a target epoch one below/above while its slot is
 * inside the epoch window. The leak must count it online by slot, not by
 * target epoch, or an honest validator is leaked.
 */
class LeakVoterWindowTest {

    private static final long SLOTS = 8;

    @Test
    void aVoteInTheWindowCountsEvenWithADifferentTargetEpoch() {
        PQKey key = PQKey.createNew();
        AttestationData vote = vote(key, 9L, 0L); // epoch 1 window, target 0
        Map<String, AttestationData> included = new HashMap<>();
        included.put(Utils.HEX.encode(key.getPubKey()), vote);
        Set<String> voters = CasperService.votersInEpochWindow(1L, included, SLOTS, null);
        assertTrue(voters.contains(Utils.HEX.encode(key.getPubKey())),
                "an in-window vote is online for the leak");
    }

    @Test
    void aVoteOutsideTheWindowDoesNotCount() {
        PQKey key = PQKey.createNew();
        AttestationData vote = vote(key, 16L, 1L); // epoch 2 window
        Map<String, AttestationData> included = new HashMap<>();
        included.put(Utils.HEX.encode(key.getPubKey()), vote);
        Set<String> voters = CasperService.votersInEpochWindow(1L, included, SLOTS, null);
        assertFalse(voters.contains(Utils.HEX.encode(key.getPubKey())));
    }

    @Test
    void anExcludedEquivocatorStaysOut() {
        PQKey key = PQKey.createNew();
        AttestationData vote = vote(key, 9L, 1L);
        Map<String, AttestationData> included = new HashMap<>();
        included.put(Utils.HEX.encode(key.getPubKey()), vote);
        Set<String> voters = CasperService.votersInEpochWindow(1L, included, SLOTS,
                Set.of(Utils.HEX.encode(key.getPubKey())));
        assertFalse(voters.contains(Utils.HEX.encode(key.getPubKey())));
    }

    private static AttestationData vote(PQKey key, long slot, long targetEpoch) {
        AttestationData att = new AttestationData();
        att.setValidatorPubkey(key.getPubKey());
        att.setSlot(slot);
        att.setTargetEpoch(targetEpoch);
        return att;
    }
}
