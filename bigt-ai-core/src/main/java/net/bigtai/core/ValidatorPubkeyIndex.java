package net.bigtai.core;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Resolves a validator's full ML-DSA pubkey from its hash160, so compact beacons
 * can reference attesters by hash. A resolved key is checked against the hash.
 */
public final class ValidatorPubkeyIndex {

    private static final Map<String, byte[]> KEYS = new ConcurrentHashMap<>();
    // V5 (2026-12-05 review): a junk beacon can reference random attester
    // hash160s. Without a negative cache every such miss walks the stake table
    // on every retry. A miss is only a cache entry, never a verdict: it expires
    // so a key registered later still resolves.
    private static final Map<String, Long> MISSES = new ConcurrentHashMap<>();
    private static final long MISS_TTL_MS = Long.getLong("pos.pubkeyMissTtlMs", 60_000L);
    private static final int MISS_MAX_ENTRIES = 100_000;
    private static volatile Function<byte[], byte[]> fallback;

    private ValidatorPubkeyIndex() {
    }

    public static void register(byte[] pubkey) {
        if (pubkey != null && pubkey.length > 0) {
            KEYS.putIfAbsent(Utils.HEX.encode(Utils.sha256hash160(pubkey)), pubkey.clone());
        }
    }

    /** Looked up (e.g. from the store) when the in-memory index has no entry. */
    public static void setFallback(Function<byte[], byte[]> lookup) {
        fallback = lookup;
    }

    /** The full pubkey for {@code hash160}, or null when unknown. */
    public static byte[] resolve(byte[] hash160) {
        String k = Utils.HEX.encode(hash160);
        byte[] key = KEYS.get(k);
        if (key != null) {
            return key;
        }
        long now = System.currentTimeMillis();
        Long missedAt = MISSES.get(k);
        if (missedAt != null && now - missedAt < MISS_TTL_MS) {
            return null;
        }
        if (fallback != null) {
            key = fallback.apply(hash160);
            if (key != null && java.util.Arrays.equals(Utils.sha256hash160(key), hash160)) {
                KEYS.putIfAbsent(k, key.clone());
                MISSES.remove(k);
            } else {
                key = null;
            }
        }
        if (key == null) {
            if (MISSES.size() >= MISS_MAX_ENTRIES) {
                MISSES.clear();
            }
            MISSES.put(k, now);
        }
        return key;
    }

    /** Clears the in-memory index. Test isolation only. */
    public static void clear() {
        KEYS.clear();
        MISSES.clear();
    }
}
