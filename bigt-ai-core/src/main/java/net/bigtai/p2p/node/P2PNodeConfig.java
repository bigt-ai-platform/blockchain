package net.bigtai.p2p.node;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import net.bigtai.p2p.wire.NetAddress;
import net.bigtai.p2p.wire.VersionMessage;

/** Configuration for one chain's P2P listener/connector. */
public record P2PNodeConfig(int port, byte[] magic, List<String> seeds, String userAgent,
        int startHeight, int maxPeers, int maxMessageBytes, long pingIntervalMs,
        long connectIntervalMs, byte[] genesisHash, byte[] consensusDigest,
        Map<String, byte[]> consensusGroupDigests) {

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
            userAgent = "bigtai:dev";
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
        if (consensusDigest == null) {
            consensusDigest = new byte[VersionMessage.CONSENSUS_DIGEST_SIZE];
        }
        if (consensusDigest.length != VersionMessage.CONSENSUS_DIGEST_SIZE) {
            throw new IllegalArgumentException("consensusDigest must be "
                    + VersionMessage.CONSENSUS_DIGEST_SIZE + " bytes");
        }
        if (VersionMessage.isZero(consensusDigest)) {
            throw new IllegalArgumentException(
                    "consensusDigest must be non-zero (consensus-parameter identity is required)");
        }
        consensusDigest = consensusDigest.clone();
        if (consensusGroupDigests == null) {
            consensusGroupDigests = Collections.emptyMap();
        }
        if (consensusGroupDigests.size() > VersionMessage.MAX_CONSENSUS_GROUPS) {
            throw new IllegalArgumentException("too many consensus parameter groups");
        }
        TreeMap<String, byte[]> sorted = new TreeMap<>();
        for (Map.Entry<String, byte[]> entry : consensusGroupDigests.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null
                    || entry.getValue().length != VersionMessage.CONSENSUS_DIGEST_SIZE) {
                throw new IllegalArgumentException("invalid consensus parameter group digest");
            }
            sorted.put(entry.getKey(), entry.getValue().clone());
        }
        consensusGroupDigests = Collections.unmodifiableMap(new LinkedHashMap<>(sorted));
    }

    /**
     * Legacy constructor: no consensus-parameter digest. Kept for source
     * compatibility but fails closed in the record constructor (F-3).
     */
    @Deprecated
    public P2PNodeConfig(int port, byte[] magic, List<String> seeds, String userAgent,
            int startHeight, int maxPeers, int maxMessageBytes, long pingIntervalMs,
            long connectIntervalMs, byte[] genesisHash) {
        this(port, magic, seeds, userAgent, startHeight, maxPeers, maxMessageBytes,
                pingIntervalMs, connectIntervalMs, genesisHash,
                new byte[VersionMessage.CONSENSUS_DIGEST_SIZE], Collections.emptyMap());
    }

    /** Legacy constructor without pinned genesis/consensus (fails closed in the record constructor). */
    @Deprecated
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

    @Override
    public byte[] consensusDigest() {
        return consensusDigest.clone();
    }

    @Override
    public Map<String, byte[]> consensusGroupDigests() {
        LinkedHashMap<String, byte[]> copy = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : consensusGroupDigests.entrySet()) {
            copy.put(entry.getKey(), entry.getValue().clone());
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Legacy zero-digest helper; kept only as a fail-closed compatibility
     * entry point.
     */
    @Deprecated
    public static P2PNodeConfig defaults(int port, byte[] magic, List<String> seeds) {
        return defaults(port, magic, seeds, new byte[32]);
    }

    @Deprecated
    public static P2PNodeConfig defaults(int port, byte[] magic, List<String> seeds,
            byte[] genesisHash) {
        return new P2PNodeConfig(port, magic, seeds, "bigtai:dev", 0, 64,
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
