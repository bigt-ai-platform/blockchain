package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;

/**
 * 2026-12-21 review item 7: collapsing the history to one entry per
 * {@code (targetEpoch, targetCheckpoint)} kept fillers out but also dropped a
 * later same-slot vote (the double-vote evidence) and a later source epoch (the
 * surround evidence), making detection depend on arrival order.
 */
class SlashingHistoryEvidenceTest {

    @Test
    void aLaterSameSlotVoteStillProducesDoubleVoteEvidence() {
        SlashingService slashing = new SlashingService();
        AttestationData first = vote(10L, "head-1", 10L, "target-10", 9L);
        assertNull(slashing.checkDoubleVote(first));

        AttestationData laterSlot = vote(11L, "head-2", 10L, "target-10", 9L);
        // 2026-12-23 review item 4: the same target epoch/checkpoint with
        // different signed data is a double vote, even at a different slot.
        assertNotNull(slashing.checkDoubleVote(laterSlot));

        AttestationData sameSlotDifferentHead = vote(11L, "head-3", 10L, "target-10", 9L);
        AttestationData evidence = slashing.checkDoubleVote(sameSlotDifferentHead);
        assertNotNull(evidence, "the same-slot/different-head predecessor must still be in the history");
        assertTrue(evidence.getBeaconBlockHash().equals(first.getBeaconBlockHash())
                        || evidence.getBeaconBlockHash().equals(laterSlot.getBeaconBlockHash()),
                "the evidence must name a prior vote for the same target");
    }

    @Test
    void aLaterVoteForTheSameTargetStaysForSurroundEvidence() {
        SlashingService slashing = new SlashingService();
        // A different target epoch, so this is not a double vote; the later
        // outer vote stays available for the surround check.
        AttestationData decoy = vote(1L, "decoy", 9L, "target-9", 9L);
        assertNull(slashing.checkDoubleVote(decoy));
        AttestationData surroundOuter = vote(2L, "outer", 10L, "target-10", 1L);
        assertNull(slashing.checkDoubleVote(surroundOuter));

        AttestationData inner = vote(3L, "inner", 6L, "target-6", 5L);
        AttestationData evidence = slashing.checkSurroundVote(inner);
        assertNotNull(evidence, "the earlier source epoch must not be dropped as a duplicate");
        assertEquals(surroundOuter.getBeaconBlockHash(), evidence.getBeaconBlockHash());
    }

    private static AttestationData vote(long slot, String head, long targetEpoch, String target, long sourceEpoch) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(slot / 8);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes()));
        a.setSourceCheckpoint(Sha256Hash.of(("source-" + sourceEpoch).getBytes()));
        a.setTargetCheckpoint(Sha256Hash.of(target.getBytes()));
        a.setValidatorPubkey(new byte[] { 1, 2, 3, 4 });
        a.setSignature(Sha256Hash.of(("sig-" + head + slot).getBytes()).getBytes());
        return a;
    }
}
