package net.bigtai.state;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import java.math.BigInteger;

import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.StateCodec.MalformedEncodingException;
import net.bigtai.state.StateCodec.Reader;
import net.bigtai.state.StateCodec.Writer;

/**
 * Canonical codecs for the A.9 {@code lookback} module leaves: {@code ckpt},
 * {@code just}, {@code eq}, {@code finality}, {@code hdrchain} and the R17
 * windowed floor-terminator rows ({@code floorterm}). Every value
 * starts with {@code u16 version = 1}; fixed 32-byte hashes are raw bytes (no
 * length prefix); every parser rejects trailing bytes and non-canonical
 * booleans.
 */
public final class LookbackCodec {

    private LookbackCodec() {
    }

    public static final String DOMAIN_CKPT = "lookback:ckpt";
    public static final String DOMAIN_JUST = "lookback:just";
    public static final String DOMAIN_EQ = "lookback:eq";
    public static final String DOMAIN_FINALITY = "lookback:finality";
    public static final String DOMAIN_HDRCHAIN = "lookback:hdrchain";
    public static final String DOMAIN_FLOORTERM = "lookback:floorterm";

    public static final int VALUE_VERSION = 1;

    /** Empty header-chain digest {@code headerChainDigest(-1)} (R20). */
    public static final byte[] EMPTY_HEADER_CHAIN_DIGEST = StateCodec.sha256(
            SnapshotConstants.HEADER_CHAIN_EMPTY_DOMAIN.getBytes(StandardCharsets.UTF_8));

    /** Common view over a canonical lookback entry. */
    public interface Entry {
        String domainTag();

        byte[] keyBytes();

        byte[] valueBytes();
    }

    /** {@code lookback:ckpt}: epoch-keyed checkpoint finality entry. */
    public static final class CkptEntry implements Entry {
        public final long epoch;
        public final byte[] checkpointHash;
        public final long boundaryChainlength;
        public final boolean justified;
        public final boolean finalized;

        public CkptEntry(long epoch, byte[] checkpointHash, long boundaryChainlength,
                boolean justified, boolean finalized) {
            this.epoch = epoch;
            this.checkpointHash = requireHash(checkpointHash, "checkpointHash");
            if (boundaryChainlength < 0L) {
                throw new MalformedEncodingException(
                        "lookback:ckpt boundaryChainlength must be >= 0: " + boundaryChainlength);
            }
            this.boundaryChainlength = boundaryChainlength;
            this.justified = justified;
            this.finalized = finalized;
        }

        @Override
        public String domainTag() {
            return DOMAIN_CKPT;
        }

        @Override
        public byte[] keyBytes() {
            requireEpoch(epoch);
            return new Writer().u64(epoch).toBytes();
        }

        @Override
        public byte[] valueBytes() {
            return new Writer()
                    .u16(VALUE_VERSION)
                    .raw(checkpointHash)
                    .i64(boundaryChainlength)
                    .u8(justified ? 1 : 0)
                    .u8(finalized ? 1 : 0)
                    .toBytes();
        }

        public StateTree.Leaf toLeaf() {
            return new StateTree.Leaf(StateTree.keyMaterial(DOMAIN_CKPT, keyBytes()), valueBytes());
        }

        public static CkptEntry decode(byte[] keyBytes, byte[] valueBytes) {
            Reader key = new Reader(keyBytes);
            long epoch = readEpoch(key);
            key.requireFinished();

            Reader value = new Reader(valueBytes);
            readVersion(value);
            byte[] checkpointHash = value.raw(32);
            long boundaryChainlength = value.i64();
            boolean justified = readBool(value, "justified");
            boolean finalized = readBool(value, "finalized");
            value.requireFinished();
            return new CkptEntry(epoch, checkpointHash, boundaryChainlength, justified, finalized);
        }
    }

    /** {@code lookback:just}: epoch-keyed justification link entry. */
    public static final class JustEntry implements Entry {
        public final long epoch;
        public final long sourceEpoch;
        public final byte[] sourceCheckpointHash;
        public final long targetEpoch;
        public final byte[] targetCheckpointHash;
        public final boolean justified;

        public JustEntry(long epoch, long sourceEpoch, byte[] sourceCheckpointHash,
                long targetEpoch, byte[] targetCheckpointHash, boolean justified) {
            this.epoch = epoch;
            this.sourceEpoch = sourceEpoch;
            this.sourceCheckpointHash = requireHash(sourceCheckpointHash, "sourceCheckpointHash");
            this.targetEpoch = targetEpoch;
            this.targetCheckpointHash = requireHash(targetCheckpointHash, "targetCheckpointHash");
            this.justified = justified;
        }

