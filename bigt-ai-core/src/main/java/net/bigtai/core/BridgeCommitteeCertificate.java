package net.bigtai.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Bounded bridge committee certificate over the full validator-set root
 * (plan/staking-bridge-committee-design.md section 2.3).
 *
 * <p>The header commits to the full-set Merkle-sum root and total effective
 * stake plus a chain-derived sortition seed and sample size {@code k}. Each
 * entry proves one validator's leaf interval, lists the sortition point
 * indices it covers, and carries an ML-DSA signature over the header digest
 * and its covered points. A certificate is valid only when every entry is
 * valid and the union of covered points reaches
 * {@link BridgeValidatorSetTree#quorum(int)}.
 */
public final class BridgeCommitteeCertificate {

    private static final byte[] HEADER_DOMAIN =
            "bigtai/bridge-committee-header/v1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ENTRY_DOMAIN =
            "bigtai/bridge-committee-entry/v1".getBytes(StandardCharsets.US_ASCII);
    /** Upper bound on a certificate's entries and point indices. */
    public static final int MAX_K = 4_096;

    private BridgeCommitteeCertificate() {
    }

    /** Certificate header bound into every entry signature. */
    public record Header(String chainId, long previousEpoch,
            Sha256Hash previousCheckpointHash, long epoch, Sha256Hash blockHash,
            Sha256Hash validatorSetRoot, Sha256Hash confirmedBlocksRoot,
            BigInteger totalEffectiveStake, byte[] sortitionSeed, int k) {
        public Header {
            if (chainId == null || chainId.isEmpty()) {
                throw new IllegalArgumentException("chainId is required");
            }
            if (previousCheckpointHash == null || blockHash == null || validatorSetRoot == null
                    || confirmedBlocksRoot == null) {
                throw new IllegalArgumentException("certificate hashes are required");
            }
            if (totalEffectiveStake == null || totalEffectiveStake.signum() <= 0) {
                throw new IllegalArgumentException("total effective stake must be positive");
            }
            if (sortitionSeed == null || sortitionSeed.length != Sha256Hash.LENGTH) {
                throw new IllegalArgumentException("sortition seed must be 32 bytes");
            }
            if (k <= 0 || k > MAX_K) {
                throw new IllegalArgumentException("k is out of range");
            }
            sortitionSeed = sortitionSeed.clone();
        }

        @Override
        public byte[] sortitionSeed() {
            return sortitionSeed.clone();
        }

        public Sha256Hash digest() {
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                DataOutputStream out = new DataOutputStream(baos);
                out.write(HEADER_DOMAIN);
                writeBytes(out, chainId.getBytes(StandardCharsets.UTF_8));
                out.writeLong(previousEpoch);
                out.write(previousCheckpointHash.getBytes());
                out.writeLong(epoch);
                out.write(blockHash.getBytes());
                out.write(validatorSetRoot.getBytes());
                out.write(confirmedBlocksRoot.getBytes());
                writeBytes(out, totalEffectiveStake.toByteArray());
                writeBytes(out, sortitionSeed);
                out.writeInt(k);
                out.flush();
                return Sha256Hash.of(baos.toByteArray());
            } catch (IOException e) {
                throw new IllegalStateException("cannot encode certificate header", e);
            }
        }
    }

    /**
     * One signer's certificate entry. Point indices must be strictly ascending
     * and unique; the signature covers the header and this exact point list.
     */
    public record Entry(byte[] pubkey, BridgeValidatorSetTree.LeafProof proof,
            int[] pointIndices, byte[] signature) {
        public Entry {
            if (pubkey == null || pubkey.length == 0) {
                throw new IllegalArgumentException("entry pubkey is required");
            }
            if (proof == null) {
                throw new IllegalArgumentException("entry proof is required");
            }
            if (pointIndices == null || pointIndices.length == 0) {
                throw new IllegalArgumentException("entry needs covered points");
            }
            if (signature == null || signature.length == 0) {
                throw new IllegalArgumentException("entry signature is required");
            }
            pubkey = pubkey.clone();
            pointIndices = pointIndices.clone();
            signature = signature.clone();
        }

        @Override
        public byte[] pubkey() {
            return pubkey.clone();
        }

        @Override
        public int[] pointIndices() {
            return pointIndices.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }
    }

    /** Header plus signer entries. */
    public record Certificate(Header header, List<Entry> entries) {
        public Certificate {
            if (header == null) {
                throw new IllegalArgumentException("certificate header is required");
            }
            entries = entries == null ? List.of()
                    : java.util.Collections.unmodifiableList(new ArrayList<>(entries));
        }
    }

    /** Digest a signer signs: header digest plus the covered point indices. */
    public static Sha256Hash entrySigningDigest(Header header, int[] pointIndices) {
        if (header == null || pointIndices == null || pointIndices.length == 0) {
            throw new IllegalArgumentException("header and points are required");
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.write(ENTRY_DOMAIN);
            out.write(header.digest().getBytes());
            out.writeInt(pointIndices.length);
            for (int point : pointIndices) {
                out.writeInt(point);
            }
            out.flush();
            return Sha256Hash.of(baos.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException("cannot encode committee entry", e);
        }
    }

    /**
     * Fail-closed verification. Any malformed entry, invalid proof, interval
     * mismatch, bad signature, duplicate signer or duplicate point fails the
     * whole certificate; distinct covered points must reach the quorum.
     */
    public static boolean verify(Certificate certificate) {
        if (certificate == null || certificate.header() == null || certificate.entries() == null) {
            return false;
        }
        Header header = certificate.header();
        int quorum = BridgeValidatorSetTree.quorum(header.k());
        List<Entry> entries = certificate.entries();
        if (entries.isEmpty() || entries.size() > quorum) {
            return false;
        }
        Set<String> signers = new HashSet<>();
        Set<Integer> covered = new HashSet<>();
        for (Entry entry : entries) {
            byte[] pubkey = entry.pubkey();
            if (!signers.add(Utils.HEX.encode(pubkey))) {
                return false;
            }
            BridgeValidatorSetTree.LeafInterval interval = BridgeValidatorSetTree.verifyProof(
                    header.validatorSetRoot(), header.totalEffectiveStake(), entry.proof());
            if (interval == null || !java.util.Arrays.equals(entry.proof().pubkey(), pubkey)) {
                return false;
            }
            int[] points = entry.pointIndices();
            int previous = -1;
            for (int point : points) {
                if (point < 0 || point >= header.k() || point <= previous) {
                    return false;
                }
                previous = point;
                BigInteger expected = BridgeValidatorSetTree.sortitionPoint(
                        header.sortitionSeed(), point, header.totalEffectiveStake());
                if (!interval.contains(expected)) {
                    return false;
                }
            }
            if (!verifySignature(pubkey, entry.signature(),
                    entrySigningDigest(header, points))) {
                return false;
            }
            for (int point : points) {
                covered.add(point);
            }
        }
        return covered.size() >= quorum;
    }

    private static boolean verifySignature(byte[] pubkey, byte[] signature, Sha256Hash signing) {
        try {
            return net.bigtai.crypto.pq.PQScriptUtils.verifyPQ(
                    PQKey.fromPublicOnly(pubkey).getPublicKeyBytes(), signature, signing);
        } catch (Exception e) {
            return false;
        }
    }

    private static void writeBytes(DataOutputStream out, byte[] value) throws IOException {
        out.writeInt(value.length);
        out.write(value);
    }
}
