package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;

/**
 * C4 (2026-12-06 review): the H8 "lower source with a higher target" allowance
 * is one half of a surround pair and is now REFUSED. The signer derives its
 * source from the target's ancestry, so it never needs to regress the source.
 *
 * <p>Same-target, same-source and same-slot conflicts are still refused.
 */
class ValidatorDutyGuardRegressionTest {

    private static AttestationData vote(long slot, long sourceEpoch, long targetEpoch,
            String source, String target, String head) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(Sha256Hash.of(source.getBytes()));
        a.setTargetCheckpoint(Sha256Hash.of(target.getBytes()));
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes()));
        a.setValidatorPubkey(new byte[] { 9, 9, 9 });
        a.setSignature(Sha256Hash.of(("sig-" + slot + head).getBytes()).getBytes());
        return a;
    }

    @Test
    void aLowerSourceWithAHigherTargetIsRefusedAsASurround() {
        AttestationData previous = vote(11, 10, 11, "source-10", "target-11", "head-11");
        AttestationData next = vote(12, 8, 12, "source-8", "target-12", "head-12");
        assertTrue(ValidatorDutyService.guardWouldRefuse(previous, next),
                "C4: 8->12 surrounds 10->11 and must never be signed");
    }

    @Test
    void aSameTargetConflictIsStillRefused() {
        AttestationData previous = vote(11, 10, 11, "source-10", "target-11", "head-11");
        AttestationData conflict = vote(11, 10, 11, "source-10", "target-OTHER", "head-11");
        assertTrue(ValidatorDutyService.guardWouldRefuse(previous, conflict),
                "a different target checkpoint in the same target epoch is equivocation");
    }

    @Test
    void aSourceRegressionWithoutATargetAdvanceIsStillRefused() {
        AttestationData previous = vote(11, 10, 11, "source-10", "target-11", "head-11");
        AttestationData regress = vote(11, 9, 11, "source-9", "target-11", "head-11");
        assertTrue(ValidatorDutyService.guardWouldRefuse(previous, regress),
                "without a target advance, lowering the source still re-votes history");
    }

    @Test
    void aSameSlotDifferentMessageIsStillRefused() {
        AttestationData previous = vote(11, 10, 11, "source-10", "target-11", "head-A");
        AttestationData equivocation = vote(11, 10, 11, "source-10", "target-11", "head-B");
        assertTrue(ValidatorDutyService.guardWouldRefuse(previous, equivocation),
                "two different messages for one slot are slashable");
    }
}