        @Override
        public String domainTag() {
            return DOMAIN_JUST;
        }

        @Override
        public byte[] keyBytes() {
            requireEpoch(epoch);
            return new Writer().u64(epoch).toBytes();
        }

        @Override
        public byte[] valueBytes() {
            return new Writer()
                    .u16(VALUE_VERSION)
                    .i64(sourceEpoch)
                    .raw(sourceCheckpointHash)
                    .i64(targetEpoch)
                    .raw(targetCheckpointHash)
                    .u8(justified ? 1 : 0)
                    .toBytes();
        }

        public StateTree.Leaf toLeaf() {
            return new StateTree.Leaf(
                    StateTree.keyMaterial(DOMAIN_JUST, keyBytes()), valueBytes());
        }

        public static JustEntry decode(byte[] keyBytes, byte[] valueBytes) {
            Reader key = new Reader(keyBytes);
            long epoch = readEpoch(key);
            key.requireFinished();

            Reader value = new Reader(valueBytes);
            readVersion(value);
            long sourceEpoch = value.i64();
            byte[] sourceCheckpointHash = value.raw(32);
            long targetEpoch = value.i64();
            byte[] targetCheckpointHash = value.raw(32);
            boolean justified = readBool(value, "justified");
            value.requireFinished();
            return new JustEntry(epoch, sourceEpoch, sourceCheckpointHash, targetEpoch,
                    targetCheckpointHash, justified);
        }
    }

    /** {@code lookback:eq}: epoch/validator-keyed equivocation evidence entry. */
    public static final class EqEntry implements Entry {
        public final long epoch;
        public final byte[] validatorKeyHash;
        public final List<byte[]> targetHashes;

        public EqEntry(long epoch, byte[] validatorKeyHash, List<byte[]> targetHashes) {
            requireEpoch(epoch);
            this.epoch = epoch;
            this.validatorKeyHash = requireHash(validatorKeyHash, "validatorKeyHash");
            if (targetHashes == null || targetHashes.size() < 2) {
                throw new MalformedEncodingException("eq entry needs at least 2 targets");
            }
            List<byte[]> copy = new ArrayList<>(targetHashes.size());
            byte[] previous = null;
            for (byte[] target : targetHashes) {
                byte[] h = requireHash(target, "targetHash");
                if (previous != null && StateCodec.compareUnsigned(previous, h) >= 0) {
                    throw new MalformedEncodingException(
                            "eq targets must be strictly ascending unsigned byte order");
                }
                copy.add(h);
                previous = h;
            }
            this.targetHashes = List.copyOf(copy);
        }

        @Override
        public String domainTag() {
            return DOMAIN_EQ;
        }

        @Override
        public byte[] keyBytes() {
            return new Writer().u64(epoch).raw(validatorKeyHash).toBytes();
        }

        @Override
        public byte[] valueBytes() {
            Writer w = new Writer().u16(VALUE_VERSION).u32(targetHashes.size());
            for (byte[] target : targetHashes) {
                w.raw(target);
            }
            return w.toBytes();
        }

        public static EqEntry decode(byte[] keyBytes, byte[] valueBytes) {
            Reader key = new Reader(keyBytes);
            long epoch = readEpoch(key);
            byte[] validatorKeyHash = key.raw(32);
            key.requireFinished();

            Reader value = new Reader(valueBytes);
            readVersion(value);
            long count = value.u32();
            if (count < 2) {
                throw new MalformedEncodingException("eq target count must be >= 2: " + count);
            }
            if (count * 32L > value.remaining()) {
                throw new MalformedEncodingException("eq target count " + count
                        + " exceeds remaining " + value.remaining());
            }
            List<byte[]> targets = new ArrayList<>((int) count);
            for (long i = 0; i < count; i++) {
                targets.add(value.raw(32));
            }
            value.requireFinished();
            return new EqEntry(epoch, validatorKeyHash, targets);
        }
    }

    /** {@code lookback:finality}: empty-key finalized-anchor singleton. */
    public static final class FinalityEntry implements Entry {
        public final long highestFinalizedEpoch;
        public final byte[] highestFinalizedCheckpointHash;
        public final boolean finalityComplete;

