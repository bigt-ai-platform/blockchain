package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Guards the attestation-prune boundary scale. The key slot is the wall-clock
 * slot; the old bound used {@code finalizedEpoch * slotsPerEpoch} (epoch scale),
 * so the range delete never matched and {@code pos_state} grew unbounded.
 */
public class SlotServiceAttestationPruneTest {

    @Test
    public void boundaryIsSlotScaleAndKeepsTheReadLookback() {
        // current wall-clock slot 21_581_590 minus the 10-epoch lookback (320 slots).
        assertEquals("att_00000000000021581270_",
                SlotService.attestationPruneBeforeKey(21_581_590L, 320L));
    }

    @Test
    public void staleKeysFallBelowTheFixedBoundButNotTheOldEpochBound() {
        String beforeKey = SlotService.attestationPruneBeforeKey(21_581_590L, 320L);
        // previous bound: finalizedEpoch (11055) * mainnet slotsPerEpoch (8) — epoch scale.
        String oldBound = "att_" + String.format("%020d", 11055L * 8L) + "_";
        // a real stale attestation key (~21.5M slot).
        String staleKey = "att_" + String.format("%020d", 21_463_340L) + "_050101010a20";

        // the fix prunes it (it is below the slot-scale bound)...
        assertTrue(staleKey.compareTo(beforeKey) < 0, "stale key must be pruned by the fixed bound");
        // ...while the old epoch-scale bound sat below every real key, so it never pruned.
        assertTrue(staleKey.compareTo(oldBound) > 0, "old bound must never have matched a real key");
    }

    @Test
    public void clampsAtZeroOnAFreshChain() {
        assertEquals("att_00000000000000000000_", SlotService.attestationPruneBeforeKey(10L, 320L));
        assertEquals("att_00000000000000000000_", SlotService.attestationPruneBeforeKey(0L, 320L));
    }
}
