package net.bigtai.state;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.state.LookbackCodec.CkptEntry;
import net.bigtai.state.LookbackCodec.EqEntry;
import net.bigtai.state.LookbackCodec.FinalityEntry;
import net.bigtai.state.LookbackCodec.HdrchainEntry;
import net.bigtai.state.LookbackCodec.JustEntry;
import net.bigtai.state.StateCodec.MalformedEncodingException;

class LookbackCodecTest {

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

    @Test
    void protocolConstantsAreExact() {
        assertEquals(4688L, SnapshotConstants.W_CONFIRMED);
        assertEquals(15L, SnapshotConstants.W_EPOCH);
        assertEquals(120L, SnapshotConstants.W_SLOT);
        assertEquals(65_536, SnapshotConstants.MAX_KEY_MATERIAL_BYTES);
        assertEquals(25_165_824, SnapshotConstants.MAX_CANONICAL_LEAF_BYTES);
        assertEquals(1_048_576, SnapshotConstants.CHUNK_MAX_BYTES);
        assertEquals(4096, SnapshotConstants.CHUNK_MAX_LEAVES);
        assertEquals(8_388_608L, SnapshotConstants.MAX_QC_BYTES);
        assertEquals(8_388_608L, SnapshotConstants.MAX_MANIFEST_BYTES);
        assertEquals(8_388_608L, SnapshotConstants.MAX_PROOF_BYTES);
        assertEquals(1_048_576L, SnapshotConstants.MAX_BODY_BYTES);
        assertEquals(65_536, SnapshotConstants.MAX_MODULE_SELECTION_BYTES);
        assertEquals(25_165_824 + 16_384, SnapshotConstants.MAX_SINGLE_LEAF_PROOF_BYTES);
        assertEquals(69_632, SnapshotConstants.MAX_ABS_REQUEST_BYTES);
        assertEquals(512 * 1024 * 1024, SnapshotConstants.MAX_FLOOR_IMAGE_BYTES);
        assertEquals(8_000_000, SnapshotConstants.MAX_FLOOR_IMAGE_LEAVES);
        assertEquals(8192L, SnapshotConstants.WITHDRAWAL_DELAY_SLOTS);
        assertEquals(1, SnapshotConstants.SNAPSHOT_SCHEMA_FORMAT_VERSION);
        assertEquals(1, SnapshotConstants.MODULE_SCHEMA_SET_VERSION);
        assertEquals(0x00010001, SnapshotConstants.SCHEMA_VERSION_BASELINE);
        assertEquals(1_118_208, SnapshotConstants.MAX_BODY_MESSAGE_BYTES);
    }

    @Test
    void domainTagsAreExact() {
        assertEquals("lookback:ckpt", LookbackCodec.DOMAIN_CKPT);
        assertEquals("lookback:just", LookbackCodec.DOMAIN_JUST);
        assertEquals("lookback:eq", LookbackCodec.DOMAIN_EQ);
        assertEquals("lookback:finality", LookbackCodec.DOMAIN_FINALITY);
        assertEquals("lookback:hdrchain", LookbackCodec.DOMAIN_HDRCHAIN);
    }

    @Test
    void ckptRoundTripAndStrictRejection() {
        CkptEntry entry = new CkptEntry(7L, hash(1), 56L, true, false);
        byte[] key = entry.keyBytes();
        byte[] value = entry.valueBytes();
        assertEquals(8, key.length);
        assertEquals(2 + 32 + 8 + 1 + 1, value.length);
        assertEquals(0, value[0]);
        assertEquals(1, value[1]);

        CkptEntry decoded = CkptEntry.decode(key, value);
        assertEquals(7L, decoded.epoch);
        assertArrayEquals(hash(1), decoded.checkpointHash);
        assertEquals(56L, decoded.boundaryChainlength);
        assertTrue(decoded.justified);
        assertEquals(false, decoded.finalized);

        assertThrows(MalformedEncodingException.class,
                () -> CkptEntry.decode(key, append(value, 0)));
        assertThrows(MalformedEncodingException.class,
                () -> CkptEntry.decode(append(key, 0), value));

        byte[] badVersion = value.clone();
        badVersion[1] = 2;
        assertThrows(MalformedEncodingException.class, () -> CkptEntry.decode(key, badVersion));

        byte[] badBool = value.clone();
        badBool[badBool.length - 1] = 2;
        assertThrows(MalformedEncodingException.class, () -> CkptEntry.decode(key, badBool));

        // A negative boundary chainlength is not a canonical chain position.
        byte[] negativeBoundary = value.clone();
        for (int i = 34; i < 42; i++) {
            negativeBoundary[i] = (byte) 0xFF;
        }
        assertThrows(MalformedEncodingException.class,
                () -> CkptEntry.decode(key, negativeBoundary));
        assertThrows(MalformedEncodingException.class,
                () -> new CkptEntry(7L, hash(1), -1L, true, false));
    }

