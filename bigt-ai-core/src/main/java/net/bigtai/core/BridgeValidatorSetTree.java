package net.bigtai.core;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Canonical Merkle-sum tree over the full active validator set for bridge
 * light clients (plan/staking-bridge-committee-design.md section 2).
 *
 * <p>Leaves are ordered by public key and commit to
 * {@code (validatorPubkey, effectiveWeight)}. Each node commits to its two
 * children, their hashes and their summed weight; the root commits to the
 * whole ordered set and its total effective stake E. A leaf proof reveals the
 * validator's cumulative interval {@code [prefix, prefix + weight)} inside
 * {@code [0, E)}, so stake-weighted point sortition can select a bounded
 * signer committee without sending the full 1,024-entry set in a certificate.
 */
public final class BridgeValidatorSetTree {

    private static final byte[] DOMAIN = "bigtai/validator-set-tree/v1".getBytes(
            java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] LEAF_DOMAIN = "bigtai/validator-set-tree/leaf".getBytes(
            java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] EMPTY_DOMAIN = "bigtai/validator-set-tree/empty".getBytes(
            java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] NODE_DOMAIN = "bigtai/validator-set-tree/node".getBytes(
            java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] POINT_DOMAIN = "bigtai/bridge-sortition/v1".getBytes(
            java.nio.charset.StandardCharsets.UTF_8);
    private static final BigInteger EMPTY_SUM = BigInteger.ZERO;
    /** Recommended first-cut sortition sample size (certificate ~641 KiB). */
    public static final int RECOMMENDED_SORTITION_K = 128;

    /** Strict committee quorum: floor(2K / 3) + 1 distinct covered points. */
    public static int quorum(int k) {
        if (k <= 0) {
            throw new IllegalArgumentException("k must be positive");
        }
        return Math.floorDiv(2 * k, 3) + 1;
    }

    /** One sibling on a leaf's authentication path. */
    public record ProofNode(byte[] hash, BigInteger sum) {
        public ProofNode {
            if (hash == null || hash.length != Sha256Hash.LENGTH) {
                throw new IllegalArgumentException("proof node hash must be 32 bytes");
            }
            if (sum == null || sum.signum() < 0) {
                throw new IllegalArgumentException("proof node sum must be non-negative");
            }
            hash = hash.clone();
        }

        @Override
        public byte[] hash() {
            return hash.clone();
        }
    }

    /** Leaf inclusion proof plus the cumulative interval prefix. */
    public record LeafProof(int leafIndex, byte[] pubkey, BigInteger weight,
            List<ProofNode> siblings) {
        public LeafProof {
            if (leafIndex < 0) {
                throw new IllegalArgumentException("leaf index must be non-negative");
            }
            if (pubkey == null || pubkey.length == 0) {
                throw new IllegalArgumentException("validator pubkey is required");
            }
            if (weight == null || weight.signum() <= 0) {
                throw new IllegalArgumentException("validator weight must be positive");
            }
            if (siblings == null || siblings.isEmpty()) {
                throw new IllegalArgumentException("leaf proof needs siblings");
            }
            pubkey = pubkey.clone();
            siblings = java.util.Collections.unmodifiableList(new ArrayList<>(siblings));
        }

        @Override
        public byte[] pubkey() {
            return pubkey.clone();
        }
    }

    /** Verified leaf interval: cumulative prefix plus weight inside [0, E). */
    public record LeafInterval(int leafIndex, BigInteger prefix, BigInteger weight) {
        public BigInteger end() {
            return prefix.add(weight);
        }

        public boolean contains(BigInteger point) {
            return point != null && point.compareTo(prefix) >= 0 && point.compareTo(end()) < 0;
        }
    }

    private static final class Node {
        private final byte[] hash;
        private final BigInteger sum;

        private Node(byte[] hash, BigInteger sum) {
            this.hash = hash;
            this.sum = sum;
        }
    }

    private final List<BridgeValidatorSetCommitment.Entry> leaves;
    private final int treeSize;
    private final Node[] nodes;
    private final Map<String, Integer> indexByKey;

