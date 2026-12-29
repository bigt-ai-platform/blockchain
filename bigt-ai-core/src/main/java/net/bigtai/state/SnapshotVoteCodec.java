package net.bigtai.state;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQSignatureProvider;

/**
 * R13/R14 snapshot artifact identity, snapshot vote and quorum certificate
 * (QC) encoding, canonical bitmap/signature ordering and verification.
 *
 * <p>{@code snapshotBodyHash = SHA256("BIGT-FSS-BODY-V1" || bodyBytes)},
 * {@code snapshotCommitment = SHA256("BIGT-FSS-COMMIT-V1" || bodyHash)},
 * {@code snapshotId = SHA256("BIGT-FSS-ID-V1" || bodyHash)} and
 * {@code snapshotVoteDigest = SHA256("BIGT-FSS-VOTE-V1" || commitment)}. The QC
 * never includes or signs {@code snapshotId} and never includes the body.</p>
 */
public final class SnapshotVoteCodec {

    public static final int VOTE_VERSION = 1;
    public static final int QC_VERSION = 1;
    public static final int PUBKEY_BYTES = ValidatorModule.PUBKEY_BYTES;
    public static final int SIGNATURE_BYTES = PQConstants.ML_DSA_87_SIGNATURE_BYTES;

    private SnapshotVoteCodec() {
    }

    public static byte[] snapshotBodyHash(byte[] bodyBytes) {
        return StateCodec.domainHash("BIGT-FSS-BODY-V1", bodyBytes);
    }

    public static byte[] snapshotCommitment(byte[] bodyHash) {
        return StateCodec.domainHash("BIGT-FSS-COMMIT-V1", bodyHash);
    }

    public static byte[] snapshotId(byte[] bodyHash) {
        return StateCodec.domainHash("BIGT-FSS-ID-V1", bodyHash);
    }

    public static byte[] snapshotVoteDigest(byte[] snapshotCommitment) {
        return StateCodec.domainHash("BIGT-FSS-VOTE-V1", snapshotCommitment);
    }

    /** One canonical snapshot vote. */
    public record Vote(int version, byte[] snapshotCommitment, byte[] checkpointHash,
            long checkpointChainlength, long checkpointEpoch, byte[] validatorPubkey,
            byte[] signature) {
        public Vote {
            snapshotCommitment = snapshotCommitment.clone();
            checkpointHash = checkpointHash.clone();
            validatorPubkey = validatorPubkey.clone();
            signature = signature.clone();
        }

        public byte[] encode() {
            return new StateCodec.Writer().u16(version).raw(snapshotCommitment)
                    .raw(checkpointHash).i64(checkpointChainlength).i64(checkpointEpoch)
                    .u32(validatorPubkey.length).raw(validatorPubkey).raw(signature).toBytes();
        }

        public static Vote decode(byte[] bytes) {
            StateCodec.Reader r = new StateCodec.Reader(bytes);
            int version = r.u16();
            byte[] commitment = r.raw(32);
            byte[] checkpointHash = r.raw(32);
            long cl = r.i64();
            long epoch = r.i64();
            long pubLen = r.u32();
            if (pubLen != PUBKEY_BYTES) {
                throw new StateCodec.MalformedEncodingException("validatorPubkeyLen " + pubLen
                        + " != " + PUBKEY_BYTES);
            }
            byte[] pubkey = r.raw(PUBKEY_BYTES);
            byte[] signature = r.raw(SIGNATURE_BYTES);
            r.requireFinished();
            if (version != VOTE_VERSION) {
                throw new StateCodec.MalformedEncodingException("unsupported snapshot vote version "
                        + version);
            }
            return new Vote(version, commitment, checkpointHash, cl, epoch, pubkey, signature);
        }
    }

    /** Signs one snapshot vote for the given commitment and checkpoint fields. */
    public static Vote sign(PQSignatureProvider provider, byte[] privateKey, byte[] snapshotCommitment,
            byte[] checkpointHash, long checkpointChainlength, long checkpointEpoch,
            byte[] validatorPubkey) {
        byte[] digest = snapshotVoteDigest(snapshotCommitment);
        byte[] signature = provider.sign(PQConstants.ALG_ML_DSA_87, privateKey, digest);
        if (signature.length != SIGNATURE_BYTES) {
            throw new IllegalStateException("unexpected ML-DSA-87 signature size " + signature.length);
        }
        return new Vote(VOTE_VERSION, snapshotCommitment, checkpointHash, checkpointChainlength,
                checkpointEpoch, validatorPubkey, signature);
    }

