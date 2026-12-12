package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.StakeRecord;

/**
 * 2026-12-21 review item 16: the SOCIAL single proposer was always index 0, so
 * that validator being offline halted the chain (and a staker could grind a
 * lower key to take the sole slot). The proposer rotates deterministically.
 */
class SingleProposerRotationTest {

    private final List<StakeRecord> validators = List.of(
            new StakeRecord(new byte[] { 1 }, BigInteger.TEN, null),
            new StakeRecord(new byte[] { 2 }, BigInteger.TEN, null),
            new StakeRecord(new byte[] { 3 }, BigInteger.TEN, null));

    @AfterEach
    void reset() {
        SlotService.setSingleProposer(false);
        SlotService.setSingleProposerRotationSlots(0);
    }

    @Test
    void theSoleProposerRotatesEveryWindow() {
        SlotService.setSingleProposer(true);
        SlotService.setSingleProposerRotationSlots(8);

        assertEquals(0, SlotService.selectProposerForSlot(0, validators, null));
        assertEquals(0, SlotService.selectProposerForSlot(7, validators, null));
        assertEquals(1, SlotService.selectProposerForSlot(8, validators, null));
        assertEquals(2, SlotService.selectProposerForSlot(16, validators, null));
        assertEquals(0, SlotService.selectProposerForSlot(24, validators, null));
    }

    @Test
    void zeroRotationKeepsTheLegacySingleProposer() {
        SlotService.setSingleProposer(true);
        SlotService.setSingleProposerRotationSlots(0);
        for (long slot = 0; slot < 40; slot++) {
            assertEquals(0, SlotService.selectProposerForSlot(slot, validators, null));
        }
    }
}
