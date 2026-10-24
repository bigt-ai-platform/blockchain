package net.bigtangle.p2p.wire;

import java.util.Arrays;

/** One {@code inv}/{@code getdata} entry: object type + 32-byte hash. */
public record InventoryItem(int type, byte[] hash) {

    public static final int TYPE_ERROR = 0;
    public static final int TYPE_TX = 1;
    public static final int TYPE_BLOCK = 2;
    /** Not a Bitcoin type: PoS validator attestation (JSON payload). */
    public static final int TYPE_ATTESTATION = 0x40;

    public InventoryItem {
        if (hash == null || hash.length != 32) {
            throw new IllegalArgumentException("inventory hash must be 32 bytes");
        }
        hash = hash.clone();
    }

    @Override
    public byte[] hash() {
        return hash.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof InventoryItem i && type == i.type && Arrays.equals(hash, i.hash);
    }

    @Override
    public int hashCode() {
        return 31 * type + Arrays.hashCode(hash);
    }
}
