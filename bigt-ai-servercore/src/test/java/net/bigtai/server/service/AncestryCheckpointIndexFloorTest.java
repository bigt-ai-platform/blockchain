package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.StateCodec;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.VerifiedFloorFixture;

/**
 * Finding 6 + U6: the durable {@code floor_<C>} terminator is only usable when
 * it belongs to the current verified floor baseline. Every canonical rule of
 * {@link SnapshotFloorVerifier#verifyTerminator} applies, stale/orphan
 * terminators are ignored (never used as a shortcut), and the current
 * terminator is bound to the authenticated lookback evidence and persisted
 * floor.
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
        return "B|" + hex(beacon.getBytes()) + "|" + cl + "|" + epoch + "|"
                + (epochStart ? "1" : "0") + "\n";
    }

    private static String cRow(Sha256Hash block, long confirmingCl, Sha256Hash beacon) {
        return "C|" + hex(block.getBytes()) + "|" + confirmingCl + "|"
                + (beacon == null ? "-" : hex(beacon.getBytes())) + "\n";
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

    private static NetworkParameters params() {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        return params;
    }

    private static VerifiedFloorFixture fixture(Sha256Hash checkpoint, long epoch,
            List<FloorTerminator.BeaconRow> beacons, List<FloorTerminator.ConfirmedRow> confirmed)
            throws Exception {
        return fixture(checkpoint, epoch, beacons, confirmed, 0L);
    }

    private static VerifiedFloorFixture fixture(Sha256Hash checkpoint, long epoch,
            List<FloorTerminator.BeaconRow> beacons, List<FloorTerminator.ConfirmedRow> confirmed,
            long eraId) throws Exception {
        return new VerifiedFloorFixture(params(), CL, epoch, CL * SLOTS, eraId, checkpoint,
                SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_LOCAL, beacons, confirmed,
                List.of()).seed();
    }

    private static void assertCanonicalRejected(byte[] raw) {
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verifyTerminator(FloorTerminator.fromBytes(raw), SLOTS));
    }

    private static VerifiedFloorFixture emptyFixture(Sha256Hash checkpoint) throws Exception {
        return fixture(checkpoint, EPOCH, List.of(), List.of());
    }

    private static void putRawTerminator(VerifiedFloorFixture f, Sha256Hash checkpoint,
            byte[] raw) {
        f.pos.put(AncestryCheckpointIndex.SERVICE + "/"
                + AncestryCheckpointIndex.floorKey(checkpoint), raw);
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
        VerifiedFloorFixture f = fixture(c, EPOCH,
                List.of(new FloorTerminator.BeaconRow(first.getBytes(), CL, EPOCH, true),
                        new FloorTerminator.BeaconRow(second.getBytes(), CL, EPOCH, true)),
                List.of());

        AncestryCheckpointIndex.FloorTerminator loaded =
                AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS);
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
        VerifiedFloorFixture f = emptyFixture(c);
        putRawTerminator(f, c, record(c, EPOCH, EPOCH - 1,
                bRow(second, CL, EPOCH, true) + bRow(first, CL, EPOCH, true)));
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS));
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(f.store(), c));
    }

    @Test
    void windowViolatingRowsDeferWithTheChainSlotsPerEpoch() throws Exception {
        Sha256Hash c = hash(7);
        long belowWindow = CL - SnapshotConstants.wConfirmed(SLOTS) - 1;
        VerifiedFloorFixture f = emptyFixture(c);
        putRawTerminator(f, c, record(c, EPOCH, EPOCH - 1,
                bRow(hash(20), belowWindow, belowWindow / SLOTS, false)));
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS),
                "a B| row below the R15 window must defer");
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(f.store(), c),
                "the slots-aware loader resolves slots from params and validates the window");
    }

    @Test
    void wrongBeaconEpochDerivationDefersWithSlots() throws Exception {
        Sha256Hash c = hash(8);
        // B| row epoch disagrees with chainlength / slotsPerEpoch.
        VerifiedFloorFixture f = emptyFixture(c);
        putRawTerminator(f, c, record(c, EPOCH, EPOCH - 1,
                bRow(hash(21), CL, EPOCH - 1, true)));
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS));
    }

    @Test
    void nullMandatoryHashesDefer() {
        Sha256Hash c = hash(9);
        // C| row without a confirming beacon: the text codec accepts a "-"
        // field, the canonical rules refuse it.
        assertCanonicalRejected(record(c, EPOCH, EPOCH - 1,
                bRow(c, CL, EPOCH, true) + cRow(hash(30), CL, null)));
    }

    @Test
    void nullableOptionalHashesLoadWithoutFailing() throws Exception {
        Sha256Hash c = hash(10);
        // txHash and confirmingBeacon are optional in the E| row format.
        FloorTerminator.EventRow event = new FloorTerminator.EventRow(CL - 2, hash(31).getBytes(),
                'S', new byte[] {1, 2, 3}, java.math.BigInteger.TEN, new byte[] {4}, null, 0L,
                1L, null, 0L, true);
        VerifiedFloorFixture f = new VerifiedFloorFixture(params(), CL, EPOCH, CL * SLOTS, 0L,
                c, SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_LOCAL,
                List.of(new FloorTerminator.BeaconRow(c.getBytes(), CL, EPOCH, true)), List.of(),
                List.of(event)).seed();
        AncestryCheckpointIndex.FloorTerminator loaded =
                AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS);
        assertEquals(1, loaded.events().size());
        assertNull(loaded.events().get(0).txHash());
        assertNull(loaded.events().get(0).confirmingBeacon());
    }

    @Test
    void headerRangeViolationsDefer() {
        Sha256Hash c = hash(11);
        // highestFinalizedEpoch must stay strictly below the checkpoint epoch.
        assertCanonicalRejected(record(c, EPOCH, EPOCH, ""));
    }

    @Test
    void duplicateBeaconIdentityDefers() throws Exception {
        Sha256Hash c = hash(12);
        VerifiedFloorFixture f = emptyFixture(c);
        putRawTerminator(f, c, record(c, EPOCH, EPOCH - 1,
                bRow(hash(22), CL, EPOCH, true) + bRow(hash(22), CL, EPOCH, true)));
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS));
    }

    @Test
    void canonicalVerifierAcceptsTheSameRecord() throws Exception {
        Sha256Hash c = hash(13);
        byte[] floor = record(c, EPOCH, EPOCH - 1, bRow(c, CL, EPOCH, true));
        SnapshotFloorVerifier.verifyTerminator(FloorTerminator.fromBytes(floor), SLOTS);
        VerifiedFloorFixture f = fixture(c, EPOCH,
                List.of(new FloorTerminator.BeaconRow(c.getBytes(), CL, EPOCH, true)),
                List.of());
        assertEquals(1, AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS).beacons().size());
    }

    // ------------------------------------------------------------------
    // U6 follow-up: the terminator loader threads the locally configured era
    // ------------------------------------------------------------------

    @Test
    void eraNVerifiedFloorTerminatorAcceptedWithConfiguredEra() throws Exception {
        Sha256Hash c = hash(60);
        VerifiedFloorFixture f = fixture(c, EPOCH,
                List.of(new FloorTerminator.BeaconRow(c.getBytes(), CL, EPOCH, true)),
                List.of(), 7L);

        assertEquals(CL, AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS, 7L)
                .chainlength());
        CasperService.AncestryFinality fin = CasperService.finalityOnAncestry(c, CL, f.store(),
                SLOTS, EPOCH, 7L);
        assertTrue(fin.complete, "configured-era finality read must use the shortcut");
        assertEquals(EPOCH - 1L, fin.highestFinalizedEpoch);
        AncestryFold fold = AncestryFold.walkFromVerifiedFloor(c, -1L, f.store(), params(), 7L);
        assertTrue(fold.isComplete(), "configured-era fold must use the floor terminator");
        assertEquals(1, fold.beacons().size());
    }

    @Test
    void eraMismatchRefusedWithoutPoisoningDeterministicWalk() throws Exception {
        Sha256Hash c = hash(61);
        VerifiedFloorFixture f = fixture(c, EPOCH,
                List.of(new FloorTerminator.BeaconRow(c.getBytes(), CL, EPOCH, true)),
                List.of(), 7L);

        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS, 0L),
                "an explicitly mismatched configured era must fail closed");
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS, 6L));

        // No locally established era: the non-default-era shortcut is not used
        // and the deterministic walk remains the fallback without throwing.
        assertNull(AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS));
        CasperService.AncestryFinality fin = CasperService.finalityOnAncestry(c, CL, f.store(),
                SLOTS, EPOCH);
        assertEquals(false, fin.complete);
        assertEquals(-1L, fin.highestFinalizedEpoch);

        // Era-0 behaviour is unchanged for both the legacy and explicit loaders.
        Sha256Hash e0 = hash(62);
        VerifiedFloorFixture zero = fixture(e0, EPOCH,
                List.of(new FloorTerminator.BeaconRow(e0.getBytes(), CL, EPOCH, true)),
                List.of(), 0L);
        assertEquals(CL, AncestryCheckpointIndex.loadFloor(zero.store(), e0, SLOTS, 0L)
                .chainlength());
        assertEquals(CL, AncestryCheckpointIndex.loadFloor(zero.store(), e0, SLOTS)
                .chainlength());
    }

    @Test
    void storeConfiguredEraIsUsedByNoEraLiveFinalityAndMismatchFailsClosed() throws Exception {
        Sha256Hash c = hash(63);
        VerifiedFloorFixture f = fixture(c, EPOCH,
                List.of(new FloorTerminator.BeaconRow(c.getBytes(), CL, EPOCH, true)),
                List.of(), 7L);
        // The store carries the node's configured era: no-era readers resolve it.
        f.snapshotExpectedEraId = 7L;
        CasperService.AncestryFinality fin = CasperService.finalityOnAncestry(c, CL, f.store(),
                SLOTS, EPOCH);
        assertTrue(fin.complete, "configured store era must accept the era-N floor");
        assertEquals(EPOCH - 1L, fin.highestFinalizedEpoch);

        // A configured era that disagrees with the floor fails closed.
        f.snapshotExpectedEraId = 0L;
        assertThrows(TransientCheckException.class,
                () -> CasperService.finalityOnAncestry(c, CL, f.store(), SLOTS, EPOCH));
    }

    // ------------------------------------------------------------------
    // U6: stale, orphan, unbound and tampered terminators are refused
    // ------------------------------------------------------------------

    @Test
    void staleTerminatorAtAnOrphanCheckpointIsNotUsedAsAShortcut() throws Exception {
        Sha256Hash current = hash(40);
        Sha256Hash orphan = hash(41);
        VerifiedFloorFixture f = fixture(current, EPOCH,
                List.of(new FloorTerminator.BeaconRow(current.getBytes(), CL, EPOCH, true)),
                List.of());
        // Seed a stale/orphan terminator for another checkpoint.
        VerifiedFloorFixture other = fixture(orphan, EPOCH,
                List.of(new FloorTerminator.BeaconRow(orphan.getBytes(), CL, EPOCH, true)),
                List.of());
        f.pos.put(AncestryCheckpointIndex.SERVICE + "/"
                        + AncestryCheckpointIndex.floorKey(orphan),
                other.terminator.toBytes());
        assertNull(AncestryCheckpointIndex.loadFloor(f.store(), orphan, SLOTS),
                "an orphan terminator must not authorize a finality shortcut");
        // The deterministic walk has no bodies for the orphan and fails closed
        // rather than accepting the orphan terminator's finality.
        CasperService.AncestryFinality fin = CasperService.finalityOnAncestry(orphan, CL,
                f.store(), SLOTS, EPOCH);
        assertEquals(false, fin.complete);
        // The current verified floor still loads.
        assertEquals(CL, AncestryCheckpointIndex.loadFloor(f.store(), current, SLOTS)
                .chainlength());
    }

    @Test
    void terminatorWithoutAnyCurrentFloorFailsClosed() throws Exception {
        Sha256Hash c = hash(42);
        VerifiedFloorFixture f = fixture(c, EPOCH,
                List.of(new FloorTerminator.BeaconRow(c.getBytes(), CL, EPOCH, true)),
                List.of());
        f.pos.remove("snapfloor/floor");
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(f.store(), c, SLOTS));
    }

    @Test
    void tamperedTerminatorFinalityAndDigestFailClosed() throws Exception {
        Sha256Hash c = hash(43);
        List<FloorTerminator.BeaconRow> rows =
                List.of(new FloorTerminator.BeaconRow(c.getBytes(), CL, EPOCH, true));

        // Tampered H| highestFinalizedEpoch: not bound to lookback:finality.
        VerifiedFloorFixture finality = fixture(c, EPOCH, rows, List.of());
        FloorTerminator tamperedFinality = new FloorTerminator(
                new FloorTerminator.Header(c.getBytes(), CL, EPOCH, CL * SLOTS, EPOCH - 2,
                        true),
                finality.terminator.beacons, finality.terminator.confirmed,
                finality.terminator.events, finality.terminator.digest);
        finality.pos.put(AncestryCheckpointIndex.SERVICE + "/"
                        + AncestryCheckpointIndex.floorKey(c),
                tamperedFinality.toBytes());
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(finality.store(), c, SLOTS),
                "a tampered H| finality line must not authorize the finality shortcut");

        // Tampered D| digest row: not bound to lookback:floorterm/floor.
        VerifiedFloorFixture digest = fixture(c, EPOCH, rows, List.of());
        FloorTerminator tamperedDigest = new FloorTerminator(digest.terminator.header,
                digest.terminator.beacons, digest.terminator.confirmed,
                digest.terminator.events,
                new FloorTerminator.DigestRow(hash(50).getBytes(),
                        digest.terminator.digest.snapshotId,
                        digest.terminator.digest.snapshotCommitment,
                        digest.terminator.digest.coverageDigest));
        digest.pos.put(AncestryCheckpointIndex.SERVICE + "/"
                        + AncestryCheckpointIndex.floorKey(c), tamperedDigest.toBytes());
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(digest.store(), c, SLOTS),
                "a tampered D| binding must be refused");

        // Tampered rows: a row not carried by the authenticated lookback:floorterm leaf.
        VerifiedFloorFixture tamperedRows = fixture(c, EPOCH, rows, List.of());
        FloorTerminator rowTampered = new FloorTerminator(tamperedRows.terminator.header,
                List.of(new FloorTerminator.BeaconRow(hash(51).getBytes(), CL, EPOCH, true)),
                List.of(), List.of(), tamperedRows.terminator.digest);
        tamperedRows.pos.put(AncestryCheckpointIndex.SERVICE + "/"
                        + AncestryCheckpointIndex.floorKey(c), rowTampered.toBytes());
        assertThrows(TransientCheckException.class,
                () -> AncestryCheckpointIndex.loadFloor(tamperedRows.store(), c, SLOTS));
    }
}
