package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * R17 floor terminator derivation checks: B|/C|/E| rows are exactly the R15
 * windowed rows from canonical ancestry/brfact state (never tip guesses or
 * map-order dependent), and H|/anchor chainlength, slot and epoch boundaries
 * are derived deterministically from the checkpoint context.
 */
class SnapshotFloorTerminatorDerivationTest {

    private static final long SLOTS = 8L;

    private static byte[] h(int fill) {
        byte[] b = new byte[32];
        Arrays.fill(b, (byte) fill);
        return b;
    }

    private static StateTree.Leaf leaf(String domain, int i) {
        return new StateTree.Leaf(
                StateTree.keyMaterial(domain, new StateCodec.Writer().u64(i).toBytes()),
                ("value-" + i).getBytes(StandardCharsets.UTF_8));
    }

    private static CoverageManifest manifest() {
        return CoverageManifest.baseline(Map.of("core", 1, "lookback", 1));
    }

    private static SnapshotFloorAssembler.Bundle assemble(long chainlength, long slot, long epoch,
            long highestFinalizedEpoch) throws Exception {
        Map<String, List<StateTree.Leaf>> modules = new LinkedHashMap<>();
        List<StateTree.Leaf> core = new ArrayList<>();
        core.add(leaf("outputs", 0));
        core.add(leaf("outputs", 1));
        modules.put("core", core);
        List<StateTree.Leaf> lookback = new ArrayList<>();
        // Authenticated lookback evidence bound to this checkpoint: the
        // finality singleton and the checkpoint-epoch ckpt entry.
        byte[] finalizedHash = highestFinalizedEpoch >= 0L ? h(12) : new byte[32];
        lookback.add(new LookbackCodec.FinalityEntry(highestFinalizedEpoch, finalizedHash, true)
                .toLeaf());
        lookback.add(new LookbackCodec.HdrchainEntry(
                SnapshotConstants.expectedHeaderAnchorChainlength(chainlength, SLOTS), h(6))
                .toLeaf());
        long ckptBoundaryChainlength = Math.min(chainlength, epoch * SLOTS);
        byte[] ckptBoundaryHash = ckptBoundaryChainlength == chainlength ? h(4) : h(13);
        boolean ckptFinalized = epoch == 0L
                || (highestFinalizedEpoch >= 0L && epoch <= highestFinalizedEpoch);
        lookback.add(new LookbackCodec.CkptEntry(epoch, ckptBoundaryHash, ckptBoundaryChainlength,
                true, ckptFinalized).toLeaf());
        long checkpointSourceEpoch = highestFinalizedEpoch >= 0L && highestFinalizedEpoch < epoch
                ? highestFinalizedEpoch : -1L;
        lookback.add(new LookbackCodec.JustEntry(epoch, checkpointSourceEpoch,
                checkpointSourceEpoch >= 0L ? finalizedHash : new byte[32], epoch,
                ckptBoundaryHash, true).toLeaf());
        if (highestFinalizedEpoch >= 0L) {
            long finalizedBoundaryCl = Math.min(chainlength, highestFinalizedEpoch * SLOTS);
            lookback.add(new LookbackCodec.CkptEntry(highestFinalizedEpoch, finalizedHash,
                    finalizedBoundaryCl, true, true).toLeaf());
            long finalizedSourceEpoch = highestFinalizedEpoch > 0L
                    ? highestFinalizedEpoch - 1L : -1L;
            lookback.add(new LookbackCodec.JustEntry(highestFinalizedEpoch, finalizedSourceEpoch,
                    finalizedSourceEpoch >= 0L ? h(14) : new byte[32], highestFinalizedEpoch,
                    finalizedHash, true).toLeaf());
        }
        List<FloorTerminator.BeaconRow> beaconRows =
                List.of(new FloorTerminator.BeaconRow(h(4), chainlength, epoch, true));
        List<FloorTerminator.EventRow> eventRows = List.of(new FloorTerminator.EventRow(
                chainlength, h(9), 'A', h(10), BigInteger.ONE, h(11), null, 0L, epoch, h(4),
                0L, true));
        lookback.add(new LookbackCodec.FloorTermEntry(beaconRows, List.of(), eventRows).toLeaf());
        modules.put("lookback", lookback);

        StateSnapshotBuilder builder = new StateSnapshotBuilder("ordermatch", 0L, h(3), h(4),
                chainlength, slot, epoch, h(5), 2, manifest());
        for (Map.Entry<String, List<StateTree.Leaf>> e : modules.entrySet()) {
            builder.addModule(e.getKey(), 1, e.getValue());
        }
        StateSnapshotBuilder.Result built = builder.build();

        SnapshotFloorAssembler.Inputs inputs = new SnapshotFloorAssembler.Inputs(
                CoverageManifest.SCHEMA_VERSION, 2, h(5), 0L, "ordermatch", h(3), h(4),
                chainlength, slot, epoch, SLOTS, SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, h(6),
                modules, built, highestFinalizedEpoch, true,
                beaconRows,
                List.of(),
                eventRows);
        return SnapshotFloorAssembler.assemble(inputs);
    }

