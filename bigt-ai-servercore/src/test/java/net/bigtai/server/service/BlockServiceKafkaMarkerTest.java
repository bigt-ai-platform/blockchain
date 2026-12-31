package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor.ModuleEntry;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.KafkaFloorOffsetMarker;
import net.bigtai.store.SnapfloorState;

/** BlockService Kafka offset/marker wiring tests. */
class BlockServiceKafkaMarkerTest {

    private static final long CL = 5000L;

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
    }

    private static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 11 + i + 1);
        }
        return out;
    }

    private static Block block(long chainlength) {
        Block b = mock(Block.class);
        when(b.getLastMiningRewardBlock()).thenReturn(chainlength);
        return b;
    }

    private static Block beacon(long chainlength) {
        Block b = block(chainlength);
        when(b.getBlockType()).thenReturn(BlockType.BLOCKTYPE_BEACON);
        return b;
    }

    private SnapshotFloor storeFloor() throws Exception {
        SnapshotFloor floor = new SnapshotFloor(SnapshotConstants.SCHEMA_VERSION_BASELINE, 2L,
                hash(1), 7L, "bigt-test", hash(2), hash(3), CL, 40_000L, CL / 8L, hash(4),
                hash(5), hash(6), hash(7),
                List.of(new ModuleEntry("core", 1L, hash(20), hash(21), 5L, 2L)),
                SnapshotConstants.expectedHeaderAnchorChainlength(CL, 8L), hash(8),
                SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, SnapshotFloor.FLAG_VERIFIED);
        pos.put(SnapfloorState.SERVICE + "\0" + SnapfloorState.FLOOR_KEY, floor.encode());
        return floor;
    }

    private void setPruneFloor(long floor) {
        pos.put("prune\0blocks", ByteBuffer.allocate(8).putLong(floor).array());
    }

    @Test
    void markerOffsetGateSkipsPreFloorAndProcessesPostFloorOffsets() throws Exception {
        SnapshotFloor floor = storeFloor();
        KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 100L);

        // Strictly below-floor records on a bound partition are suppressed,
        // including a late replay above the recorded offset.
        assertTrue(BlockService.isPreFloorKafkaRecord(store, beacon(CL - 1), 0, 99L));
        assertTrue(BlockService.isPreFloorKafkaRecord(store, beacon(CL - 1), 0, 101L));
        // A non-beacon container built on the floor has lastMiningRewardBlock
        // == the parent's floor chainlength and must still be stored: never
        // ack-and-drop a not-yet-stored block at the floor height.
        assertFalse(BlockService.isPreFloorKafkaRecord(store, block(CL), 0, 100L));
        assertFalse(BlockService.isPreFloorKafkaRecord(store, block(CL), 0, 99L));
        // A beacon at floor+1 is post-floor.
        assertFalse(BlockService.isPreFloorKafkaRecord(store, beacon(CL + 1), 0, 100L));
        // A block beyond the floor, or of unknown position, is never dropped by
        // its offset alone: a republished old block can raise the binding above it.
        assertFalse(BlockService.isPreFloorKafkaRecord(store, beacon(CL + 50), 0, 99L));
        assertFalse(BlockService.isPreFloorKafkaRecord(store, block(-1L), 0, 99L));
        // An unbound partition has no marker binding and must not be dropped
        // from the floor chainlength alone.
        assertFalse(BlockService.isPreFloorKafkaRecord(store, beacon(CL - 1), 1, 99L));
        // Offset > recorded is processed (post-floor).
        assertFalse(BlockService.isPreFloorKafkaRecord(store, beacon(CL + 1), 0, 101L));
        // Unknown chainlength follows the normal path when the offset is post-floor.
        assertFalse(BlockService.isPreFloorKafkaRecord(store, block(-1L), 0, 101L));
    }

    @Test
    void absentOrMalformedMarkerKeepsChainlengthReplayGuard() throws Exception {
        setPruneFloor(100L);
        // No marker: prune floor suppresses below-floor blocks.
        assertTrue(BlockService.isPreFloorKafkaRecord(store, block(99L), 0, 5L));
        assertFalse(BlockService.isPreFloorKafkaRecord(store, block(100L), 0, 5L));

        settings.put(KafkaFloorOffsetMarker.SETTING_NAME, new byte[] { 1, 2 });
        assertTrue(BlockService.isPreFloorKafkaRecord(store, block(99L), 0, 5L));
        assertFalse(BlockService.isPreFloorKafkaRecord(store, block(100L), 0, 5L));
    }

    @Test
    void markerForOtherPartitionFallsBackToReplayGuardNotOffset() throws Exception {
        SnapshotFloor floor = storeFloor();
        KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 100L);
        setPruneFloor(10L);
        // Other partition: the marker has no binding there, so neither the
        // offset gate nor the marker floor chainlength may suppress a record.
        assertFalse(BlockService.isPreFloorKafkaRecord(store, block(CL - 1L), 1, 50L));
        assertFalse(BlockService.isPreFloorKafkaRecord(store, block(CL + 1L), 1, 50L));
        // Only the independent persisted prune floor still applies.
        assertTrue(BlockService.isPreFloorKafkaRecord(store, block(9L), 1, 50L));
        assertFalse(BlockService.isPreFloorKafkaRecord(store, block(10L), 1, 50L));
    }
}