        public FinalityEntry(long highestFinalizedEpoch, byte[] highestFinalizedCheckpointHash,
                boolean finalityComplete) {
            this.highestFinalizedEpoch = highestFinalizedEpoch;
            this.highestFinalizedCheckpointHash =
                    requireHash(highestFinalizedCheckpointHash, "highestFinalizedCheckpointHash");
            this.finalityComplete = finalityComplete;
        }

        @Override
        public String domainTag() {
            return DOMAIN_FINALITY;
        }

        @Override
        public byte[] keyBytes() {
            return new byte[0];
        }

        @Override
        public byte[] valueBytes() {
            return new Writer()
                    .u16(VALUE_VERSION)
                    .i64(highestFinalizedEpoch)
                    .raw(highestFinalizedCheckpointHash)
                    .u8(finalityComplete ? 1 : 0)
                    .toBytes();
        }

        public StateTree.Leaf toLeaf() {
            return new StateTree.Leaf(
                    StateTree.keyMaterial(DOMAIN_FINALITY, new byte[0]), valueBytes());
        }

        public static FinalityEntry decode(byte[] keyBytes, byte[] valueBytes) {
            Reader key = new Reader(keyBytes);
            key.requireFinished();
            Reader value = new Reader(valueBytes);
            readVersion(value);
            long highestFinalizedEpoch = value.i64();
            byte[] highestFinalizedCheckpointHash = value.raw(32);
            boolean finalityComplete = readBool(value, "finalityComplete");
            value.requireFinished();
            return new FinalityEntry(highestFinalizedEpoch, highestFinalizedCheckpointHash,
                    finalityComplete);
        }
    }

    /** {@code lookback:hdrchain}: empty-key pre-window header digestsingleton. */
    public static final class HdrchainEntry implements Entry {
        public final long anchorChainlength;
        public final byte[] headerChainDigest;

        public HdrchainEntry(long anchorChainlength, byte[] headerChainDigest) {
            this.anchorChainlength = anchorChainlength;
            this.headerChainDigest = requireHash(headerChainDigest, "headerChainDigest");
        }

        @Override
        public String domainTag() {
            return DOMAIN_HDRCHAIN;
        }

        @Override
        public byte[] keyBytes() {
            return new byte[0];
        }

        @Override
        public byte[] valueBytes() {
            return new Writer()
                    .u16(VALUE_VERSION)
                    .i64(anchorChainlength)
                    .raw(headerChainDigest)
                    .toBytes();
        }

        public StateTree.Leaf toLeaf() {
            return new StateTree.Leaf(
                    StateTree.keyMaterial(DOMAIN_HDRCHAIN, keyBytes()), valueBytes());
        }

        public static HdrchainEntry decode(byte[] keyBytes, byte[] valueBytes) {
            Reader key = new Reader(keyBytes);
            key.requireFinished();
            Reader value = new Reader(valueBytes);
            readVersion(value);
            long anchorChainlength = value.i64();
            byte[] headerChainDigest = value.raw(32);
            value.requireFinished();
            return new HdrchainEntry(anchorChainlength, headerChainDigest);
        }
    }

    /**
     * {@code lookback:floorterm}: the canonical R17 windowed B|/C|/E|
     * terminator rows at checkpoint C. This single authenticated entry is the
     * shared representation used by both local floor computation (which
     * derives it from the ancestry fold) and snapshot import (which copies the
     * verified rows into the floor terminator), so an imported node's
     * pre-window fold prefix is byte-identical to a full node's.
     */
    public static final class FloorTermEntry implements Entry {
        public final List<FloorTerminator.BeaconRow> beacons;
        public final List<FloorTerminator.ConfirmedRow> confirmed;
        public final List<FloorTerminator.EventRow> events;

        public FloorTermEntry(List<FloorTerminator.BeaconRow> beacons,
                List<FloorTerminator.ConfirmedRow> confirmed,
                List<FloorTerminator.EventRow> events) {
            this.beacons = beacons == null ? List.of() : List.copyOf(beacons);
            this.confirmed = confirmed == null ? List.of() : List.copyOf(confirmed);
            this.events = events == null ? List.of() : List.copyOf(events);
            validateRows();
        }

