package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
 * C4 real-path regression: the byte bounds must be enforced on the actual
 * vote-ingest, proposer-embedding and verifier paths, not only on the
 * {@code withinByteBounds} helper. The acceptance rule itself stays at the
 * existing chain baseline while the approval gate is open.
 */
class AttestationByteBoundsPathsTest {

    @Test
    void processVoteRejectsAnOversizedSignedVoteBeforeAnyStateChange() throws Exception {
        TestParams params = new TestParams();
        PQKey key = PQKey.createNewMLDSA();
        AttestationData vote = signedVote(params, key, 1L, 0L);
        // Padded signature bundle exceeds the baseline per-attestation bound.
        vote.setSignature(new byte[AttestationData.MAX_SERIALIZED_BYTES + 1]);

        CasperService casper = new CasperService();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        assertFalse(casper.processVote(vote, store),
                "processVote must reject an oversized vote before persisting or weighting it");
    }

    @Test
    void proposerEmbeddingDropsAnOversizedVoteButKeepsAnHonestOne() throws Exception {
        TestParams params = new TestParams();
        long spe = params.getSlotsPerEpoch();
        PQKey honestKey = PQKey.createNewMLDSA();
        AttestationData honest = signedVote(params, honestKey,
                AttestationData.assignedSlot(honestKey.getPubKey(), 0L, spe), 0L);

        PQKey paddedKey = PQKey.createNewMLDSA();
        AttestationData padded = signedVote(params, paddedKey,
                AttestationData.assignedSlot(paddedKey.getPubKey(), 0L, spe), 0L);
        padded.setRandaoCommitment(new byte[AttestationData.MAX_RANDAO_FIELD_BYTES + 1]);

        List<AttestationData> embedded = CasperService.embeddableAttestations(
                List.of(padded, honest), spe, -1L, -1L, null, params);
        assertEquals(1, embedded.size(),
                "the proposer must drop the oversized vote and keep the honest vote");
        assertEquals(honest.getMessageHash(), embedded.get(0).getMessageHash());
    }

    @Test
    void embeddedAttestationVerifierRejectsAnOversizedVote() throws Exception {
        NetworkParameters params = new TestParams();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);
        Sha256Hash prev = Sha256Hash.of("reward-parent".getBytes());
        Block beacon = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(prev, new HashSet<>(), 5L).toByteArray());
        beacon.addTransaction(reward);

        PQKey key = PQKey.createNewMLDSA();
        AttestationData vote = signedVote((TestParams) params, key, 1L, 0L);
        vote.setSignature(new byte[AttestationData.MAX_SERIALIZED_BYTES + 1]);

        SlotData sd = new SlotData(1L, 0L, 0L, prev);
        sd.setAttestations(new ArrayList<>(List.of(vote)));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(prev)).thenReturn(null);
        Method verify = ServiceBaseCheck.class.getDeclaredMethod("verifyEmbeddedAttestations",
                Block.class, SlotData.class, BlockStoreInterface.class);
        verify.setAccessible(true);
        assertFalse((Boolean) verify.invoke(check, beacon, sd, store),
                "the embedded-attestation verifier must reject an oversized vote");
    }

    @Test
    void honestSignedVoteStillPassesTheBaselineBound() throws Exception {
        TestParams params = new TestParams();
        AttestationData vote = signedVote(params, PQKey.createNewMLDSA(), 1L, 0L);
        assertTrue(vote.withinByteBounds(), "a real ML-DSA-87 vote must fit the baseline bound");
    }

    private static AttestationData signedVote(TestParams params, PQKey key, long slot, long targetEpoch) {
        AttestationData att = new AttestationData();
        att.setSlot(slot);
        att.setEpoch(params.getEpochForSlot(slot));
        att.setSourceEpoch(0L);
        att.setTargetEpoch(targetEpoch);
        att.setBeaconBlockHash(Sha256Hash.of("head".getBytes()));
        att.setSourceCheckpoint(Sha256Hash.ZERO_HASH);
        att.setTargetCheckpoint(Sha256Hash.ZERO_HASH);
        att.setValidatorPubkey(key.getPublicKeyBytes());
        att.setRandaoCommitment(new byte[32]);
        att.setRandaoReveal(new byte[32]);
        att.setSignature(key.sign(att.signingHash(params)).serialize());
        return att;
    }
}