    @Test
    void justRoundTripAndStrictRejection() {
        JustEntry entry = new JustEntry(9L, 8L, hash(2), 9L, hash(3), true);
        byte[] key = entry.keyBytes();
        byte[] value = entry.valueBytes();
        assertEquals(8, key.length);
        assertEquals(2 + 8 + 32 + 8 + 32 + 1, value.length);
        JustEntry decoded = JustEntry.decode(key, value);
        assertEquals(9L, decoded.epoch);
        assertEquals(8L, decoded.sourceEpoch);
        assertArrayEquals(hash(2), decoded.sourceCheckpointHash);
        assertEquals(9L, decoded.targetEpoch);
        assertArrayEquals(hash(3), decoded.targetCheckpointHash);
        assertTrue(decoded.justified);
        assertThrows(MalformedEncodingException.class,
                () -> JustEntry.decode(key, append(value, 7)));
    }

    @Test
    void eqRoundTripOrderingAndStrictRejection() {
        byte[] a = hash(10);
        byte[] b = hash(20);
        byte[] c = hash(30);
        EqEntry entry = new EqEntry(3L, hash(4), List.of(a, b, c));
        byte[] key = entry.keyBytes();
        byte[] value = entry.valueBytes();
        assertEquals(40, key.length);
        assertEquals(2 + 4 + 3 * 32, value.length);
        EqEntry decoded = EqEntry.decode(key, value);
        assertEquals(3L, decoded.epoch);
        assertArrayEquals(hash(4), decoded.validatorKeyHash);
        assertEquals(3, decoded.targetHashes.size());
        assertArrayEquals(a, decoded.targetHashes.get(0));
        assertArrayEquals(c, decoded.targetHashes.get(2));

        // Unsorted or duplicate targets are rejected on construction and decode.
        assertThrows(MalformedEncodingException.class,
                () -> new EqEntry(3L, hash(4), List.of(b, a)));
        assertThrows(MalformedEncodingException.class,
                () -> new EqEntry(3L, hash(4), List.of(a, a)));
        assertThrows(MalformedEncodingException.class,
                () -> new EqEntry(3L, hash(4), List.of(a)));

        // Encode an unsorted payload by hand and require decode rejection.
        byte[] unsortedValue = value.clone();
        for (int i = 0; i < 32; i++) {
            unsortedValue[2 + 4 + i] = b[i];
            unsortedValue[2 + 4 + 32 + i] = a[i];
        }
        assertThrows(MalformedEncodingException.class,
                () -> EqEntry.decode(key, unsortedValue));
        assertThrows(MalformedEncodingException.class,
                () -> EqEntry.decode(key, append(value, 0)));
    }

    @Test
    void finalityAndHdrchainSingletons() {
        FinalityEntry finality = new FinalityEntry(12L, hash(5), true);
        assertEquals(0, finality.keyBytes().length);
        byte[] finalityValue = finality.valueBytes();
        assertEquals(2 + 8 + 32 + 1, finalityValue.length);
        FinalityEntry parsed = FinalityEntry.decode(new byte[0], finalityValue);
        assertEquals(12L, parsed.highestFinalizedEpoch);
        assertArrayEquals(hash(5), parsed.highestFinalizedCheckpointHash);
        assertTrue(parsed.finalityComplete);
        assertThrows(MalformedEncodingException.class,
                () -> FinalityEntry.decode(new byte[0], append(finalityValue, 1)));
        assertThrows(MalformedEncodingException.class,
                () -> FinalityEntry.decode(new byte[] { 0 }, finalityValue));

        HdrchainEntry hdr = new HdrchainEntry(311L, hash(6));
        assertEquals(0, hdr.keyBytes().length);
        byte[] hdrValue = hdr.valueBytes();
        assertEquals(2 + 8 + 32, hdrValue.length);
        HdrchainEntry parsedHdr = HdrchainEntry.decode(new byte[0], hdrValue);
        assertEquals(311L, parsedHdr.anchorChainlength);
        assertArrayEquals(hash(6), parsedHdr.headerChainDigest);
        assertThrows(MalformedEncodingException.class,
                () -> HdrchainEntry.decode(new byte[0], append(hdrValue, 0)));
    }

