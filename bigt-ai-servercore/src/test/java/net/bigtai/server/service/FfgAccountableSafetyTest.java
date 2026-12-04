package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C-2 (2026-12-04 review): finality safety was vacuous because the declared
 * source epoch was not tied to the source block, and surround votes were never
 * slashable. The first half of the rule — the tie — is enforced in the vote
 * count: a vote whose declared source epoch disagrees with the source block's
 * chain epoch does not count.
 */
class FfgAccountableSafetyTest {

    @Test
    void aDeclaredSourceEpochMustMatchTheSourceBlock() {
        assertTrue(CasperService.sourceEpochMatches(3L, 3L));
        assertFalse(CasperService.sourceEpochMatches(3L, 2L),
                "a vote may not claim a source epoch its source block does not have");
        assertFalse(CasperService.sourceEpochMatches(3L, 4L));
    }

    @Test
    void anUnreadableSourceIsNotCounted() {
        assertFalse(CasperService.sourceEpochMatches(3L, -1L),
                "K3/A2: an unreadable source block is not evidence the claim is right");
    }

    @Test
    void surroundIsAPureEpochComparison() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block a = beacon(params, genesis.getHash(), 10L, "a");
        Block b = beacon(params, a.getHash(), 11L, "b");
        Block sibling = beacon(params, genesis.getHash(), 10L, "sibling");

        BlockStoreInterface store = org.mockito.Mockito.mock(BlockStoreInterface.class);
        org.mockito.Mockito.when(store.get(genesis.getHash())).thenReturn(genesis);
        org.mockito.Mockito.when(store.get(a.getHash())).thenReturn(a);
        org.mockito.Mockito.when(store.get(b.getHash())).thenReturn(b);
        org.mockito.Mockito.when(store.get(sibling.getHash())).thenReturn(sibling);

        SlashingService slashing = new SlashingService();
        // C4: strict epoch containment is slashable with no store access. The
        // signer now refuses to produce such a pair, so an ancestor-related
        // source regression is no longer an honest legacy shape.
        AttestationData earlier = vote(b.getHash(), 5L, 5L);
        AttestationData later = vote(a.getHash(), 3L, 6L);
        assertTrue(SlashingService.isSurroundVote(earlier, later), "strict containment holds");
        assertTrue(SlashingService.isSlashableAttestationPair(earlier, later),
                "surround is a pure epoch comparison");

        // Sources on incompatible branches: the same offence.
        AttestationData other = vote(sibling.getHash(), 3L, 6L);
        assertTrue(SlashingService.isSlashableAttestationPair(earlier, other));
    }

    @Test
    void aSurroundPairIsSlashableAndSoIsADoubleVote() {
        byte[] key = new byte[] { 1, 2, 3 };
        AttestationData earlier = vote(Sha256Hash.of("branch-b".getBytes()), 5L, 5L);
        earlier.setSlot(1);
        earlier.setValidatorPubkey(key);
        AttestationData later = vote(Sha256Hash.of("branch-a".getBytes()), 3L, 6L);
        later.setSlot(2);
        later.setValidatorPubkey(key);
        assertTrue(SlashingService.isSurroundVote(earlier, later), "strict containment holds");
        assertTrue(SlashingService.isSlashableAttestationPair(earlier, later),
                "C4: the signing guard forbids producing a surrounding pair");

        AttestationData sameSlot = vote(Sha256Hash.of("other".getBytes()), 3L, 6L);
        sameSlot.setSlot(2);
        sameSlot.setBeaconBlockHash(Sha256Hash.of("other-head".getBytes()));
        sameSlot.setValidatorPubkey(key);
        assertTrue(SlashingService.isSlashableAttestationPair(later, sameSlot),
                "a same-slot double vote is still slashable");
    }

    private static AttestationData vote(Sha256Hash sourceCheckpoint, long sourceEpoch, long targetEpoch) {
        AttestationData a = new AttestationData();
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(sourceCheckpoint);
        a.setTargetCheckpoint(Sha256Hash.of(("t" + targetEpoch).getBytes()));
        a.setBeaconBlockHash(Sha256Hash.of(("h" + targetEpoch).getBytes()));
        return a;
    }

    private static Block beacon(NetworkParameters params, Sha256Hash prev, long chainlength, String seed)
            throws Exception {
        Block block = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("RewardInfo");
        tx.setData(new RewardInfo(prev, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.setTime(1_600_000_000L + seed.hashCode());
        return block;
    }
}
