package net.bigtangle.core;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Minimal deterministic Merkle commitment for security entitlements.
 *
 * <p>Leaf encoding is domain-separated:
 * {@code SHA256("security-entitlement-v1" || actionId || addressHash || amount)}.
 * Internal nodes hash the lexicographically sorted pair, so a proof does not
 * depend on left/right ordering. This is intentionally simple; the on-chain
 * value is the root, and proofs are produced by the snapshot service.</p>
 */
public final class SecurityMerkle {

    public static final String LEAF_PREFIX = "security-entitlement-v1";

    private SecurityMerkle() {
    }

    public static Sha256Hash leafHash(String actionId, String addressHashHex, BigInteger amount) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write(out, LEAF_PREFIX);
        write(out, actionId);
        write(out, addressHashHex);
        byte[] value = amount == null ? BigInteger.ZERO.toByteArray() : amount.toByteArray();
        out.write(value, 0, value.length);
        return Sha256Hash.of(out.toByteArray());
    }

    public static boolean verify(Sha256Hash root, Sha256Hash leaf, List<String> proof) {
        if (root == null || leaf == null || proof == null) {
            return false;
        }
        Sha256Hash current = leaf;
        for (String siblingHex : proof) {
            if (siblingHex == null || siblingHex.isEmpty()) {
                return false;
            }
            byte[] siblingBytes;
            try {
                siblingBytes = Utils.HEX.decode(siblingHex);
            } catch (RuntimeException e) {
                return false;
            }
            if (siblingBytes.length != 32) {
                return false;
            }
            current = parent(current, Sha256Hash.wrap(siblingBytes));
        }
        return current.equals(root);
    }

    /**
     * Build a root for tests/snapshot tooling. Leaves are sorted; an odd leaf
     * is carried to the next level unchanged.
     */
    public static Sha256Hash root(List<Sha256Hash> leaves) {
        return tree(leaves).root();
    }

    public static Tree tree(List<Sha256Hash> leaves) {
        return new Tree(leaves);
    }

    public static final class Tree {
        private final List<List<Sha256Hash>> levels = new ArrayList<>();

        public Tree(List<Sha256Hash> leaves) {
            if (leaves == null || leaves.isEmpty()) {
                return;
            }
            List<Sha256Hash> level = new ArrayList<>(leaves);
            level.sort(Comparator.comparing(Sha256Hash::toString));
            levels.add(level);
            while (level.size() > 1) {
                List<Sha256Hash> next = new ArrayList<>((level.size() + 1) / 2);
                for (int i = 0; i < level.size(); i += 2) {
                    if (i + 1 < level.size()) {
                        next.add(parent(level.get(i), level.get(i + 1)));
                    } else {
                        next.add(level.get(i));
                    }
                }
                next.sort(Comparator.comparing(Sha256Hash::toString));
                levels.add(next);
                level = next;
            }
        }

        public Sha256Hash root() {
            return levels.isEmpty() ? Sha256Hash.ZERO_HASH
                    : levels.get(levels.size() - 1).get(0);
        }

        public List<String> proof(int leafIndex) {
            List<String> proof = new ArrayList<>();
            if (levels.isEmpty() || leafIndex < 0 || leafIndex >= levels.get(0).size()) {
                return proof;
            }
            int index = leafIndex;
            for (int i = 0; i < levels.size() - 1; i++) {
                List<Sha256Hash> level = levels.get(i);
                int sibling = index ^ 1;
                if (sibling < level.size()) {
                    proof.add(Utils.HEX.encode(level.get(sibling).getBytes()));
                }
                index /= 2;
            }
            return proof;
        }

        public List<Sha256Hash> leaves() {
            return levels.isEmpty() ? List.of() : levels.get(0);
        }
    }

    private static Sha256Hash parent(Sha256Hash a, Sha256Hash b) {
        byte[] left = a.getBytes();
        byte[] right = b.getBytes();
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        if (compare(left, right) <= 0) {
            out.write(left, 0, left.length);
            out.write(right, 0, right.length);
        } else {
            out.write(right, 0, right.length);
            out.write(left, 0, left.length);
        }
        return Sha256Hash.twiceOf(out.toByteArray());
    }

    private static int compare(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = a[i] & 0xff;
            int y = b[i] & 0xff;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return Integer.compare(a.length, b.length);
    }

    private static void write(ByteArrayOutputStream out, String value) {
        if (value == null) {
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.write(bytes, 0, bytes.length);
    }
}
