package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.store.BlockStoreInterface;

/**
 * R17/§5.2: a verified floor terminator seeded by snapshot import terminates
 * the ancestry fold and finality read at C without pre-floor bodies, and a
 * position bound below the floor window is a deterministic pruned result.
 */
class FloorTerminatorReadTest {

    private final NetworkParameters params = TestParams.get();

    private static Sha256Hash hash(int seed) {
        byte[] bytes = new byte[32];
        bytes[0] = (byte) seed;
        return Sha256Hash.wrap(bytes);
    }

    private static byte[] terminator(Sha256Hash checkpoint, long cl, long epoch, long slot,
            long highestFinalizedEpoch) {
        SnapshotRecords.FloorTerminator.Header header =
                new SnapshotRecords.FloorTerminator.Header(checkpoint.getBytes(), cl, epoch, slot,
                        highestFinalizedEpoch, true);
        List<SnapshotRecords.FloorTerminator.BeaconRow> beacons = List.of(
                new SnapshotRecords.FloorTerminator.BeaconRow(checkpoint.getBytes(), cl, epoch,
                        true));
        List<SnapshotRecords.FloorTerminator.ConfirmedRow> confirmed = List.of(
                new SnapshotRecords.FloorTerminator.ConfirmedRow(hash(9).getBytes(), cl,
                        checkpoint.getBytes()));
        List<SnapshotRecords.FloorTerminator.EventRow> events = List.of(
                new SnapshotRecords.FloorTerminator.EventRow(cl - 2, hash(8).getBytes(), 'S',
                        new byte[] {1, 2, 3}, BigInteger.TEN, new byte[] {4}, hash(7).getBytes(),
                        0L, 1L, checkpoint.getBytes(), 0L, true));
        SnapshotRecords.FloorTerminator.DigestRow digest =
                new SnapshotRecords.FloorTerminator.DigestRow(hash(1).getBytes(),
                        hash(2).getBytes(), hash(3).getBytes(), hash(4).getBytes());
        return new SnapshotRecords.FloorTerminator(header, beacons, confirmed, events, digest)
                .toBytes();
    }

    private BlockStoreInterface storeWithFloor(Sha256Hash checkpoint, byte[] floor) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString())).thenAnswer(inv -> {
            String service = inv.getArgument(0);
            String key = inv.getArgument(1);
            if (AncestryCheckpointIndex.SERVICE.equals(service)
                    && key.equals(AncestryCheckpointIndex.floorKey(checkpoint))) {
                return floor;
            }
            return null;
        });
        return store;
    }

    @Test
    void foldTerminatesAtTheFloorTerminator() throws Exception {
        long slots = params.getSlotsPerEpoch();
        long cl = 10_000L;
        Sha256Hash c = hash(5);
        BlockStoreInterface store = storeWithFloor(c, terminator(c, cl, cl / slots, cl * slots,
                cl / slots - 1));

        // A read at/above the floor window uses the terminator and never reads
        // a pre-floor body.
        AncestryFold fold = AncestryFold.walk(c, -1L, store, params);
        assertTrue(fold.isComplete());
        assertEquals(cl, fold.positionOf(hash(9)));
        assertEquals(1, fold.beacons().size());
        // E| rows are exposed to the fact walk (walkFacts) for the checkpoint
        // index; the plain body walk only needs beacons/confirmed positions.
        AncestryCheckpointIndex.FloorTerminator floor =
                AncestryCheckpointIndex.loadFloor(store, c);
        assertEquals(1, floor.events().size());
    }

    @Test
    void positionBoundBelowTheFloorWindowIsPruned() throws Exception {
        long slots = params.getSlotsPerEpoch();
        long cl = 10_000L;
        Sha256Hash c = hash(6);
        BlockStoreInterface store = storeWithFloor(c, terminator(c, cl, cl / slots, cl * slots,
                cl / slots - 1));
        long below = cl - SnapshotConstants.wConfirmed(slots) - 1;
        assertThrows(AncestryFold.PrunedAncestryException.class,
                () -> AncestryFold.walk(c, below, store, params));
        AncestryFold inWindow = AncestryFold.walk(c, cl - SnapshotConstants.wConfirmed(slots),
                store, params);
        assertTrue(inWindow.isComplete());
    }

    @Test
    void finalityReadTerminatesAtTheFloorTerminator() throws Exception {
        long slots = params.getSlotsPerEpoch();
        long cl = 10_000L;
        long epoch = cl / slots;
        Sha256Hash c = hash(7);
        BlockStoreInterface store = storeWithFloor(c, terminator(c, cl, epoch, cl * slots,
                epoch - 1));
        CasperService.AncestryFinality fin = CasperService.finalityOnAncestry(c, cl, store, slots,
                epoch);
        assertTrue(fin.complete);
        assertEquals(epoch - 1, fin.highestFinalizedEpoch);
    }

    @Test
    void corruptFloorTerminatorDefers() throws Exception {
        Sha256Hash c = hash(8);
        BlockStoreInterface store = storeWithFloor(c, "V|2\nnot-a-record".getBytes(
                StandardCharsets.UTF_8));
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(store, c));
    }

    @Test
    void checkpointMismatchedTerminatorDefers() throws Exception {
        Sha256Hash c = hash(9);
        long cl = 10_000L;
        long slots = params.getSlotsPerEpoch();
        BlockStoreInterface store = storeWithFloor(c, terminator(hash(10), cl, cl / slots,
                cl * slots, cl / slots - 1));
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(store, c));
    }
}