        private void validateRows() {
            FloorTerminator.BeaconRow previousBeacon = null;
            for (FloorTerminator.BeaconRow b : beacons) {
                if (b == null) {
                    throw new MalformedEncodingException("null floorterm beacon row");
                }
                requireHash(b.beaconHash, "beaconHash");
                if (previousBeacon != null
                        && FloorTerminator.BEACON_ORDER.compare(previousBeacon, b) >= 0) {
                    throw new MalformedEncodingException(
                            "floorterm beacon rows are not strictly canonically ordered");
                }
                previousBeacon = b;
            }
            FloorTerminator.ConfirmedRow previousConfirmed = null;
            for (FloorTerminator.ConfirmedRow c : confirmed) {
                if (c == null) {
                    throw new MalformedEncodingException("null floorterm confirmed row");
                }
                requireHash(c.blockHash, "blockHash");
                requireOptionalHash(c.confirmingBeacon, "confirmingBeacon");
                if (previousConfirmed != null
                        && FloorTerminator.CONFIRMED_ORDER.compare(previousConfirmed, c) >= 0) {
                    throw new MalformedEncodingException(
                            "floorterm confirmed rows are not strictly canonically ordered");
                }
                previousConfirmed = c;
            }
            FloorTerminator.EventRow previousEvent = null;
            for (FloorTerminator.EventRow e : events) {
                if (e == null) {
                    throw new MalformedEncodingException("null floorterm event row");
                }
                requireHash(e.blockHash, "blockHash");
                if (e.kind == '|' || e.kind == '\n' || e.kind == '\r') {
                    throw new MalformedEncodingException("invalid floorterm event kind");
                }
                if (e.amount == null) {
                    throw new MalformedEncodingException("floorterm event amount is null");
                }
                requireOptionalHash(e.txHash, "txHash");
                requireOptionalHash(e.confirmingBeacon, "confirmingBeacon");
                if (previousEvent != null
                        && FloorTerminator.EVENT_ORDER.compare(previousEvent, e) >= 0) {
                    throw new MalformedEncodingException(
                            "floorterm event rows are not strictly canonically ordered");
                }
                previousEvent = e;
            }
        }

        @Override
        public String domainTag() {
            return DOMAIN_FLOORTERM;
        }

        @Override
        public byte[] keyBytes() {
            return new byte[0];
        }

        @Override
        public byte[] valueBytes() {
            Writer w = new Writer().u16(VALUE_VERSION).u32(beacons.size());
            for (FloorTerminator.BeaconRow b : beacons) {
                w.raw(b.beaconHash).i64(b.chainlength).i64(b.epoch).bool(b.epochStart);
            }
            w.u32(confirmed.size());
            for (FloorTerminator.ConfirmedRow c : confirmed) {
                w.raw(c.blockHash).i64(c.confirmingChainlength)
                        .u8(c.confirmingBeacon == null ? 0 : 1);
                if (c.confirmingBeacon != null) {
                    w.raw(c.confirmingBeacon);
                }
            }
            w.u32(events.size());
            for (FloorTerminator.EventRow e : events) {
                w.i64(e.position).raw(e.blockHash).u8(e.kind & 0xFF)
                        .nullableBytes(e.pubkey).nullableBigInt(e.amount)
                        .nullableBytes(e.withdrawalCredentials);
                writeNullableFixed32(w, e.txHash);
                w.i64(e.activation).i64(e.evaluationEpoch);
                writeNullableFixed32(w, e.confirmingBeacon);
                w.i64(e.bondOutputIndex).bool(e.applied);
            }
            return w.toBytes();
        }

        public StateTree.Leaf toLeaf() {
            return new StateTree.Leaf(
                    StateTree.keyMaterial(DOMAIN_FLOORTERM, new byte[0]), valueBytes());
        }

