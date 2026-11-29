package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

/**
 * C8 (plan/l0-consensus-redesign.md §5): the epoch whose attesters are rewarded
 * must be the CHAIN epoch an {@code AttestationData} carries, not the beacon's
 * wall-clock slot epoch.
 *
 * <p>With wall-clock slots the two domains differ by orders of magnitude, so the
 * voter intersection was always empty and the epoch fee pool was silently
 * burned.
 */
public class RewardVoterEpochTest {

    private static final long SLOTS_PER_EPOCH = 32L;

    @Test
    public void chainDomainUsesTheParentChainlength() {
        // A beacon whose slot epoch is 10,000 but whose parent sits at
        // chainlength 3 * 32 (chain epoch 3): the rewarded epoch is 1.
        long slot = 10_000L * SLOTS_PER_EPOCH + 1;
        long parentChainlength = 3L * SLOTS_PER_EPOCH;

        assertEquals(1L, SlotService.rewardVoterEpoch(slot, parentChainlength, SLOTS_PER_EPOCH, true),
                "the rewarded epoch must be chain epoch two back, not slot epoch two back");
    }

    @Test
    public void legacyDomainUsesTheSlotEpoch() {
        long slot = 10_000L * SLOTS_PER_EPOCH + 1;

        assertEquals(9_998L, SlotService.rewardVoterEpoch(slot, 3L * SLOTS_PER_EPOCH, SLOTS_PER_EPOCH, false),
                "legacy behaviour: slot epoch two back");
    }

    /**
     * The regression in one assertion: with wall-clock slots the legacy value
     * cannot match any attestation's target epoch, which is why the pool was
     * always empty.
     */
    @Test
    public void theTwoDomainsCannotAgreeForWallClockSlots() {
        long slot = 10_000L * SLOTS_PER_EPOCH + 1;
        long parentChainlength = 3L * SLOTS_PER_EPOCH;
        long chainEpoch = parentChainlength / SLOTS_PER_EPOCH;

        assertNotEquals(SlotService.rewardVoterEpoch(slot, parentChainlength, SLOTS_PER_EPOCH, false),
                chainEpoch - 2,
                "slot-epoch and chain-epoch rewards must not be treated as the same epoch");
        assertEquals(chainEpoch - 2,
                SlotService.rewardVoterEpoch(slot, parentChainlength, SLOTS_PER_EPOCH, true));
    }

    @Test
    public void degenerateConfigFallsBackToNoEpoch() {
        assertEquals(-2L, SlotService.rewardVoterEpoch(0L, 0L, 0L, true));
    }
}
