package net.bigtai.p2p.node;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.core.Sha256Hash;
import net.bigtai.p2p.wire.NetAddress;

/**
 * Bitcoin-style address manager: a "new" table bucketed by /16 network plus a
 * "tried" table of addresses that completed a handshake. There is no DHT; peers
 * learn addresses via {@code addr}/{@code getaddr} on the same P2P port.
 *
 * <p>In-memory for now (per-process). Persistence to the store is a separate
 * follow-up so restart does not lose the peer set.</p>
 */
public final class AddrMan {

    public static final int DEFAULT_NEW_BUCKETS = 256;
    public static final int DEFAULT_TRIED_BUCKETS = 64;
    public static final int DEFAULT_BUCKET_SIZE = 64;

    private final int newBuckets;
    private final int triedBuckets;
    private final int bucketSize;
    private final List<LinkedHashMap<String, NetAddress>> newTable;
    private final List<LinkedHashMap<String, NetAddress>> triedTable;

    public AddrMan() {
        this(DEFAULT_NEW_BUCKETS, DEFAULT_TRIED_BUCKETS, DEFAULT_BUCKET_SIZE);
    }

    public AddrMan(int newBuckets, int triedBuckets, int bucketSize) {
        if (newBuckets <= 0 || triedBuckets <= 0 || bucketSize <= 0) {
            throw new IllegalArgumentException("bucket counts/size must be positive");
        }
        this.newBuckets = newBuckets;
        this.triedBuckets = triedBuckets;
        this.bucketSize = bucketSize;
        this.newTable = createTable(newBuckets);
        this.triedTable = createTable(triedBuckets);
    }

    private static List<LinkedHashMap<String, NetAddress>> createTable(int buckets) {
        List<LinkedHashMap<String, NetAddress>> table = new ArrayList<>(buckets);
        for (int i = 0; i < buckets; i++) {
            table.add(new LinkedHashMap<>());
        }
        return table;
    }

    public static String key(NetAddress address) {
        return address.hostString() + ":" + address.port();
    }

    /** /16 source group, Bitcoin's anti-eclipse bucketing unit. */
    public static String group(NetAddress address) {
        byte[] ip = address.ip();
        if (ip.length == 16 && ip[10] == (byte) 0xff && ip[11] == (byte) 0xff) {
            return (ip[12] & 0xff) + "." + (ip[13] & 0xff);
        }
        return Integer.toHexString(((ip[0] & 0xff) << 8) | (ip[1] & 0xff));
    }

    public synchronized boolean add(NetAddress address) {
        return add(address, "");
    }

    public synchronized boolean add(NetAddress address, String sourceGroup) {
        if (address == null || address.port() == NetAddress.UNSPECIFIED_PORT
                || !isRoutable(address)) {
            return false;
        }
        String key = key(address);
        if (containsNew(key) || containsTried(key)) {
            return false;
        }
        int bucket = bucketFor(address, sourceGroup, newBuckets, 0);
        LinkedHashMap<String, NetAddress> map = newTable.get(bucket);
        if (map.size() >= bucketSize) {
            // Evict the oldest entry in this bucket (Bitcoin replaces by
            // quality; insertion order is a simple, deterministic stand-in).
            String oldest = map.keySet().iterator().next();
            map.remove(oldest);
        }
        map.put(key, address);
        return true;
    }

    public synchronized void markTried(NetAddress address) {
        if (address == null || !isRoutable(address)) {
            return;
        }
        String key = key(address);
        for (Map<String, NetAddress> bucket : newTable) {
            bucket.remove(key);
        }
        if (containsTried(key)) {
            return;
        }
        int bucket = bucketFor(address, "", triedBuckets, 1);
        LinkedHashMap<String, NetAddress> map = triedTable.get(bucket);
        if (map.size() >= bucketSize) {
            map.remove(map.keySet().iterator().next());
        }
        map.put(key, address);
    }

    /** Tried addresses first, then new ones, newest-last per bucket. */
    public synchronized List<NetAddress> entries(int max) {
        List<NetAddress> out = new ArrayList<>(Math.min(max, size()));
        append(triedTable, out, max);
        append(newTable, out, max);
        return out;
    }

    private static void append(List<LinkedHashMap<String, NetAddress>> table,
            List<NetAddress> out, int max) {
        for (LinkedHashMap<String, NetAddress> bucket : table) {
            for (NetAddress address : bucket.values()) {
                if (out.size() >= max) {
                    return;
                }
                out.add(address);
            }
        }
    }

    public synchronized int size() {
        return count(newTable) + count(triedTable);
    }

    private static int count(List<LinkedHashMap<String, NetAddress>> table) {
        int total = 0;
        for (Map<String, NetAddress> bucket : table) {
            total += bucket.size();
        }
        return total;
    }

    public synchronized boolean contains(NetAddress address) {
        String key = key(address);
        return containsNew(key) || containsTried(key);
    }

    private boolean containsNew(String key) {
        for (Map<String, NetAddress> bucket : newTable) {
            if (bucket.containsKey(key)) {
                return true;
            }
        }
        return false;
    }

    private boolean containsTried(String key) {
        for (Map<String, NetAddress> bucket : triedTable) {
            if (bucket.containsKey(key)) {
                return true;
            }
        }
        return false;
    }

