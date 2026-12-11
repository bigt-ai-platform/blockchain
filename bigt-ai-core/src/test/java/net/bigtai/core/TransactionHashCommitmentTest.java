package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;

/**
 * V2 (2026-12-17 review): the transaction hash is the transaction's identity.
 * It must commit to fields a verifier can see and judge — the memo and the PQ
 * key bundle — while the signature fields cannot be part of the preimage,
 * because they are signatures OVER that hash.
 */
class TransactionHashCommitmentTest {

    @Test
    void aDifferentMemoIsADifferentTransaction() {
        Transaction a = transaction();
        Transaction b = transaction();
        b.setMemo(new MemoInfo("invoice-0002"));
        assertNotEquals(a.getHash(), b.getHash(),
                "a relayed copy with a different memo must not keep the identity of the original");
    }

    @Test
    void aDifferentPqKeyBundleIsADifferentTransaction() {
        Transaction a = pqTransaction(new byte[] { 1, 2, 3, 4 });
        Transaction b = pqTransaction(new byte[] { 1, 2, 3, 5 });
        assertNotEquals(a.getHash(), b.getHash());
    }

    @Test
    void signatureFieldsDoNotChangeTheHash() {
        Transaction a = pqTransaction(new byte[] { 1, 2, 3, 4 });
        Transaction b = pqTransaction(new byte[] { 1, 2, 3, 4 });
        a.setDataSignature(new byte[] { 9, 9 });
        b.setDataSignature(new byte[] { 8, 8 });
        a.setPqSignatureBundle(new byte[] { 7, 7 });
        b.setPqSignatureBundle(new byte[] { 6, 6 });
        assertEquals(a.getHash(), b.getHash(),
                "the field that signs the hash cannot be inside the hash");
    }

    @Test
    void aMemoChangedCopyCannotStandInForTheOriginalBlock() {
        TestParams params = new TestParams();
        Transaction original = transaction();
        Block a = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        a.addTransaction(original);
        Transaction relayed = transaction();
        relayed.setMemo(new MemoInfo("invoice-0002"));
        Block b = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        b.addTransaction(relayed);
        assertNotEquals(a.getHash(), b.getHash(),
                "the block that carries the changed copy must not claim the original block's hash");
        assertNotEquals(original.getHash(), relayed.getHash());
    }

    @Test
    void identicalTransactionsAgree() {
        assertEquals(transaction().getHash(), transaction().getHash());
    }

    private Transaction transaction() {
        TestParams params = new TestParams();
        Transaction tx = new Transaction(params);
        tx.setMemo(new MemoInfo("invoice-0001"));
        tx.addOutput(Coin.COIN, ECKey.fromPrivate(java.math.BigInteger.valueOf(1234)));
        return tx;
    }

    private Transaction pqTransaction(byte[] keyBundle) {
        TestParams params = new TestParams();
        Transaction tx = new Transaction(params);
        tx.setVersion(net.bigtai.crypto.pq.PQConstants.TX_PQ_VERSION);
        tx.setPqKeyBundle(keyBundle);
        tx.setPqSignatureBundle(new byte[] { 0, 1 });
        return tx;
    }
}
