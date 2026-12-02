package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.CasperService;

/**
 * H11 commit–reveal: the commitment and reveal are carried INSIDE the signed
 * attestation, not as a side channel. The existing ML-DSA attestation signature
 * must cover both fields, and the C-9 beacon inclusion commitment (the
 * attestation root) changes with them.
 *
 * <p>Red before the fix: the two fields were nullable data with no coverage in
 * {@link AttestationData#getMessageHash()}, so mutating them did not invalidate
 * the signature.
 */
class RandaoCommitmentIsInTheSignatureTest {

    private static byte[] commitment(byte seed) {
        byte[] b = new byte[32];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) (seed + i);
        }
        return b;
    }

    private static AttestationData signedAttestation(PQKey key) {
        AttestationData a = new AttestationData();
        a.setSlot(7);
        a.setEpoch(1);
        a.setSourceEpoch(0);
        a.setTargetEpoch(1);
        a.setBeaconBlockHash(Sha256Hash.of(new byte[] { 1 }));
        a.setSourceCheckpoint(Sha256Hash.of(new byte[] { 2 }));
        a.setTargetCheckpoint(Sha256Hash.of(new byte[] { 3 }));
        a.setValidatorPubkey(key.getPubKey());
        a.setRandaoCommitment(commitment((byte) 10));
        a.setRandaoReveal(commitment((byte) 40));
        AttestationSigner.sign(a, key, TestParams.get());
        return a;
    }

    @Test
    void changingTheCommitmentChangesTheMessageHashAndBreaksTheSignature() {
        PQKey key = PQKey.createNew();
        AttestationData a = signedAttestation(key);
        assertTrue(a.verifySignature(TestParams.get()), "precondition: the honest attestation verifies");
        Sha256Hash original = a.getMessageHash();
        Sha256Hash originalRoot = CasperService.computeAttestationRoot(List.of(a));

        a.setRandaoCommitment(commitment((byte) 99));

        assertNotEquals(original, a.getMessageHash(),
                "H11: the commitment must be part of the signed message");
        assertNotEquals(originalRoot, CasperService.computeAttestationRoot(List.of(a)),
                "H11: the C-9 beacon inclusion root must commit to the new field");
        assertFalse(a.verifySignature(TestParams.get()),
                "H11: changing the commitment must invalidate the attestation signature");
    }

    @Test
    void changingTheRevealChangesTheMessageHashAndBreaksTheSignature() {
        PQKey key = PQKey.createNew();
        AttestationData a = signedAttestation(key);
        assertTrue(a.verifySignature(TestParams.get()), "precondition: the honest attestation verifies");
        Sha256Hash original = a.getMessageHash();

        a.setRandaoReveal(commitment((byte) 77));

        assertNotEquals(original, a.getMessageHash(),
                "H11: the reveal must be part of the signed message");
        assertFalse(a.verifySignature(TestParams.get()),
                "H11: changing the reveal must invalidate the attestation signature");
    }

    @Test
    void absentFieldsAreCoveredToo() {
        PQKey key = PQKey.createNew();
        AttestationData a = signedAttestation(key);
        Sha256Hash original = a.getMessageHash();

        a.setRandaoCommitment(null);
        a.setRandaoReveal(null);

        assertNotEquals(original, a.getMessageHash(),
                "H11: null vs present commit/reveal must be distinguishable");
        assertFalse(a.verifySignature(TestParams.get()),
                "H11: stripping commit/reveal must invalidate the signature");
    }
}
