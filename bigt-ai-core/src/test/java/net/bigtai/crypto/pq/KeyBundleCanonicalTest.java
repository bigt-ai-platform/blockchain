package net.bigtai.crypto.pq;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 2026-12-18 review C2: a key bundle has one canonical wire encoding, matching
 * the hardened SignatureBundle parser. Any variant that decodes to the same
 * semantic key but consumes different bytes must be rejected deterministically.
 */
class KeyBundleCanonicalTest {

    private static KeyBundle canonical() {
        return new KeyBundle(List.of(
                new KeyBundle.Entry(PQConstants.ALG_ML_DSA_87, new byte[] { 1, 2, 3 }),
                new KeyBundle.Entry(PQConstants.ALG_SLH_DSA_SHA2_256S, new byte[] { 4, 5 })));
    }

    @Test
    void canonicalBundleRoundTrips() {
        KeyBundle original = canonical();
        byte[] bytes = original.serialize();
        assertEquals(original, KeyBundle.deserialize(bytes));
        assertArrayEquals(bytes, KeyBundle.deserialize(bytes).serialize());
    }

    @Test
    void trailingBytesAreRejected() {
        byte[] bytes = canonical().serialize();
        byte[] padded = java.util.Arrays.copyOf(bytes, bytes.length + 1);
        assertThrows(IllegalArgumentException.class, () -> KeyBundle.deserialize(padded));
    }

    @Test
    void duplicateAlgorithmIsRejected() {
        KeyBundle duplicate = new KeyBundle(List.of(
                new KeyBundle.Entry(PQConstants.ALG_ML_DSA_87, new byte[] { 1 }),
                new KeyBundle.Entry(PQConstants.ALG_ML_DSA_87, new byte[] { 2 })));
        assertThrows(IllegalArgumentException.class,
                () -> KeyBundle.deserialize(duplicate.serialize()));
    }

    @Test
    void unknownAlgorithmIsRejected() {
        KeyBundle unknown = new KeyBundle(List.of(
                new KeyBundle.Entry(99, new byte[] { 1 })));
        assertThrows(IllegalArgumentException.class,
                () -> KeyBundle.deserialize(unknown.serialize()));
    }

    @Test
    void olderVersionIsRejected() {
        KeyBundle old = new KeyBundle(PQConstants.BUNDLE_VERSION - 1, List.of(
                new KeyBundle.Entry(PQConstants.ALG_ML_DSA_87, new byte[] { 1 })));
        assertThrows(IllegalArgumentException.class,
                () -> KeyBundle.deserialize(old.serialize()));
    }

    @Test
    void unsortedEntriesAreRejected() {
        // Manually emit SLH-DSA before ML-DSA; the canonical constructor would sort.
        byte[] raw = rawBundle(PQConstants.BUNDLE_VERSION,
                new int[] { PQConstants.ALG_SLH_DSA_SHA2_256S, PQConstants.ALG_ML_DSA_87 },
                new byte[][] { { 4, 5 }, { 1, 2, 3 } });
        assertThrows(IllegalArgumentException.class, () -> KeyBundle.deserialize(raw));
    }


    @Test
    void canonicalKeyBundleCarriesARealSignatureThatVerifies() {
        byte[] mlSeed = new byte[32];
        byte[] slhSeed = new byte[32];
        java.util.Arrays.fill(mlSeed, (byte) 11);
        java.util.Arrays.fill(slhSeed, (byte) 13);
        net.bigtai.core.PQKey key = net.bigtai.core.PQKey.fromSeeds(mlSeed, slhSeed);

        // Re-parse through the canonical deserializer, then verify with the
        // parsed bundle through the real proposer and witness verification paths.
        KeyBundle parsed = KeyBundle.deserialize(key.getKeyBundleBytes());
        assertArrayEquals(key.getKeyBundleBytes(), parsed.serialize());
        net.bigtai.core.Sha256Hash signingHash = net.bigtai.core.Sha256Hash.of("canonical-bundle-path".getBytes());
        // The canonical bundle verifies through both the runtime witness path
        // (TX domain + per-algorithm domains) and the proposer path (which
        // signs the same domain-separated message directly).
        SignatureBundle signature = key.sign(signingHash, true);
        assertTrue(PQScriptUtils.verifyPQ(PQScriptUtils.prefixedPubkey(parsed), signature.serialize(), signingHash),
                "a canonical dual-suite bundle must verify through the runtime witness path");

        net.bigtai.crypto.pq.PQSignatureProvider provider = PQScriptUtils.getProvider();
        byte[] mlMsg = PQScriptUtils.domainSeparatedHash(signingHash.getBytes(), PQConstants.MLDSA_SIG_DOMAIN);
        byte[] slhMsg = PQScriptUtils.domainSeparatedHash(signingHash.getBytes(), PQConstants.SLHDSA_SIG_DOMAIN);
        SignatureBundle proposerSignature = new SignatureBundle(List.of(
                new SignatureBundle.Entry(PQConstants.ALG_ML_DSA_87,
                        provider.sign(PQConstants.ALG_ML_DSA_87, key.getMLDSAPrivateKey(), mlMsg)),
                new SignatureBundle.Entry(PQConstants.ALG_SLH_DSA_SHA2_256S,
                        provider.sign(PQConstants.ALG_SLH_DSA_SHA2_256S, key.getSLHDSAPrivateKey(), slhMsg))));
        assertTrue(PQScriptUtils.verifyProposerSignature(parsed, proposerSignature, signingHash.getBytes()),
                "a canonical dual-suite bundle must verify as a proposer");
    }

    private static byte[] rawBundle(int version, int[] algorithms, byte[][] keys) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(version);
        out.write(algorithms.length);
        for (int i = 0; i < algorithms.length; i++) {
            out.write(algorithms[i]);
            out.write((keys[i].length >>> 8) & 0xFF);
            out.write(keys[i].length & 0xFF);
            out.write(keys[i], 0, keys[i].length);
        }
        return out.toByteArray();
    }
}