    public static boolean verifyVoteSignature(PQSignatureProvider provider, Vote vote) {
        byte[] digest = snapshotVoteDigest(vote.snapshotCommitment());
        return provider.verify(PQConstants.ALG_ML_DSA_87, vote.validatorPubkey(), digest,
                vote.signature());
    }

    /** Canonical snapshot QC. */
    public record Qc(int version, byte[] snapshotCommitment, byte[] checkpointHash,
            long checkpointChainlength, long checkpointEpoch, byte[] validatorSetRoot,
            int signatureCount, byte[] signerBitmap, List<byte[]> signatures) {
        public Qc {
            snapshotCommitment = snapshotCommitment.clone();
            checkpointHash = checkpointHash.clone();
            validatorSetRoot = validatorSetRoot.clone();
            signerBitmap = signerBitmap.clone();
            List<byte[]> copy = new ArrayList<>(signatures.size());
            for (byte[] s : signatures) {
                copy.add(s.clone());
            }
            signatures = List.copyOf(copy);
        }

        /**
         * Canonical bytes: fixed header, {@code u32 signatureCount}, raw
         * {@code ceil(N/8)} signer bitmap bytes (no length prefix; the bitmap
         * length is the remaining bytes after the fixed-size signatures) and
         * {@code signatureCount * 4627} signature bytes. The 1024-validator
         * worst case is 4,738,294 bytes (R14/§8).
         */
        public byte[] encode() {
            StateCodec.Writer w = new StateCodec.Writer();
            w.u16(version).raw(snapshotCommitment).raw(checkpointHash)
                    .i64(checkpointChainlength).i64(checkpointEpoch).raw(validatorSetRoot)
                    .u32(signatureCount).raw(signerBitmap);
            for (byte[] s : signatures) {
                w.raw(s);
            }
            return w.toBytes();
        }

        public static Qc decode(byte[] bytes) {
            StateCodec.Reader r = new StateCodec.Reader(bytes);
            int version = r.u16();
            if (version != QC_VERSION) {
                throw new StateCodec.MalformedEncodingException("unsupported QC version " + version);
            }
            byte[] commitment = r.raw(32);
            byte[] checkpointHash = r.raw(32);
            long cl = r.i64();
            long epoch = r.i64();
            byte[] validatorSetRoot = r.raw(32);
            long signatureCount = r.u32();
            if (signatureCount > ValidatorModule.MAX_ACTIVE_VALIDATORS) {
                throw new StateCodec.MalformedEncodingException("QC signatureCount out of range "
                        + signatureCount);
            }
            long sigBytes = signatureCount * (long) SIGNATURE_BYTES;
            if (sigBytes > r.remaining()) {
                throw new StateCodec.MalformedEncodingException("QC signatures exceed payload");
            }
            int bitmapLen = (int) (r.remaining() - sigBytes);
            byte[] bitmap = r.raw(bitmapLen);
            List<byte[]> signatures = new ArrayList<>((int) signatureCount);
            for (long i = 0; i < signatureCount; i++) {
                signatures.add(r.raw(SIGNATURE_BYTES));
            }
            r.requireFinished();
            if (popcount(bitmap) != signatureCount) {
                throw new StateCodec.MalformedEncodingException("signatureCount != popcount(signerBitmap)");
            }
            return new Qc(version, commitment, checkpointHash, cl, epoch, validatorSetRoot,
                    (int) signatureCount, bitmap, signatures);
        }

        /**
         * Structural canonical encoding check (no validator count known).
         * With a pinned validator set use {@link #requireCanonicalEncoding(int)}
         * so the exact bitmap length and padding bits are also enforced.
         */
        public void requireCanonicalEncoding() {
            requireCanonicalEncoding(-1);
        }

        /**
         * Rejects non-canonical QC field shapes and, when {@code validatorCount}
         * is positive, a bitmap whose length is not exactly {@code ceil(N/8)}
         * or whose unused padding bits are non-zero. Also verifies that a
         * decode/encode round trip reproduces the canonical bytes.
         */
        public void requireCanonicalEncoding(int validatorCount) {
            if (version != QC_VERSION) {
                throw new StateCodec.MalformedEncodingException(
                        "unsupported QC version " + version);
            }
            if (snapshotCommitment == null || snapshotCommitment.length != 32
                    || checkpointHash == null || checkpointHash.length != 32
                    || validatorSetRoot == null || validatorSetRoot.length != 32) {
                throw new StateCodec.MalformedEncodingException("non-canonical QC fixed hashes");
            }
            if (signerBitmap == null) {
                throw new StateCodec.MalformedEncodingException("missing QC signerBitmap");
            }
            if (signatureCount != signatures.size()
                    || popcount(signerBitmap) != signatureCount) {
                throw new StateCodec.MalformedEncodingException(
                        "non-canonical QC signatureCount/bitmap/signatures mismatch");
            }
            for (byte[] signature : signatures) {
                if (signature == null || signature.length != SIGNATURE_BYTES) {
                    throw new StateCodec.MalformedEncodingException(
                            "non-canonical QC signature length");
                }
            }
            if (validatorCount > 0) {
                int bitmapBytes = (validatorCount + 7) / 8;
                if (signerBitmap.length != bitmapBytes) {
                    throw new StateCodec.MalformedEncodingException(
                            "non-canonical QC signerBitmap length " + signerBitmap.length
                                    + " != ceil(" + validatorCount + "/8)=" + bitmapBytes);
                }
                if (validatorCount % 8 != 0) {
                    int paddingMask = 0xFF << (validatorCount % 8);
                    if ((signerBitmap[bitmapBytes - 1] & paddingMask) != 0) {
                        throw new StateCodec.MalformedEncodingException(
                                "non-canonical QC signerBitmap padding bits");
                    }
                }
            }
            byte[] encoded = encode();
            Qc roundTrip = decode(encoded);
            if (!Arrays.equals(roundTrip.encode(), encoded)) {
                throw new StateCodec.MalformedEncodingException(
                        "non-canonical QC round-trip encoding");
            }
        }
    }

