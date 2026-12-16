package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;

/** After a fold, both materialized views of IncludedVotes must carry the same copies. */
class IncludedVotesMaterializeTest {

    @Test
    void materializeRebuildsTheCopyListTogetherWithTheMapView() {
        CasperService.IncludedVotes votes = new CasperService.IncludedVotes();
        AttestationData first = att(1, Sha256Hash.of("first".getBytes()));
        AttestationData second = att(2, Sha256Hash.of("second".getBytes()));
        votes.record(first, 5L, Sha256Hash.of("anchor".getBytes()));
        votes.record(second, 5L, Sha256Hash.of("anchor".getBytes()));
        CasperService.VoteCopy chosen = votes.copies.get(0);

        Map<Long, Map<String, CasperService.VoteCopy>> selected = new LinkedHashMap<>();
        Map<String, CasperService.VoteCopy> byVoter = new LinkedHashMap<>();
        byVoter.put("v", chosen);
        selected.put(1L, byVoter);
        votes.materialize(selected);

        assertEquals(1, votes.copies.size(), "the copy list must match the selected map view");
        assertEquals(1, votes.orderedCopies().size());
        assertEquals(1, votes.size());
        assertEquals(chosen.sequence, votes.orderedCopies().get(0).sequence,
                "selected copy positions are preserved");
        assertTrue(votes.values().contains(first));
        assertEquals(first, votes.orderedCopies().get(0).att);
        assertEquals(1, votes.copy().copies.size(), "copying a materialized container keeps the same set");
        assertEquals(List.of(chosen.sequence),
                votes.copy().orderedCopies().stream().map(c -> c.sequence).toList());
    }

    @Test
    void foldingTheSameEvidenceContainerTwiceDoesNotDestroyItsCompleteCopyView() {
        CasperService.IncludedVotes votes = new CasperService.IncludedVotes();
        byte[] validator = new byte[] { 7 };
        AttestationData first = att(1, Sha256Hash.of("target-a".getBytes()));
        first.setValidatorPubkey(validator);
        AttestationData conflicting = att(1, Sha256Hash.of("target-b".getBytes()));
        conflicting.setValidatorPubkey(validator);
        AttestationData other = att(1, Sha256Hash.of("target-c".getBytes()));
        other.setValidatorPubkey(new byte[] { 8 });
        other.setSourceEpoch(1);
        votes.record(first, 3L, Sha256Hash.of("anchor".getBytes()));
        votes.record(conflicting, 3L, Sha256Hash.of("anchor".getBytes()));
        votes.record(other, 4L, Sha256Hash.of("anchor".getBytes()));
        int copiesBefore = votes.copies.size();
        String equivBefore = CasperService.chainEquivocators(votes).toString();

        CasperService.VoteFoldResult firstFold = CasperService.foldVotes(votes, Set.of(0L), null, 0L,
                32L, null, null, new HashMap<>());
        assertEquals(copiesBefore, votes.copies.size(),
                "folding must not strip the caller's unchosen/equivocating copies");
        assertEquals(equivBefore, CasperService.chainEquivocators(votes).toString(),
                "equivocation evidence remains visible after a fold");
        assertEquals(copiesBefore, firstFold.evidence().size(),
                "a fold exposes the complete evidence view");
        assertTrue(firstFold.selected().isEmpty(), "no copy in this fixture is countable");

        CasperService.VoteFoldResult secondFold = CasperService.foldVotes(votes, Set.of(0L), null, 0L,
                32L, null, null, new HashMap<>());
        assertEquals(copiesBefore, votes.copies.size());
        assertEquals(firstFold.evidence().size(), secondFold.evidence().size(),
                "a second fold sees the same complete evidence");
        assertEquals(firstFold.chosen(1L), secondFold.chosen(1L));
        assertEquals(firstFold.justified, secondFold.justified);
        assertEquals(equivBefore, CasperService.chainEquivocators(votes).toString());
    }

    private static AttestationData att(long epoch, Sha256Hash target) {
        AttestationData a = new AttestationData();
        a.setValidatorPubkey(new byte[] { (byte) epoch });
        a.setTargetEpoch(epoch);
        a.setTargetCheckpoint(target);
        return a;
    }
}
