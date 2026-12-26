package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * H1 votes (2026-12-25 review): on a light-client chain a vote may count toward
 * finality only when its bridge checkpoint sidecar verifies over the canonical
 * source-to-target digest. Missing, invalid and temporarily unverifiable
 * sidecars are excluded; non-light-client chains keep the legacy behaviour.
 */
class CasperBridgeSidecarFinalityTest {

    @AfterEach
    void clearPolicy() {
        CasperService.useAttestationPolicy(null);
    }

    @Test
    void missingInvalidOrUnverifiableSidecarCannotCountForFinality() throws Exception {
        TestParams params = lightClientParams();
        CasperService.useAttestationPolicy(params);
        PQKey voter = PQKey.createNewMLDSA();
        long targetEpoch = 10L;
        long chainlength = targetEpoch * params.getSlotsPerEpoch();
        Sha256Hash targetCheckpoint = Sha256Hash.of("sidecar-finality-target".getBytes());
        Sha256Hash setHash = Sha256Hash.of("sidecar-finality-set".getBytes());
        Block target = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), chainlength, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        RewardInfo info = new RewardInfo(Sha256Hash.ZERO_HASH, new HashSet<>(), chainlength);
        info.setValidatorSetHash(setHash);
        reward.setData(info.toByteArray());
        target.addTransaction(reward);
        target.invalidateTransactionHashes();

        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getParams()).thenReturn(params);
        when(store.get(target.getHash())).thenReturn(target);
        when(store.getPosState(anyString(), anyString()))
                .thenAnswer(invocation -> pos.get(invocation.getArgument(0) + "\u0000"
                        + invocation.getArgument(1)));
        org.mockito.Mockito.doAnswer(invocation -> {
            pos.put(invocation.getArgument(0) + "\u0000" + invocation.getArgument(1),
                    ((byte[]) invocation.getArgument(2)).clone());
            return null;
        }).when(store).savePosState(anyString(), anyString(),
                org.mockito.ArgumentMatchers.any(byte[].class));
        when(store.getPosStateByServicePrefix(anyString(), anyString()))
                .thenAnswer(invocation -> new HashMap<String, byte[]>());
        BridgeLightClientCommitments.recordConfirmedReferences(target, java.util.List.of(),
                params, store);
        Sha256Hash root = BridgeLightClientCommitments.confirmedRootForBoundary(store,
                target.getHash(), chainlength);
        assertNotNull(root, "fixture precondition: the target boundary has a confirmed root");

        Sha256Hash sourceCheckpoint = Sha256Hash.of("sidecar-finality-source".getBytes());
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(params.getChainId(),
                targetEpoch - 1, sourceCheckpoint, targetEpoch, target.getHash(), setHash, root);
        AttestationDataFactory factory = new AttestationDataFactory();
        net.bigtai.core.AttestationData vote = factory.vote(voter, targetEpoch,
                sourceCheckpoint, target.getHash());
        assertFalse(CasperService.bridgeSidecarCountsForFinality(vote, store, params),
                "a vote with no bridge sidecar must not count on a light-client chain");

        vote.setBridgeCheckpointSignature(voter.sign(digest).serialize());
        assertTrue(CasperService.bridgeSidecarCountsForFinality(vote, store, params),
                "a valid bridge sidecar makes the vote countable");

        vote.setBridgeCheckpointSignature(voter.sign(Sha256Hash.of("wrong-digest".getBytes()))
                .serialize());
        assertFalse(CasperService.bridgeSidecarCountsForFinality(vote, store, params),
                "an invalid sidecar signature must not count");

        // F4: unreadable target data is a retryable deferral, not a permanent
        // exclusion. The same vote counts once the target becomes readable.
        net.bigtai.core.AttestationData valid = factory.vote(voter, targetEpoch,
                sourceCheckpoint, target.getHash());
        valid.setBridgeCheckpointSignature(voter.sign(digest).serialize());
        when(store.get(target.getHash())).thenReturn(null);
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> CasperService.bridgeSidecarCountsForFinality(valid, store, params),
                "a vote whose target commitments are unreadable must defer");
        when(store.get(target.getHash())).thenReturn(target);
        assertTrue(CasperService.bridgeSidecarCountsForFinality(valid, store, params),
                "once the target commitments arrive, the same vote counts");
    }

    @Test
    void aNonLightClientChainKeepsLegacySidecarOptionalBehaviour() {
        TestParams params = new TestParams();
        CasperService.useAttestationPolicy(params);
        net.bigtai.core.AttestationData vote = new AttestationDataFactory().vote(
                PQKey.createNewMLDSA(), 10L, Sha256Hash.of("src".getBytes()),
                Sha256Hash.of("target".getBytes()));
        assertTrue(CasperService.bridgeSidecarCountsForFinality(vote,
                mock(BlockStoreInterface.class), params),
                "non-light-client chains do not require the bridge sidecar");
    }

    private static TestParams lightClientParams() {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        return params;
    }

    /** Minimal vote fixture with all bridge digest fields set. */
    private static final class AttestationDataFactory {
        net.bigtai.core.AttestationData vote(PQKey voter, long targetEpoch,
                Sha256Hash sourceCheckpoint, Sha256Hash targetCheckpoint) {
            net.bigtai.core.AttestationData att = new net.bigtai.core.AttestationData();
            att.setSlot(targetEpoch * 32L);
            att.setEpoch(targetEpoch);
            att.setSourceEpoch(targetEpoch - 1);
            att.setTargetEpoch(targetEpoch);
            att.setSourceCheckpoint(sourceCheckpoint);
            att.setTargetCheckpoint(targetCheckpoint);
            att.setValidatorPubkey(voter.getPubKey());
            return att;
        }
    }
}
