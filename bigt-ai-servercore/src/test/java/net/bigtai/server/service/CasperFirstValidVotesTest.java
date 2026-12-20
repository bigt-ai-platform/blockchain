package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;

/**
 * C5: firstValidVotes must seed the sequential fold with the caller-supplied
 * justified set, not with genesis alone. A vote whose source epoch is a
 * justified non-genesis epoch must be returned.
 */
class CasperFirstValidVotesTest {

    @Test
    void aVoteFromAJustifiedNonGenesisSourceCounts() {
        TestParams params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        AttestationData vote = new AttestationData();
        vote.setValidatorPubkey(new byte[] { 1, 2, 3 });
        vote.setSlot(1L);
        vote.setEpoch(0L);
        vote.setSourceEpoch(1L);
        vote.setTargetEpoch(2L);
        Sha256Hash source = Sha256Hash.of("source-1".getBytes());
        Sha256Hash target = Sha256Hash.of("target-2".getBytes());
        vote.setSourceCheckpoint(source);
        vote.setTargetCheckpoint(target);
        vote.setBeaconBlockHash(target);

        CasperService.IncludedVotes included = new CasperService.IncludedVotes();
        included.record(vote, 10L, null);
        Map<Long, Sha256Hash> boundaries = new HashMap<>();
        boundaries.put(1L, source);
        boundaries.put(2L, target);
        // C1: a target epoch's fixed stake snapshot is only available once the
        // branch has reached that epoch's end position.
        Sha256Hash ancestryTip = Sha256Hash.of("first-valid-tip".getBytes());
        long ancestryChainlength = 3L * params.getSlotsPerEpoch() - 1L;

        Map<String, AttestationData> selected = CasperService.firstValidVotes(included, 2L, target,
                Set.of(), Set.of(0L, 1L), ancestryTip, ancestryChainlength,
                params.getSlotsPerEpoch(), store.proxy(), boundaries);
        assertTrue(selected.containsValue(vote),
                "a vote with justified source epoch 1 must be selected");

        Map<String, AttestationData> rejected = CasperService.firstValidVotes(included, 2L, target,
                Set.of(), Set.of(0L), ancestryTip, ancestryChainlength,
                params.getSlotsPerEpoch(), store.proxy(), boundaries);
        assertTrue(rejected.isEmpty(),
                "without source justification the same vote must not be selected");
    }
}