    public static int popcount(byte[] bitmap) {
        int count = 0;
        for (byte b : bitmap) {
            count += Integer.bitCount(b & 0xFF);
        }
        return count;
    }

    /** Validator index of a pubkey in a sorted active set, or -1. */
    private static int indexOf(List<ValidatorModule.Entry> sortedSet, byte[] pubkey) {
        int lo = 0;
        int hi = sortedSet.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int cmp = StateCodec.compareUnsigned(sortedSet.get(mid).pubkey(), pubkey);
            if (cmp == 0) {
                return mid;
            }
            if (cmp < 0) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return -1;
    }

    /**
     * Assembles a canonical QC from verified votes over one commitment and
     * checkpoint. Rejects unknown signers, mismatched checkpoint/commitment
     * fields, duplicate signers and a missing strict supermajority
     * ({@code signedWeight * 3 > totalWeight * 2}).
     */
    public static Qc assemble(PQSignatureProvider provider, List<ValidatorModule.Entry> sortedSet,
            List<Vote> votes, byte[] snapshotCommitment, byte[] checkpointHash,
            long checkpointChainlength, long checkpointEpoch) {
        ValidatorModule.requireSorted(sortedSet);
        BigInteger totalWeight = BigInteger.ZERO;
        for (ValidatorModule.Entry e : sortedSet) {
            totalWeight = totalWeight.add(e.weight());
        }
        Map<Integer, Vote> byIndex = new HashMap<>();
        for (Vote vote : votes) {
            if (!Arrays.equals(vote.snapshotCommitment(), snapshotCommitment)
                    || !Arrays.equals(vote.checkpointHash(), checkpointHash)
                    || vote.checkpointChainlength() != checkpointChainlength
                    || vote.checkpointEpoch() != checkpointEpoch) {
                throw new StateCodec.MalformedEncodingException(
                        "snapshot vote checkpoint/commitment mismatch");
            }
            int index = indexOf(sortedSet, vote.validatorPubkey());
            if (index < 0) {
                throw new StateCodec.MalformedEncodingException("snapshot vote unknown signer");
            }
            if (!verifyVoteSignature(provider, vote)) {
                throw new StateCodec.MalformedEncodingException("invalid snapshot vote signature");
            }
            if (byIndex.put(index, vote) != null) {
                throw new StateCodec.MalformedEncodingException("duplicate snapshot vote signer");
            }
        }
        int n = sortedSet.size();
        byte[] bitmap = new byte[(n + 7) / 8];
        List<byte[]> signatures = new ArrayList<>();
        BigInteger signedWeight = BigInteger.ZERO;
        for (int i = 0; i < n; i++) {
            Vote vote = byIndex.get(i);
            if (vote == null) {
                continue;
            }
            bitmap[i / 8] |= (byte) (1 << (i % 8));
            signatures.add(vote.signature());
            signedWeight = signedWeight.add(sortedSet.get(i).weight());
        }
        if (signedWeight.multiply(BigInteger.valueOf(3))
                .compareTo(totalWeight.multiply(BigInteger.TWO)) <= 0) {
            throw new StateCodec.MalformedEncodingException(
                    "snapshot QC lacks strict supermajority");
        }
        return new Qc(QC_VERSION, snapshotCommitment, checkpointHash, checkpointChainlength,
                checkpointEpoch, ValidatorModule.root(sortedSet), signatures.size(), bitmap,
                signatures);
    }

