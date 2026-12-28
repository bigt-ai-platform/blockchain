package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/** Phase 1 end-to-end computation wiring tests (deferral + canonical coverage). */
public class SnapshotComputationTest {

    @Test
    void defaultCoverageHasStableModuleVersions() {
        CoverageManifest coverage = SnapshotComputation.defaultCoverage();
        assertEquals(CoverageManifest.SCHEMA_VERSION, coverage.schemaVersion());
        assertEquals(1, coverage.moduleVersions().get("core"));
        assertEquals(1, coverage.moduleVersions().get("lookback"));
        assertEquals(1, coverage.moduleVersions().get("validator"));
        assertTrue(coverage.moduleVersions().containsKey("orders"));
        assertEquals(coverage.stateCoverageDigest().length, 32);
    }

    @Test
    void floorSourceMapping() {
        assertEquals(SnapshotFloor.FLOOR_SOURCE_LOCAL, SnapshotComputation.floorSource(false));
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, SnapshotComputation.floorSource(true));
    }

    @Test
    void missingCheckpointChainlengthDefersInsteadOfBuildingARoot() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(any())).thenReturn(-1L);
        SnapshotStateRowSource rows = mock(SnapshotStateRowSource.class);
        byte[] genesis = new byte[32];
        Arrays.fill(genesis, (byte) 3);
        assertThrows(TransientCheckException.class, () -> SnapshotComputation.compute(store, rows,
                TestParams.get(), Sha256Hash.of("checkpoint".getBytes()), 0L, genesis,
                SnapshotFloor.FLOOR_SOURCE_SNAPSHOT));
    }

    @Test
    void nullInputsFailFast() {
        assertThrows(IllegalArgumentException.class, () -> SnapshotComputation.compute(null, null,
                null, null, 0L, new byte[32], 0));
    }
}
