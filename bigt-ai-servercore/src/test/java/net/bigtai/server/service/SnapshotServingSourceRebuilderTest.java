package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.TestParams;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapshotComputation;
import net.bigtai.store.SnapshotFloorAssembler;
import net.bigtai.store.SnapshotStateRowSource;

/**
 * DB-free tests for rebuilding a serving source from a persisted verified
 * floor using the real store/row-source seam.
 */
class SnapshotServingSourceRebuilderTest {

    private static final long CL = 5000L;
    private static final long SLOT = 40_000L;
    private static final long EPOCH = 625L;

    private static byte[] filled(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private record Fixture(SnapshotServingSource source, SnapshotFloor floor,
            SnapshotComputation.Result result) {
    }

    private static Fixture fixture(int fill, int floorSource) throws Exception {
        byte[] genesis = filled(fill, 32);
        byte[] checkpoint = filled(fill + 1, 32);
        byte[] parametersDigest = filled(9, 32);
        byte[] headerChainDigest = filled(10, 32);
        CoverageManifest coverage = CoverageManifest.baseline(Map.of("core", 1));
        List<StateTree.Leaf> leaves = List.of(
                new StateTree.Leaf(
                        StateTree.keyMaterial("outputs",
                                new StateCodec.Writer().u64(0).toBytes()),
                        ("value-" + fill).getBytes(StandardCharsets.UTF_8)));
        // Authenticated lookback evidence bound to this checkpoint: CL is an
        // exact epoch boundary, so the ckpt entry binds the checkpoint itself.
        List<StateTree.Leaf> lookback = List.of(
                new LookbackCodec.FinalityEntry(EPOCH - 1L, filled(12, 32), true).toLeaf(),
                new LookbackCodec.CkptEntry(EPOCH, checkpoint, CL, true, false).toLeaf(),
                new LookbackCodec.CkptEntry(EPOCH - 1L, filled(12, 32),
                        (EPOCH - 1L) * SnapshotConstants.SLOTS_PER_EPOCH, true, true).toLeaf(),
                new LookbackCodec.JustEntry(EPOCH, EPOCH - 1L, filled(12, 32), EPOCH,
                        checkpoint, true).toLeaf(),
                new LookbackCodec.JustEntry(EPOCH - 1L, EPOCH - 2L, filled(13, 32), EPOCH - 1L,
                        filled(12, 32), true).toLeaf(),
                new LookbackCodec.FloorTermEntry(List.of(), List.of(), List.of()).toLeaf());
        StateSnapshotBuilder builder = new StateSnapshotBuilder("rebuild-test", 0L,
                genesis, checkpoint, CL, SLOT, EPOCH, parametersDigest, 2, coverage);
        builder.addModule("core", 1, leaves);
        builder.addModule("lookback", 1, lookback);
        StateSnapshotBuilder.Result built = builder.build();
        Map<String, List<StateTree.Leaf>> modules = new LinkedHashMap<>();
        modules.put("core", leaves);
        modules.put("lookback", lookback);
        SnapshotFloorAssembler.Inputs inputs = new SnapshotFloorAssembler.Inputs(
                coverage.schemaVersion(), 2, parametersDigest, 0L, "rebuild-test", genesis,
                checkpoint, CL, SLOT, EPOCH, SnapshotConstants.SLOTS_PER_EPOCH, floorSource,
                headerChainDigest, modules, built, EPOCH - 1L, true,
                List.of(), List.of(), List.of());
        SnapshotFloorAssembler.Bundle bundle = SnapshotFloorAssembler.assemble(inputs);
        SnapshotComputation.Result result = new SnapshotComputation.Result(null, null, null,
                modules, built, coverage, bundle, headerChainDigest, EPOCH - 1L, true);
        SnapshotServingSource source = SnapshotServingSource.fromComputation(result, null, null);
        return new Fixture(source, bundle.floor(), result);
    }

    private static final class RecordingRowSource implements SnapshotStateRowSource {
        final AtomicInteger closes = new AtomicInteger();

        @Override
        public TableSnapshot readTable(String tableName, RowFilter filter) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }

    private static SnapshotServingSourceRebuilder rebuilder(
            SnapshotComputation.Result result, AtomicInteger computes, RecordingRowSource rows) {
        SnapshotServingSourceRebuilder rebuilder = new SnapshotServingSourceRebuilder();
        rebuilder.configure(new TestParams(), store -> rows,
                (store, rowSource, params, checkpoint, eraId, genesis, floorSource) -> {
                    computes.incrementAndGet();
                    return result;
                });
        return rebuilder;
    }

    @Test
    void rebuildsSourceForLocalAndSnapshotVerifiedFloorsWithoutStoreWrites() throws Exception {
        for (int floorSource : new int[] {
                SnapshotFloor.FLOOR_SOURCE_LOCAL, SnapshotFloor.FLOOR_SOURCE_SNAPSHOT }) {
            Fixture f = fixture(1, floorSource);
            BlockStoreInterface store = mock(BlockStoreInterface.class);
            RecordingRowSource rows = new RecordingRowSource();
            AtomicInteger computes = new AtomicInteger();
            SnapshotServingSourceRebuilder rebuilder = rebuilder(f.result, computes, rows);

            SnapshotServingSource source = rebuilder.rebuild(store, f.floor);

            assertNotNull(source);
            assertEquals(source.body().snapshotId().length, 32);
            assertEquals(computes.get(), 1);
            assertEquals(rows.closes.get(), 1, "row source must be closed");
            verifyNoInteractions(store);
            // Repeating the rebuild is idempotent and still write-free.
            assertNotNull(rebuilder.rebuild(store, f.floor));
            assertEquals(computes.get(), 2);
            assertEquals(rows.closes.get(), 2);
            verifyNoInteractions(store);
        }
    }

    @Test
    void mismatchedRecomputedFloorIsRefusedWithNoWrites() throws Exception {
        Fixture persisted = fixture(1, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        Fixture other = fixture(2, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        RecordingRowSource rows = new RecordingRowSource();
        AtomicInteger computes = new AtomicInteger();
        SnapshotServingSourceRebuilder rebuilder = rebuilder(other.result, computes, rows);

        assertThrows(BlockStoreException.class, () -> rebuilder.rebuild(store, persisted.floor));
        assertEquals(computes.get(), 1);
        assertEquals(rows.closes.get(), 1);
        verifyNoInteractions(store);
    }

    @Test
    void nullOrUnverifiedFloorAndMissingDependenciesAreNoOpsOrFailClosed() throws Exception {
        Fixture f = fixture(1, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        AtomicInteger computes = new AtomicInteger();
        RecordingRowSource rows = new RecordingRowSource();
        SnapshotServingSourceRebuilder rebuilder = rebuilder(f.result, computes, rows);

        assertNull(rebuilder.rebuild(null, f.floor));
        assertNull(rebuilder.rebuild(store, null));
        assertEquals(computes.get(), 0);

        SnapshotFloor unverified = new SnapshotFloor(f.floor.schemaVersion, f.floor.ruleVersion,
                f.floor.parametersDigest, f.floor.eraId, f.floor.chainId, f.floor.genesisHash,
                f.floor.checkpointHash, f.floor.checkpointChainlength, f.floor.checkpointSlot,
                f.floor.checkpointEpoch, f.floor.stateRoot, f.floor.snapshotId,
                f.floor.snapshotCommitment, f.floor.stateCoverageDigest, f.floor.modules,
                f.floor.headerAnchorChainlength, f.floor.headerChainDigest, f.floor.floorSource,
                0);
        assertNull(rebuilder.rebuild(store, unverified));
        assertEquals(computes.get(), 0);

        SnapshotServingSourceRebuilder noParams = new SnapshotServingSourceRebuilder();
        noParams.configure(null, store1 -> rows, (s, r, p, c, e, g, fs) -> f.result);
        assertThrows(BlockStoreException.class, () -> noParams.rebuild(store, f.floor));
        assertEquals(computes.get(), 0);

        SnapshotServingSourceRebuilder noRowSource = new SnapshotServingSourceRebuilder();
        noRowSource.configure(new TestParams(), store1 -> null,
                (s, r, p, c, e, g, fs) -> f.result);
        assertThrows(BlockStoreException.class, () -> noRowSource.rebuild(store, f.floor));
        verifyNoInteractions(store);
    }

    @Test
    void rowSourceFactoryFailurePropagatesWithoutWrites() throws Exception {
        Fixture f = fixture(1, SnapshotFloor.FLOOR_SOURCE_SNAPSHOT);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        AtomicInteger computes = new AtomicInteger();
        SnapshotServingSourceRebuilder rebuilder = new SnapshotServingSourceRebuilder();
        rebuilder.configure(new TestParams(), store1 -> {
            throw new BlockStoreException("row source unavailable");
        }, (s, r, p, c, e, g, fs) -> {
            computes.incrementAndGet();
            return f.result;
        });

        assertThrows(BlockStoreException.class, () -> rebuilder.rebuild(store, f.floor));
        assertEquals(computes.get(), 0);
        verifyNoInteractions(store);
    }
}
