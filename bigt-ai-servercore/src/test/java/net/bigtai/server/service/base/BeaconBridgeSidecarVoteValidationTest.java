package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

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
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.CasperService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H1 (latest review): a vote carrying the bridge checkpoint sidecar signature
 * must still validate as a beacon attestation after the compact SlotData
 * encoding round-trips. Dropping the sidecar changed the signed message hash
 * and rejected every honest beacon.
 */
class BeaconBridgeSidecarVoteValidationTest {

    @Test
    void aDecodedVoteWithABridgeSidecarPassesBeaconAttestationValidation() throws Exception {
        ServiceBaseCheck.clearVerificationCaches();
        TestParams params = new TestParams();
        PQKey voter = PQKey.createNewMLDSA();
        ValidatorPubkeyIndex.register(voter.getPubKey());
        long targetEpoch = 10L;
        long slot = AttestationData.assignedSlot(voter.getPubKey(), targetEpoch,
                params.getSlotsPerEpoch());

        AttestationData vote = new AttestationData();
        vote.setSlot(slot);
        vote.setEpoch(targetEpoch);
        vote.setSourceEpoch(targetEpoch - 1);
        vote.setTargetEpoch(targetEpoch);
        vote.setSourceCheckpoint(Sha256Hash.of("sidecar-source".getBytes()));
        vote.setTargetCheckpoint(Sha256Hash.of("sidecar-target".getBytes()));
        vote.setBeaconBlockHash(Sha256Hash.of("sidecar-beacon".getBytes()));
        vote.setValidatorPubkey(voter.getPubKey());
        vote.setBridgeCheckpointSignature(
                voter.sign(Sha256Hash.of("bridge-checkpoint-digest".getBytes())).serialize());
        AttestationSigner.sign(vote, voter, params);
        assertTrue(vote.authentic(params), "the signed fixture vote must be authentic");

        Sha256Hash prev = Sha256Hash.of("sidecar-parent".getBytes());
        SlotData sd = new SlotData(slot + 1, targetEpoch + 1, 0L, prev);
        sd.setAttestations(new ArrayList<>(List.of(vote)));
        byte[] encoded = SlotDataCodec.encodeCompact(sd);
        SlotData decoded = SlotDataCodec.decodeCompact(encoded);
        AttestationData decodedVote = decoded.getAttestations().get(0);
        assertEquals(vote.getMessageHash(), decodedVote.getMessageHash(),
                "the compact round-trip must preserve the signed message hash");
        assertTrue(decodedVote.authentic(params),
                "the decoded vote must remain authentic");
        decoded.setAttestationRoot(CasperService.computeAttestationRoot(
                decoded.getAttestations()));

        Block block = Block.setBlock7(params, prev, prev,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(prev, new HashSet<>(), 100L).toByteArray());
        block.addTransaction(reward);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                null, null);
        Method verify = ServiceBaseCheck.class.getDeclaredMethod("verifyEmbeddedAttestations",
                Block.class, SlotData.class, BlockStoreInterface.class);
        verify.setAccessible(true);
        assertTrue((Boolean) verify.invoke(check, block, decoded, store),
                "a decoded attestation with a bridge sidecar must pass beacon validation");

        // Control: stripping the sidecar from the decoded vote changes its signed
        // message hash and must make the beacon attestation invalid.
        decodedVote.setBridgeCheckpointSignature(null);
        assertFalse((Boolean) verify.invoke(check, block, decoded, store),
                "a stripped sidecar must invalidate the embedded attestation");
        ServiceBaseCheck.clearVerificationCaches();
    }
}
