package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;

/**
 * C4 (plan/l0-consensus-redesign.md §6): a finalized anchor is adopted only on a
 * QUORUM of peers. The old path took the single highest claim, so one peer could
 * finalize this node onto a minority branch that then refuses the majority chain
 * forever.
 */
public class FinalizedAnchorQuorumTest {

    private static SyncBlockService.AnchorVote vote(long epoch, String tag) {
        return new SyncBlockService.AnchorVote(epoch, Sha256Hash.of(tag.getBytes()));
    }

    @Test
    public void aSinglePeerIsNeverEnough() {
        List<SyncBlockService.AnchorVote> votes = List.of(vote(5, "a"));
        assertNull(SyncBlockService.chooseQuorum(votes, 3),
                "one peer's claim must not finalize anything (and fewer than 3 responders never can)");
    }

    @Test
    public void twoOfFourIsNotAQuorum() {
        List<SyncBlockService.AnchorVote> votes = List.of(
                vote(5, "a"), vote(5, "a"), vote(4, "b"), vote(4, "c"));
        assertNull(SyncBlockService.chooseQuorum(votes, 3),
                "2 of 4 is below the 2/3 threshold");
    }

    @Test
    public void threeOfFourAgreeingIsAdopted() {
        List<SyncBlockService.AnchorVote> votes = List.of(
                vote(5, "a"), vote(5, "a"), vote(5, "a"), vote(4, "b"));
        SyncBlockService.AnchorVote chosen = SyncBlockService.chooseQuorum(votes, 3);
        assertEquals(5, chosen.epoch());
        assertEquals(Sha256Hash.of("a".getBytes()), chosen.hash());
    }

    @Test
    public void theHighestAgreedEpochWins() {
        // 6 responders -> 2/3 is 4 votes. Only the high anchor qualifies.
        List<SyncBlockService.AnchorVote> votes = new ArrayList<>(List.of(
                vote(4, "low"), vote(4, "low"),
                vote(5, "high"), vote(5, "high"), vote(5, "high"), vote(5, "high")));
        SyncBlockService.AnchorVote chosen = SyncBlockService.chooseQuorum(votes, 3);
        assertEquals(5L, chosen.epoch(), "the anchor with the quorum wins, not the lower epoch");
    }

    @Test
    public void aSplitWithinOneEpochAdoptsNothing() {
        // 3/3 of six responders: neither anchor reaches 2/3, so the node stays
        // unfinalized rather than picking a side.
        List<SyncBlockService.AnchorVote> votes = List.of(
                vote(5, "aaa"), vote(5, "aaa"), vote(5, "aaa"),
                vote(5, "bbb"), vote(5, "bbb"), vote(5, "bbb"));
        assertNull(SyncBlockService.chooseQuorum(votes, 3),
                "an even split must not be resolved by a tie-break that no rule chooses");
    }

    @Test
    public void duplicateEntriesForOnePeerCountOnce() {
        // 2026-12-09 review: the SAME peer appearing in two requester entries used
        // to vote twice. Two peers can never form a three-responder quorum, no
        // matter how many entries they have.
        assertNull(SyncBlockService.chooseQuorum(List.of(
                new SyncBlockService.AnchorVote("peer-a", 5L, Sha256Hash.of("a".getBytes())),
                new SyncBlockService.AnchorVote("peer-a", 5L, Sha256Hash.of("a".getBytes())),
                new SyncBlockService.AnchorVote("peer-b", 5L, Sha256Hash.of("a".getBytes()))), 3),
                "duplicate entries for one peer must not manufacture a quorum");

        assertEquals(5L, SyncBlockService.chooseQuorum(List.of(
                new SyncBlockService.AnchorVote("peer-a", 5L, Sha256Hash.of("a".getBytes())),
                new SyncBlockService.AnchorVote("peer-b", 5L, Sha256Hash.of("a".getBytes())),
                new SyncBlockService.AnchorVote("peer-c", 5L, Sha256Hash.of("a".getBytes()))), 3)
                .epoch(),
                "three distinct peers agreeing IS the quorum");
    }
}
