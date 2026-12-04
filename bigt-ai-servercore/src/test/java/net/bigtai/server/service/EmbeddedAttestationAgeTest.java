package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;

/**
 * P1 (2026-12-08 review): a vote may not be embedded arbitrarily long after
 * its target. Before the bound, a proposer could replay one valid old vote and
 * force every node into a walk to that epoch on every finality/leak pass.
 */
class EmbeddedAttestationAgeTest {

    @Test
    void aVoteOlderThanTheInclusionWindowIsRejected() throws Exception {
        assertFalse(verifyVote(20L, 20L - CasperService.ATTESTATION_LOOKBACK_EPOCHS - 1L),
                "a target outside the inclusion window must be invalid");
    }

    @Test
    void aVoteInsideTheInclusionWindowIsAccepted() throws Exception {
        assertTrue(verifyVote(20L, 20L - CasperService.ATTESTATION_LOOKBACK_EPOCHS),
                "a target at the window edge is still a valid late vote");
    }

    @Test
    void aVoteAtExactlyTheInclusionBoundaryIsAccepted() throws Exception {
        long targetEpoch = 10L;
        long embeddingChainlength = (targetEpoch
                + CasperService.ATTESTATION_LOOKBACK_EPOCHS)
                * TestParams.get().getSlotsPerEpoch();
        assertTrue(verifyVoteAtChainlength(embeddingChainlength, targetEpoch),
                "the last valid embedding position is (target + W) * slotsPerEpoch");
    }

    @Test
    void aVoteOneBlockAfterTheInclusionBoundaryIsRejected() throws Exception {
        long targetEpoch = 10L;
        long embeddingChainlength = (targetEpoch
                + CasperService.ATTESTATION_LOOKBACK_EPOCHS)
                * TestParams.get().getSlotsPerEpoch() + 1L;
        assertFalse(verifyVoteAtChainlength(embeddingChainlength, targetEpoch),
                "one block past the boundary must be rejected, exactly as the fold drops it");
    }

    @Test
    void aVoteWhoseDeclaredEpochDoesNotMatchItsSlotIsRejected() throws Exception {        NetworkParameters params = TestParams.get();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);
        Sha256Hash parentHash = Sha256Hash.of("age-parent".getBytes());
        Block parent = parent(params, parentHash, 20L);
        Block beacon = Block.setBlock7(params, parentHash, parentHash,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(parentHash, new HashSet<>(), 20L * params.getSlotsPerEpoch())
                .toByteArray());
        beacon.addTransaction(reward);

        PQKey key = PQKey.createNewMLDSA();
        long targetEpoch = 15L;
        AttestationData vote = vote(key, targetEpoch, params);
        // The signed payload claims the wrong epoch for its slot.
        vote.setEpoch(targetEpoch + 1L);
        AttestationSigner.sign(vote, key, params);
        SlotData sd = slotData(vote, params);
        BlockStoreInterface store = store(parentHash, parent);

        assertFalse(invoke(check, beacon, sd, store),
                "the embedded vote must satisfy the same epoch/slot rule as observe");
    }

    private boolean verifyVote(long chainEpoch, long targetEpoch) throws Exception {
        NetworkParameters params = TestParams.get();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);
        Sha256Hash parentHash = Sha256Hash.of("age-parent".getBytes());
        Block parent = parent(params, parentHash, chainEpoch);
        Block beacon = Block.setBlock7(params, parentHash, parentHash,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(parentHash, new HashSet<>(),
                chainEpoch * params.getSlotsPerEpoch()).toByteArray());
        beacon.addTransaction(reward);

        PQKey key = PQKey.createNewMLDSA();
        AttestationData vote = vote(key, targetEpoch, params);
        SlotData sd = slotData(vote, params);
        BlockStoreInterface store = store(parentHash, parent);
        return invoke(check, beacon, sd, store);
    }

    private boolean verifyVoteAtChainlength(long embeddingChainlength, long targetEpoch) throws Exception {
        NetworkParameters params = TestParams.get();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);
        Sha256Hash parentHash = Sha256Hash.of(("age-parent-" + embeddingChainlength).getBytes());
        long parentChainlength = Math.max(0L, embeddingChainlength - 1L);
        Block parent = Block.setBlock7(params, parentHash, parentHash,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction parentReward = new Transaction(params);
        parentReward.setDataClassName("RewardInfo");
        parentReward.setData(new RewardInfo(Sha256Hash.ZERO_HASH, new HashSet<>(),
                parentChainlength).toByteArray());
        parent.addTransaction(parentReward);

        Block beacon = Block.setBlock7(params, parentHash, parentHash,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(parentHash, new HashSet<>(),
                embeddingChainlength).toByteArray());
        beacon.addTransaction(reward);

        PQKey key = PQKey.createNewMLDSA();
        AttestationData vote = vote(key, targetEpoch, params);
        SlotData sd = slotData(vote, params);
        BlockStoreInterface store = store(parentHash, parent);
        return invoke(check, beacon, sd, store);
    }

    private AttestationData vote(PQKey key, long targetEpoch, NetworkParameters params) {
        AttestationData vote = new AttestationData();
        vote.setEpoch(targetEpoch);
        vote.setSourceEpoch(Math.max(0L, targetEpoch - 1L));
        vote.setTargetEpoch(targetEpoch);
        vote.setTargetCheckpoint(Sha256Hash.of(("target-" + targetEpoch).getBytes()));
        vote.setSourceCheckpoint(Sha256Hash.of(("source-" + targetEpoch).getBytes()));
        vote.setBeaconBlockHash(Sha256Hash.of("beacon".getBytes()));
        vote.setValidatorPubkey(key.getPubKey());
        vote.setSlot(AttestationData.assignedSlot(key.getPubKey(), targetEpoch,
                params.getSlotsPerEpoch()));
        AttestationSigner.sign(vote, key, params);
        return vote;
    }

    private SlotData slotData(AttestationData vote, NetworkParameters params) {
        SlotData sd = new SlotData(Math.max(vote.getSlot(), 21L * params.getSlotsPerEpoch()),
                Math.max(vote.getEpoch(), 21L), 0L, Sha256Hash.ZERO_HASH);
        sd.setAttestations(new ArrayList<>(List.of(vote)));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        return sd;
    }

    private Block parent(NetworkParameters params, Sha256Hash parentHash, long chainEpoch)
            throws Exception {
        Block parent = Block.setBlock7(params, parentHash, parentHash,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(Sha256Hash.ZERO_HASH, new HashSet<>(),
                chainEpoch * params.getSlotsPerEpoch()).toByteArray());
        parent.addTransaction(reward);
        return parent;
    }

    private BlockStoreInterface store(Sha256Hash parentHash, Block parent) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(parentHash)).thenReturn(parent);
        when(store.getRewardChainLength(any())).thenReturn(-1L);
        return store;
    }

    private boolean invoke(ServiceBaseCheck check, Block beacon, SlotData sd,
            BlockStoreInterface store) throws Exception {
        Method verify = ServiceBaseCheck.class.getDeclaredMethod("verifyEmbeddedAttestations",
                Block.class, SlotData.class, BlockStoreInterface.class);
        verify.setAccessible(true);
        return (Boolean) verify.invoke(check, beacon, sd, store);
    }
}
