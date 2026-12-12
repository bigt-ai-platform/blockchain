package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;

/**
 * 2026-12-20 review item 19: the signature fields sign {@link Transaction#getHash()},
 * so they cannot be part of it. The block's merkle root now commits a witness
 * hash that includes them: two blocks whose only difference is
 * {@code dataSignature}/{@code pqSignatureBundle} can no longer share a block
 * hash (and therefore a verdict).
 */
class TransactionWitnessCommitmentTest {

    private final TestParams params = new TestParams();

    @Test
    void theSignatureDoesNotChangeTheTxid() {
        assertEquals(funded(1).getHash(), funded(2).getHash(),
                "the txid is the message the signature covers");
    }

    @Test
    void theSignatureChangesTheWitnessIdentity() {
        assertNotEquals(funded(1).getWitnessHash(), funded(2).getWitnessHash(),
                "the witness hash commits the signature bytes");
    }

    @Test
    void aBlockMerkleRootCommitsTheSignature() {
        assertNotEquals(block(funded(1)).getMerkleRoot(), block(funded(2)).getMerkleRoot(),
                "a copied block with different signature bytes must get a different merkle root");
        assertNotEquals(block(funded(1)).getHash(), block(funded(2)).getHash(),
                "and therefore a different block hash");
    }

    @Test
    void anUnsignedTransactionKeepsItsHistoricalLeaf() {
        Transaction unsigned = new Transaction(params);
        unsigned.setData(new byte[] { 4, 5, 6 });
        assertEquals(unsigned.getHash(), unsigned.getWitnessHash(),
                "unsigned transactions keep the old merkle leaf");
    }

    private Transaction funded(int signatureByte) {
        Transaction tx = new Transaction(params);
        tx.setData(new byte[] { 1, 2, 3 });
        tx.setDataSignature(new byte[] { (byte) signatureByte, (byte) signatureByte });
        return tx;
    }

    private Block block(Transaction tx) {
        Block block = Block.setBlock7(params, Sha256Hash.of("prev".getBytes()),
                Sha256Hash.of("branch".getBytes()), BlockType.BLOCKTYPE_TOKEN_CREATION.name(), 0, 0);
        block.addTransaction(tx);
        return block;
    }
}
