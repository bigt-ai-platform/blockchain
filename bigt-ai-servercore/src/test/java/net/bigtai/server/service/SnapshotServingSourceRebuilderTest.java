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

import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.SnapshotComputation;
import net.bigtai.store.SnapshotFloorAssembler;
import net.bigtai.store.SnapshotStateRowSource;
import net.bigtai.store.VerifiedFloorFixture;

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
            SnapshotComputation.Result result, VerifiedFloorFixture verified) {
    }

    private static Fixture fixture(int fill, int floorSource) throws Exception {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SnapshotConstants.SLOTS_PER_EPOCH);
        Sha256Hash checkpoint = Sha256Hash.wrap(filled(fill + 1, 32));
        VerifiedFloorFixture verified = floorSource == SnapshotFloor.FLOOR_SOURCE_LOCAL
                ? VerifiedFloorFixture.local(params, checkpoint, CL, EPOCH, SLOT)
                : VerifiedFloorFixture.snapshot(params, checkpoint, CL, EPOCH, SLOT);
        verified.seed();
        byte[] parametersDigest = params.consensusDigest();
        int ruleVersion = params.getSnapshotRuleVersion();
        CoverageManifest coverage = CoverageManifest.baseline(Map.of("core", 1));
        List<StateTree.Leaf> leaves = List.of(
                new StateTree.Leaf(
                        StateTree.keyMaterial("outputs",
                                new StateCodec.Writer().u64(0).toBytes()),
                        ("value-" + fill).getBytes(StandardCharsets.UTF_8)));
        StateSnapshotBuilder builder = new StateSnapshotBuilder(params.getChainId(), 0L,
                verified.floor.genesisHash, verified.floor.checkpointHash, CL, SLOT, EPOCH,
                parametersDigest, ruleVersion, coverage);
        builder.addModule("core", 1, leaves);
        StateSnapshotBuilder.Result built = builder.build();
        Map<String, List<StateTree.Leaf>> modules = new LinkedHashMap<>();
        modules.put("core", leaves);
        SnapshotFloorVerifier.ChainIdentity identity = new SnapshotFloorVerifier.ChainIdentity(
                coverage.schemaVersion(), ruleVersion, parametersDigest, params.getChainId(),
                0L, verified.floor.genesisHash, params.getSlotsPerEpoch());
        SnapshotFloorAssembler.Bundle bundle = new SnapshotFloorAssembler.Bundle(
                verified.floor, verified.membership, verified.images, verified.anchor,
                verified.terminator, verified.completion, identity,
                verified.terminator.header.highestFinalizedEpoch, true, verified.evidence, null);
        SnapshotComputation.Result result = new SnapshotComputation.Result(null, null, null,
                modules, built, coverage, bundle, verified.headerChainDigest,
                verified.terminator.header.highestFinalizedEpoch, true);
        return new Fixture(SnapshotServingSource.fromComputation(result, null, null),
                verified.floor, result, verified);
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
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SnapshotConstants.SLOTS_PER_EPOCH);
        return rebuilder(params, result, computes, rows);
    }

    private static SnapshotServingSourceRebuilder rebuilder(NetworkParameters params,
            SnapshotComputation.Result result, AtomicInteger computes, RecordingRowSource rows) {
        SnapshotServingSourceRebuilder rebuilder = new SnapshotServingSourceRebuilder();
        rebuilder.configure(params, store -> rows,
                (store, rowSource, p, checkpoint, eraId, genesis, floorSource) -> {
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
            BlockStoreInterface store = f.verified.store();
            RecordingRowSource rows = new RecordingRowSource();
            AtomicInteger computes = new AtomicInteger();
            SnapshotServingSourceRebuilder rebuilder = rebuilder(f.verified.params, f.result,
                    computes, rows);

            SnapshotServingSource source = rebuilder.rebuild(store, f.floor);

            assertNotNull(source);
            assertEquals(source.body().snapshotId().length, 32);
            assertEquals(computes.get(), 1);
            assertEquals(rows.closes.get(), 1, "row source must be closed");
            assertEquals(0, f.verified.writes, "rebuild must not write the store");
            // Repeating the rebuild is idempotent and still write-free.
            assertNotNull(rebuilder.rebuild(store, f.floor));
            assertEquals(computes.get(), 2);
            assertEquals(rows.closes.get(), 2);
            assertEquals(0, f.verified.writes, "rebuild must not write the store");
        }
    }

    @Test
    void mismatchedRecomputedFloorIsRefusedWithNoWrites() throws Exception {
        Fixture persisted = fixture(1, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        Fixture other = fixture(2, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        BlockStoreInterface store = persisted.verified.store();
        RecordingRowSource rows = new RecordingRowSource();
        AtomicInteger computes = new AtomicInteger();
        SnapshotServingSourceRebuilder rebuilder = rebuilder(persisted.verified.params,
                other.result, computes, rows);

        assertThrows(BlockStoreException.class, () -> rebuilder.rebuild(store, persisted.floor));
        assertEquals(computes.get(), 1);
        assertEquals(rows.closes.get(), 1);
        assertEquals(0, persisted.verified.writes, "refused rebuild must not write the store");
    }

    @Test
    void tamperedPersistedFloorIdentityIsRefusedWithNoWrites() throws Exception {
        Fixture f = fixture(1, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        SnapshotFloor original = f.floor;
        SnapshotFloor wrongChain = new SnapshotFloor(original.schemaVersion, original.ruleVersion,
                original.parametersDigest, original.eraId, "other-chain", original.genesisHash,
                original.checkpointHash, original.checkpointChainlength,
                original.checkpointSlot, original.checkpointEpoch, original.stateRoot,
                original.snapshotId, original.snapshotCommitment,
                original.stateCoverageDigest, original.modules,
                original.headerAnchorChainlength, original.headerChainDigest,
                original.floorSource, original.flags);
        f.verified.pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY,
                wrongChain.encode());
        RecordingRowSource rows = new RecordingRowSource();
        AtomicInteger computes = new AtomicInteger();
        SnapshotServingSourceRebuilder rebuilder = rebuilder(f.verified.params, f.result,
                computes, rows);

        assertThrows(Exception.class, () -> rebuilder.rebuild(f.verified.store(), wrongChain));
        assertEquals(0, computes.get());
        assertEquals(0, rows.closes.get());
        assertEquals(0, f.verified.writes,
                "a refused rebuild must not write the store");
    }

    @Test
    void nullOrUnverifiedFloorAndMissingDependenciesAreNoOpsOrFailClosed() throws Exception {
        Fixture f = fixture(1, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        BlockStoreInterface store = f.verified.store();
        AtomicInteger computes = new AtomicInteger();
        RecordingRowSource rows = new RecordingRowSource();
        SnapshotServingSourceRebuilder rebuilder = rebuilder(f.verified.params, f.result,
                computes, rows);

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
        assertEquals(0, f.verified.writes, "refused rebuild must not write the store");

        SnapshotServingSourceRebuilder noRowSource = new SnapshotServingSourceRebuilder();
        noRowSource.configure(f.verified.params, store1 -> null,
                (s, r, p, c, e, g, fs) -> f.result);
        assertThrows(BlockStoreException.class, () -> noRowSource.rebuild(store, f.floor));
        assertEquals(0, f.verified.writes, "refused rebuild must not write the store");
    }

    @Test
    void rowSourceFactoryFailurePropagatesWithoutWrites() throws Exception {
        Fixture f = fixture(1, SnapshotFloor.FLOOR_SOURCE_SNAPSHOT);
        BlockStoreInterface store = f.verified.store();
        AtomicInteger computes = new AtomicInteger();
        SnapshotServingSourceRebuilder rebuilder = new SnapshotServingSourceRebuilder();
        rebuilder.configure(f.verified.params, store1 -> {
            throw new BlockStoreException("row source unavailable");
        }, (s, r, p, c, e, g, fs) -> {
            computes.incrementAndGet();
            return f.result;
        });

        assertThrows(BlockStoreException.class, () -> rebuilder.rebuild(store, f.floor));
        assertEquals(computes.get(), 0);
        assertEquals(0, f.verified.writes, "refused rebuild must not write the store");
    }
}