    @Test
    void floorTermEntryRoundTripsNullableFixedHashFields() {
        SnapshotRecords.FloorTerminator.BeaconRow beacon =
                new SnapshotRecords.FloorTerminator.BeaconRow(hash(4), 20_000L, 2500L, true);
        SnapshotRecords.FloorTerminator.ConfirmedRow confirmed =
                new SnapshotRecords.FloorTerminator.ConfirmedRow(hash(9), 20_000L, hash(4));
        SnapshotRecords.FloorTerminator.EventRow event =
                new SnapshotRecords.FloorTerminator.EventRow(19_998L, hash(8), 'S', hash(10),
                        java.math.BigInteger.TEN, hash(11), hash(12), 0L, 2500L, hash(4), 3L,
                        true);
        LookbackCodec.FloorTermEntry entry = new LookbackCodec.FloorTermEntry(
                List.of(beacon), List.of(confirmed), List.of(event));
        assertEquals(0, entry.keyBytes().length);
        byte[] value = entry.valueBytes();
        LookbackCodec.FloorTermEntry decoded =
                LookbackCodec.FloorTermEntry.decode(new byte[0], value);
        assertArrayEquals(value, decoded.valueBytes());
        assertEquals(1, decoded.beacons.size());
        assertEquals(1, decoded.confirmed.size());
        assertEquals(1, decoded.events.size());
        assertArrayEquals(hash(12), decoded.events.get(0).txHash);
        assertArrayEquals(hash(4), decoded.events.get(0).confirmingBeacon);
        assertArrayEquals(hash(4), decoded.confirmed.get(0).confirmingBeacon);
        assertTrue(entry.toLeaf().keyMaterial().length > 0);
        assertThrows(MalformedEncodingException.class,
                () -> LookbackCodec.FloorTermEntry.decode(new byte[] { 1 }, value));
        assertThrows(MalformedEncodingException.class,
                () -> LookbackCodec.FloorTermEntry.decode(new byte[0], append(value, 0)));
        assertThrows(MalformedEncodingException.class,
                () -> new LookbackCodec.FloorTermEntry(List.of(
                        new SnapshotRecords.FloorTerminator.BeaconRow(hash(5), 20_001L, 2500L,
                                true),
                        beacon), List.of(), List.of()));

        // Null event amounts canonicalize to zero so the floorterm leaf and
        // the persisted V|2 floor terminator carry the same value.
        SnapshotRecords.FloorTerminator.EventRow nullAmount =
                new SnapshotRecords.FloorTerminator.EventRow(19_998L, hash(8), 'X', hash(10),
                        null, hash(11), null, 0L, 2500L, hash(4), -1L, true);
        assertEquals(java.math.BigInteger.ZERO, nullAmount.amount);
        LookbackCodec.FloorTermEntry canonicalZero = new LookbackCodec.FloorTermEntry(
                List.of(beacon), List.of(confirmed), List.of(nullAmount));
        LookbackCodec.FloorTermEntry explicitZero = new LookbackCodec.FloorTermEntry(
                List.of(beacon), List.of(confirmed), List.of(
                        new SnapshotRecords.FloorTerminator.EventRow(19_998L, hash(8), 'X',
                                hash(10), java.math.BigInteger.ZERO, hash(11), null, 0L, 2500L,
                                hash(4), -1L, true)));
        assertArrayEquals(explicitZero.valueBytes(), canonicalZero.valueBytes());
        assertArrayEquals(canonicalZero.valueBytes(),
                LookbackCodec.FloorTermEntry.decode(new byte[0],
                        canonicalZero.valueBytes()).valueBytes());
        // A non-canonical encoded null amount (nullable tag 0) is rejected.
        byte[] nonCanonical = new StateCodec.Writer()
                .u16(LookbackCodec.VALUE_VERSION)
                .u32(0)
                .u32(0)
                .u32(1)
                .i64(1L).raw(hash(8)).u8('X')
                .nullableBytes(null)
                .nullableBigInt(null)
                .nullableBytes(null)
                .u8(0)
                .i64(0L).i64(0L)
                .u8(0)
                .i64(0L).bool(false)
                .toBytes();
        assertThrows(MalformedEncodingException.class,
                () -> LookbackCodec.FloorTermEntry.decode(new byte[0], nonCanonical));
    }

    @Test
    void headerChainDigestEmptyAndChainVectors() {
        byte[] expectedEmpty = sha256("BIGT-HDR-CHAIN-EMPTY-V1".getBytes(StandardCharsets.UTF_8));
        assertArrayEquals(expectedEmpty, LookbackCodec.emptyHeaderChainDigest());
        assertArrayEquals(expectedEmpty, LookbackCodec.EMPTY_HEADER_CHAIN_DIGEST);

        List<byte[]> headers = new ArrayList<>();
        headers.add(hash(100));
        headers.add(hash(101));
        headers.add(hash(102));

        byte[] manual = expectedEmpty;
        for (int n = 0; n < headers.size(); n++) {
            byte[] nBytes = new byte[8];
            long v = n;
            for (int i = 7; i >= 0; i--) {
                nBytes[i] = (byte) (v & 0xFF);
                v >>>= 8;
            }
            manual = sha256("BIGT-HDR-CHAIN-V1".getBytes(StandardCharsets.UTF_8), nBytes,
                    headers.get(n), manual);
        }
        assertArrayEquals(manual, LookbackCodec.headerChainDigest(headers));

        byte[] step = LookbackCodec.emptyHeaderChainDigest();
        for (int n = 0; n < headers.size(); n++) {
            step = LookbackCodec.headerChainDigest(n, headers.get(n), step);
        }
        assertArrayEquals(manual, step);

        assertThrows(MalformedEncodingException.class,
                () -> LookbackCodec.headerChainDigest(-1, hash(1), expectedEmpty));
    }

    private static byte[] append(byte[] original, int value) {
        byte[] out = Arrays.copyOf(original, original.length + 1);
        out[out.length - 1] = (byte) value;
        return out;
    }
}