        public static FloorTermEntry decode(byte[] keyBytes, byte[] valueBytes) {
            Reader key = new Reader(keyBytes);
            key.requireFinished();
            Reader value = new Reader(valueBytes);
            readVersion(value);

            long beaconCount = value.u32();
            if (beaconCount > value.remaining() / 49L) {
                throw new MalformedEncodingException("floorterm beacon count " + beaconCount
                        + " exceeds payload");
            }
            List<FloorTerminator.BeaconRow> beacons = new ArrayList<>((int) beaconCount);
            for (long i = 0; i < beaconCount; i++) {
                beacons.add(new FloorTerminator.BeaconRow(value.raw(32), value.i64(),
                        value.i64(), value.bool()));
            }
            long confirmedCount = value.u32();
            if (confirmedCount > value.remaining() / 41L) {
                throw new MalformedEncodingException("floorterm confirmed count "
                        + confirmedCount + " exceeds payload");
            }
            List<FloorTerminator.ConfirmedRow> confirmed =
                    new ArrayList<>((int) confirmedCount);
            for (long i = 0; i < confirmedCount; i++) {
                confirmed.add(new FloorTerminator.ConfirmedRow(value.raw(32), value.i64(),
                        nullableFixed32(value)));
            }
            long eventCount = value.u32();
            if (eventCount > value.remaining() / 60L) {
                throw new MalformedEncodingException("floorterm event count " + eventCount
                        + " exceeds payload");
            }
            List<FloorTerminator.EventRow> events = new ArrayList<>((int) eventCount);
            for (long i = 0; i < eventCount; i++) {
                long position = value.i64();
                byte[] blockHash = value.raw(32);
                char kind = (char) value.u8();
                byte[] pubkey = value.nullableBytes();
                BigInteger amount = value.nullableBigInt();
                if (amount == null) {
                    throw new MalformedEncodingException("floorterm event amount is null");
                }
                byte[] creds = value.nullableBytes();
                byte[] txHash = nullableFixed32(value);
                long activation = value.i64();
                long evaluationEpoch = value.i64();
                byte[] confirmingBeacon = nullableFixed32(value);
                long bondOutputIndex = value.i64();
                boolean applied = value.bool();
                events.add(new FloorTerminator.EventRow(position, blockHash, kind, pubkey,
                        amount, creds, txHash, activation, evaluationEpoch, confirmingBeacon,
                        bondOutputIndex, applied));
            }
            value.requireFinished();
            return new FloorTermEntry(beacons, confirmed, events);
        }

        private static byte[] nullableFixed32(Reader reader) {
            int tag = reader.u8();
            if (tag == 0) {
                return null;
            }
            if (tag != 1) {
                throw new MalformedEncodingException("non-canonical null tag " + tag);
            }
            return reader.raw(32);
        }

        private static void writeNullableFixed32(Writer writer, byte[] value) {
            if (value == null) {
                writer.u8(0);
                return;
            }
            writer.u8(1).raw(value);
        }

        private static void requireOptionalHash(byte[] value, String field) {
            if (value != null) {
                requireHash(value, field);
            }
        }
    }

    /**
     * Empty header-chain digest, {@code headerChainDigest(-1)}:
     * {@code SHA256("BIGT-HDR-CHAIN-EMPTY-V1")}.
     */
    public static byte[] emptyHeaderChainDigest() {
        return EMPTY_HEADER_CHAIN_DIGEST.clone();
    }

    /**
     * One header-chain digest step (R20):
     * {@code SHA256("BIGT-HDR-CHAIN-V1" || u64(chainlength) || headerHash ||
     * previousDigest)} where {@code previousDigest = headerChainDigest(chainlength - 1)}.
     */
    public static byte[] headerChainDigest(long chainlength, byte[] headerHash,
            byte[] previousDigest) {
        if (chainlength < 0) {
            throw new MalformedEncodingException(
                    "headerChainDigest chainlength must be >= 0: " + chainlength);
        }
        requireHash(headerHash, "headerHash");
        requireHash(previousDigest, "previousDigest");
        return StateCodec.domainHash(SnapshotConstants.HEADER_CHAIN_DOMAIN,
                u64Bytes(chainlength), headerHash, previousDigest);
    }

    /** Computes the digest for a prefix of header hashes indexed from chainlength 0. */
    public static byte[] headerChainDigest(List<byte[]> headerHashes) {
        byte[] digest = emptyHeaderChainDigest();
        for (int i = 0; i < headerHashes.size(); i++) {
            digest = headerChainDigest(i, headerHashes.get(i), digest);
        }
        return digest;
    }

    private static byte[] u64Bytes(long value) {
        return new Writer().u64(value).toBytes();
    }

    private static void requireEpoch(long epoch) {
        if (epoch < 0) {
            throw new MalformedEncodingException("lookback epoch must be >= 0: " + epoch);
        }
    }

    private static long readEpoch(Reader reader) {
        long epoch = reader.u64();
        requireEpoch(epoch);
        return epoch;
    }

    private static void readVersion(Reader reader) {
        int version = reader.u16();
        if (version != VALUE_VERSION) {
            throw new MalformedEncodingException("unsupported lookback value version " + version);
        }
    }

    private static boolean readBool(Reader reader, String field) {
        int b = reader.u8();
        if (b != 0 && b != 1) {
            throw new MalformedEncodingException("non-canonical " + field + " flag " + b);
        }
        return b == 1;
    }

    static byte[] requireHash(byte[] value, String field) {
        if (value == null) {
            throw new MalformedEncodingException("missing " + field);
        }
        if (value.length != 32) {
            throw new MalformedEncodingException(
                    field + " must be 32 bytes, got " + value.length);
        }
        return value.clone();
    }
}
