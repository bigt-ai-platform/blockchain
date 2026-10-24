package net.bigtangle.p2p.wire;

/** Bitcoin-style service bits advertised in {@code version} and {@code addr}. */
public final class P2PServices {

    /** Serves the full chain history (Bitcoin's NODE_NETWORK). */
    public static final long NODE_NETWORK = 1L;
    /** Serves only recent history; {@code prunedBelow} says where it starts. */
    public static final long NODE_NETWORK_LIMITED = 1L << 10;

    private P2PServices() {
    }

    public static boolean isFull(long services) {
        return (services & NODE_NETWORK) != 0;
    }

    public static boolean isLimited(long services) {
        return (services & NODE_NETWORK_LIMITED) != 0;
    }

    /** Full peers always qualify; limited peers only for ranges at/above their floor. */
    public static boolean canServe(long services, int prunedBelow, long fromHeight) {
        if (isFull(services)) {
            return true;
        }
        return isLimited(services) && prunedBelow <= fromHeight;
    }
}
