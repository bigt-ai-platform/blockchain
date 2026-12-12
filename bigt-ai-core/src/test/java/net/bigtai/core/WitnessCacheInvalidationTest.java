package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;

/**
 * 2026-12-21 review item 18: a setter that invalidates the transaction must
 * also invalidate its witness identity, or the block serializes a stale merkle
 * root after a signature/script mutation.
 */
class WitnessCacheInvalidationTest {

    @Test
    void invalidatingTheTransactionClearsTheWitnessHash() {
        TestParams params = new TestParams();
        Transaction tx = new Transaction(params);
        tx.setData(new byte[] { 1, 2, 3 });
        tx.setDataSignature(new byte[] { 4, 5 });
        Sha256Hash before = tx.getWitnessHash();

        tx.setLockTime(7L); // calls unCache()

        assertNotEquals(before, tx.getWitnessHash(),
                "the witness hash must be recomputed after the tx is invalidated");
    }
}
