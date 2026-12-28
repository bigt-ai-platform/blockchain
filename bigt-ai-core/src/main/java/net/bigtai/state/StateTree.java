package net.bigtai.state;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Canonical state SMT, leaf records, proofs and deterministic chunking
 * (plan §4.2/R13/R19/R26).
 *
 * <p>Leaf identity:
 * {@code namespaceHash = SHA256(0x01 || namespace)},
 * {@code keyMaterial = u16(len(domainTag)) || domainTag || keyBytes},
 * {@code keyHash = SHA256(0x02 || namespaceHash || keyMaterial)},
 * {@code valueHash = SHA256(0x04 || valueBytes)},
 * {@code leafHash = SHA256(0x03 || keyHash || valueHash)}. The tree is a
 * binary sparse Merkle tree of depth 256 with {@code ZERO_32} as the default
 * empty child, {@code SHA256(0x05 || left || right)} internal nodes and
 * {@code SHA256("BIGT-SMT-EMPTY-V1")} as the empty root.</p>
 */
public final class StateTree {

    public static final int DEPTH = 256;
    public static final int HASH_BYTES = 32;
    public static final int MAX_KEY_MATERIAL_BYTES = 65_536;
    public static final int MAX_CANONICAL_LEAF_BYTES = 25_165_824;
    public static final int CHUNK_MAX_BYTES = 1_048_576;
    public static final int CHUNK_MAX_LEAVES = 4096;

    public static final byte[] ZERO_32 = new byte[HASH_BYTES];
    public static final byte[] EMPTY_ROOT = StateCodec.domainHash("BIGT-SMT-EMPTY-V1");
    public static final byte[] EMPTY_HEADER_CHAIN =
            StateCodec.domainHash("BIGT-HDR-CHAIN-EMPTY-V1");

    private StateTree() {
    }

