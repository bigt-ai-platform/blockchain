package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.AttestationData;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.ValidatorPubkeyIndex;
import net.bigtangle.params.MainNetParams;

/** A BLS attestation must carry the BLS key the named validator registered. */
public class AttestationBlsBindingTest {

    private final MainNetParams params = new MainNetParams() {
        @Override
        public long attestationBlsBindingSlot() {
            return 0L;
        }
    };

    private static AttestationData vote(PQKey validator, byte[] blsPubkey) {
        AttestationData a = new AttestationData();
        a.setSlot(1000);
        a.setEpoch(125);
        a.setSourceEpoch(123);
        a.setTargetEpoch(124);
        a.setBeaconBlockHash(Sha256Hash.of(new byte[] { 1 }));
        a.setSourceCheckpoint(Sha256Hash.of(new byte[] { 2 }));
        a.setTargetCheckpoint(Sha256Hash.of(new byte[] { 3 }));
        a.setValidatorPubkey(validator.getPubKey());
        a.setBlsPubkey(blsPubkey);
        return a;
    }

    @Test
    public void honestBlsVoteIsAccepted() {
        PQKey victim = PQKey.createNew();
        ValidatorPubkeyIndex.registerBls(victim.getPubKey(), RandaoService.blsPubkey(victim));
        AttestationData a = vote(victim, RandaoService.blsPubkey(victim));
        a.setSignature(RandaoService.blsSign(victim, a.getMessageHash().getBytes()));
        assertTrue(a.authentic(params));
    }

    @Test
    public void voteForgedWithAttackersBlsKeyIsRejected() {
        PQKey victim = PQKey.createNew();
        PQKey attacker = PQKey.createNew();
        ValidatorPubkeyIndex.registerBls(victim.getPubKey(), RandaoService.blsPubkey(victim));
        AttestationData forged = vote(victim, RandaoService.blsPubkey(attacker));
        forged.setSignature(RandaoService.blsSign(attacker, forged.getMessageHash().getBytes()));
        // The signature itself is valid for the attacker's key; only the binding rejects it.
        assertTrue(forged.verifySignature());
        assertFalse(forged.authentic(params));
    }
}
