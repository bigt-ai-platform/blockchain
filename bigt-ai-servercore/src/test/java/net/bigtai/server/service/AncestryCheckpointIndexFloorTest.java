package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.StateCodec;
import net.bigtai.store.BlockStoreInterface;

/**
 * Finding 6: the durable {@code floor_<C>} terminator loader validates through
 * the canonical {@link SnapshotFloorVerifier#verifyTerminator} rules (window
 * bounds, canonical row order, mandatory hashes and header ranges) and fails
 * closed with {@link TransientCheckException} instead of trusting a weakly
 * parsed record that then feeds consensus finality.
 */
class AncestryCheckpointIndexFloorTest {

    private static final long SLOTS = 8L;
    private static final long CL = 10_000L;
    private static final long EPOCH = CL / SLOTS;

    private static Sha256Hash hash(int seed) {
        byte[] bytes = new byte[32];
        bytes[0] = (byte) seed;
        bytes[31] = (byte) (seed * 3);
        return Sha256Hash.wrap(bytes);
    }

    private static String hex(byte[] value) {
        return java.util.HexFormat.of().formatHex(value);
    }

    private static String bRow(Sha256Hash beacon, long cl, long epoch, boolean epochStart) {
        return "B|" + hex(beacon.getBytes()) + "|" + cl + "|" + epoch + "|" + (epochStart ? "1" : "0")
                + "\n";
    }

    private static String cRow(Sha256Hash block, long confirmingCl, Sha256Hash beacon) {
        return "C|" + hex(block.getBytes()) + "|" + confirmingCl + "|"
                + (beacon == null ? "-" : hex(beacon.getBytes())) + "\n";
    }

    private static String eRow(long position, Sha256Hash block, char kind, Sha256Hash txHash,
            Sha256Hash beacon) {
        return "E|" + position + "|" + hex(block.getBytes()) + "|" + kind + "|"
                + hex(new byte[] { 1, 2, 3 }) + "|10|" + hex(new byte[] { 4 }) + "|"
                + (txHash == null ? "-" : hex(txHash.getBytes())) + "|0|1|"
                + (beacon == null ? "-" : hex(beacon.getBytes())) + "|0|1\n";
    }

    private static byte[] record(Sha256Hash checkpoint, long epoch, long highestFinalized,
            String rows) {
        StringBuilder sb = new StringBuilder();
        sb.append("V|2\n");
        sb.append("H|").append(hex(checkpoint.getBytes())).append('|').append(CL).append('|')
                .append(epoch).append('|').append(CL * SLOTS).append('|')
                .append(highestFinalized).append("|1\n");
        sb.append(rows);
        sb.append("D|").append(hex(hash(1).getBytes())).append('|')
                .append(hex(hash(2).getBytes())).append('|')
                .append(hex(hash(3).getBytes())).append('|')
                .append(hex(hash(4).getBytes())).append('\n');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static BlockStoreInterface storeWithFloor(Sha256Hash checkpoint, byte[] floor)
            throws Exception {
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
    void canonicalTerminatorLoadsAndKeepsBeaconOrder() throws Exception {
        Sha256Hash c = hash(5);
        // Two B| rows at the same chainlength: the canonical order is unsigned
        // beacon hash ascending, never a chainlength-only sort.
        Sha256Hash low = Sha256Hash.wrap(StateCodec.sha256("beacon-low".getBytes(
                StandardCharsets.UTF_8)));
        Sha256Hash high = Sha256Hash.wrap(StateCodec.sha256("beacon-high".getBytes(
                StandardCharsets.UTF_8)));
        Sha256Hash first = StateCodec.compareUnsigned(low.getBytes(), high.getBytes()) < 0
                ? low : high;
        Sha256Hash second = first == low ? high : low;
        byte[] floor = record(c, EPOCH, EPOCH - 1,
                bRow(first, CL, EPOCH, true) + bRow(second, CL, EPOCH, true));
        BlockStoreInterface store = storeWithFloor(c, floor);

        AncestryCheckpointIndex.FloorTerminator loaded =
                AncestryCheckpointIndex.loadFloor(store, c, SLOTS);
        assertEquals(2, loaded.beacons().size());
        assertArrayEquals(first.getBytes(), loaded.beacons().get(0).hash().getBytes(),
                "B| rows must stay in canonical BEACON_ORDER");
        assertArrayEquals(second.getBytes(), loaded.beacons().get(1).hash().getBytes());
    }

    @Test
    void nonCanonicalBeaconOrderDefers() throws Exception {
        Sha256Hash c = hash(6);
        Sha256Hash low = Sha256Hash.wrap(StateCodec.sha256("beacon-low".getBytes(
                StandardCharsets.UTF_8)));
        Sha256Hash high = Sha256Hash.wrap(StateCodec.sha256("beacon-high".getBytes(
                StandardCharsets.UTF_8)));
        Sha256Hash first = StateCodec.compareUnsigned(low.getBytes(), high.getBytes()) < 0
                ? low : high;
        Sha256Hash second = first == low ? high : low;
        // Reversed order inside the same chainlength.
        byte[] floor = record(c, EPOCH, EPOCH - 1,
                bRow(second, CL, EPOCH, true) + bRow(first, CL, EPOCH, true));
        BlockStoreInterface store = storeWithFloor(c, floor);
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(store, c, SLOTS));
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(store, c),
                "canonical ordering is slots-independent and always enforced");
    }

