package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import net.bigtai.store.VerifiedFloorFixture;

/**
 * R17/§5.2: a verified floor terminator seeded by snapshot import terminates
 * the ancestry fold and finality read at C without pre-floor bodies, and a
 * position bound below the floor window is a deterministic pruned result. The
 * terminator is only usable through the current verified floor baseline
 * (U6): stale, orphan and corrupt records fail closed.
 */
class FloorTerminatorReadTest {

    private final NetworkParameters params = new TestParams();

    private static Sha256Hash hash(int seed) {
        byte[] bytes = new byte[32];
        bytes[0] = (byte) seed;
        return Sha256Hash.wrap(bytes);
    }

    private VerifiedFloorFixture fixture(Sha256Hash checkpoint, long cl, long epoch, long slot) {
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
        return new VerifiedFloorFixture(params, cl, epoch, slot, 0L, checkpoint,
                SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_LOCAL, beacons, confirmed, events)
                .seed();
    }

    @Test
    void foldTerminatesAtTheFloorTerminator() throws Exception {
        long slots = params.getSlotsPerEpoch();
        long cl = 10_000L;
        Sha256Hash c = hash(5);
        VerifiedFloorFixture f = fixture(c, cl, cl / slots, cl * slots);
        BlockStoreInterface store = f.store();

        // A read at/above the floor window uses the terminator and never reads
        // a pre-floor body. A locally produced floor with no lower history must
        // defer for live consensus; snapshot-root reads keep the window.
        assertThrows(TransientCheckException.class,
                () -> AncestryFold.walk(c, -1L, store, params));
        AncestryFold fold = AncestryFold.walkFromVerifiedFloor(c, -1L, store, params, 0L);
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
        VerifiedFloorFixture f = fixture(c, cl, cl / slots, cl * slots);
        BlockStoreInterface store = f.store();
        long below = cl - SnapshotConstants.wConfirmed(slots) - 1;
        assertThrows(AncestryFold.PrunedAncestryException.class,
                () -> AncestryFold.walkFromVerifiedFloor(c, below, store, params, 0L));
        AncestryFold inWindow = AncestryFold.walkFromVerifiedFloor(c,
                cl - SnapshotConstants.wConfirmed(slots), store, params, 0L);
        assertTrue(inWindow.isComplete());
    }

    @Test
    void finalityReadTerminatesAtTheFloorTerminator() throws Exception {
        long slots = params.getSlotsPerEpoch();
        long cl = 10_000L;
        long epoch = cl / slots;
        Sha256Hash c = hash(7);
        VerifiedFloorFixture f = fixture(c, cl, epoch, cl * slots);
        BlockStoreInterface store = f.store();
        CasperService.AncestryFinality fin = CasperService.finalityOnAncestry(c, cl, store, slots,
                epoch);
        assertTrue(fin.complete);
        assertEquals(epoch - 1, fin.highestFinalizedEpoch);
    }

    @Test
    void corruptFloorTerminatorDefers() throws Exception {
        Sha256Hash c = hash(8);
        long cl = 10_000L;
        long slots = params.getSlotsPerEpoch();
        VerifiedFloorFixture f = fixture(c, cl, cl / slots, cl * slots);
        f.seed();
        f.pos.put(AncestryCheckpointIndex.SERVICE + "/"
                        + AncestryCheckpointIndex.floorKey(c),
                "V|2\nnot-a-record".getBytes(StandardCharsets.UTF_8));
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(f.store(), c));
    }

    @Test
    void checkpointMismatchedTerminatorDefers() throws Exception {
        Sha256Hash c = hash(9);
        long cl = 10_000L;
        long slots = params.getSlotsPerEpoch();
        VerifiedFloorFixture f = fixture(c, cl, cl / slots, cl * slots);
        f.seed();
        // A terminator describing another checkpoint stored under c's key.
        VerifiedFloorFixture other = fixture(hash(10), cl, cl / slots, cl * slots);
        f.pos.put(AncestryCheckpointIndex.SERVICE + "/"
                        + AncestryCheckpointIndex.floorKey(c),
                other.terminator.toBytes());
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(f.store(), c));
    }
}
