package net.bigtai.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Merkle inclusion proof using the same byte-order and duplicated-last
 * construction as {@link Block#merkleRootOf(List)}. This is the proof needed
 * for a transaction witness hash to be checked against a block's transaction
 * Merkle root.
 */
public final class BlockMerkleProof {

    private static final int MAX_LEVELS = 64;
    private final List<byte[]> siblings = new ArrayList<>();
    private final List<Boolean> leafIsLeft = new ArrayList<>();

    public void addSibling(byte[] sibling, boolean isLeft) {
        if (sibling == null || sibling.length != Sha256Hash.LENGTH) {
            throw new IllegalArgumentException("sibling must be a 32-byte hash");
        }
        if (siblings.size() >= MAX_LEVELS) {
            throw new IllegalArgumentException("too many Merkle levels");
        }
        siblings.add(sibling.clone());
        leafIsLeft.add(isLeft);
    }

    public int levels() {
        return siblings.size();
    }

    public static BlockMerkleProof build(List<Sha256Hash> leaves, int index) {
        if (leaves == null || leaves.isEmpty() || index < 0 || index >= leaves.size()) {
            throw new IllegalArgumentException("invalid Merkle leaf index");
        }
        BlockMerkleProof proof = new BlockMerkleProof();
        List<byte[]> level = new ArrayList<>(leaves.size());
        for (Sha256Hash leaf : leaves) {
            level.add(leaf.getBytes());
        }
        int idx = index;
        while (level.size() > 1) {
            int pairLeft = (idx / 2) * 2;
            int siblingIndex = idx % 2 == 0 ? pairLeft + 1 : pairLeft;
            if (siblingIndex >= level.size()) {
                siblingIndex = idx;
            }
            boolean isLeft = idx % 2 == 0;
            proof.addSibling(level.get(siblingIndex), isLeft);
            List<byte[]> next = new ArrayList<>((level.size() + 1) / 2);
            for (int i = 0; i < level.size(); i += 2) {
                byte[] left = Utils.reverseBytes(level.get(i));
                byte[] right = Utils.reverseBytes(
                        i + 1 < level.size() ? level.get(i + 1) : level.get(i));
                next.add(Utils.reverseBytes(
                        Sha256Hash.hashTwice(left, 0, Sha256Hash.LENGTH, right, 0, Sha256Hash.LENGTH)));
            }
            idx /= 2;
            level = next;
        }
        return proof;
    }

    public boolean verify(Sha256Hash leaf, Sha256Hash expectedRoot) {
        if (leaf == null || expectedRoot == null) {
            return false;
        }
        byte[] current = leaf.getBytes();
        for (int i = 0; i < siblings.size(); i++) {
            byte[] sibling = siblings.get(i);
            byte[] left = leafIsLeft.get(i) ? current : sibling;
            byte[] right = leafIsLeft.get(i) ? sibling : current;
            byte[] combined = Sha256Hash.hashTwice(
                    Utils.reverseBytes(left), 0, Sha256Hash.LENGTH,
                    Utils.reverseBytes(right), 0, Sha256Hash.LENGTH);
            current = Utils.reverseBytes(combined);
        }
        return Sha256Hash.wrap(current).equals(expectedRoot);
    }

    public byte[] toByteArray() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(siblings.size());
            for (int i = 0; i < siblings.size(); i++) {
                out.writeBoolean(leafIsLeft.get(i));
                out.write(siblings.get(i));
            }
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("cannot encode block Merkle proof", e);
        }
    }

    public static BlockMerkleProof parse(byte[] data) throws IOException {
        if (data == null) {
            throw new IOException("missing block Merkle proof");
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        int count = in.readInt();
        if (count < 0 || count > MAX_LEVELS) {
            throw new IOException("invalid block Merkle proof length " + count);
        }
        BlockMerkleProof proof = new BlockMerkleProof();
        for (int i = 0; i < count; i++) {
            boolean isLeft = in.readBoolean();
            byte[] sibling = new byte[Sha256Hash.LENGTH];
            in.readFully(sibling);
            proof.addSibling(sibling, isLeft);
        }
        if (in.available() != 0) {
            throw new IOException("trailing bytes in block Merkle proof");
        }
        return proof;
    }
}
