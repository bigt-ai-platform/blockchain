package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * C-4 (2026-12-04 review): vote admission was missing two cheap bounds.
 *
 * <ol>
 *   <li>A vote could declare a CURRENT target from an arbitrarily old slot.
 *       The target floor already rejects genuinely old votes, so that shape is
 *       only spam — and each accepted vote rewrote the voter's full persisted
 *       history (~60 MB).</li>
 *   <li>Re-delivery of an already-known vote rewrote that history again
 *       because dedupe only compared the LAST entry, and the HTTP proof
 *       endpoint had no dedupe at all.</li>
 * </ol>
 */
class CasperVoteFloodTest {

    @Test
    void aLongPastSlotWithACurrentTargetIsDroppedBeforeAnyStoreRead() throws Exception {
        NetworkParameters params = TestParams.get();
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);
        // Justified epoch 5, one epoch of grace -> floor is slot 4*32.
        casper.ensureCheckpoint(5L, Sha256Hash.of("justified".getBytes())).justified = true;

        AttestationData att = new AttestationData();
        att.setSlot(0L);
        att.setEpoch(0L);
        att.setSourceEpoch(5L);
        att.setTargetEpoch(5L);
        att.setTargetCheckpoint(Sha256Hash.of("target".getBytes()));
        att.setSourceCheckpoint(Sha256Hash.of("source".getBytes()));
        att.setBeaconBlockHash(Sha256Hash.of("head".getBytes()));
        att.setValidatorPubkey(new byte[] { 1, 1, 1 });

        // Null store: the rejection must happen before any stake/store lookup.
        assertDoesNotThrow(() -> casper.processVote(att, null));
    }

    @Test
    void anOldVoteIsNotRecordedTwiceWhenInterleaved() throws Exception {
        SlashingService slashing = new SlashingService();
        byte[] pubkey = new byte[] { 9, 9, 9 };

        AttestationData a = vote(pubkey, 10L, "a");
        AttestationData b = vote(pubkey, 11L, "b");

        slashing.checkDoubleVote(a);
        slashing.checkDoubleVote(b);
        // Re-delivery of A after B: the old code only compared the tail and
        // appended A again (and rewrote the whole persisted history).
        slashing.checkDoubleVote(a);

        List<AttestationData> history = historyOf(slashing, pubkey);
        assertEquals(2, history.size(), "a known vote must not be recorded again");
        assertEquals(10L, history.get(0).getSlot());
        assertEquals(11L, history.get(1).getSlot());
    }

    @Test
    void aRepeatedProofPairIsClaimedOnlyOnce() {
        SlashingService slashing = new SlashingService();
        AttestationData a = vote(new byte[] { 7, 7 }, 20L, "x");
        AttestationData b = vote(new byte[] { 7, 7 }, 21L, "y");

        assertTrue(slashing.claimProof(a, b), "first submission is processed");
        assertFalse(slashing.claimProof(a, b), "an identical pair must not be re-processed");
        assertFalse(slashing.claimProof(b, a), "the pair is order-independent");

        slashing.releaseProof(a, b);
        assertTrue(slashing.claimProof(a, b), "a released claim may be retried");
    }

    private static AttestationData vote(byte[] pubkey, long slot, String head) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(slot / 32);
        a.setSourceEpoch(0L);
        a.setTargetEpoch(slot / 32);
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes()));
        a.setTargetCheckpoint(Sha256Hash.of(("t" + head).getBytes()));
        a.setSourceCheckpoint(Sha256Hash.of(("s" + head).getBytes()));
        a.setValidatorPubkey(pubkey);
        return a;
    }

    @SuppressWarnings("unchecked")
    private static List<AttestationData> historyOf(SlashingService slashing, byte[] pubkey) throws Exception {
        Field f = SlashingService.class.getDeclaredField("voteHistory");
        f.setAccessible(true);
        Map<String, List<AttestationData>> map = (Map<String, List<AttestationData>>) f.get(slashing);
        List<AttestationData> list = map.get(net.bigtai.core.Utils.HEX.encode(pubkey));
        return list == null ? new ArrayList<>() : list;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
