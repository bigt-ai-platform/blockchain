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
    private static final Map<String, byte[]> BLS_KEYS = new ConcurrentHashMap<>();
    private static volatile Function<byte[], byte[]> fallback;
    private static volatile Function<byte[], byte[]> blsFallback;

    private ValidatorPubkeyIndex() {
    }

    public static void registerBls(byte[] pubkey, byte[] blsPubkey) {
        if (pubkey != null && blsPubkey != null) {
            BLS_KEYS.putIfAbsent(Utils.HEX.encode(Utils.sha256hash160(pubkey)), blsPubkey.clone());
        }
    }

    /** Looked up (e.g. from the store) when the BLS index has no entry; keyed by pubkey hash160. */
    public static void setBlsFallback(Function<byte[], byte[]> lookup) {
        blsFallback = lookup;
    }

    /** The BLS key {@code pubkey} registered in its STAKE deposit, or null when unknown. */
    public static byte[] registeredBls(byte[] pubkey) {
        byte[] hash = Utils.sha256hash160(pubkey);
        String k = Utils.HEX.encode(hash);
        byte[] bls = BLS_KEYS.get(k);
        if (bls == null && blsFallback != null) {
            bls = blsFallback.apply(hash);
            if (bls != null) {
                BLS_KEYS.putIfAbsent(k, bls.clone());
            }
        }
        return bls;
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
