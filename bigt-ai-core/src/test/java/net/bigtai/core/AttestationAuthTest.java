package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.params.MainNetParams;

public class AttestationAuthTest {

    private static final MainNetParams PARAMS = new MainNetParams();

    /** An attestation at {@code validator}'s assigned slot of epoch 125. */
    private static AttestationData attestation(PQKey validator) {
        return attestation(AttestationData.assignedSlot(validator.getPubKey(), 125, PARAMS.getSlotsPerEpoch()),
                validator);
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
        AttestationData a = attestation(v);
        a.setSignature(v.sign(a.signingHash(PARAMS)).serialize());
        assertTrue(a.authentic(PARAMS));
    }

    @Test
    public void mldsaAttestationSignedByOtherKeyIsRejected() {
        PQKey v = PQKey.createNew();
        AttestationData a = attestation(v);
        a.setSignature(PQKey.createNew().sign(a.signingHash(PARAMS)).serialize());
        assertFalse(a.authentic(PARAMS));
    }

    @Test
    public void tamperedMldsaAttestationIsRejected() {
        PQKey v = PQKey.createNew();
        AttestationData a = attestation(v);
        a.setSignature(v.sign(a.signingHash(PARAMS)).serialize());
        a.setTargetEpoch(a.getTargetEpoch() + 1);
        assertFalse(a.authentic(PARAMS));
    }

    /**
     * L0-2: a key that validates on two chains signs votes for both. Without
     * the chain in the signed hash, the other chain's vote verified here and
     * paired with a local vote as a slashable double vote.
     */
    @Test
    public void aVoteSignedForAnotherChainIsNotAuthentic() {
        MainNetParams other = new MainNetParams() {
            {
                this.chainId = "ordermatch";
            }
        };
        PQKey v = PQKey.createNew();
        AttestationData a = attestation(v);
        a.setSignature(v.sign(a.signingHash(other)).serialize());
        assertTrue(a.authentic(other), "precondition: valid on the chain it was signed for");
        assertFalse(a.authentic(PARAMS), "a vote signed for another chain must not verify here");

        AttestationData unbound = attestation(v);
        unbound.setSignature(v.sign(unbound.getMessageHash()).serialize());
        assertFalse(unbound.authentic(PARAMS), "a signature over the bare message names no chain");
    }

    @Test
    public void unsignedAttestationIsRejected() {
        PQKey v = PQKey.createNew();
        AttestationData a = attestation(v);
        assertFalse(a.authentic(PARAMS));
        a.setSignature(new byte[96]);
        assertFalse(a.authentic(PARAMS));
    }

    @Test
    public void perEpochVoteOnlyAtAssignedSlot() {
        PQKey v = PQKey.createNew();
        MainNetParams p = PARAMS;
        long spe = p.getSlotsPerEpoch();
        long epoch = 125;
        long assigned = AttestationData.assignedSlot(v.getPubKey(), epoch, spe);
        assertTrue(assigned >= epoch * spe && assigned < (epoch + 1) * spe);
        for (long s = epoch * spe; s < (epoch + 1) * spe; s++) {
            AttestationData a = attestation(s, v);
            a.setSignature(v.sign(a.signingHash(PARAMS)).serialize());
            assertEquals(s == assigned, a.authentic(p), "slot " + s);
        }
    }
}
