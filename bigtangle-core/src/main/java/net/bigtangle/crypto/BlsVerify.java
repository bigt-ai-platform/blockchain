package net.bigtangle.crypto;

import java.math.BigInteger;
import java.util.concurrent.ConcurrentHashMap;

import org.bouncycastle.crypto.bls.BLS12_381BasicScheme;
import org.bouncycastle.crypto.bls.BLS12_381G1;
import org.bouncycastle.crypto.bls.BLS12_381G2HashToCurve;
import org.bouncycastle.crypto.bls.BLS12_381G2Point;
import org.bouncycastle.crypto.bls.BLS12_381Pairing;
import org.bouncycastle.crypto.bls.BLS12_381Serialization;
import org.bouncycastle.crypto.bls.BLS12_381SubgroupCheck;
import org.bouncycastle.crypto.bls.Fp12Element;
import org.bouncycastle.crypto.bls.Fp2Element;
import org.bouncycastle.math.ec.ECPoint;

/**
 * BLS12-381 basic-scheme verification with the same verdicts as
 * {@link BLS12_381BasicScheme#verify}. Uses native blst (~1 ms/verify) when its
 * library loads, otherwise a pure-Java path that is ~2x faster than
 * BouncyCastle (psi-endomorphism cofactor clearing, memoized public keys).
 * Set {@code -Dbigtangle.bls.native=false} to force the Java path.
 */
public final class BlsVerify {

    private static final String DST = new String(BLS12_381BasicScheme.DST, java.nio.charset.StandardCharsets.US_ASCII);
    private static final boolean NATIVE = loadNative();
    /** Pubkey hex -> validated native point; null value means invalid. */
    private static final ConcurrentHashMap<String, java.util.Optional<supranational.blst.P1_Affine>> NATIVE_PUBKEYS =
            new ConcurrentHashMap<>();

    /** |x| of the BLS12-381 curve parameter x = -0xd201000000010000. */
    private static final BigInteger ABS_X = new BigInteger("d201000000010000", 16);
    private static final ECPoint NEG_G1 = BLS12_381G1.getGenerator(BLS12_381G1.createCurve()).negate();
    /** Pubkey bytes -> validated point; a missing entry for a cached key means invalid. */
    private static final ConcurrentHashMap<String, ECPoint> PUBKEYS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> INVALID_PUBKEYS = new ConcurrentHashMap<>();
    private static final int PUBKEY_CACHE_MAX = 4096;

    private BlsVerify() {
    }

    /** Same verdict as {@code BLS12_381BasicScheme.verify(decompressG1(pk), msg, decompressG2(sig))}. */
    public static boolean verify(byte[] compressedPubkey, byte[] message, byte[] compressedSig) {
        return NATIVE ? verifyNative(compressedPubkey, message, compressedSig)
                : verifyJava(compressedPubkey, message, compressedSig);
    }

    public static boolean isNative() {
        return NATIVE;
    }

