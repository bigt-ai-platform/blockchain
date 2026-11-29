package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;

/**
 * C5: one offence has ONE identity.
 *
 * <p>
 * The defect this pins is "first received wins": two competing SLASHING blocks
 * for the same equivocation minted under different keys on different nodes, so
 * the UTXO sets split. The identity must be a pure function of the evidence —
 * independent of which container carried it, and of the order the two signed
 * members were written in — while still binding the reporter (a container must
 * not be able to re-point the payout of an existing offence).
 */
public class SlashingEvidenceIdentityTest {

    private static AttestationData attestation(long slot, long epoch, String headHex, String sigSeed) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(epoch);
        a.setSourceEpoch(epoch - 1);
        a.setTargetEpoch(epoch);
        a.setBeaconBlockHash(Sha256Hash.of(headHex.getBytes()));
        a.setSourceCheckpoint(Sha256Hash.of(("source" + headHex).getBytes()));
        a.setTargetCheckpoint(Sha256Hash.of(("target" + headHex).getBytes()));
        a.setValidatorPubkey(new byte[] { 1, 2, 3 });
        a.setSignature(Sha256Hash.of(sigSeed.getBytes()).getBytes());
        return a;
    }

    @Test
    public void identityIsIndependentOfTheOrderThePairWasWrittenIn() {
        AttestationData a = attestation(7, 3, "head-a", "sig-a");
        AttestationData b = attestation(7, 3, "head-b", "sig-b");
        Sha256Hash ab = StakeService.evidenceHash(a, b, "reporter-1");
        Sha256Hash ba = StakeService.evidenceHash(b, a, "reporter-1");
        assertNotNull(ab);
        assertEquals(ab, ba, "two containers that swap the pair must name the same offence");
    }

    @Test
    public void identityBindsTheReporterSoAContainerCannotRepointThePayout() {
        AttestationData a = attestation(7, 3, "head-a", "sig-a");
        AttestationData b = attestation(7, 3, "head-b", "sig-b");
        assertNotEquals(StakeService.evidenceHash(a, b, "reporter-1"),
                StakeService.evidenceHash(a, b, "reporter-2"));
    }

    @Test
    public void identityChangesWithTheSignedContentOrSignature() {
        AttestationData a = attestation(7, 3, "head-a", "sig-a");
        AttestationData b = attestation(7, 3, "head-b", "sig-b");
        Sha256Hash base = StakeService.evidenceHash(a, b, null);

        AttestationData otherHead = attestation(7, 3, "head-c", "sig-b");
        assertNotEquals(base, StakeService.evidenceHash(a, otherHead, null),
                "a different attestation is a different piece of evidence");

        AttestationData otherSignature = attestation(7, 3, "head-b", "sig-c");
        assertNotEquals(base, StakeService.evidenceHash(a, otherSignature, null),
                "the signature is part of the identity, not just the message");
    }

    @Test
    public void proposalEquivocationUsesTheSameOrderIndependentRule() {
        SlotData s1 = new SlotData(11, 4, 0, Sha256Hash.of("parent".getBytes()));
        s1.setFeePool(1);
        s1.setProposerSignature(Sha256Hash.of("psig-1".getBytes()).getBytes());
        SlotData s2 = new SlotData(11, 4, 0, Sha256Hash.of("parent".getBytes()));
        s2.setFeePool(2);
        s2.setProposerSignature(Sha256Hash.of("psig-2".getBytes()).getBytes());

        assertEquals(StakeService.evidenceHash(s1, s2, "rep"),
                StakeService.evidenceHash(s2, s1, "rep"));
        assertNotEquals(StakeService.evidenceHash(s1, s2, "rep"),
                StakeService.evidenceHash(s1, s2, "other-rep"));
    }
}