    @Test
    void headerChainAnchorBoundaryChainlengthDerivation() throws Exception {
        long w = SnapshotConstants.wConfirmed(SLOTS);
        long[][] cases = {
                { 0L, -1L },
                { w - 1L, -1L },
                { w, -1L },
                { w + 1L, 0L },
                { w + 2L, 1L },
                { 20_000L, 20_000L - w - 1L },
        };
        for (long[] c : cases) {
            long chainlength = c[0];
            long expectedAnchor = c[1];
            long epoch = chainlength / SLOTS;
            // slot at the epoch boundary and at the last slot of the epoch.
            long slot = epoch * SLOTS;
            SnapshotFloorAssembler.Bundle b = assemble(chainlength, slot, epoch,
                    Math.max(-1L, epoch - 1L));
            assertEquals(expectedAnchor, b.floor().headerAnchorChainlength,
                    "anchor chainlength for C.cl=" + chainlength);
            assertEquals(expectedAnchor, b.anchor().anchorChainlength);
            assertEquals(chainlength, b.floor().checkpointChainlength);
            assertEquals(chainlength, b.terminator().header.chainlength);
            assertEquals(epoch, b.terminator().header.epoch);
            assertEquals(slot, b.terminator().header.slot);
        }
    }

    @Test
    void checkpointSlotAndEpochBoundaryDerivationIsExact() throws Exception {
        // chainlength 7 -> epoch 0, chainlength 8 -> epoch 1, 15 -> epoch 1, 16 -> epoch 2
        long[][] cases = {
                { 0L, 0L, 0L },
                { 7L, 55L, 0L },
                { 8L, 64L, 1L },
                { 15L, 119L, 1L },
                { 16L, 128L, 2L },
        };
        for (long[] c : cases) {
            long chainlength = c[0];
            long slot = c[1];
            long epoch = c[2];
            SnapshotFloorAssembler.Bundle b = assemble(chainlength, slot, epoch,
                    epoch > 0 ? epoch - 1 : -1L);
            assertEquals(chainlength, b.floor().checkpointChainlength);
            assertEquals(slot, b.floor().checkpointSlot);
            assertEquals(epoch, b.floor().checkpointEpoch);
            FloorTerminator.Header header = b.terminator().header;
            assertEquals(chainlength, header.chainlength);
            assertEquals(slot, header.slot);
            assertEquals(epoch, header.epoch);
            assertEquals(epoch > 0 ? epoch - 1 : -1L, header.highestFinalizedEpoch);
            assertTrue(header.finalityComplete);
        }
    }

