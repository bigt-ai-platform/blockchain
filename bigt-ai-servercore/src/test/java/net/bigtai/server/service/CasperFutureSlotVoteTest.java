package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;

/**
 * M3 (2026-12-03 review): a vote's slot is bounded by the wall clock. Without
 * the bound a far-future vote pins LMD-GHOST to an unreachable head and, as the
 * validator's latest slot, clears the slashing history window.
 *
 * <p>The fixture passes a null store on purpose: the rejection must happen
 * before any store/stake lookup.
 */
class CasperFutureSlotVoteTest {

    @Test
    void aFarFutureVoteIsDroppedBeforeAnyStoreRead() {
        CasperService casper = new CasperService();
        AttestationData att = new AttestationData();
        att.setSlot(Long.MAX_VALUE - 1);
        att.setEpoch(SlotService.slotAt(System.currentTimeMillis()));
        att.setSourceEpoch(0);
        att.setTargetEpoch(0);
        att.setBeaconBlockHash(Sha256Hash.of("future".getBytes()));
        att.setValidatorPubkey(new byte[] { 1, 1, 1 });

        try {
            assertFalse(casper.processVote(att, null),
                    "M3: a far-future slot must be rejected before touching the store");
        } catch (Exception e) {
            throw new AssertionError("the rejection must happen before any store read", e);
        }
    }
}
