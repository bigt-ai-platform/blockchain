package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;

/**
 * H8 (2026-12-03 review): after a reorg demotes the justified checkpoint, an
 * honest validator's next vote may carry a LOWER source epoch as long as the
 * target strictly advances. Refusing that vote made the validator abstain
 * forever while the inactivity leak kept burning its bond.
 *
 * <p>Same-target and same-slot conflicts must still be refused.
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
    void aLowerSourceIsAllowedWhenTheTargetStrictlyAdvances() {
        AttestationData previous = vote(11, 10, 11, "source-10", "target-11", "head-11");
        AttestationData next = vote(12, 8, 12, "source-8", "target-12", "head-12");
        assertFalse(ValidatorDutyService.guardWouldRefuse(previous, next),
                "H8: 8->12 must be signable after the justified checkpoint was demoted to 8");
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
