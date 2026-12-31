package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor.ModuleEntry;
import net.bigtai.params.TestParams;

/** Resolver/recorder binding tests for the R9 Kafka floor offset tracker. */
class KafkaFloorOffsetTrackerTest {

    private static final long CL = 5000L;
    private static final long SLOTS = 8L;
    private static final long ANCHOR_CL =
            SnapshotConstants.expectedHeaderAnchorChainlength(CL, SLOTS);

    private final Map<String, byte[]> settings = new HashMap<>();
    private final Map<String, byte[]> pos = new HashMap<>();
    private BlockStoreInterface store;

    @AfterEach
    void tearDown() {
        KafkaFloorOffsetTracker.clearShared();
    }

    @BeforeEach
    void setUp() throws Exception {
        KafkaFloorOffsetTracker.clearShared();
        store = mock(BlockStoreInterface.class);
        doAnswer(inv -> {
            settings.put(inv.getArgument(0), ((byte[]) inv.getArgument(1)).clone());
            return null;
        }).when(store).saveSettingValue(anyString(), any(byte[].class));
        doAnswer(inv -> {
            byte[] value = settings.get(inv.getArgument(0));
            return value == null ? null : value.clone();
        }).when(store).getSettingValue(anyString());
        doAnswer(inv -> {
            pos.put(inv.getArgument(0) + "\0" + inv.getArgument(1),
                    ((byte[]) inv.getArgument(2)).clone());
            return null;
        }).when(store).savePosState(anyString(), anyString(), any(byte[].class));
        doAnswer(inv -> {
            byte[] value = pos.get(inv.getArgument(0) + "\0" + inv.getArgument(1));
            return value == null ? null : value.clone();
        }).when(store).getPosState(anyString(), anyString());
        doAnswer(inv -> Set.of()).when(store).getPosStateKeysByServicePrefix(anyString(), anyString());
        doAnswer(inv -> pos.remove(inv.getArgument(0) + "\0" + inv.getArgument(1)))
                .when(store).deletePosState(anyString(), anyString());
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        when(store.getParams()).thenReturn(params);
    }

    private static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 17 + i + 1);
        }
        return out;
    }

    private static SnapshotFloor floor(long chainlength) {
        byte[] cp = hash(3);
        return new SnapshotFloor(SnapshotConstants.SCHEMA_VERSION_BASELINE, 2L, hash(1), 7L,
                "bigt-test", hash(2), cp, chainlength, 40_000L, chainlength / SLOTS, hash(4),
                hash(5), hash(6), hash(7),
                List.of(new ModuleEntry("core", 1L, hash(20), hash(21), 5L, 2L)),
                SnapshotConstants.expectedHeaderAnchorChainlength(chainlength, SLOTS), hash(8),
                SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, SnapshotFloor.FLAG_VERIFIED);
    }

    @Test
    void resolvesGreatestObservedOffsetAtOrBelowFloorPerPartition() {
        KafkaFloorOffsetTracker tracker = new KafkaFloorOffsetTracker();
        tracker.record(0, 10L, 100L);
        tracker.record(0, 20L, 150L);
        tracker.record(0, 30L, 200L);
        tracker.record(1, 5L, 120L);
        // Unknown chainlength or unbound positions are ignored.
        tracker.record(0, 40L, -1L);
        tracker.record(-1, 50L, 130L);
        tracker.record(0, -1L, 130L);

        KafkaFloorOffsetMarker.OffsetBindings at150 =
                tracker.resolveForChainlength(150L);
        assertEquals(2, at150.offsets().size());
        assertEquals(20L, at150.offsetFor(0).longValue());
        assertEquals(5L, at150.offsetFor(1).longValue());

        KafkaFloorOffsetMarker.OffsetBindings at100 = tracker.resolveForChainlength(100L);
        assertEquals(1, at100.offsets().size());
        assertEquals(10L, at100.offsetFor(0).longValue());

        // No observation at/below the floor -> explicit unbound fallback.
        assertTrue(tracker.resolveForChainlength(50L).isEmpty());
        assertEquals(KafkaFloorOffsetMarker.OffsetBindings.UNBOUND,
                tracker.resolveForChainlength(50L));

        // Same chainlength keeps the greatest offset (monotonic per partition).
        tracker.record(0, 15L, 100L);
        assertEquals(15L, tracker.resolveForChainlength(100L).offsetFor(0).longValue());

        tracker.reset();
        assertTrue(tracker.resolveForChainlength(200L).isEmpty());
    }

    @Test
    void journalCompletionBindsTrackerMapAndUnboundFallbackRemains() throws Exception {
        SnapshotFloor floor = floor(CL);
        pos.put(SnapfloorState.SERVICE + "\0" + SnapfloorState.FLOOR_KEY, floor.encode());
        FloorMembership membership = new FloorMembership(floor.stateRoot,
                floor.stateCoverageDigest, floor.checkpointChainlength, List.of());
        HeaderChainAnchor anchor = new HeaderChainAnchor(floor.checkpointChainlength,
                floor.checkpointHash, ANCHOR_CL, floor.headerChainDigest);
        FloorTerminator terminator = new FloorTerminator(
                new FloorTerminator.Header(floor.checkpointHash, floor.checkpointChainlength,
                        floor.checkpointEpoch, floor.checkpointSlot, CL / SLOTS - 1, true),
                List.of(), List.of(), List.of(),
                new FloorTerminator.DigestRow(floor.stateRoot, floor.snapshotId,
                        floor.snapshotCommitment, floor.stateCoverageDigest));
        SnapshotImportCoordinator.Completion completion = new SnapshotImportCoordinator.Completion(
                floor, membership, Map.of(), anchor, terminator, CL / SLOTS - 1, true, null);

        // Default constructor without installed tracker stays unbound.
        new SnapfloorCoreJournal(store).writeCompletion(completion);
        assertFalse(KafkaFloorOffsetMarker.load(store).orElseThrow().isBound());

        // Installed node tracker is used by the default constructor.
        KafkaFloorOffsetTracker tracker = new KafkaFloorOffsetTracker();
        tracker.record(0, 700L, CL);
        tracker.record(1, 900L, CL);
        KafkaFloorOffsetTracker.installShared(tracker);
        assertEquals(tracker, KafkaFloorOffsetTracker.sharedResolver());
        new SnapfloorCoreJournal(store).writeCompletion(completion);
        KafkaFloorOffsetMarker.Marker marker =
                KafkaFloorOffsetMarker.load(store).orElseThrow();
        assertEquals(2, marker.partitionCount());
        assertEquals(700L, marker.offsetFor(0).longValue());
        assertEquals(900L, marker.offsetFor(1).longValue());
        assertEquals(KafkaFloorOffsetMarker.Direction.SKIP_PRE_FLOOR,
                KafkaFloorOffsetMarker.decide(store, 0, 700L).direction());
        assertEquals(KafkaFloorOffsetMarker.Direction.PROCESS_POST_FLOOR,
                KafkaFloorOffsetMarker.decide(store, 0, 701L).direction());
        assertEquals(KafkaFloorOffsetMarker.Direction.SKIP_PRE_FLOOR,
                KafkaFloorOffsetMarker.decide(store, 1, 900L).direction());
        assertEquals(KafkaFloorOffsetMarker.Direction.PROCESS_POST_FLOOR,
                KafkaFloorOffsetMarker.decide(store, 1, 901L).direction());
    }
}
