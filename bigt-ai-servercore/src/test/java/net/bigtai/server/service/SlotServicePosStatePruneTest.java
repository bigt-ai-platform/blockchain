package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Guards the two pos_state prune-floor scales. {@code ckpt_}/{@code cl_} keys
 * live on the chain (finality) epoch scale (~11k) while {@code validators_}/
 * {@code usedslot_}/{@code slotsight_}/
 * {@code beacon_} live on the WALL-CLOCK epoch/slot scale (~2.7M/21.5M).
 * Comparing the latter against the chain-epoch floor never matched, so those
 * tables grew without bound {@code posvalidators} in particular.
 */
public class SlotServicePosStatePruneTest {

    private static final long SLOTS_PER_EPOCH = 8L;                       // mainnet
    private static final long WALL_SLOT = 21_582_089L;                    // getCurrentSlot()
    private static final long WALL_EPOCH = WALL_SLOT / SLOTS_PER_EPOCH;   // getCurrentEpoch() = 2_697_761
    private static final long CHAIN_EPOCH = 11_091L;                      // finalized epoch on a live L0

    @Test
    public void floorIsRelativeAndClamped() {
        assertEquals(WALL_EPOCH - 10, SlotService.pruneFloor(WALL_EPOCH, 10));
        assertEquals(0L, SlotService.pruneFloor(5L, 10L)); // fresh chain never underflows
        assertEquals(5L, SlotService.pruneFloor(5L, -1L)); // negative lookback ignored
    }

    @Test
    public void wallClockEpochKeysArePrunedAgainstTheWallFloorNotTheChainFloor() {
        long wallFloor = SlotService.pruneFloor(WALL_EPOCH, 10);
        long staleValidators = WALL_EPOCH - 1_000; // e.g. validators_<old wall-clock epoch>
        // the fixed floor reaches wall-clock-epoch keys and prunes the stale one...
        assertTrue(staleValidators < wallFloor, "stale wall-clock epoch must fall below the wall floor");
        // ...while the chain-epoch floor (~11k) sits ~250x below every wall-clock key, so the
        // old code's `2696761 < 11090` was never true and the key was never pruned.
        assertTrue(staleValidators > CHAIN_EPOCH, "chain-epoch floor can never reach a wall-clock key");
    }

    /**
     * Second-review item 4: boundary snapshots are
     * {@code validators_<epoch>_<beacon>} (and {@code ..._chain}), so the old
     * whole-suffix parse never pruned them. The epoch is the leading digits.
     */
    @Test
    public void boundaryAndLeakKeysExposeTheirLeadingEpoch() {
        assertEquals(123L, SlotService.epochFromKey("validators_", "validators_123_abc"));
        assertEquals(123L, SlotService.epochFromKey("validators_", "validators_123_abc_chain"));
        assertEquals(45L, SlotService.epochFromKey("ckpt_", "ckpt_45"));
        assertEquals(7L, SlotService.epochFromKey("applied_epoch_", "applied_epoch_7"));
        assertEquals(9L, SlotService.epochFromKey("delta_", "delta_9_pubkey"));
        assertEquals(null, SlotService.epochFromKey("validators_", "validators__abc"));
        assertEquals(null, SlotService.epochFromKey("validators_", "other_1"));
    }

    @Test
    public void wallClockSlotKeysMapToTheWallEpochFloor() {
        long wallFloor = SlotService.pruneFloor(WALL_EPOCH, 10);
        long staleSlot = 21_463_162L; // oldest slotmap/beacon_ key in the live DB
        long recentSlot = WALL_SLOT;
        assertTrue(staleSlot / SLOTS_PER_EPOCH < wallFloor, "stale slot maps below the wall floor");
        assertTrue(recentSlot / SLOTS_PER_EPOCH >= wallFloor, "a recent slot stays");
    }
}