    public static byte[] namespaceHash(String namespace) {
        return StateCodec.sha256(new byte[] {0x01},
                namespace.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] keyMaterial(String domainTag, byte[] keyBytes) {
        byte[] tag = domainTag.getBytes(StandardCharsets.UTF_8);
        if (tag.length > 0xFFFF) {
            throw new StateCodec.MalformedEncodingException("domain tag too long");
        }
        StateCodec.Writer w = new StateCodec.Writer();
        w.u16(tag.length);
        w.raw(tag);
        w.raw(keyBytes == null ? new byte[0] : keyBytes);
        return w.toBytes();
    }

    public static byte[] keyHash(String namespace, String domainTag, byte[] keyBytes) {
        return keyHash(namespace, keyMaterial(domainTag, keyBytes));
    }

    public static byte[] keyHash(String namespace, byte[] keyMaterial) {
        if (keyMaterial.length > MAX_KEY_MATERIAL_BYTES) {
            throw new StateCodec.MalformedEncodingException("keyMaterial exceeds "
                    + MAX_KEY_MATERIAL_BYTES + " bytes");
        }
        return StateCodec.sha256(new byte[] {0x02}, namespaceHash(namespace), keyMaterial);
    }

    public static byte[] valueHash(byte[] valueBytes) {
        return StateCodec.sha256(new byte[] {0x04}, valueBytes);
    }

    public static byte[] leafHash(byte[] keyHash, byte[] valueHash) {
        return StateCodec.sha256(new byte[] {0x03}, keyHash, valueHash);
    }

    public static byte[] nodeHash(byte[] left, byte[] right) {
        return StateCodec.sha256(new byte[] {0x05}, left, right);
    }

    /** Canonical one-leaf record: u32 keyMaterialLen || keyMaterial || u32 valueLen || valueBytes. */
    public static byte[] encodeLeafRecord(byte[] keyMaterial, byte[] valueBytes) {
        if (keyMaterial.length > MAX_KEY_MATERIAL_BYTES) {
            throw new StateCodec.MalformedEncodingException("keyMaterial exceeds "
                    + MAX_KEY_MATERIAL_BYTES + " bytes");
        }
        StateCodec.Writer w = new StateCodec.Writer();
        w.u32(keyMaterial.length).raw(keyMaterial).u32(valueBytes.length).raw(valueBytes);
        byte[] out = w.toBytes();
        if (out.length > MAX_CANONICAL_LEAF_BYTES) {
            throw new StateCodec.MalformedEncodingException("leaf record exceeds "
                    + MAX_CANONICAL_LEAF_BYTES + " bytes");
        }
        return out;
    }

    /** One decoded canonical leaf record. */
    public record LeafRecord(byte[] keyMaterial, byte[] valueBytes) {
        public byte[] encode() {
            return encodeLeafRecord(keyMaterial, valueBytes);
        }
    }

    public static LeafRecord decodeLeafRecord(byte[] record) {
        if (record.length > MAX_CANONICAL_LEAF_BYTES) {
            throw new StateCodec.MalformedEncodingException("leaf record exceeds cap");
        }
        StateCodec.Reader r = new StateCodec.Reader(record);
        long kmLen = r.u32();
        if (kmLen > MAX_KEY_MATERIAL_BYTES || kmLen > r.remaining()) {
            throw new StateCodec.MalformedEncodingException("keyMaterial length " + kmLen
                    + " out of range");
        }
        byte[] km = r.raw((int) kmLen);
        long vLen = r.u32();
        if (vLen > r.remaining()) {
            throw new StateCodec.MalformedEncodingException("value length " + vLen
                    + " out of range");
        }
        byte[] value = r.raw((int) vLen);
        r.requireFinished();
        return new LeafRecord(km, value);
    }

    /** A tree leaf addressed by its canonical key material and value bytes. */
    public record Leaf(byte[] keyMaterial, byte[] valueBytes) {
        public Leaf {
            keyMaterial = keyMaterial.clone();
            valueBytes = valueBytes.clone();
        }

        public byte[] keyHash(String namespace) {
            return StateTree.keyHash(namespace, keyMaterial);
        }

        public byte[] valueHash() {
            return StateTree.valueHash(valueBytes);
        }

        public byte[] leafHash(String namespace) {
            return StateTree.leafHash(keyHash(namespace), valueHash());
        }

        public byte[] encodeRecord() {
            return encodeLeafRecord(keyMaterial, valueBytes);
        }
    }

    /** Sorted leaf entry keyed by keyHash. */
    private record Node(byte[] keyHash, byte[] hash) {
    }

    /**
     * Computes the module SMT root over {@code leaves}. Leaves with duplicate
     * keyHash values fail closed.
     */
    public static byte[] root(String namespace, List<Leaf> leaves) {
        if (leaves.isEmpty()) {
            return EMPTY_ROOT.clone();
        }
        List<Node> nodes = sortedNodes(namespace, leaves);
        for (int bit = DEPTH - 1; bit >= 0; bit--) {
            nodes = parent(nodes, bit);
        }
        if (nodes.size() != 1) {
            throw new IllegalStateException("SMT did not converge to one root");
        }
        return nodes.get(0).hash;
    }

    /**
     * Computes the SMT path siblings for {@code keyHash}: {@code siblings[bit]}
     * is the hash of the subtree with the opposite path bit at {@code bit}
     * (0 = MSB of keyHash, 255 = LSB), or {@code ZERO_32} when that subtree is
     * empty. Works whether or not the key is present.
     */
    public static byte[][] proof(String namespace, List<Leaf> leaves, byte[] keyHash) {
        if (leaves.isEmpty()) {
            byte[][] siblings = new byte[DEPTH][];
            for (int bit = DEPTH - 1; bit >= 0; bit--) {
                siblings[bit] = ZERO_32.clone();
            }
            return siblings;
        }
        List<Node> nodes = sortedNodes(namespace, leaves);
        byte[][] siblings = new byte[DEPTH][];
        for (int bit = DEPTH - 1; bit >= 0; bit--) {
            byte[] sibling = null;
            for (Node node : nodes) {
                if (samePrefix(node.keyHash, keyHash, bit)
                        && bit(node.keyHash, bit) != bit(keyHash, bit)) {
                    if (sibling != null) {
                        throw new IllegalStateException("ambiguous SMT sibling at bit " + bit);
                    }
                    sibling = node.hash;
                }
            }
            siblings[bit] = sibling == null ? ZERO_32.clone() : sibling.clone();
            nodes = parent(nodes, bit);
        }
        return siblings;
    }

    /** Computes the root and the presence proof for one leaf. */
    public static RootAndProof rootAndProof(String namespace, List<Leaf> leaves, byte[] keyHash) {
        if (leaves.isEmpty()) {
            throw new StateCodec.MalformedEncodingException("no leaves");
        }
        boolean present = false;
        for (Leaf leaf : leaves) {
            if (Arrays.equals(leaf.keyHash(namespace), keyHash)) {
                present = true;
                break;
            }
        }
        if (!present) {
            throw new StateCodec.MalformedEncodingException("leaf not present");
        }
        byte[][] siblings = proof(namespace, leaves, keyHash);
        return new RootAndProof(root(namespace, leaves), siblings);
    }

    /** Presence proof siblings[256] keyed by path bit (0 = MSB, 255 = LSB). */
    public record RootAndProof(byte[] root, byte[][] siblings) {
        public RootAndProof {
            root = root.clone();
            siblings = siblings.clone();
        }
    }

    /** Verifies a presence proof for {@code leaf} against {@code root}. */
    public static boolean verifyPresence(String namespace, byte[] root, Leaf leaf, byte[][] siblings) {
        if (siblings == null || siblings.length != DEPTH) {
            return false;
        }
        byte[] kh = leaf.keyHash(namespace);
        byte[] node = leaf.leafHash(namespace);
        return climb(root, kh, node, siblings);
    }

    /**
     * Verifies an absence proof: starting from the empty leaf ({@code ZERO_32})
     * and climbing the key's path with the given siblings reproduces the root.
     * A path that reaches an existing leaf cannot satisfy this.
     */
    public static boolean verifyAbsence(byte[] root, byte[] keyHash, byte[][] siblings) {
        if (root == null || root.length != HASH_BYTES
                || keyHash == null || keyHash.length != HASH_BYTES
                || siblings == null || siblings.length != DEPTH) {
            return false;
        }
        byte[] node = ZERO_32.clone();
        boolean empty = true;
        for (int bit = DEPTH - 1; bit >= 0; bit--) {
            byte[] sibling = siblings[bit];
            if (sibling == null || sibling.length != HASH_BYTES) {
                return false;
            }
            boolean siblingEmpty = allZero(sibling);
            // An empty subtree is represented by ZERO_32 at every skipped
            // level, not by hashing ZERO_32 with ZERO_32.
            if (empty && siblingEmpty) {
                continue;
            }
            node = bit(keyHash, bit) == 1 ? nodeHash(sibling, node) : nodeHash(node, sibling);
            empty = false;
        }
        if (empty) {
            return Arrays.equals(EMPTY_ROOT, root);
        }
        return Arrays.equals(node, root);
    }

    private static boolean climb(byte[] root, byte[] keyHash, byte[] start, byte[][] siblings) {
        byte[] node = start;
        for (int bit = DEPTH - 1; bit >= 0; bit--) {
            byte[] sibling = siblings[bit];
            if (sibling == null || sibling.length != HASH_BYTES) {
                return false;
            }
            node = bit(keyHash, bit) == 1 ? nodeHash(sibling, node) : nodeHash(node, sibling);
        }
        return Arrays.equals(node, root);
    }

    /**
     * Deterministically chunks sorted leaves (A.11): at most
     * {@code CHUNK_MAX_BYTES} leaf-record bytes or {@code CHUNK_MAX_LEAVES}
     * leaves per chunk, whichever comes first; one oversize leaf is placed
     * alone in its own chunk.
     */
    public static List<Chunk> chunk(String namespace, List<Leaf> leaves) {
        List<Leaf> sorted = new ArrayList<>(leaves);
        sorted.sort((a, b) -> StateCodec.compareUnsigned(a.keyHash(namespace), b.keyHash(namespace)));
        List<Chunk> out = new ArrayList<>();
        List<Leaf> current = new ArrayList<>();
        int currentBytes = 0;
        for (Leaf leaf : sorted) {
            int size = leaf.encodeRecord().length;
            if (size > CHUNK_MAX_BYTES) {
                if (!current.isEmpty()) {
                    out.add(newChunk(namespace, current));
                    current = new ArrayList<>();
                    currentBytes = 0;
                }
                out.add(newChunk(namespace, List.of(leaf)));
                continue;
            }
            if (!current.isEmpty() && (current.size() >= CHUNK_MAX_LEAVES
                    || currentBytes + size > CHUNK_MAX_BYTES)) {
                out.add(newChunk(namespace, current));
                current = new ArrayList<>();
                currentBytes = 0;
            }
            current.add(leaf);
            currentBytes += size;
        }
        if (!current.isEmpty()) {
            out.add(newChunk(namespace, current));
        }
        return out;
    }

    /** One canonical chunk: ordered leaf records plus its hash and first/last key hash. */
    public record Chunk(byte[] bytes, byte[] chunkHash, byte[] firstKeyHash, byte[] lastKeyHash,
            int leafCount) {
        public Chunk {
            bytes = bytes.clone();
            chunkHash = chunkHash.clone();
            firstKeyHash = firstKeyHash.clone();
            lastKeyHash = lastKeyHash.clone();
        }
    }

    private static Chunk newChunk(String namespace, List<Leaf> leaves) {
        StateCodec.Writer w = new StateCodec.Writer();
        byte[] first = null;
        byte[] last = null;
        for (Leaf leaf : leaves) {
            w.raw(leaf.encodeRecord());
            byte[] kh = leaf.keyHash(namespace);
            if (first == null) {
                first = kh;
            }
            last = kh;
        }
        byte[] bytes = w.toBytes();
        return new Chunk(bytes, StateCodec.domainHash("BIGT-CHUNK-V1", bytes), first, last,
                leaves.size());
    }

    /** One module chunk-manifest entry (A.11): 108 canonical bytes. */
    public record ManifestEntry(int index, byte[] firstKeyHash, byte[] lastKeyHash, int leafCount,
            int rawBytes, byte[] chunkHash) {
        public byte[] encode() {
            return new StateCodec.Writer().u32(index).raw(firstKeyHash).raw(lastKeyHash)
                    .u32(leafCount).u32(rawBytes).raw(chunkHash).toBytes();
        }

        public static ManifestEntry decode(StateCodec.Reader r) {
            return new ManifestEntry((int) r.u32(), r.raw(HASH_BYTES), r.raw(HASH_BYTES),
                    (int) r.u32(), (int) r.u32(), r.raw(HASH_BYTES));
        }
    }

    /**
     * {@code chunkManifestRoot}: SMT root over manifest entry leaves (namespace
     * {@code manifest:<module>}, domain tag {@code manifest:<module>}, key =
     * u32 index big-endian, value = canonical manifest entry bytes).
     */
    public static byte[] chunkManifestRoot(String moduleName, List<ManifestEntry> entries) {
        String tag = "manifest:" + moduleName;
        List<Leaf> leaves = new ArrayList<>(entries.size());
        for (ManifestEntry e : entries) {
            byte[] keyBytes = new StateCodec.Writer().u32(e.index()).toBytes();
            leaves.add(new Leaf(keyMaterial(tag, keyBytes), e.encode()));
        }
        return root(tag, leaves);
    }

    /**
     * Canonical state root over the ordered module map:
     * {@code SHA256("BIGT-STATE-V1" || u32(count) || str(name) || 32 root ...)}
     * with modules sorted by UTF-8 name.
     */
    public static byte[] stateRoot(Map<String, byte[]> moduleRoots) {
        TreeMap<String, byte[]> sorted = new TreeMap<>(moduleRoots);
        StateCodec.Writer w = new StateCodec.Writer();
        w.u32(sorted.size());
        for (Map.Entry<String, byte[]> e : sorted.entrySet()) {
            if (e.getValue() == null || e.getValue().length != HASH_BYTES) {
                throw new StateCodec.MalformedEncodingException("module root must be 32 bytes");
            }
            w.str(e.getKey()).raw(e.getValue());
        }
        return StateCodec.domainHash("BIGT-STATE-V1", w.toBytes());
    }

    /**
     * Rebuilds a module SMT root from precomputed key materials and value
     * hashes (A.10 floor membership image verification): keyHash =
     * SHA256(0x02 || namespaceHash || keyMaterial) and
     * leafHash = SHA256(0x03 || keyHash || valueHash). Duplicate keyHash
     * values fail closed.
     */
    public static byte[] rootFromKeyMaterialsAndValueHashes(String namespace,
            List<byte[]> keyMaterials, List<byte[]> valueHashes) {
        if (keyMaterials == null || valueHashes == null || keyMaterials.size() != valueHashes.size()) {
            throw new StateCodec.MalformedEncodingException("key/value list mismatch");
        }
        if (keyMaterials.isEmpty()) {
            return EMPTY_ROOT.clone();
        }
        List<Node> nodes = new ArrayList<>(keyMaterials.size());
        for (int i = 0; i < keyMaterials.size(); i++) {
            byte[] kh = keyHash(namespace, keyMaterials.get(i));
            byte[] vh = valueHashes.get(i);
            if (vh == null || vh.length != HASH_BYTES) {
                throw new StateCodec.MalformedEncodingException("valueHash must be 32 bytes");
            }
            nodes.add(new Node(kh, leafHash(kh, vh)));
        }
        nodes.sort((a, b) -> StateCodec.compareUnsigned(a.keyHash, b.keyHash));
        for (int i = 1; i < nodes.size(); i++) {
            if (Arrays.equals(nodes.get(i - 1).keyHash, nodes.get(i).keyHash)) {
                throw new StateCodec.MalformedEncodingException("duplicate keyHash "
                        + HexFormat.of().formatHex(nodes.get(i).keyHash));
            }
        }
        for (int bit = DEPTH - 1; bit >= 0; bit--) {
            nodes = parent(nodes, bit);
        }
        if (nodes.size() != 1) {
            throw new IllegalStateException("SMT did not converge to one root");
        }
        return nodes.get(0).hash;
    }

    private static List<Node> sortedNodes(String namespace, List<Leaf> leaves) {
        List<Node> nodes = new ArrayList<>(leaves.size());
        for (Leaf leaf : leaves) {
            nodes.add(new Node(leaf.keyHash(namespace), leaf.leafHash(namespace)));
        }
        nodes.sort((a, b) -> StateCodec.compareUnsigned(a.keyHash, b.keyHash));
        for (int i = 1; i < nodes.size(); i++) {
            if (Arrays.equals(nodes.get(i - 1).keyHash, nodes.get(i).keyHash)) {
                throw new StateCodec.MalformedEncodingException("duplicate keyHash "
                        + HexFormat.of().formatHex(nodes.get(i).keyHash));
            }
        }
        return nodes;
    }

    private static List<Node> parent(List<Node> nodes, int bit) {
        List<Node> out = new ArrayList<>((nodes.size() + 1) / 2);
        int i = 0;
        while (i < nodes.size()) {
            int j = groupEnd(nodes, bit, i);
            byte[] left = null;
            byte[] right = null;
            for (int k = i; k < j; k++) {
                if (bit(nodes.get(k).keyHash, bit) == 0) {
                    left = nodes.get(k).hash;
                } else {
                    right = nodes.get(k).hash;
                }
            }
            byte[] h = nodeHash(left == null ? ZERO_32 : left, right == null ? ZERO_32 : right);
            out.add(new Node(nodes.get(i).keyHash, h));
            i = j;
        }
        return out;
    }

    private static int groupStart(List<Node> nodes, int bit, int index) {
        int i = index;
        while (i > 0 && samePrefix(nodes.get(i - 1).keyHash, nodes.get(index).keyHash, bit)) {
            i--;
        }
        return i;
    }

    private static int groupEnd(List<Node> nodes, int bit, int start) {
        int j = start + 1;
        while (j < nodes.size() && samePrefix(nodes.get(start).keyHash, nodes.get(j).keyHash, bit)) {
            j++;
        }
        return j;
    }

    private static int parentIndex(List<Node> nodes, int bit, int target) {
        int out = 0;
        int i = 0;
        while (i < nodes.size()) {
            int j = groupEnd(nodes, bit, i);
            if (target >= i && target < j) {
                return out;
            }
            out++;
            i = j;
        }
        throw new IllegalStateException("target lost during SMT combine");
    }

    private static boolean samePrefix(byte[] a, byte[] b, int bits) {
        for (int p = 0; p < bits; p++) {
            if (bit(a, p) != bit(b, p)) {
                return false;
            }
        }
        return true;
    }

    private static int bit(byte[] keyHash, int position) {
        return (keyHash[position / 8] >> (7 - (position % 8))) & 1;
    }

    private static boolean allZero(byte[] b) {
        for (byte x : b) {
            if (x != 0) {
                return false;
            }
        }
        return true;
    }
}
