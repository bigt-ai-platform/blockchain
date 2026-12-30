package net.bigtai.state;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

class SnapshotSelectorTest {

    private static byte[] fill(int value) {
        byte[] out = new byte[32];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static SnapshotSelector.Anchor anchor(int fill, long cl, long epoch) {
        return new SnapshotSelector.Anchor(fill(fill), cl, cl, epoch);
    }

    @Test
    void nonBoundaryBeaconsMustCarryZeroCommitment() {
        assertTrue(SnapshotSelector.beaconCommitmentAllowed(9L, 8L, false));
        assertFalse(SnapshotSelector.beaconCommitmentAllowed(9L, 8L, true),
                "a non-epoch-start beacon must reject a non-zero snapshotCommitment");
    }

    @Test
    void boundaryBeaconsMayCarryCommitment() {
        assertTrue(SnapshotSelector.beaconCommitmentAllowed(8L, 8L, false));
        assertTrue(SnapshotSelector.beaconCommitmentAllowed(8L, 8L, true),
                "an epoch-start beacon may carry a non-zero snapshotCommitment");
    }

    @Test
    void missingRetainedSlotDefers() {
        assertThrows(SnapshotSelector.DeferredSelectionException.class,
                () -> SnapshotSelector.beaconCommitmentAllowed(-1L, 8L, true));
        assertThrows(SnapshotSelector.DeferredSelectionException.class,
                () -> SnapshotSelector.beaconCommitmentAllowed(-1L, 8L, false));
    }

    @Test
    void selectPassesTheBeaconChainEpochAsTheExclusiveCap() {
        // Beacon at chainlength 24 (epoch 3, exact boundary) must select the
        // latest finalized checkpoint with epoch <= 2; the exclusive cap is the
        // beacon's own chain epoch, matching
        // SnapshotCommitmentService.defaultSelector's inclusive epoch - 1.
        long[] observedCap = new long[] { -1L };
        SnapshotSelector.AncestryFinality finality = (hash, cl, slots, maxExclusiveEpoch) -> {
            observedCap[0] = maxExclusiveEpoch;
            return anchor(9, 16L, 2L);
        };
        SnapshotSelector.Selection selection = SnapshotSelector.select(fill(5), 24L, 24L, 8L,
                finality);
        assertNotNull(selection);
        assertEquals(3L, observedCap[0],
                "the exclusive cap must be the beacon epoch so epoch - 1 is selectable");
        assertEquals(2L, selection.epoch());
        assertEquals(16L, selection.chainlength());
        assertArrayEquals(fill(5), selection.witness().hash());
        assertEquals(24L, selection.witness().chainlength());
    }

    @Test
    void selectFindsTheLatestFinalizedEpochForOffBoundaryChainlengths() {
        long slots = 8L;
        for (long cl : new long[] { 23L, 24L, 25L, 31L, 32L, 39L }) {
            long epoch = cl / slots;
            long highestFinalized = epoch - 1L;
            long[] observedCap = new long[] { -1L };
            SnapshotSelector.AncestryFinality finality = (hash, beaconCl, spe, maxExclusive) -> {
                observedCap[0] = maxExclusive;
                // Report the finalized anchor at epoch - 1 (the latest epoch the
                // selector is allowed to use).
                return new SnapshotSelector.Anchor(fill(7), highestFinalized * spe,
                        highestFinalized * spe, maxExclusive - 1L);
            };
            // The beacon sits at an epoch-start slot; its reward chainlength
            // may sit anywhere inside that epoch's range.
            SnapshotSelector.Selection selection = SnapshotSelector.select(fill(6), cl,
                    epoch * slots, slots, finality);
            assertNotNull(selection, "chainlength " + cl + " must select epoch - 1");
            assertEquals(epoch, observedCap[0], "cap for chainlength " + cl);
            assertEquals(highestFinalized, selection.epoch(),
                    "chainlength " + cl + " must select the latest finalized epoch");
        }
    }

    @Test
    void selectReturnsNullBeforeTheFirstFinalizedEpoch() {
        SnapshotSelector.AncestryFinality finality = (hash, cl, slots, maxExclusiveEpoch) ->
                null;
        assertNull(SnapshotSelector.select(fill(1), 8L, 8L, 8L, finality));
        assertNull(SnapshotSelector.select(fill(1), 0L, 0L, 8L, finality),
                "epoch 0 is the shared floor, not a finalized checkpoint");
    }

    @Test
    void selectRejectsAnAnchorAtOrAboveTheBeaconEpoch() {
        SnapshotSelector.AncestryFinality finality = (hash, cl, slots, maxExclusiveEpoch) ->
                anchor(9, 24L, 3L);
        assertThrows(SnapshotSelector.DeferredSelectionException.class,
                () -> SnapshotSelector.select(fill(5), 24L, 24L, 8L, finality));
    }

    @Test
    void selectDefersWithoutABeaconAncestryAnchor() {
        SnapshotSelector.AncestryFinality finality = (hash, cl, slots, maxExclusiveEpoch) ->
                anchor(9, 16L, 2L);
        assertThrows(SnapshotSelector.DeferredSelectionException.class,
                () -> SnapshotSelector.select(null, 24L, 24L, 8L, finality));
    }
}
