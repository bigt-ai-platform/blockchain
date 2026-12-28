package net.bigtai.state;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SnapshotSelectorTest {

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
}
