package net.bigtangle.crypto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.bouncycastle.crypto.bls.BLS12_381BasicScheme;
import org.bouncycastle.crypto.bls.BLS12_381G1;
import org.bouncycastle.crypto.bls.BLS12_381G2HashToCurve;
import org.bouncycastle.crypto.bls.BLS12_381Serialization;
import org.junit.jupiter.api.Test;

public class BlsVerifyTest {

    @Test
    public void hashToCurveMatchesBouncyCastle() {
        BLS12_381G2HashToCurve bc = new BLS12_381G2HashToCurve(BLS12_381BasicScheme.DST);
        for (int i = 0; i < 8; i++) {
            byte[] m = ("message-" + i).getBytes();
            assertEquals(bc.hashToCurve(m), BlsVerify.hashToCurve(m));
        }
        assertEquals(bc.hashToCurve(new byte[0]), BlsVerify.hashToCurve(new byte[0]));
    }

    @Test
    public void verdictsMatchBouncyCastle() {
        BigInteger sk = BLS12_381BasicScheme.keyGen(new byte[32], new byte[0]);
        BigInteger other = BLS12_381BasicScheme.keyGen(new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14,
                15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32 }, new byte[0]);
        byte[] pk = BLS12_381Serialization.compressG1(BLS12_381BasicScheme.skToPk(sk));
        byte[] otherPk = BLS12_381Serialization.compressG1(BLS12_381BasicScheme.skToPk(other));
        byte[] m = "slot-5".getBytes();
        byte[] sig = BLS12_381Serialization.compressG2(BLS12_381BasicScheme.sign(sk, m));

        assertTrue(BlsVerify.verify(pk, m, sig));
        assertTrue(bc(pk, m, sig));
        assertFalse(BlsVerify.verify(pk, "slot-6".getBytes(), sig), "wrong message");
        assertFalse(BlsVerify.verify(otherPk, m, sig), "wrong key");
        byte[] tampered = sig.clone();
        tampered[10] ^= 1;
        assertEquals(bc(pk, m, tampered), BlsVerify.verify(pk, m, tampered));
        assertFalse(BlsVerify.verify(pk, m, tampered), "tampered signature");
        assertFalse(BlsVerify.verify(new byte[48], m, sig), "zero key");
        assertFalse(BlsVerify.verify(pk, m, new byte[96]), "zero signature");
        assertFalse(BlsVerify.verify(null, m, sig));
        assertFalse(BlsVerify.verify(pk, m, null));
        // memoized key still verifies
        assertTrue(BlsVerify.verify(pk, m, sig));
    }

    @Test
    public void nativeAndJavaPathsAgree() {
        assertTrue(BlsVerify.isNative(), "blst native library must load on supported platforms");
        BigInteger sk = BLS12_381BasicScheme.keyGen(new byte[32], new byte[0]);
        byte[] pk = BLS12_381Serialization.compressG1(BLS12_381BasicScheme.skToPk(sk));
        java.util.Random rnd = new java.util.Random(42);
        for (int i = 0; i < 20; i++) {
            byte[] m = ("m" + i).getBytes();
            byte[] sig = BLS12_381Serialization.compressG2(BLS12_381BasicScheme.sign(sk, m));
            assertTrue(BlsVerify.verifyNative(pk, m, sig));
            assertEquals(BlsVerify.verifyJava(pk, m, sig), BlsVerify.verifyNative(pk, m, sig));
            byte[] wrongMsg = ("x" + i).getBytes();
            assertEquals(BlsVerify.verifyJava(pk, wrongMsg, sig), BlsVerify.verifyNative(pk, wrongMsg, sig));
            byte[] flipped = sig.clone();
            flipped[1 + rnd.nextInt(94)] ^= (byte) (1 << rnd.nextInt(8));
            assertEquals(BlsVerify.verifyJava(pk, m, flipped), BlsVerify.verifyNative(pk, m, flipped));
            byte[] junkPk = new byte[48];
            rnd.nextBytes(junkPk);
            assertEquals(BlsVerify.verifyJava(junkPk, m, sig), BlsVerify.verifyNative(junkPk, m, sig));
            byte[] junkSig = new byte[96];
            rnd.nextBytes(junkSig);
            assertEquals(BlsVerify.verifyJava(pk, m, junkSig), BlsVerify.verifyNative(pk, m, junkSig));
        }
        byte[] infSig = new byte[96];
        infSig[0] = (byte) 0xc0;
        byte[] infPk = new byte[48];
        infPk[0] = (byte) 0xc0;
        assertFalse(BlsVerify.verifyNative(pk, "m".getBytes(), infSig));
        assertFalse(BlsVerify.verifyNative(infPk, "m".getBytes(), infSig));
        assertEquals(BlsVerify.verifyJava(infPk, "m".getBytes(), infSig),
                BlsVerify.verifyNative(infPk, "m".getBytes(), infSig));
    }

    private static boolean bc(byte[] pk, byte[] m, byte[] sig) {
        try {
            return BLS12_381BasicScheme.verify(BLS12_381Serialization.decompressG1(pk, BLS12_381G1.createCurve()), m,
                    BLS12_381Serialization.decompressG2(sig));
        } catch (Exception e) {
            return false;
        }
    }
}