    @Test
    void beaconRowsAreWindowedAndDeterministicallyOrdered() {
        long cl = 5000L;
        long windowStart = cl - SnapshotConstants.wConfirmed(SLOTS);
        FloorTerminator.BeaconRow below = new FloorTerminator.BeaconRow(h(1), windowStart - 1,
                (windowStart - 1) / SLOTS, false);
        FloorTerminator.BeaconRow start = new FloorTerminator.BeaconRow(h(2), windowStart,
                windowStart / SLOTS, true);
        FloorTerminator.BeaconRow atC = new FloorTerminator.BeaconRow(h(3), cl, cl / SLOTS, false);
        FloorTerminator.BeaconRow aboveC = new FloorTerminator.BeaconRow(h(4), cl + 1,
                (cl + 1) / SLOTS, false);
        // Same chainlength ties are broken by unsigned beacon hash bytes.
        FloorTerminator.BeaconRow tieA = new FloorTerminator.BeaconRow(h(0x10), start.chainlength,
                start.epoch, false);
        FloorTerminator.BeaconRow tieB = new FloorTerminator.BeaconRow(h(0x20), start.chainlength,
                start.epoch, false);

        List<FloorTerminator.BeaconRow> out = SnapshotComputation.windowFloorBeacons(
                List.of(aboveC, atC, tieB, below, tieA, start), windowStart, cl);
        assertEquals(4, out.size());
        assertEquals(windowStart, out.get(0).chainlength);
        assertArrayEquals(h(2), out.get(0).beaconHash);
        assertArrayEquals(h(0x10), out.get(1).beaconHash);
        assertArrayEquals(h(0x20), out.get(2).beaconHash);
        assertEquals(cl, out.get(3).chainlength);
    }

    @Test
    void confirmedAndEventRowsAreWindowedAndDeterministicallyOrdered() {
        long cl = 5000L;
        long windowStart = cl - SnapshotConstants.wConfirmed(SLOTS);
        FloorTerminator.ConfirmedRow below = new FloorTerminator.ConfirmedRow(h(1),
                windowStart - 1, h(7));
        FloorTerminator.ConfirmedRow atStart = new FloorTerminator.ConfirmedRow(h(2), windowStart,
                h(7));
        FloorTerminator.ConfirmedRow atC = new FloorTerminator.ConfirmedRow(h(3), cl, h(7));
        FloorTerminator.ConfirmedRow above = new FloorTerminator.ConfirmedRow(h(4), cl + 1, h(7));
        FloorTerminator.ConfirmedRow samePosLowerHash = new FloorTerminator.ConfirmedRow(h(0x11),
                cl, h(7));
        List<FloorTerminator.ConfirmedRow> confirmed = SnapshotComputation.windowFloorConfirmed(
                List.of(above, atC, below, samePosLowerHash, atStart), windowStart, cl);
        assertEquals(3, confirmed.size());
        assertEquals(windowStart, confirmed.get(0).confirmingChainlength);
        assertEquals(cl, confirmed.get(1).confirmingChainlength);
        assertArrayEquals(h(3), confirmed.get(1).blockHash);
        assertArrayEquals(h(0x11), confirmed.get(2).blockHash);

        FloorTerminator.EventRow eventBelow = new FloorTerminator.EventRow(windowStart - 1, h(1),
                'S', h(9), BigInteger.ONE, h(10), null, 0L, 0L, h(7), 0L, true);
        FloorTerminator.EventRow eventAtStart = new FloorTerminator.EventRow(windowStart, h(2),
                'S', h(9), BigInteger.ONE, h(10), null, 0L, 0L, h(7), 0L, true);
        FloorTerminator.EventRow eventAtC = new FloorTerminator.EventRow(cl, h(3), 'S', h(9),
                BigInteger.ONE, h(10), null, 0L, 0L, h(7), 0L, true);
        FloorTerminator.EventRow eventAbove = new FloorTerminator.EventRow(cl + 1, h(4), 'S', h(9),
                BigInteger.ONE, h(10), null, 0L, 0L, h(7), 0L, true);
        FloorTerminator.EventRow eventTieKindA = new FloorTerminator.EventRow(cl, h(3), 'A', h(9),
                BigInteger.ONE, h(10), null, 0L, 0L, h(7), 0L, true);
        List<FloorTerminator.EventRow> events = SnapshotComputation.windowFloorEvents(
                List.of(eventAbove, eventAtC, eventBelow, eventTieKindA, eventAtStart),
                windowStart, cl);
        assertEquals(3, events.size());
        assertEquals(windowStart, events.get(0).position);
        assertEquals(cl, events.get(1).position);
        assertEquals('A', events.get(1).kind);
        assertEquals('S', events.get(2).kind);
    }
}