    private BridgeValidatorSetTree(List<BridgeValidatorSetCommitment.Entry> sorted) {
        this.leaves = java.util.Collections.unmodifiableList(new ArrayList<>(sorted));
        int size = 1;
        while (size < leaves.size()) {
            size <<= 1;
        }
        this.treeSize = size;
        this.nodes = new Node[2 * size];
        this.indexByKey = new HashMap<>();
        for (int i = 0; i < leaves.size(); i++) {
            BridgeValidatorSetCommitment.Entry entry = leaves.get(i);
            indexByKey.put(entry.getPubkeyHex(), i);
            nodes[size + i] = new Node(leafHash(entry.getPubkey(), entry.getWeight()),
                    entry.getWeight());
        }
        byte[] emptyHash = Sha256Hash.of(EMPTY_DOMAIN).getBytes();
        for (int i = leaves.size(); i < size; i++) {
            nodes[size + i] = new Node(emptyHash, EMPTY_SUM);
        }
        for (int i = size - 1; i >= 1; i--) {
            nodes[i] = parentNode(nodes[2 * i], nodes[2 * i + 1]);
        }
    }

    public static BridgeValidatorSetTree of(Collection<BridgeValidatorSetCommitment.Entry> entries) {
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("validator set must not be empty");
        }
        if (entries.size() > BridgeValidatorSetCommitment.MAX_VALIDATORS) {
            throw new IllegalArgumentException("too many validators: " + entries.size());
        }
        List<BridgeValidatorSetCommitment.Entry> sorted = new ArrayList<>(entries.size());
        Set<String> seen = new HashSet<>();
        for (BridgeValidatorSetCommitment.Entry entry : entries) {
            if (entry == null || entry.getWeight() == null || entry.getWeight().signum() <= 0) {
                throw new IllegalArgumentException("validator entry needs a positive weight");
            }
            if (!seen.add(entry.getPubkeyHex())) {
                throw new IllegalArgumentException("duplicate validator pubkey: " + entry.getPubkeyHex());
            }
            sorted.add(entry);
        }
        sorted.sort(Comparator.comparing(BridgeValidatorSetCommitment.Entry::getPubkeyHex));
        return new BridgeValidatorSetTree(sorted);
    }

    public static BridgeValidatorSetTree fromStakeRecords(Collection<StakeRecord> records) {
        return of(BridgeValidatorSetCommitment.fromStakeRecords(records));
    }

    public Sha256Hash getRoot() {
        return Sha256Hash.wrap(nodes[1].hash);
    }

    public BigInteger getTotalWeight() {
        return nodes[1].sum;
    }

    public int getLeafCount() {
        return leaves.size();
    }

    public int getTreeSize() {
        return treeSize;
    }

    public List<BridgeValidatorSetCommitment.Entry> getLeaves() {
        return leaves;
    }

    /** Inclusion proof for a validator public key, or null when not in the set. */
    public LeafProof proof(byte[] pubkey) {
        if (pubkey == null) {
            return null;
        }
        Integer index = indexByKey.get(Utils.HEX.encode(pubkey));
        if (index == null) {
            return null;
        }
        List<ProofNode> siblings = new ArrayList<>();
        int nodeIndex = treeSize + index;
        while (nodeIndex > 1) {
            int sibling = nodeIndex ^ 1;
            siblings.add(new ProofNode(nodes[sibling].hash, nodes[sibling].sum));
            nodeIndex >>= 1;
        }
        BridgeValidatorSetCommitment.Entry entry = leaves.get(index);
        return new LeafProof(index, entry.getPubkey(), entry.getWeight(), siblings);
    }

    /**
     * Verifies a leaf proof against a committed root and total weight and
     * returns the validator's cumulative interval, or null on any mismatch.
     * Fails closed on malformed/short proofs and impossible sums.
     */
    public static LeafInterval verifyProof(Sha256Hash root, BigInteger totalWeight,
            LeafProof proof) {
        if (root == null || totalWeight == null || totalWeight.signum() <= 0 || proof == null) {
            return null;
        }
        List<ProofNode> siblings = proof.siblings();
        if (siblings == null || siblings.isEmpty() || siblings.size() > 16) {
            return null; // 2^16 leaves is beyond any supported set; bounded depth
        }
        int treeSize = 1 << siblings.size();
        if (proof.leafIndex() >= treeSize) {
            return null;
        }
        int leafNodeIndex = treeSize + proof.leafIndex();
        Node current = new Node(leafHash(proof.pubkey(), proof.weight()), proof.weight());
        BigInteger prefix = BigInteger.ZERO;
        for (int level = 0; level < siblings.size(); level++) {
            ProofNode sibling = siblings.get(level);
            if (sibling == null || sibling.sum().signum() < 0) {
                return null;
            }
            boolean isRightChild = ((leafNodeIndex >>> level) & 1) != 0;
            Node siblingNode = new Node(sibling.hash(), sibling.sum());
            if (isRightChild) {
                prefix = prefix.add(siblingNode.sum);
                current = parentNode(siblingNode, current);
            } else {
                current = parentNode(current, siblingNode);
            }
        }
        if (!java.util.Arrays.equals(current.hash, root.getBytes())) {
            return null;
        }
        if (!current.sum.equals(totalWeight)) {
            return null;
        }
        if (prefix.add(proof.weight()).compareTo(totalWeight) > 0) {
            return null;
        }
        return new LeafInterval(proof.leafIndex(), prefix, proof.weight());
    }

    /** Weighted point in [0, E) for point index {@code j}. */
    public static BigInteger sortitionPoint(byte[] seed, int j, BigInteger totalWeight) {
        if (seed == null || totalWeight == null || totalWeight.signum() <= 0 || j < 0) {
            throw new IllegalArgumentException("invalid sortition point inputs");
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(DOMAIN.length + seed.length + 8);
            baos.write(POINT_DOMAIN);
            baos.write(intBytes(seed.length));
            baos.write(seed);
            baos.write(intBytes(j));
            return new BigInteger(1, Sha256Hash.of(baos.toByteArray()).getBytes()).mod(totalWeight);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Stake-weighted point sortition: for each of {@code k} points, the unique
     * validator whose cumulative interval contains the point. Points are
     * sampled with replacement, so one validator can cover several points.
     * Returns leaf index -> covered point indices (deterministic order).
     */
    public Map<Integer, List<Integer>> pointCoverage(byte[] seed, int k) {
        if (k <= 0) {
            throw new IllegalArgumentException("k must be positive");
        }
        BigInteger total = getTotalWeight();
        Map<Integer, List<Integer>> covered = new java.util.LinkedHashMap<>();
        List<BigInteger> prefixes = new ArrayList<>(leaves.size());
        BigInteger acc = BigInteger.ZERO;
        for (BridgeValidatorSetCommitment.Entry entry : leaves) {
            prefixes.add(acc);
            acc = acc.add(entry.getWeight());
        }
        for (int j = 0; j < k; j++) {
            BigInteger point = sortitionPoint(seed, j, total);
            int index = locate(point, prefixes);
            covered.computeIfAbsent(index, ignored -> new ArrayList<>()).add(j);
        }
        return covered;
    }

    /** The unique leaf index whose cumulative interval contains {@code point}. */
    public int locatePoint(BigInteger point) {
        if (point == null || point.signum() < 0 || point.compareTo(getTotalWeight()) >= 0) {
            throw new IllegalArgumentException("point outside [0, E)");
        }
        List<BigInteger> prefixes = new ArrayList<>(leaves.size());
        BigInteger acc = BigInteger.ZERO;
        for (BridgeValidatorSetCommitment.Entry entry : leaves) {
            prefixes.add(acc);
            acc = acc.add(entry.getWeight());
        }
        return locate(point, prefixes);
    }

    private int locate(BigInteger point, List<BigInteger> prefixes) {
        int low = 0;
        int high = leaves.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            BigInteger start = prefixes.get(mid);
            BigInteger end = start.add(leaves.get(mid).getWeight());
            if (point.compareTo(start) < 0) {
                high = mid - 1;
            } else if (point.compareTo(end) >= 0) {
                low = mid + 1;
            } else {
                return mid;
            }
        }
        throw new IllegalStateException("no validator interval contains the point");
    }

    private static byte[] leafHash(byte[] pubkey, BigInteger weight) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            baos.write(LEAF_DOMAIN);
            baos.write(intBytes(pubkey.length));
            baos.write(pubkey);
            byte[] weightBytes = weight.toByteArray();
            baos.write(intBytes(weightBytes.length));
            baos.write(weightBytes);
            return Sha256Hash.of(baos.toByteArray()).getBytes();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Node parentNode(Node left, Node right) {
        BigInteger sum = left.sum.add(right.sum);
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            baos.write(NODE_DOMAIN);
            baos.write(left.hash);
            baos.write(right.hash);
            baos.write(fixed32(left.sum));
            baos.write(fixed32(right.sum));
            return new Node(Sha256Hash.of(baos.toByteArray()).getBytes(), sum);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] fixed32(BigInteger value) {
        byte[] raw = value.toByteArray();
        byte[] out = new byte[32];
        if (raw.length > 32) {
            throw new IllegalArgumentException("summary value exceeds 32 bytes");
        }
        System.arraycopy(raw, 0, out, 32 - raw.length, raw.length);
        return out;
    }

    private static byte[] intBytes(int value) {
        return new byte[] { (byte) (value >>> 24), (byte) (value >>> 16),
                (byte) (value >>> 8), (byte) value };
    }
}
