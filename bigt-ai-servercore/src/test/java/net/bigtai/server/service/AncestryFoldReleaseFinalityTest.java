package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;

/**
 * 2026-12-23 review item 4: a node missing finality ancestry must not turn a
 * re-stake generation into a permanent fold rejection. The full node accepts
 * the same re-stake; the node whose finality ancestry is unavailable defers.
 */
class AncestryFoldReleaseFinalityTest {

    private final TestParams params = new TestParams();
    private final long S;

    AncestryFoldReleaseFinalityTest() {
        params.setSlotsPerEpoch(8192L);
        S = params.getSlotsPerEpoch();
        CasperService.useAttestationPolicy(params);
    }

    @Test
    void fullFinalityAcceptsTheRestake() throws Exception {
        Fixture f = fixture(false);
        AncestryFold fold = AncestryFold.walk(f.b2.getHash(), -1L, f.store.proxy(), params);
        java.util.List<AncestryFold.BranchGeneration> gens = fold.generations(f.store.proxy());
        assertTrue(gens.stream()
                        .anyMatch(g -> g.originStakeBlock().equals(f.restake.getHash())),
                "a full node with finalized release ancestry accepts the re-stake generation");
    }

    @Test
    void anActiveGenesisSeedVoterCountsForReleaseFinality() throws Exception {
        Fixture f = fixture(true);
        AncestryFold fold = AncestryFold.walk(f.b2.getHash(), -1L, f.store.proxy(), params);
        java.util.List<AncestryFold.BranchGeneration> gens = fold.generations(f.store.proxy());
        assertTrue(gens.stream().anyMatch(g -> g.originStakeBlock().equals(f.restake.getHash())),
                "an active genesis-seed voter must contribute its weight to release finality");
        AncestryFold.BranchGeneration releasedGen = gens.stream()
                .filter(g -> !g.originStakeBlock().equals(f.restake.getHash()))
                .filter(g -> g.releaseEpoch() >= 0)
                .findFirst()
                .orElseThrow(() -> new AssertionError("prior generation must have a release tranche"));
        assertEquals(Boolean.TRUE,
                StakeService.branchGenerationReleasedBefore(releasedGen, f.b2.getHash(),
                        f.store.proxy()),
                "application/slashing and fold release finality share the same active set");
    }

    @Test
    void missingFinalityAncestryDefersTheRestakeInsteadOfRejectingIt() throws Exception {
        Fixture f = fixture(false);
        AncestryFold fold = AncestryFold.walk(f.b2.getHash(), -1L, f.store.proxy(), params);
        // The fold walked the branch from its branch facts; now the older
        // beacon's bytes AND its branch fact are unavailable to the finality
        // query (a node missing finality data). The fold itself can still
        // derive the branch, so the failure is reached inside
        // releaseFinalizedBefore: it must defer, not record a rejection.
        f.store.blocks.remove(f.b1.getHash());
        f.store.pos.remove(BranchTestStore.key(BranchFacts.SERVICE, BranchFacts.key(f.b1.getHash())));
        assertThrows(TransientCheckException.class,
                () -> fold.generations(f.store.proxy()),
                "missing finality ancestry is a transient deferral, not a rejected re-stake");
    }

    private Fixture fixture(boolean voterIsGenesisSeed) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        BranchTestStore store = new BranchTestStore(params);
        store.putBlock(genesis, 0L, true);

        PQKey offender = PQKey.createNew();
        PQKey voter = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(offender.getPubKey());
        net.bigtai.core.ValidatorPubkeyIndex.register(voter.getPubKey());

        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, offender,
                StakeService.MIN_STAKE, 1);
        Block exit = BranchFactTestSupport.exitBlock(params, genesis, offender.getPubKey(), 2);
        Block voterStake = null;
        net.bigtai.core.StakeRecord voterRow = new net.bigtai.core.StakeRecord(
                voter.getPubKey(),
                voterIsGenesisSeed ? StakeService.MIN_STAKE.multiply(BigInteger.valueOf(4))
                        : StakeService.MIN_STAKE,
                voter.getPubKeyHash());
        voterRow.setActivatedEpoch(0L);
        if (!voterIsGenesisSeed) {
            voterStake = BranchFactTestSupport.stakeBlock(params, genesis, voter,
                    StakeService.MIN_STAKE, 3);
            store.putBlock(voterStake, 3L, true);
            voterRow.setBlockHash(voterStake.getHash());
        }
        store.putBlock(stake, 1L, true);
        store.putBlock(exit, 2L, true);
        store.saveStakeDeposit(voterRow);

        // The voter stake is confirmed at an earlier position so it is
        // unconditionally the epoch-0 churn admission and active by epoch 4
        // regardless of key/hash ordering.
        long voterChainlength = 1L; // epoch-0 confirmation position
        List<Sha256Hash> b0Refs = voterStake == null ? List.of() : List.of(voterStake.getHash());
        Block b0 = beacon(genesis, genesis.getHash(), voterChainlength,
                b0Refs, new ArrayList<>(), 40);
        store.putBlock(b0, voterChainlength, true);
        BranchFactTestSupport.recordConfirmed(b0,
                voterStake == null ? List.of() : List.of(voterStake), store.proxy());

        long eventChainlength = 4L * S;
        Block b1 = beacon(b0, b0.getHash(), eventChainlength,
                List.of(stake.getHash(), exit.getHash()),
                new ArrayList<>(), 41);
        store.putBlock(b1, eventChainlength, true);
        BranchFactTestSupport.recordConfirmed(b1, List.of(stake, exit), store.proxy());

        Block restake = BranchFactTestSupport.stakeBlock(params, genesis, offender,
                StakeService.MIN_STAKE.multiply(BigInteger.TWO), 4);
        store.putBlock(restake, 5L, true);

        long candidateChainlength = 6L * S;
        List<AttestationData> votes = new ArrayList<>();
        votes.add(vote(voter, 4, 0, genesis.getHash(), b1.getHash()));
        votes.add(vote(voter, 5, 4, b1.getHash(), b1.getHash()));
        Block b2 = beacon(b1, b1.getHash(), candidateChainlength, List.of(restake.getHash()),
                votes, 42);
        store.putBlock(b2, candidateChainlength, true);
        BranchFactTestSupport.recordConfirmed(b2, List.of(restake), store.proxy());
        return new Fixture(store, b1, b2, restake);
    }

    private AttestationData vote(PQKey key, long targetEpoch, long sourceEpoch,
            Sha256Hash sourceCheckpoint, Sha256Hash targetCheckpoint) {
        AttestationData a = new AttestationData();
        long slot = AttestationData.assignedSlot(key.getPubKey(), targetEpoch, S);
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(sourceCheckpoint);
        a.setTargetCheckpoint(targetCheckpoint);
        a.setBeaconBlockHash(Sha256Hash.of(("head-" + targetEpoch).getBytes()));
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private Block beacon(Block dagParent, Sha256Hash prevReward, long chainlength,
            List<Sha256Hash> refs, List<AttestationData> votes, int salt) throws Exception {
        Block b = Block.createBlock(params, dagParent, dagParent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(1_700_000_000L + salt * 10_000L + chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(chainlength, chainlength / S, salt, dagParent.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    private static final class Fixture {
        final BranchTestStore store;
        final Block b1;
        final Block b2;
        final Block restake;

        Fixture(BranchTestStore store, Block b1, Block b2, Block restake) {
            this.store = store;
            this.b1 = b1;
            this.b2 = b2;
            this.restake = restake;
        }
    }
}
