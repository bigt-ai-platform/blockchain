package net.bigtangle.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtangle.params.MainNetParams;

public class AttestationAuthTest {

    private static MainNetParams params(long mldsaSlot) {
        return new MainNetParams() {
            @Override
            public long mldsaAttestationSlot() {
                return mldsaSlot;
            }

            @Override
            public long attestationBlsBindingSlot() {
                return 0L;
            }
        };
    }

    private static AttestationData attestation(long slot, PQKey validator) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(slot / 8);
        a.setSourceEpoch(slot / 8 - 2);
        a.setTargetEpoch(slot / 8 - 1);
        a.setBeaconBlockHash(Sha256Hash.of(new byte[] { 1 }));
        a.setSourceCheckpoint(Sha256Hash.of(new byte[] { 2 }));
        a.setTargetCheckpoint(Sha256Hash.of(new byte[] { 3 }));
        a.setValidatorPubkey(validator.getPubKey());
        return a;
    }

    @Test
    public void mldsaAttestationSignedByValidatorVerifies() {
        PQKey v = PQKey.createNew();
        AttestationData a = attestation(1000, v);
        a.setSignature(v.sign(a.getMessageHash()).serialize());
        assertTrue(a.authentic(params(0)));
    }

    @Test
    public void mldsaAttestationSignedByOtherKeyIsRejected() {
        PQKey v = PQKey.createNew();
        AttestationData a = attestation(1000, v);
        a.setSignature(PQKey.createNew().sign(a.getMessageHash()).serialize());
        assertFalse(a.authentic(params(0)));
    }

    @Test
    public void tamperedMldsaAttestationIsRejected() {
        PQKey v = PQKey.createNew();
        AttestationData a = attestation(1000, v);
        a.setSignature(v.sign(a.getMessageHash()).serialize());
        a.setTargetEpoch(a.getTargetEpoch() + 1);
        assertFalse(a.authentic(params(0)));
    }

    @Test
    public void schemeMustMatchSlot() {
        PQKey v = PQKey.createNew();
        AttestationData a = attestation(1000, v);
        a.setSignature(v.sign(a.getMessageHash()).serialize());
        // Before the ML-DSA slot an attestation without a BLS key is not acceptable.
        assertFalse(a.authentic(params(1001)));
        AttestationData withBls = attestation(1000, v);
        withBls.setBlsPubkey(new byte[48]);
        withBls.setSignature(v.sign(withBls.getMessageHash()).serialize());
        assertFalse(withBls.authentic(params(0)));
    }

    @Test
    public void unregisteredBlsKeyIsRejected() {
        PQKey v = PQKey.createNew();
        AttestationData a = attestation(1000, v);
        a.setBlsPubkey(new byte[48]);
        a.setSignature(new byte[96]);
        // BLS era, binding on from slot 0: the key is not the validator's registered one.
        assertFalse(a.authentic(params(Long.MAX_VALUE)));
    }

    @Test
    public void perEpochVoteOnlyAtAssignedSlot() {
        PQKey v = PQKey.createNew();
        MainNetParams p = new MainNetParams() {
            @Override
            public long mldsaAttestationSlot() {
                return 0L;
            }

            @Override
            public long epochAttestationSlot() {
                return 0L;
            }
        };
        long spe = p.getSlotsPerEpoch();
        long epoch = 125;
        long assigned = AttestationData.assignedSlot(v.getPubKey(), epoch, spe);
        assertTrue(assigned >= epoch * spe && assigned < (epoch + 1) * spe);
        for (long s = epoch * spe; s < (epoch + 1) * spe; s++) {
            AttestationData a = attestation(s, v);
            a.setSignature(v.sign(a.getMessageHash()).serialize());
            assertEquals(s == assigned, a.authentic(p), "slot " + s);
        }
    }
}
