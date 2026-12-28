package net.bigtai.state;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import net.bigtai.state.StateCodec.MalformedEncodingException;
import net.bigtai.state.StateCodec.Reader;
import net.bigtai.state.StateCodec.Writer;

/**
 * Canonical codecs for the A.9 {@code lookback} module leaves: {@code ckpt},
 * {@code just}, {@code eq}, {@code finality} and {@code hdrchain}. Every value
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
