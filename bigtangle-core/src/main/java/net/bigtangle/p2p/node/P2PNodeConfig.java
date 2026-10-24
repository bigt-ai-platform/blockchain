package net.bigtangle.p2p.node;

import java.util.ArrayList;
import java.util.List;

import net.bigtangle.p2p.wire.NetAddress;

/** Configuration for one chain's P2P listener/connector. */
public record P2PNodeConfig(int port, byte[] magic, List<String> seeds, String userAgent,
        int startHeight, int maxPeers, int maxMessageBytes, long pingIntervalMs,
        long connectIntervalMs, byte[] genesisHash) {

    public P2PNodeConfig {
        if (port < 0 || port > 0xffff) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        if (magic == null || magic.length != 4) {
            throw new IllegalArgumentException("magic must be 4 bytes");
        }
        magic = magic.clone();
        seeds = seeds == null ? List.of() : List.copyOf(new ArrayList<>(seeds));
        if (userAgent == null || userAgent.isBlank()) {
            userAgent = "bigtangle:dev";
        }
        if (maxPeers <= 0) {
            maxPeers = 64;
        }
        if (maxMessageBytes <= 0) {
            maxMessageBytes = 32 * 1024 * 1024;
        }
        if (pingIntervalMs <= 0) {
            pingIntervalMs = 120_000;
        }
        if (connectIntervalMs <= 0) {
            connectIntervalMs = 30_000;
        }
        if (genesisHash == null) {
            genesisHash = new byte[32];
        }
        if (genesisHash.length != 32) {
            throw new IllegalArgumentException("genesisHash must be 32 bytes");
        }
        genesisHash = genesisHash.clone();
    }

    /** Constructor without a pinned genesis (unit tests / legacy callers). */
    public P2PNodeConfig(int port, byte[] magic, List<String> seeds, String userAgent,
            int startHeight, int maxPeers, int maxMessageBytes, long pingIntervalMs,
            long connectIntervalMs) {
        this(port, magic, seeds, userAgent, startHeight, maxPeers, maxMessageBytes,
                pingIntervalMs, connectIntervalMs, new byte[32]);
    }

    @Override
    public byte[] magic() {
        return magic.clone();
    }

    @Override
    public byte[] genesisHash() {
        return genesisHash.clone();
    }

    public static P2PNodeConfig defaults(int port, byte[] magic, List<String> seeds) {
        return defaults(port, magic, seeds, new byte[32]);
    }

    public static P2PNodeConfig defaults(int port, byte[] magic, List<String> seeds,
            byte[] genesisHash) {
        return new P2PNodeConfig(port, magic, seeds, "bigtangle:dev", 0, 64,
                32 * 1024 * 1024, 120_000, 30_000, genesisHash);
    }

    public List<NetAddress> seedAddresses() {
        List<NetAddress> addresses = new ArrayList<>();
        for (String seed : seeds) {
            String value = seed.trim();
            if (value.isEmpty()) {
                continue;
            }
            String host = value;
            int port = this.port;
            int colon = value.lastIndexOf(':');
            if (colon > 0 && colon < value.length() - 1) {
                host = value.substring(0, colon);
                try {
                    port = Integer.parseInt(value.substring(colon + 1));
                } catch (NumberFormatException ignored) {
                    // keep the default port
                }
            }
            addresses.add(NetAddress.fromHost(host, port));
        }
        return addresses;
    }
}
