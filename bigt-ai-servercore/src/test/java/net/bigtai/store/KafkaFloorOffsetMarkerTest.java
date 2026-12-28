package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor.ModuleEntry;

/** Node-local Kafka floor offset bootstrap marker tests (R9, §5.3). */
class KafkaFloorOffsetMarkerTest {

    private static final long CL = 5000L;
    private static final long SLOTS = 8L;
    private static final long ANCHOR_CL = SnapshotConstants.expectedHeaderAnchorChainlength(CL, SLOTS);

    private final Map<String, byte[]> settings = new HashMap<>();
    private final Map<String, byte[]> pos = new HashMap<>();
    private BlockStoreInterface store;

    @BeforeEach
    void setUp() throws Exception {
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
    }

    private static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 13 + i + 1);
        }
        return out;
    }

    private static SnapshotFloor floor(int seed) {
        return new SnapshotFloor(SnapshotConstants.SCHEMA_VERSION_BASELINE, 2L, hash(1), 7L,
                "bigt-test", hash(2), hash(seed), CL, 40_000L, CL / SLOTS, hash(4), hash(5),
                hash(6), hash(7),
                List.of(new ModuleEntry("core", 1L, hash(20), hash(21), 5L, 2L)),
                ANCHOR_CL, hash(8), SnapshotFloor.FLOOR_SOURCE_SNAPSHOT,
                SnapshotFloor.FLAG_VERIFIED);
    }

    private void storeFloor(SnapshotFloor floor) throws Exception {
        pos.put(SnapfloorState.SERVICE + "\0" + SnapfloorState.FLOOR_KEY, floor.encode());
    }

    @Test
    void markerPersistsIdempotentlyAndDecidesPrePostFloorOffsets() throws Exception {
        SnapshotFloor floor = floor(3);
        storeFloor(floor);
        assertTrue(KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 120L));
        assertFalse(KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 120L),
                "same floor and binding must be idempotent");
        KafkaFloorOffsetMarker.Marker marker = KafkaFloorOffsetMarker.load(store).orElseThrow();
        assertArrayEquals(floor.checkpointHash, marker.floorCheckpointHash());
        assertEquals(CL, marker.floorChainlength());
        assertEquals(0, marker.partition());
        assertEquals(120L, marker.offset());
        assertEquals(KafkaFloorOffsetMarker.SETTING_NAME,
                settings.keySet().iterator().next());
        assertTrue(KafkaFloorOffsetMarker.SETTING_NAME.length() <= 32);

        assertEquals(KafkaFloorOffsetMarker.Direction.SKIP_PRE_FLOOR,
                KafkaFloorOffsetMarker.decide(store, 0, 120L).direction());
        assertEquals(KafkaFloorOffsetMarker.Direction.SKIP_PRE_FLOOR,
                KafkaFloorOffsetMarker.decide(store, 0, 5L).direction());
        assertEquals(KafkaFloorOffsetMarker.Direction.PROCESS_POST_FLOOR,
                KafkaFloorOffsetMarker.decide(store, 0, 121L).direction());
        // Other partition cannot use the recorded offset: replay-guard fallback.
        assertEquals(KafkaFloorOffsetMarker.Direction.FALLBACK_REPLAY_GUARD,
                KafkaFloorOffsetMarker.decide(store, 1, 121L).direction());
        // No offset supplied by a legacy caller: replay-guard fallback.
        assertEquals(KafkaFloorOffsetMarker.Direction.FALLBACK_REPLAY_GUARD,
                KafkaFloorOffsetMarker.decide(store, -1, -1L).direction());
    }

    @Test
    void malformedAbsentOrMismatchedMarkerFailsClosedToReplayGuard() throws Exception {
        SnapshotFloor floor = floor(3);
        storeFloor(floor);
        assertEquals(KafkaFloorOffsetMarker.Direction.FALLBACK_REPLAY_GUARD,
                KafkaFloorOffsetMarker.decide(store, 0, 10L).direction());
        assertTrue(KafkaFloorOffsetMarker.load(store).isEmpty());

        settings.put(KafkaFloorOffsetMarker.SETTING_NAME, new byte[] { 1, 2, 3 });
        assertEquals(KafkaFloorOffsetMarker.Direction.FALLBACK_REPLAY_GUARD,
                KafkaFloorOffsetMarker.decide(store, 0, 10L).direction());
        assertTrue(KafkaFloorOffsetMarker.load(store).isEmpty());

        // Marker bound to a different checkpoint than snapfloor/floor.
        KafkaFloorOffsetMarker.recordFloor(store, hash(99), CL, 0, 10L);
        assertEquals(KafkaFloorOffsetMarker.Direction.FALLBACK_REPLAY_GUARD,
                KafkaFloorOffsetMarker.decide(store, 0, 10L).direction());
        // No authoritative floor stored: fail closed too.
        pos.remove(SnapfloorState.SERVICE + "\0" + SnapfloorState.FLOOR_KEY);
        KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 10L);
        assertEquals(KafkaFloorOffsetMarker.Direction.FALLBACK_REPLAY_GUARD,
                KafkaFloorOffsetMarker.decide(store, 0, 10L).direction());
    }

    @Test
    void unboundMarkerRecordsFloorButFallsBackUntilAnOffsetIsBound() throws Exception {
        SnapshotFloor floor = floor(3);
        storeFloor(floor);
        assertTrue(KafkaFloorOffsetMarker.recordFloor(store, floor,
                KafkaFloorOffsetMarker.UNBOUND_PARTITION, KafkaFloorOffsetMarker.UNBOUND_OFFSET));
        KafkaFloorOffsetMarker.Marker marker = KafkaFloorOffsetMarker.load(store).orElseThrow();
        assertFalse(marker.isBound());
        assertEquals(CL, marker.floorChainlength());
        KafkaFloorOffsetMarker.Decision decision =
                KafkaFloorOffsetMarker.decide(store, 0, 999L);
        assertEquals(KafkaFloorOffsetMarker.Direction.FALLBACK_REPLAY_GUARD, decision.direction());
        assertNotNull(decision.marker());

        // Binding the same floor later is allowed and not treated as a downgrade.
        assertTrue(KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 42L));
        assertEquals(KafkaFloorOffsetMarker.Direction.PROCESS_POST_FLOOR,
                KafkaFloorOffsetMarker.decide(store, 0, 43L).direction());
        // An idempotent unbound re-commit must not erase the binding.
        assertFalse(KafkaFloorOffsetMarker.recordFloor(store, floor,
                KafkaFloorOffsetMarker.UNBOUND_PARTITION, KafkaFloorOffsetMarker.UNBOUND_OFFSET));
        assertTrue(KafkaFloorOffsetMarker.load(store).orElseThrow().isBound());
    }

    @Test
    void staleFloorWriteIsIgnoredAndDifferentHashAtSameHeightIsRefused() throws Exception {
        SnapshotFloor higher = floor(3);
        storeFloor(higher);
        KafkaFloorOffsetMarker.recordFloor(store, higher, 0, 200L);

        // Older floor never downgrades the marker.
        assertFalse(KafkaFloorOffsetMarker.recordFloor(store, hash(4), 100L, 0, 10L));
        assertEquals(CL, KafkaFloorOffsetMarker.load(store).orElseThrow().floorChainlength());
        // Different checkpoint hash at the same chainlength is not a floor advance.
        assertFalse(KafkaFloorOffsetMarker.recordFloor(store, hash(44), CL, 0, 300L));
        assertArrayEquals(higher.checkpointHash,
                KafkaFloorOffsetMarker.load(store).orElseThrow().floorCheckpointHash());
        // Rewinding the bound offset for the same floor is refused.
        assertFalse(KafkaFloorOffsetMarker.recordFloor(store, higher, 0, 199L));
        assertEquals(200L, KafkaFloorOffsetMarker.load(store).orElseThrow().offset());
    }

    @Test
    void malformedStoredMarkerIsReplacedByAuthoritativeFloorCommit() throws Exception {
        settings.put(KafkaFloorOffsetMarker.SETTING_NAME, new byte[] { 9, 9, 9 });
        SnapshotFloor floor = floor(3);
        assertTrue(KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 7L));
        assertEquals(7L, KafkaFloorOffsetMarker.load(store).orElseThrow().offset());
    }

    @Test
    void floorCompletionTransactionWritesMarkerAtomically() throws Exception {
        SnapshotFloor floor = floor(3);
        FloorMembership membership = new FloorMembership(floor.stateRoot,
                floor.stateCoverageDigest, floor.checkpointChainlength, List.of());
        HeaderChainAnchor anchor = new HeaderChainAnchor(floor.checkpointChainlength,
                floor.checkpointHash, floor.headerAnchorChainlength, floor.headerChainDigest);
        FloorTerminator terminator = new FloorTerminator(
                new FloorTerminator.Header(floor.checkpointHash, floor.checkpointChainlength,
                        floor.checkpointEpoch, floor.checkpointSlot, CL / SLOTS - 1, true),
                List.of(), List.of(), List.of(),
                new FloorTerminator.DigestRow(floor.stateRoot, floor.snapshotId,
                        floor.snapshotCommitment, floor.stateCoverageDigest));
        SnapfloorCoreJournal journal = new SnapfloorCoreJournal(store,
                f -> new KafkaFloorOffsetMarker.OffsetBinding(2, 777L));
        journal.writeCompletion(new SnapshotImportCoordinator.Completion(floor, membership,
                Map.of(), anchor, terminator, null));

        KafkaFloorOffsetMarker.Marker marker = KafkaFloorOffsetMarker.load(store).orElseThrow();
        assertArrayEquals(floor.checkpointHash, marker.floorCheckpointHash());
        assertEquals(floor.checkpointChainlength, marker.floorChainlength());
        assertEquals(2, marker.partition());
        assertEquals(777L, marker.offset());

        // Default journal records the floor identity unbound (fail-closed until bound).
        settings.clear();
        new SnapfloorCoreJournal(store).writeCompletion(new SnapshotImportCoordinator.Completion(
                floor, membership, Map.of(), anchor, terminator, null));
        assertFalse(KafkaFloorOffsetMarker.load(store).orElseThrow().isBound());
    }

    @Test
    void markerEncodingRejectsImpossibleBindings() {
        KafkaFloorOffsetMarker.Marker unbound = new KafkaFloorOffsetMarker.Marker(hash(1), CL,
                KafkaFloorOffsetMarker.UNBOUND_PARTITION, KafkaFloorOffsetMarker.UNBOUND_OFFSET);
        assertArrayEquals(unbound.floorCheckpointHash(),
                KafkaFloorOffsetMarker.Marker.decode(unbound.encode()).floorCheckpointHash());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new KafkaFloorOffsetMarker.Marker(hash(1), CL, 0,
                        KafkaFloorOffsetMarker.UNBOUND_OFFSET));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new KafkaFloorOffsetMarker.Marker(hash(1), CL,
                        KafkaFloorOffsetMarker.UNBOUND_PARTITION, 5L));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> KafkaFloorOffsetMarker.Marker.decode(new byte[3]));
        byte[] corrupt = unbound.encode();
        corrupt[0] = 2;
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> KafkaFloorOffsetMarker.Marker.decode(corrupt));
        // Settings name still fits the store's varchar(32) column.
        assertTrue(KafkaFloorOffsetMarker.SETTING_NAME.getBytes(StandardCharsets.UTF_8).length <= 32);
    }
}