    @Test
    void windowViolatingRowsDeferWithTheChainSlotsPerEpoch() throws Exception {
        Sha256Hash c = hash(7);
        long belowWindow = CL - SnapshotConstants.wConfirmed(SLOTS) - 1;
        byte[] floor = record(c, EPOCH, EPOCH - 1, bRow(hash(20), belowWindow,
                belowWindow / SLOTS, false));
        BlockStoreInterface store = storeWithFloor(c, floor);
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(store, c, SLOTS),
                "a B| row below the R15 window must defer");
        // The slots-independent overload cannot compute the window; it still
        // validates every other canonical rule.
        AncestryCheckpointIndex.FloorTerminator loaded =
                AncestryCheckpointIndex.loadFloor(store, c);
        assertEquals(1, loaded.beacons().size());
    }

    @Test
    void wrongBeaconEpochDerivationDefersWithSlots() throws Exception {
        Sha256Hash c = hash(8);
        // B| row epoch disagrees with chainlength / slotsPerEpoch.
        byte[] floor = record(c, EPOCH, EPOCH - 1, bRow(hash(21), CL, EPOCH - 1, true));
        BlockStoreInterface store = storeWithFloor(c, floor);
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(store, c, SLOTS));
    }

    @Test
    void nullMandatoryHashesDefer() throws Exception {
        Sha256Hash c = hash(9);
        // C| row without a confirming beacon: the text codec accepts a "-"
        // field, the canonical rules refuse it.
        byte[] floor = record(c, EPOCH, EPOCH - 1,
                bRow(c, CL, EPOCH, true) + cRow(hash(30), CL, null));
        BlockStoreInterface store = storeWithFloor(c, floor);
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(store, c, SLOTS));
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(store, c));
    }

    @Test
    void nullableOptionalHashesLoadWithoutFailing() throws Exception {
        Sha256Hash c = hash(10);
        // txHash and confirmingBeacon are optional in the E| row format.
        byte[] floor = record(c, EPOCH, EPOCH - 1,
                bRow(c, CL, EPOCH, true) + eRow(CL - 2, hash(31), 'S', null, null));
        BlockStoreInterface store = storeWithFloor(c, floor);
        AncestryCheckpointIndex.FloorTerminator loaded =
                AncestryCheckpointIndex.loadFloor(store, c, SLOTS);
        assertEquals(1, loaded.events().size());
        assertNull(loaded.events().get(0).txHash());
        assertNull(loaded.events().get(0).confirmingBeacon());
    }

    @Test
    void headerRangeViolationsDefer() throws Exception {
        Sha256Hash c = hash(11);
        // highestFinalizedEpoch must stay strictly below the checkpoint epoch.
        byte[] floor = record(c, EPOCH, EPOCH, "");
        BlockStoreInterface store = storeWithFloor(c, floor);
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(store, c, SLOTS));
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(store, c));
    }

    @Test
    void duplicateBeaconIdentityDefers() throws Exception {
        Sha256Hash c = hash(12);
        byte[] floor = record(c, EPOCH, EPOCH - 1,
                bRow(hash(22), CL, EPOCH, true) + bRow(hash(22), CL, EPOCH, true));
        BlockStoreInterface store = storeWithFloor(c, floor);
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(store, c, SLOTS));
    }

    @Test
    void canonicalVerifierAcceptsTheSameRecord() throws Exception {
        Sha256Hash c = hash(13);
        byte[] floor = record(c, EPOCH, EPOCH - 1, bRow(c, CL, EPOCH, true));
        SnapshotFloorVerifier.verifyTerminator(
                net.bigtai.state.SnapshotRecords.FloorTerminator.fromBytes(floor), SLOTS);
        assertEquals(1, AncestryCheckpointIndex.loadFloor(storeWithFloor(c, floor), c, SLOTS)
                .beacons().size());
    }
}