    /**
     * Verifies a QC against the pinned sorted anchor validator set and the
     * snapshot body: identity fields, validator set root, bitmap length,
     * padding bits, signature count and every ML-DSA-87 signature over
     * {@code snapshotVoteDigest(snapshotCommitment)}, plus the strict
     * supermajority threshold.
     */
    public static boolean verify(PQSignatureProvider provider, Qc qc, byte[] bodyHash,
            List<ValidatorModule.Entry> sortedSet, byte[] expectedCheckpointHash,
            long expectedCheckpointChainlength, long expectedCheckpointEpoch) {
        try {
            ValidatorModule.requireSorted(sortedSet);
            if (qc.version() != QC_VERSION) {
                return false;
            }
            // Canonical encoding is relative to the pinned validator count, so
            // the guard runs here where N is known.
            qc.requireCanonicalEncoding(sortedSet.size());
            byte[] commitment = snapshotCommitment(bodyHash);
            if (!Arrays.equals(qc.snapshotCommitment(), commitment)
                    || !Arrays.equals(qc.checkpointHash(), expectedCheckpointHash)
                    || qc.checkpointChainlength() != expectedCheckpointChainlength
                    || qc.checkpointEpoch() != expectedCheckpointEpoch) {
                return false;
            }
            byte[] root = ValidatorModule.root(sortedSet);
            if (!Arrays.equals(qc.validatorSetRoot(), root)) {
                return false;
            }
            int n = sortedSet.size();
            int bitmapBytes = (n + 7) / 8;
            if (qc.signerBitmap().length != bitmapBytes) {
                return false;
            }
            byte[] bitmap = qc.signerBitmap();
            // Padding bits above N must be zero.
            if (n % 8 != 0) {
                int usedBits = n % 8;
                int paddingMask = 0xFF << usedBits;
                if ((bitmap[bitmapBytes - 1] & paddingMask) != 0) {
                    return false;
                }
            }
            int count = popcount(bitmap);
            if (qc.signatureCount() != count || qc.signatures().size() != count) {
                return false;
            }
            if (qc.encode().length > SnapshotConstants.MAX_QC_BYTES) {
                return false;
            }
            byte[] digest = snapshotVoteDigest(commitment);
            BigInteger total = BigInteger.ZERO;
            BigInteger signed = BigInteger.ZERO;
            int signatureIndex = 0;
            for (int i = 0; i < n; i++) {
                boolean signedBit = ((bitmap[i / 8] >> (i % 8)) & 1) == 1;
                total = total.add(sortedSet.get(i).weight());
                if (!signedBit) {
                    continue;
                }
                byte[] signature = qc.signatures().get(signatureIndex++);
                if (!provider.verify(PQConstants.ALG_ML_DSA_87, sortedSet.get(i).pubkey(),
                        digest, signature)) {
                    return false;
                }
                signed = signed.add(sortedSet.get(i).weight());
            }
            return signed.multiply(BigInteger.valueOf(3))
                    .compareTo(total.multiply(BigInteger.TWO)) > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
