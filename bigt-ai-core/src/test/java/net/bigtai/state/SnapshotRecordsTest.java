package net.bigtai.state;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembership.MembershipModule;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage.ImageLeaf;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.FloorTerminator.BeaconRow;
import net.bigtai.state.SnapshotRecords.FloorTerminator.ConfirmedRow;
import net.bigtai.state.SnapshotRecords.FloorTerminator.DigestRow;
import net.bigtai.state.SnapshotRecords.FloorTerminator.EventRow;
import net.bigtai.state.SnapshotRecords.FloorTerminator.Header;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.ImportJournal.StoreEntry;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor.ModuleEntry;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.StateCodec.MalformedEncodingException;

class SnapshotRecordsTest {

    private static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed + i);
        }
        return out;
    }

    private static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) {
                md.update(p);
            }
            return md.digest();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static byte[] u32(long v) {
        return new byte[] { (byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v };
    }

    private static byte[] u64(long v) {
        byte[] out = new byte[8];
        for (int i = 7; i >= 0; i--) {
            out[i] = (byte) (v & 0xFF);
            v >>>= 8;
        }
        return out;
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] keyMaterial(String domainTag, byte[] keyBytes) {
        byte[] tag = utf8(domainTag);
        byte[] out = new byte[2 + tag.length + keyBytes.length];
        out[0] = (byte) (tag.length >>> 8);
        out[1] = (byte) tag.length;
        System.arraycopy(tag, 0, out, 2, tag.length);
        System.arraycopy(keyBytes, 0, out, 2 + tag.length, keyBytes.length);
        return out;
    }

    private static byte[] hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] append(byte[] original, int value) {
        byte[] out = Arrays.copyOf(original, original.length + 1);
        out[out.length - 1] = (byte) value;
        return out;
    }

    private static SnapshotFloor floor(int floorSource, List<ModuleEntry> modules) {
        return new SnapshotFloor(
                SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L, hash(1), 7L, "bigt-test",
                hash(2), hash(3), 5000L, 4000L, 625L,
                hash(4),
                floorSource == 0 ? new byte[32] : hash(5),
                floorSource == 0 ? new byte[32] : hash(6),
                hash(7), modules, 311L, hash(8), floorSource, 1);
    }

    private static ModuleEntry localModule(String name) {
        return new ModuleEntry(name, 1L, hash(20), new byte[32], 5L, 0L);
    }

    private static ModuleEntry snapshotModule(String name) {
        return new ModuleEntry(name, 1L, hash(20), hash(21), 5L, 2L);
    }

    @Test
    void stateRootMatchesManualCanonicalBytes() {
        List<ModuleEntry> entries = new ArrayList<>();
        entries.add(new ModuleEntry("zeta", 1L, hash(30), new byte[32], 0L, 0L));
        entries.add(new ModuleEntry("alpha", 1L, hash(31), new byte[32], 0L, 0L));
        entries.add(new ModuleEntry("lookback", 1L, hash(32), new byte[32], 0L, 0L));

        byte[] body = concat(
                u32(3),
                u32(5), utf8("alpha"), hash(31),
                u32(8), utf8("lookback"), hash(32),
                u32(4), utf8("zeta"), hash(30));
        byte[] expected = sha256(utf8("BIGT-STATE-V1"), body);
        assertArrayEquals(expected, SnapshotRecords.stateRoot(entries));

        java.util.Map<String, byte[]> map = new java.util.LinkedHashMap<>();
        map.put("zeta", hash(30));
        map.put("alpha", hash(31));
        map.put("lookback", hash(32));
        assertArrayEquals(expected, SnapshotRecords.stateRoot(map));
    }

    @Test
    void keySetDigestMatchesManualBytes() {
        byte[] k1 = hash(40);
        byte[] k2 = hash(60);
        byte[] expected = sha256(
                utf8("BIGT-FLOORMEM-V1"),
                u32(4), utf8("core"),
                u64(2),
                k1, k2);
        assertArrayEquals(expected, SnapshotRecords.keySetDigest("core", 2L, List.of(k1, k2)));
        assertThrows(MalformedEncodingException.class,
                () -> SnapshotRecords.keySetDigest("core", 2L, List.of(k2, k1)));
    }

    @Test
    void snapshotFloorSourceZeroRoundTripAndConditionalRules() {
        // fixture: floorSource 0 must have zero chunk fields
        SnapshotFloor local = floor(0, List.of(
                new ModuleEntry("core", 1L, hash(20), new byte[32], 5L, 0L),
                new ModuleEntry("lookback", 1L, hash(22), new byte[32], 3L, 0L)));
        byte[] bytes = local.encode();
        SnapshotFloor decoded = SnapshotFloor.decode(bytes);
        assertEquals(0, decoded.floorSource);
        assertEquals(1, decoded.flags);
        assertEquals(311L, decoded.headerAnchorChainlength);
        assertEquals(2, decoded.modules.size());
        assertEquals("core", decoded.modules.get(0).name);
        assertEquals("lookback", decoded.modules.get(1).name);
        assertArrayEquals(hash(7), decoded.stateCoverageDigest);
        assertThrows(MalformedEncodingException.class,
                () -> SnapshotFloor.decode(append(bytes, 0)));

        // Non-zero snapshotId or commitment with floorSource=0 fails closed.
        SnapshotFloor badId = new SnapshotFloor(
                SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L, hash(1), 7L, "bigt-test",
                hash(2), hash(3), 5000L, 4000L, 625L, hash(4), hash(5), new byte[32],
                hash(7), List.of(localModule("core")), 311L, hash(8), 0, 1);
        assertThrows(MalformedEncodingException.class, badId::encode);

        // Non-zero chunkManifestRoot/chunkCount with floorSource=0 fails closed.
        SnapshotFloor badChunkRoot = floor(0, List.of(snapshotModule("core")));
        assertThrows(MalformedEncodingException.class, badChunkRoot::encode);
        SnapshotFloor badChunkCount = floor(0, List.of(
                new ModuleEntry("core", 1L, hash(20), new byte[32], 5L, 2L)));
        assertThrows(MalformedEncodingException.class, badChunkCount::encode);

        // Reserved flags and clear verified bit fail closed.
        SnapshotFloor reserved = new SnapshotFloor(
                SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L, hash(1), 7L, "bigt-test",
                hash(2), hash(3), 5000L, 4000L, 625L, hash(4), new byte[32], new byte[32],
                hash(7), List.of(localModule("core")), 311L, hash(8), 0, 3);
        assertThrows(MalformedEncodingException.class, reserved::encode);
        SnapshotFloor clearVerified = new SnapshotFloor(
                SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L, hash(1), 7L, "bigt-test",
                hash(2), hash(3), 5000L, 4000L, 625L, hash(4), new byte[32], new byte[32],
                hash(7), List.of(localModule("core")), 311L, hash(8), 0, 0);
        assertThrows(MalformedEncodingException.class, clearVerified::encode);

        // The exact header anchor chainlength is chain-parameter dependent
        // (slotsPerEpoch) and is enforced by SnapshotFloorVerifier against the
        // verified ChainIdentity rather than by this structural record.
        SnapshotFloor otherSlots = new SnapshotFloor(
                SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L, hash(1), 7L, "bigt-test",
                hash(2), hash(3), 5000L, 4000L, 625L, hash(4), new byte[32], new byte[32],
                hash(7), List.of(localModule("core")), 310L, hash(8), 0, 1);
        assertArrayEquals(hash(8), SnapshotFloor.decode(otherSlots.encode()).headerChainDigest);
    }

    @Test
    void snapshotFloorSourceOneRoundTripAndConditionalRules() {
        SnapshotFloor snapshot = floor(1, List.of(
                snapshotModule("lookback"), snapshotModule("core")));
        byte[] bytes = snapshot.encode();
        SnapshotFloor decoded = SnapshotFloor.decode(bytes);
        assertEquals(1, decoded.floorSource);
        assertEquals("core", decoded.modules.get(0).name);
        assertEquals("lookback", decoded.modules.get(1).name);
        assertArrayEquals(hash(5), decoded.snapshotId);
        assertArrayEquals(hash(6), decoded.snapshotCommitment);
        assertThrows(MalformedEncodingException.class,
                () -> SnapshotFloor.decode(append(bytes, 1)));

        // Zero snapshotId/commitment with floorSource=1 fails closed.
        SnapshotFloor zeroId = new SnapshotFloor(
                SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L, hash(1), 7L, "bigt-test",
                hash(2), hash(3), 5000L, 4000L, 625L, hash(4), new byte[32], hash(6),
                hash(7), List.of(snapshotModule("core")), 311L, hash(8), 1, 1);
        assertThrows(MalformedEncodingException.class, zeroId::encode);
        SnapshotFloor zeroCommit = new SnapshotFloor(
                SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L, hash(1), 7L, "bigt-test",
                hash(2), hash(3), 5000L, 4000L, 625L, hash(4), hash(5), new byte[32],
                hash(7), List.of(snapshotModule("core")), 311L, hash(8), 1, 1);
        assertThrows(MalformedEncodingException.class, zeroCommit::encode);

        // Zero chunkManifestRoot or chunkCount with floorSource=1 fails closed.
        SnapshotFloor zeroManifestRoot = floor(1, List.of(
                new ModuleEntry("core", 1L, hash(20), new byte[32], 5L, 2L)));
        assertThrows(MalformedEncodingException.class, zeroManifestRoot::encode);
        SnapshotFloor zeroChunkCount = floor(1, List.of(
                new ModuleEntry("core", 1L, hash(20), hash(21), 5L, 0L)));
        assertThrows(MalformedEncodingException.class, zeroChunkCount::encode);

        // A canonical zero-leaf snapshot module carries chunkCount=0 and is
        // allowed, but zero leaves with claimed chunks is not.
        SnapshotFloor emptyModule = floor(1, List.of(new ModuleEntry("core", 1L,
                StateTree.EMPTY_ROOT, StateTree.chunkManifestRoot("core", List.of()), 0L, 0L)));
        byte[] emptyBytes = emptyModule.encode();
        SnapshotFloor emptyDecoded = SnapshotFloor.decode(emptyBytes);
        assertEquals(0L, emptyDecoded.modules.get(0).leafCount);
        assertEquals(0L, emptyDecoded.modules.get(0).chunkCount);
        assertArrayEquals(StateTree.EMPTY_ROOT, emptyDecoded.modules.get(0).root);
        SnapshotFloor emptyWithChunks = floor(1, List.of(new ModuleEntry("core", 1L,
                StateTree.EMPTY_ROOT, StateTree.chunkManifestRoot("core", List.of()), 0L, 1L)));
        assertThrows(MalformedEncodingException.class, emptyWithChunks::encode);

        // Invalid floorSource fails closed.
        SnapshotFloor badSource = new SnapshotFloor(
                SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L, hash(1), 7L, "bigt-test",
                hash(2), hash(3), 5000L, 4000L, 625L, hash(4), hash(5), hash(6),
                hash(7), List.of(snapshotModule("core")), 311L, hash(8), 2, 1);
        assertThrows(MalformedEncodingException.class, badSource::encode);
    }

    @Test
    void floorMembershipRoundTripSortedModulesAndTrailingRejection() {
        List<MembershipModule> modules = new ArrayList<>();
        modules.add(new MembershipModule("lookback", hash(50), 3L, 150L, hash(51)));
        modules.add(new MembershipModule("core", hash(52), 5L, 250L, hash(53)));
        FloorMembership membership = new FloorMembership(hash(54), hash(55), 5000L, modules);
        byte[] bytes = membership.encode();
        FloorMembership decoded = FloorMembership.decode(bytes);
        assertEquals(2, decoded.modules.size());
        assertEquals("core", decoded.modules.get(0).moduleName);
        assertEquals("lookback", decoded.modules.get(1).moduleName);
        assertEquals(5000L, decoded.floorChainlength);
        assertArrayEquals(hash(53), decoded.modules.get(0).keySetDigest);
        assertThrows(MalformedEncodingException.class,
                () -> FloorMembership.decode(append(bytes, 0)));

        FloorMembership duplicate = new FloorMembership(hash(54), hash(55), 5000L, List.of(
                new MembershipModule("core", hash(52), 5L, 250L, hash(53)),
                new MembershipModule("core", hash(50), 3L, 150L, hash(51))));
        assertThrows(MalformedEncodingException.class, duplicate::encode);
    }

    @Test
    void floorMembershipImageSizeFormulaOrderingAndDuplicates() {
        byte[] k1 = keyMaterial("blocks", new byte[] { 1 });
        byte[] k2 = keyMaterial("blocks", new byte[] { 2, 3 });
        byte[] k3 = keyMaterial("lookback:ckpt", new byte[0]);

        List<ImageLeaf> unsorted = List.of(
                new ImageLeaf(k3, hash(60)),
                new ImageLeaf(k1, hash(61)),
                new ImageLeaf(k2, hash(62)));

        byte[] sortedBytes = new FloorMembershipImage(hash(70), unsorted).encode("core");
        long expectedSize = 42L + (36L + k1.length) + (36L + k2.length) + (36L + k3.length);
        assertEquals(expectedSize, sortedBytes.length);
        assertEquals(expectedSize, FloorMembershipImage.encodedSize(unsorted));

        FloorMembershipImage decoded = FloorMembershipImage.decode(sortedBytes, "core");
        assertEquals(3L, decoded.leafCount);
        assertEquals(3, decoded.leaves.size());
        byte[] previous = null;
        for (ImageLeaf leaf : decoded.leaves) {
            byte[] keyHash = SnapshotRecords.floorKeyHash("core", leaf.keyMaterial);
            if (previous != null) {
                assertTrue(StateCodec.compareUnsigned(previous, keyHash) < 0);
            }
            previous = keyHash;
        }
        // Structural decode also succeeds.
        assertEquals(3, FloorMembershipImage.decode(sortedBytes).leaves.size());

        // Trailing byte and a broken size formula are rejected.
        assertThrows(MalformedEncodingException.class,
                () -> FloorMembershipImage.decode(append(sortedBytes, 0)));

        // Structural encode keeps the caller order; strict decode rejects unsorted keys.
        byte[] unsortedBytes = new FloorMembershipImage(hash(70), unsorted).encode();
        assertThrows(MalformedEncodingException.class,
                () -> FloorMembershipImage.decode(unsortedBytes, "core"));

        // Duplicate keyMaterial is rejected by namespace-aware encode and strict decode.
        List<ImageLeaf> duplicateLeaves = List.of(
                new ImageLeaf(k1, hash(61)),
                new ImageLeaf(k1, hash(62)));
        assertThrows(MalformedEncodingException.class,
                () -> new FloorMembershipImage(hash(70), duplicateLeaves).encode("core"));
        byte[] duplicateBytes = new FloorMembershipImage(hash(70), duplicateLeaves).encode();
        assertThrows(MalformedEncodingException.class,
                () -> FloorMembershipImage.decode(duplicateBytes, "core"));

        // An out-of-order list sorted by keyHash differs from keyMaterial order.
        List<ImageLeaf> byHash = new ArrayList<>(unsorted);
        byHash.sort(Comparator.comparing(
                leaf -> SnapshotRecords.floorKeyHash("core", leaf.keyMaterial),
                StateCodec::compareUnsigned));
        byte[] byHashBytes = new FloorMembershipImage(hash(70), byHash).encode();
        assertTrue(Arrays.equals(sortedBytes, byHashBytes));
    }

    @Test
    void headerChainAnchorRoundTripKeySuffixAndValidation() {
        HeaderChainAnchor anchor = new HeaderChainAnchor(5000L, hash(80), 311L, hash(81));
        byte[] bytes = anchor.encode();
        HeaderChainAnchor decoded = HeaderChainAnchor.decode(bytes);
        assertEquals(5000L, decoded.checkpointChainlength);
        assertArrayEquals(hash(80), decoded.checkpointHash);
        assertEquals(311L, decoded.anchorChainlength);
        assertArrayEquals(hash(81), decoded.headerChainDigest);
        assertEquals("311", decoded.keySuffix());
        assertEquals("hdranchain_311", HeaderChainAnchor.stateKey(311L));
        HeaderChainAnchor.decode(bytes, "311");
        assertThrows(MalformedEncodingException.class,
                () -> HeaderChainAnchor.decode(bytes, "310"));
        assertThrows(MalformedEncodingException.class,
                () -> HeaderChainAnchor.decode(append(bytes, 0)));
        // Anchor chainlength is chain-parameter dependent; structural encode
        // accepts it and the verifier checks it against slotsPerEpoch.
        assertArrayEquals(hash(81),
                HeaderChainAnchor.decode(new HeaderChainAnchor(5000L, hash(80), 310L, hash(81))
                        .encode()).headerChainDigest);
    }

    @Test
    void stagingHashesMatchManualCanonicalBytes() {
        StagedRow row1 = new StagedRow("blocks", new byte[] { 5 }, new byte[] { 6 });
        StagedRow row2 = new StagedRow("blocks", new byte[] { 1, 0 }, new byte[] { 7 });
        StagedRow row3 = new StagedRow("pos_state:pos", new byte[] { 1, 2 }, new byte[] { 3 });

        // Row hash manual vector.
        byte[] expectedRow1 = sha256(
                utf8("BIGT-STAGE-ROW-V1"),
                u32(6), utf8("blocks"),
                u32(1), new byte[] { 5 },
                u32(1), new byte[] { 6 });
        assertArrayEquals(expectedRow1, row1.rowHash);

        // Sorted order: blocks/{1,0}, blocks/{5}, pos_state:pos/{1,2}.
        byte[] body = concat(
                u32(6), utf8("blocks"), u32(2), new byte[] { 1, 0 }, row2.rowHash,
                u32(6), utf8("blocks"), u32(1), new byte[] { 5 }, row1.rowHash,
                u32(13), utf8("pos_state:pos"), u32(2), new byte[] { 1, 2 }, row3.rowHash);
        byte[] expected = sha256(utf8("BIGT-STAGE-V1"), body);
        assertArrayEquals(expected, SnapshotRecords.stagedHash(List.of(row1, row3, row2)));
        assertArrayEquals(expected, SnapshotRecords.stagedHash(List.of(row2, row1, row3)));
        assertThrows(MalformedEncodingException.class,
                () -> SnapshotRecords.stagedHash(List.of(row1, row1)));
    }

    @Test
    void importJournalRoundTripPhaseAndStagedHash() {
        List<StagedRow> rows = List.of(
                new StagedRow("blocks", new byte[] { 1 }, new byte[] { 2 }),
                new StagedRow("blocks", new byte[] { 3 }, new byte[] { 4 }));
        byte[] stagedHash = SnapshotRecords.stagedHash(rows);

        ImportJournal journal = new ImportJournal(
                ImportJournal.PHASE_COMMITTED, hash(90), hash(91), 5000L, 4000L, 625L,
                hash(92), hash(93),
                List.of(
                        new StoreEntry("module:orders", 2L, stagedHash),
                        new StoreEntry("core", 1L, hash(94))));
        byte[] bytes = journal.encode();
        ImportJournal decoded = ImportJournal.decode(bytes);
        assertEquals(ImportJournal.PHASE_COMMITTED, decoded.phase);
        assertEquals(2, decoded.stores.size());
        assertEquals("core", decoded.stores.get(0).storeName);
        assertEquals("module:orders", decoded.stores.get(1).storeName);
        assertArrayEquals(stagedHash, decoded.stores.get(1).stagedHash);
        assertEquals(2L, decoded.stores.get(1).stagedRowCount);
        assertThrows(MalformedEncodingException.class,
                () -> ImportJournal.decode(append(bytes, 0)));

        ImportJournal badPhase = new ImportJournal(
                4, hash(90), hash(91), 5000L, 4000L, 625L, hash(92), hash(93), List.of());
        assertThrows(MalformedEncodingException.class, badPhase::encode);

        ImportJournal duplicateStore = new ImportJournal(
                ImportJournal.PHASE_PREPARED, hash(90), hash(91), 5000L, 4000L, 625L,
                hash(92), hash(93), List.of(
                        new StoreEntry("core", 1L, hash(94)),
                        new StoreEntry("core", 1L, hash(94))));
        assertThrows(MalformedEncodingException.class, duplicateStore::encode);
    }

    @Test
    void floorTerminatorExactLineFormatAndRoundTrip() {
        byte[] beacon = hash(100);
        byte[] block = hash(101);
        byte[] confirmBeacon = hash(102);
        byte[] pubkey = new byte[] { (byte) 0xaa, (byte) 0xbb, (byte) 0xcc, (byte) 0xdd };
        byte[] creds = hash(103);
        byte[] tx = hash(104);
        byte[] eventBlock = hash(105);

        FloorTerminator terminator = new FloorTerminator(
                new Header(hash(110), 5000L, 625L, 4000L, 624L, true),
                List.of(new BeaconRow(beacon, 4999L, 624L, true)),
                List.of(new ConfirmedRow(block, 5000L, confirmBeacon)),
                List.of(new EventRow(4000L, eventBlock, 'A', pubkey, new BigInteger("123456"),
                        creds, tx, 12L, 624L, confirmBeacon, 3L, true)),
                new DigestRow(hash(120), hash(121), hash(122), hash(123)));

        String expected = "V|2\n"
                + "H|" + new String(hex(hash(110))) + "|5000|625|4000|624|1\n"
                + "B|" + new String(hex(beacon)) + "|4999|624|1\n"
                + "C|" + new String(hex(block)) + "|5000|" + new String(hex(confirmBeacon)) + "\n"
                + "E|4000|" + new String(hex(eventBlock)) + "|A|" + new String(hex(pubkey))
                + "|123456|" + new String(hex(creds)) + "|" + new String(hex(tx))
                + "|12|624|" + new String(hex(confirmBeacon)) + "|3|1\n"
                + "D|" + new String(hex(hash(120))) + "|" + new String(hex(hash(121)))
                + "|" + new String(hex(hash(122))) + "|" + new String(hex(hash(123))) + "\n";
        assertEquals(expected, terminator.toLine());
        assertEquals("floor_" + new String(hex(hash(110))), terminator.floorKey());

        FloorTerminator parsed = FloorTerminator.fromLine(terminator.toLine());
        assertEquals(5000L, parsed.header.chainlength);
        assertEquals(625L, parsed.header.epoch);
        assertEquals(4000L, parsed.header.slot);
        assertEquals(624L, parsed.header.highestFinalizedEpoch);
        assertEquals(1, parsed.beacons.size());
        assertEquals(1, parsed.confirmed.size());
        assertEquals(1, parsed.events.size());
        assertArrayEquals(pubkey, parsed.events.get(0).pubkey);
        assertEquals(new BigInteger("123456"), parsed.events.get(0).amount);
        assertArrayEquals(hash(123), parsed.digest.coverageDigest);
        // Parser accepts a missing final newline too.
        FloorTerminator.fromLine(expected.substring(0, expected.length() - 1));
        assertArrayEquals(terminator.toBytes(), FloorTerminator.fromBytes(terminator.toBytes()).toBytes());

        // Nullable byte fields serialize as '-' and parse back as null.
        FloorTerminator nullable = new FloorTerminator(
                new Header(hash(130), 10L, 1L, 0L, 0L, true),
                List.of(),
                List.of(new ConfirmedRow(block, 10L, null)),
                List.of(new EventRow(1L, eventBlock, 'S', null, BigInteger.ZERO, null, null,
                        0L, 0L, null, 0L, false)),
                new DigestRow(new byte[32], new byte[32], new byte[32], hash(131)));
        String nullableLine = nullable.toLine();
        assertTrue(nullableLine.contains("C|" + new String(hex(block)) + "|10|-\n"));
        assertTrue(nullableLine.contains("|S|-|0|-|-|0|0|-|0|0\n"));
        // Null amounts canonicalize to zero in memory and in the V|2 line.
        FloorTerminator nullAmountTerminator = new FloorTerminator(
                new Header(hash(130), 10L, 1L, 0L, 0L, true),
                List.of(),
                List.of(new ConfirmedRow(block, 10L, null)),
                List.of(new EventRow(1L, eventBlock, 'S', null, null, null, null,
                        0L, 0L, null, 0L, false)),
                new DigestRow(new byte[32], new byte[32], new byte[32], hash(131)));
        assertEquals(BigInteger.ZERO, nullAmountTerminator.events.get(0).amount);
        assertArrayEquals(nullable.toBytes(), nullAmountTerminator.toBytes());
        FloorTerminator parsedNullable = FloorTerminator.fromLine(nullableLine);
        assertNull(parsedNullable.confirmed.get(0).confirmingBeacon);
        assertNull(parsedNullable.events.get(0).pubkey);
        assertNull(parsedNullable.events.get(0).txHash);
        assertArrayEquals(new byte[32], parsedNullable.digest.snapshotId);
    }

    @Test
    void floorTerminatorRejectsMalformedLinesAndFlags() {
        String valid = new FloorTerminator(
                new Header(hash(140), 5000L, 625L, 4000L, 624L, true),
                List.of(),
                List.of(),
                List.of(),
                new DigestRow(hash(141), new byte[32], new byte[32], hash(142))).toLine();

        assertThrows(MalformedEncodingException.class,
                () -> FloorTerminator.fromLine(valid.replaceFirst("V\\|2", "V|1")));
        assertThrows(MalformedEncodingException.class,
                () -> FloorTerminator.fromLine(valid + "\n"));
        assertThrows(MalformedEncodingException.class,
                () -> FloorTerminator.fromLine(valid.replace("|624|1\n", "|624|0\n")));
        assertThrows(MalformedEncodingException.class,
                () -> FloorTerminator.fromLine(valid.replace("|624|1\n", "|624|2\n")));
        assertThrows(MalformedEncodingException.class,
                () -> FloorTerminator.fromLine(valid + "X|junk\n"));
        assertThrows(MalformedEncodingException.class,
                () -> FloorTerminator.fromLine(valid.replace("\n", "\n\n")));
        assertThrows(MalformedEncodingException.class,
                () -> FloorTerminator.fromLine(valid.replace(
                        new String(hex(hash(140))), "zz")));
        assertThrows(MalformedEncodingException.class,
                () -> new FloorTerminator(
                        new Header(hash(140), 5000L, 625L, 4000L, 624L, false),
                        List.of(), List.of(), List.of(),
                        new DigestRow(hash(141), new byte[32], new byte[32], hash(142)))
                        .toLine());
    }

    private static byte[] concat(byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) {
            len += p.length;
        }
        byte[] out = new byte[len];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }
}
