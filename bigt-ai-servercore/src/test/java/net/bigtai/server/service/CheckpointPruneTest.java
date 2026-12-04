package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;

/**
 * 2026-12-09 review: the in-memory checkpoint map grew with chain age even
 * though the persisted {@code ckpt_} rows were pruned. Bound it at the
 * finalized floor, keeping the genesis root.
 */
class CheckpointPruneTest {

    @Test
    void pruningDropsOldEpochsAndKeepsTheRootAndTheFloor() {
        CasperService casper = new CasperService();
        Sha256Hash hash = Sha256Hash.of("cp".getBytes());
        assertNotNull(casper.ensureCheckpoint(0L, hash));
        assertNotNull(casper.ensureCheckpoint(5L, hash));
        assertNotNull(casper.ensureCheckpoint(10L, hash));

        casper.pruneCheckpointsBelow(8L);

        assertEquals(2, casper.cachedCheckpointCount(),
                "epoch 5 is pruned; the genesis root and epochs at/above the floor are kept");
        assertNotNull(casper.ensureCheckpoint(0L, hash), "the genesis root is kept");
        assertNotNull(casper.ensureCheckpoint(10L, hash), "epochs at/above the floor are kept");
    }
}