    /** Forgets an address (self-connection, unreachable peer, bad gossip). */
    public synchronized boolean remove(NetAddress address) {
        if (address == null) {
            return false;
        }
        String key = key(address);
        boolean removed = false;
        for (Map<String, NetAddress> bucket : newTable) {
            removed |= bucket.remove(key) != null;
        }
        for (Map<String, NetAddress> bucket : triedTable) {
            removed |= bucket.remove(key) != null;
        }
        return removed;
    }

    /** Stable `host:port` lines for on-disk persistence. */
    public synchronized List<String> toLines() {
        List<String> lines = new ArrayList<>(size());
        for (LinkedHashMap<String, NetAddress> bucket : triedTable) {
            for (NetAddress address : bucket.values()) {
                lines.add(address.hostString() + ":" + address.port());
            }
        }
        for (LinkedHashMap<String, NetAddress> bucket : newTable) {
            for (NetAddress address : bucket.values()) {
                lines.add(address.hostString() + ":" + address.port());
            }
        }
        return lines;
    }

    /** Tried addresses only, i.e. those that completed a handshake. */
    public synchronized List<NetAddress> triedEntries(int max) {
        List<NetAddress> out = new ArrayList<>(Math.min(max, count(triedTable)));
        append(triedTable, out, max);
        return out;
    }

    /**
     * Tried-table addresses only: unlike {@link #toLines()} these all completed
     * a handshake, so persisting just these keeps a poisoned new-table entry
     * (for example an inbound connection's ephemeral source port) from
     * surviving a restart.
     */
    public synchronized List<String> triedLines() {
        List<String> lines = new ArrayList<>(count(triedTable));
        for (LinkedHashMap<String, NetAddress> bucket : triedTable) {
            for (NetAddress address : bucket.values()) {
                lines.add(address.hostString() + ":" + address.port());
            }
        }
        return lines;
    }

    /** Re-adds persisted addresses; invalid/DNS-failing lines are skipped. */
    public synchronized int addLines(List<String> lines) {
        if (lines == null) {
            return 0;
        }
        int added = 0;
        for (String line : lines) {
            String value = line == null ? "" : line.trim();
            if (value.isEmpty() || value.startsWith("#")) {
                continue;
            }
            int colon = value.lastIndexOf(':');
            if (colon <= 0 || colon == value.length() - 1) {
                continue;
            }
            try {
                String host = value.substring(0, colon);
                int port = Integer.parseInt(value.substring(colon + 1));
                if (add(NetAddress.fromHost(host, port))) {
                    added++;
                }
            } catch (RuntimeException ignored) {
                // skip malformed/persisted entries that no longer resolve
            }
        }
        return added;
    }

    /**
     * Bitcoin's routability filter: loopback, unspecified, link-local, multicast
     * and reserved ranges must never enter the peer table from gossip (they
     * point at the node itself or an unbindable/relay-target range). Private
     * RFC1918/ULA space stays allowed because production meshes also live on a
     * private network.
     */
    public static boolean isRoutable(NetAddress address) {
        if (address == null) {
            return false;
        }
        byte[] ip = address.ip();
        boolean ipv4Mapped = true;
        for (int i = 0; i < 10; i++) {
            if (ip[i] != 0) {
                ipv4Mapped = false;
                break;
            }
        }
        if (ipv4Mapped && ip[10] == (byte) 0xff && ip[11] == (byte) 0xff) {
            int a = ip[12] & 0xff;
            int b = ip[13] & 0xff;
            if (a == 0 || a == 127 || a >= 224) {
                return false; // unspecified/loopback/multicast+reserved
            }
            if (a == 169 && b == 254) {
                return false; // link-local
            }
            if (a == 192 && b == 0 && (ip[14] & 0xff) == 0) {
                return false; // 192.0.0.0/24 IETF protocol assignments
            }
            if (a == 198 && (b == 18 || b == 19)) {
                return false; // benchmarking
            }
            return true;
        }
        boolean allZero = true;
        for (byte b : ip) {
            if (b != 0) {
                allZero = false;
                break;
            }
        }
        if (allZero) {
            return false; // ::
        }
        // ::1 loopback
        boolean loopback = true;
        for (int i = 0; i < 15; i++) {
            if (ip[i] != 0) {
                loopback = false;
                break;
            }
        }
        if (loopback && ip[15] == 1) {
            return false;
        }
        int first = ip[0] & 0xff;
        if (first == 0xff) {
            return false; // multicast ff00::/8
        }
        // fe80::/10 link-local
        if (first == 0xfe && (ip[1] & 0xc0) == 0x80) {
            return false;
        }
        return true;
    }

    private static int bucketFor(NetAddress address, String sourceGroup, int buckets, int tableSalt) {
        String material = group(address) + "|" + (sourceGroup == null ? "" : sourceGroup)
                + "|" + tableSalt;
        byte[] hash = Sha256Hash.hashTwice(material.getBytes(StandardCharsets.UTF_8));
        int value = ((hash[0] & 0xff) << 24) | ((hash[1] & 0xff) << 16)
                | ((hash[2] & 0xff) << 8) | (hash[3] & 0xff);
        return Math.floorMod(value, buckets);
    }
}
