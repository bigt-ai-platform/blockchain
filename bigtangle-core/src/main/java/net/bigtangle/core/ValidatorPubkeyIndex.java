package net.bigtangle.core;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Resolves a validator's full ML-DSA pubkey from its hash160, so compact beacons
 * can reference attesters by hash. A resolved key is checked against the hash.
 */
public final class ValidatorPubkeyIndex {

    private static final Map<String, byte[]> KEYS = new ConcurrentHashMap<>();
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
        if (key == null && fallback != null) {
            key = fallback.apply(hash160);
            if (key != null && java.util.Arrays.equals(Utils.sha256hash160(key), hash160)) {
                KEYS.putIfAbsent(k, key.clone());
            } else {
                key = null;
            }
        }
        return key;
    }
}
