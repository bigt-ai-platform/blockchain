package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;

/**
 * M3 (2026-12-04 review): the "already reported" de-dupe key used to be the
 * validator alone, so one lost/failed SLASHING proposal suppressed every later
 * piece of evidence for that validator until restart. The key must identify the
 * evidence pair.
 */
class SlashingReportPerEvidenceTest {

    private static AttestationData vote(long slot, String beacon, String target) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setValidatorPubkey(new byte[] { 9, 9, 9 });
        a.setBeaconBlockHash(Sha256Hash.of(beacon.getBytes()));
        a.setTargetCheckpoint(Sha256Hash.of(target.getBytes()));
        a.setSourceCheckpoint(Sha256Hash.of(("s" + slot).getBytes()));
        a.setSourceEpoch(slot - 1);
        a.setTargetEpoch(slot);
        return a;
    }

    @Test
    void differentEvidenceForTheSameValidatorHasADifferentKey() {
        AttestationData first = vote(10, "head-a", "t10");
        AttestationData second = vote(11, "head-b", "t11");
        AttestationData third = vote(12, "head-c", "t12");
        String vkey = "validator";

        assertNotEquals(CasperService.slashingEvidenceKey(vkey, first, second),
                CasperService.slashingEvidenceKey(vkey, second, third),
                "a different evidence pair must not be suppressed by an earlier report");
    }

    @Test
    void theSameEvidencePairIsStillDedupedInEitherOrder() {
        AttestationData first = vote(10, "head-a", "t10");
        AttestationData second = vote(11, "head-b", "t11");
        String vkey = "validator";

        assertEquals(CasperService.slashingEvidenceKey(vkey, first, second),
                CasperService.slashingEvidenceKey(vkey, second, first),
                "the evidence pair is symmetric; a repeated observation must dedupe");
    }
}
