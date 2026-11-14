package net.bigtangle.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.Test;

public class SecurityMerkleTest {

    @Test
    public void singleLeafProofVerifies() {
        Sha256Hash leaf = SecurityMerkle.leafHash("action-1", "addr-1", BigInteger.TEN);
        Sha256Hash root = SecurityMerkle.root(List.of(leaf));
        assertEquals(leaf, root);
        assertTrue(SecurityMerkle.verify(root, leaf, List.of()));
    }

    @Test
    public void twoLeafProofVerifiesAndTamperFails() {
        Sha256Hash a = SecurityMerkle.leafHash("action-1", "addr-a", BigInteger.TEN);
        Sha256Hash b = SecurityMerkle.leafHash("action-1", "addr-b", BigInteger.valueOf(20));
        Sha256Hash root = SecurityMerkle.root(List.of(a, b));
        assertTrue(SecurityMerkle.verify(root, a, List.of(Utils.HEX.encode(b.getBytes()))));
        assertTrue(SecurityMerkle.verify(root, b, List.of(Utils.HEX.encode(a.getBytes()))));
        assertFalse(SecurityMerkle.verify(root, a, List.of(Utils.HEX.encode(a.getBytes()))));
        assertFalse(SecurityMerkle.verify(root, a, List.of("not-hex")));
    }

    @Test
    public void leafIsDomainSeparated() {
        Sha256Hash a = SecurityMerkle.leafHash("action-1", "addr-a", BigInteger.TEN);
        Sha256Hash b = SecurityMerkle.leafHash("action-2", "addr-a", BigInteger.TEN);
        assertFalse(a.equals(b));
    }

    @Test
    public void generatedProofsVerifyForOddLeafCount() {
        Sha256Hash a = SecurityMerkle.leafHash("action-1", "addr-a", BigInteger.TEN);
        Sha256Hash b = SecurityMerkle.leafHash("action-1", "addr-b", BigInteger.valueOf(20));
        Sha256Hash c = SecurityMerkle.leafHash("action-1", "addr-c", BigInteger.valueOf(30));
        SecurityMerkle.Tree tree = SecurityMerkle.tree(List.of(c, a, b));
        for (int i = 0; i < tree.leaves().size(); i++) {
            assertTrue(SecurityMerkle.verify(tree.root(), tree.leaves().get(i), tree.proof(i)));
        }
    }
}
