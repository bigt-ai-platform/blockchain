package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;

/**
 * R10/Phase 3a: reads at/below the persisted floor are deterministic pruned
 * errors; unknown records stay normal and unreadable floor state is defer.
 */
class PrunedHistoryContractTest {

    private static Sha256Hash hash(int seed) {
        byte[] bytes = new byte[32];
        bytes[0] = (byte) seed;
        bytes[31] = (byte) (seed * 7);
        return Sha256Hash.wrap(bytes);
    }

    private static byte[] floorBytes(long floor) {
        return ByteBuffer.allocate(8).putLong(floor).array();
    }

    private static byte[] snapshotFloorBytes(long chainlength, byte[] checkpointHash) {
        byte[] h = new byte[32];
        for (int i = 0; i < h.length; i++) {
            h[i] = (byte) (i + 1);
        }
        return new SnapshotFloor(SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L, h, 7L,
                "bigt-test", h, checkpointHash, chainlength, 4000L, 625L, h, h, h, h,
                List.of(new SnapshotFloor.ModuleEntry("core", 1L, h, h, 5L, 2L)),
                SnapshotConstants.expectedHeaderAnchorChainlength(chainlength), h,
                SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, SnapshotFloor.FLAG_VERIFIED).encode();
    }

    private static BlockStoreInterface storeWithFloor(long pruneFloor) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString())).thenAnswer(inv -> {
            String service = inv.getArgument(0);
            String key = inv.getArgument(1);
            if ("prune".equals(service) && "blocks".equals(key)) {
                return floorBytes(pruneFloor);
            }
            return null;
        });
        return store;
    }

    @Test
    void floorCombinesPruneFloorAndSnapshotFloor() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        byte[] checkpoint = hash(9).getBytes();
        when(store.getPosState(anyString(), anyString())).thenAnswer(inv -> {
            String service = inv.getArgument(0);
            String key = inv.getArgument(1);
            if ("prune".equals(service) && "blocks".equals(key)) {
                return floorBytes(100L);
            }
            if (SnapfloorState.SERVICE.equals(service) && SnapfloorState.FLOOR_KEY.equals(key)) {
                return snapshotFloorBytes(250L, checkpoint);
            }
            return null;
        });
        assertEquals(250L, PrunedHistoryContract.floorChainlength(store));
        assertEquals(net.bigtai.core.Utils.HEX.encode(checkpoint),
                PrunedHistoryContract.snapshotFloorHashHex(store));
    }

    @Test
    void blankedBlockBytesThrowCanonicalPrunedMessage() throws Exception {
        BlockStoreInterface store = storeWithFloor(100L);
        Sha256Hash pruned = hash(3);
        when(store.isBlockPruned(pruned)).thenReturn(true);

        PrunedHistoryException e = assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.assertBlockReadable(store, pruned, "block"));
        assertEquals("pruned history: block " + pruned + " is below retained floor 100",
                e.getMessage());
        assertEquals(100L, e.floorChainlength());

        AbstractResponse response = PrunedHistoryContract.prunedError(e);
        assertEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertEquals(e.getMessage(), response.getMessage());
    }

    @Test
    void retainedRowBelowFloorIsPrunedButUnknownHashStaysNormal() throws Exception {
        BlockStoreInterface store = storeWithFloor(100L);
        Sha256Hash old = hash(4);
        Sha256Hash atFloor = hash(5);
        Sha256Hash unknown = hash(6);
        when(store.getBlockEvaluationsByhashs(old)).thenReturn(
                BlockEvaluation.build(old, 10, 99, 1, 1, 2, true));
        when(store.getBlockEvaluationsByhashs(atFloor)).thenReturn(
                BlockEvaluation.build(atFloor, 10, 100, 1, 1, 2, true));

        PrunedHistoryException e = assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.assertBlockReadable(store, old, "header"));
        assertTrue(e.getMessage().contains("header " + old));

        PrunedHistoryContract.assertBlockReadable(store, atFloor, "block");
        PrunedHistoryContract.assertBlockReadable(store, unknown, "block");
    }

    @Test
    void rangeBelowFloorIsRejectedButAtOrAboveFloorIsAllowed() throws Exception {
        BlockStoreInterface store = storeWithFloor(100L);
        PrunedHistoryException e = assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.requireRangeReadable(store, "blocks", 50L, 150L));
        assertEquals("pruned history: blocks range 50..150 is below retained floor 100",
                e.getMessage());
        assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.requireRangeReadable(store, "blocks", 0L, 99L));
        PrunedHistoryContract.requireRangeReadable(store, "blocks", 100L, 200L);

        BlockStoreInterface unpruned = storeWithFloor(1L);
        PrunedHistoryContract.requireRangeReadable(unpruned, "blocks", 0L, 200L);
        PrunedHistoryContract.requirePositionReadable(unpruned, "state", 0L, "0");
    }

    @Test
    void positionBelowFloorIsRejected() throws Exception {
        BlockStoreInterface store = storeWithFloor(100L);
        assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.requirePositionReadable(store, "state", 99L, "99"));
        PrunedHistoryContract.requirePositionReadable(store, "state", 100L, "100");
    }

    @Test
    void corruptFloorMetadataIsAStoreErrorNotPruned() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString())).thenAnswer(inv -> {
            if (SnapfloorState.SERVICE.equals(inv.getArgument(0))) {
                return new byte[] {1, 2, 3};
            }
            return null;
        });
        assertThrows(BlockStoreException.class,
                () -> PrunedHistoryContract.floorChainlength(store));
    }

    @Test
    void deferredErrorIsDistinctFromPrunedError() {
        AbstractResponse deferred = PrunedHistoryContract.deferredError(
                new TransientCheckException("floor metadata unavailable"));
        AbstractResponse pruned = PrunedHistoryContract.prunedError(
                new PrunedHistoryException("block", "abc", 100L));
        assertEquals(ErrorResponse.HISTORY_DEFERRED, deferred.getErrorcode());
        assertEquals("history deferred: floor metadata unavailable", deferred.getMessage());
        assertEquals(ErrorResponse.PRUNED_HISTORY, pruned.getErrorcode());
        assertNotEquals(deferred.getErrorcode(), pruned.getErrorcode());
        assertNotEquals(404, deferred.getErrorcode());
    }
}
