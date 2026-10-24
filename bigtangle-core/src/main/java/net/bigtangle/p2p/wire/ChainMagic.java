package net.bigtangle.p2p.wire;

/**
 * Per-chain wire magic. The first frame on a socket carries the magic, so a
 * peer from another chain (or another network) is rejected before any payload
 * is parsed.
 */
public final class ChainMagic {

    /** 4-byte network magic values; stable forever, never re-use one. */
    public static final byte[] L0 = {0x4c, 0x30, 0x01, 0x00};          // "L0"
    public static final byte[] ORDER = {0x4f, 0x52, 0x44, 0x01};       // "ORD"
    public static final byte[] SOCIAL = {0x53, 0x4f, 0x43, 0x01};      // "SOC"
    public static final byte[] PREDICTION = {0x50, 0x52, 0x44, 0x01};  // "PRD"
    public static final byte[] EVM = {0x45, 0x56, 0x4d, 0x01};         // "EVM"

    private ChainMagic() {
    }

    /**
     * Resolves the 4-byte magic for a chain id. Known production chains get an
     * explicit constant (readable in pcaps); anything else is derived from
     * SHA-256 so new chains still get a deterministic, collision-resistant
     * value without a code change.
     */
    public static byte[] forChainId(String chainId) {
        if (chainId == null || chainId.isBlank()) {
            throw new IllegalArgumentException("chainId is required");
        }
        return switch (chainId.trim().toLowerCase()) {
            case "l0" -> L0.clone();
            case "order", "ordermatch" -> ORDER.clone();
            case "social" -> SOCIAL.clone();
            case "prediction" -> PREDICTION.clone();
            case "evm" -> EVM.clone();
            default -> derive(chainId.trim());
        };
    }

    private static byte[] derive(String chainId) {
        byte[] digest = net.bigtangle.core.Sha256Hash.hashTwice(
                ("bigtangle-p2p:" + chainId).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] magic = {digest[0], digest[1], digest[2], digest[3]};
        // Avoid a magic that is all zeroes (also used by "unset" callers).
        if (magic[0] == 0 && magic[1] == 0 && magic[2] == 0 && magic[3] == 0) {
            magic[0] = 0x42;
        }
        return magic;
    }

    public static byte[] copyOf(byte[] magic) {
        if (magic == null || magic.length != P2PCodec.MAGIC_SIZE) {
            throw new IllegalArgumentException("magic must be " + P2PCodec.MAGIC_SIZE + " bytes");
        }
        return magic.clone();
    }
}