    private static boolean loadNative() {
        if (!Boolean.parseBoolean(System.getProperty("bigtangle.bls.native", "true"))) {
            return false;
        }
        try {
            return supranational.blst.P1_Affine.generator().in_group();
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean verifyNative(byte[] compressedPubkey, byte[] message, byte[] compressedSig) {
        if (compressedPubkey == null || compressedPubkey.length != 48 || message == null
                || compressedSig == null || compressedSig.length != 96) {
            return false;
        }
        try {
            supranational.blst.P1_Affine pk = nativePubkey(compressedPubkey);
            if (pk == null) {
                return false;
            }
            supranational.blst.P2_Affine sig = new supranational.blst.P2_Affine(compressedSig);
            if (sig.is_inf() || !sig.in_group()) {
                return false;
            }
            return sig.core_verify(pk, true, message, DST) == supranational.blst.BLST_ERROR.BLST_SUCCESS;
        } catch (Exception e) {
            return false;
        }
    }

    private static supranational.blst.P1_Affine nativePubkey(byte[] compressed) {
        String key = org.bouncycastle.util.encoders.Hex.toHexString(compressed);
        java.util.Optional<supranational.blst.P1_Affine> cached = NATIVE_PUBKEYS.get(key);
        if (cached != null) {
            return cached.orElse(null);
        }
        supranational.blst.P1_Affine pk;
        try {
            pk = new supranational.blst.P1_Affine(compressed);
            if (pk.is_inf() || !pk.in_group()) {
                pk = null;
            }
        } catch (Exception e) {
            pk = null;
        }
        if (NATIVE_PUBKEYS.size() >= PUBKEY_CACHE_MAX) {
            NATIVE_PUBKEYS.clear();
        }
        NATIVE_PUBKEYS.put(key, java.util.Optional.ofNullable(pk));
        return pk;
    }

    static boolean verifyJava(byte[] compressedPubkey, byte[] message, byte[] compressedSig) {
        try {
            ECPoint pk = validatedPubkey(compressedPubkey);
            if (pk == null) {
                return false;
            }
            BLS12_381G2Point sig = BLS12_381Serialization.decompressG2(compressedSig);
            if (sig == null || sig.isInfinity() || !BLS12_381SubgroupCheck.isInG2Subgroup(sig)) {
                return false;
            }
            BLS12_381G2Point q = hashToCurve(message);
            return BLS12_381Pairing.multiPair(new ECPoint[] { pk, NEG_G1 }, new BLS12_381G2Point[] { q, sig })
                    .equals(Fp12Element.ONE);
        } catch (Exception e) {
            return false;
        }
    }

    /** RFC 9380 hash_to_curve with the basic-scheme DST; equal to BouncyCastle's output. */
    public static BLS12_381G2Point hashToCurve(byte[] message) {
        BLS12_381G2HashToCurve h = new BLS12_381G2HashToCurve(BLS12_381BasicScheme.DST);
        Fp2Element[] u = h.hashToField(message);
        return clearCofactor(h.mapToCurveAndIso3(u[0]).add(h.mapToCurveAndIso3(u[1])));
    }

    /** RFC 9380 Appendix G.3 clear_cofactor_bls12381_g2 (Budroni-Pintore). */
    static BLS12_381G2Point clearCofactor(BLS12_381G2Point p) {
        BLS12_381G2Point t1 = mulX(p);
        BLS12_381G2Point t2 = psi(p);
        BLS12_381G2Point t3 = psi(psi(p.doublePoint()));
        t3 = t3.add(t2.negate());
        t2 = mulX(t1.add(t2));
        t3 = t3.add(t2);
        t3 = t3.add(t1.negate());
        return t3.add(p.negate());
    }

    private static BLS12_381G2Point mulX(BLS12_381G2Point p) {
        return p.multiply(ABS_X).negate();
    }

    private static BLS12_381G2Point psi(BLS12_381G2Point p) {
        return BLS12_381SubgroupCheck.psiG2(p);
    }

    private static ECPoint validatedPubkey(byte[] compressed) {
        if (compressed == null || compressed.length != 48) {
            return null;
        }
        String key = org.bouncycastle.util.encoders.Hex.toHexString(compressed);
        ECPoint cached = PUBKEYS.get(key);
        if (cached != null) {
            return cached;
        }
        if (INVALID_PUBKEYS.containsKey(key)) {
            return null;
        }
        ECPoint pk = null;
        try {
            pk = BLS12_381Serialization.decompressG1(compressed, BLS12_381G1.createCurve());
            if (pk != null && !BLS12_381BasicScheme.keyValidate(pk)) {
                pk = null;
            }
        } catch (Exception e) {
            pk = null;
        }
        if (PUBKEYS.size() + INVALID_PUBKEYS.size() >= PUBKEY_CACHE_MAX) {
            PUBKEYS.clear();
            INVALID_PUBKEYS.clear();
        }
        if (pk == null) {
            INVALID_PUBKEYS.put(key, Boolean.TRUE);
        } else {
            PUBKEYS.put(key, pk);
        }
        return pk;
    }
}
