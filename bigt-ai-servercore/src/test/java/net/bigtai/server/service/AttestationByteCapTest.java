package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;

/**
 * 2026-12-22 review item 8: the embedded-attestation count must keep the
 * beacon's SlotData transaction under the 1 MiB consensus transaction cap.
 */
class AttestationByteCapTest {

    @Test
    void aLargeVoteSetIsCappedBelowTheTransactionLimit() {
        List<AttestationData> votes = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            AttestationData a = new AttestationData();
            a.setSlot(i);
            a.setEpoch(0);
            a.setSourceEpoch(0);
            a.setTargetEpoch(1);
            a.setBeaconBlockHash(Sha256Hash.of(("b" + i).getBytes()));
            a.setValidatorPubkey(new byte[] { (byte) (i >> 8), (byte) i, 1 });
            votes.add(a);
        }
        List<AttestationData> capped = CasperService.capAttestations(votes);
        assertTrue(capped.size() <= CasperService.MAX_ATTESTATIONS_PER_BEACON);
        assertTrue(capped.size() * 4_800L < 1024L * 1024L,
                "the capped vote set must fit the 1 MiB transaction cap");
    }
}
