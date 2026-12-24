package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;

/**
 * 2026-12-23 review item 2: the consensus byte bounds on an embedded vote.
 * A padded RANDAO field or a whole attestation over {@link
 * AttestationData#MAX_SERIALIZED_BYTES} must be rejected before it can be
 * embedded; otherwise one vote makes every honest beacon exceed the 1 MiB
 * transaction cap.
 */
class AttestationByteBoundsTest {

    @Test
    void aNormalAttestationIsWithinBounds() {
        AttestationData att = attestation(new byte[32], new byte[32], new byte[4_627]);
        assertTrue(att.withinByteBounds());
    }

    @Test
    void anOversizedRandaoFieldIsRejected() {
        AttestationData att = attestation(new byte[AttestationData.MAX_RANDAO_FIELD_BYTES + 1],
                new byte[32], new byte[4_627]);
        assertFalse(att.withinByteBounds(),
                "a commitment over the fixed field bound must be rejected");

        AttestationData reveal = attestation(new byte[32],
                new byte[AttestationData.MAX_RANDAO_FIELD_BYTES + 1], new byte[4_627]);
        assertFalse(reveal.withinByteBounds(),
                "a reveal over the fixed field bound must be rejected");
    }

    @Test
    void anOversizedWholeAttestationIsRejected() {
        AttestationData att = attestation(new byte[32], new byte[32],
                new byte[AttestationData.MAX_SERIALIZED_BYTES]);
        assertFalse(att.withinByteBounds(),
                "a padded signature bundle must not fit the per-attestation bound");
    }

    @Test
    void randaoFieldsAreAbsentOrExactly32Bytes() {
        assertTrue(attestation(null, null, new byte[4_627]).withinByteBounds(),
                "both RANDAO fields may be absent");
        assertTrue(attestation(new byte[32], new byte[32], new byte[4_627]).withinByteBounds(),
                "both RANDAO fields may be exactly 32 bytes");
        for (int len : new int[] { 0, 1, 31, 33 }) {
            assertFalse(attestation(new byte[len], new byte[32], new byte[4_627]).withinByteBounds(),
                    "a commitment of " + len + " bytes must be rejected");
            assertFalse(attestation(new byte[32], new byte[len], new byte[4_627]).withinByteBounds(),
                    "a reveal of " + len + " bytes must be rejected");
        }
    }

    @Test
    void bridgeCheckpointSignatureIsBoundedAndCoveredByTheVoteSignature() {
        AttestationData att = attestation(new byte[32], new byte[32], new byte[4_627]);
        att.setBridgeCheckpointSignature(
                new byte[AttestationData.MAX_BRIDGE_SIGNATURE_BYTES + 1]);
        assertFalse(att.withinByteBounds(),
                "a padded bridge sidecar signature must be rejected");

        AttestationData valid = attestation(new byte[32], new byte[32], new byte[4_627]);
        valid.setBridgeCheckpointSignature(new byte[4_627]);
        assertTrue(valid.withinByteBounds(),
                "a real bridge sidecar signature must fit the bound");

        byte[] first = valid.getMessageHash().getBytes();
        valid.setBridgeCheckpointSignature(new byte[4_627 - 1]);
        byte[] second = valid.getMessageHash().getBytes();
        assertFalse(java.util.Arrays.equals(first, second),
                "the vote message hash must commit the bridge sidecar signature");
    }

    private AttestationData attestation(byte[] commitment, byte[] reveal, byte[] signature) {
        TestParams params = new TestParams();
        AttestationData att = new AttestationData();
        att.setSlot(1L);
        att.setEpoch(params.getEpochForSlot(1L));
        att.setSourceEpoch(0L);
        att.setTargetEpoch(0L);
        att.setBeaconBlockHash(Sha256Hash.of("head".getBytes()));
        att.setSourceCheckpoint(Sha256Hash.ZERO_HASH);
        att.setTargetCheckpoint(Sha256Hash.ZERO_HASH);
        att.setValidatorPubkey(new byte[2_592]);
        att.setRandaoCommitment(commitment);
        att.setRandaoReveal(reveal);
        att.setSignature(signature);
        return att;
    }
}
