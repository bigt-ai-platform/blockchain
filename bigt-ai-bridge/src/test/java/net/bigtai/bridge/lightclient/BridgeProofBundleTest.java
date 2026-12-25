package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockMerkleProof;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.TestParams;

public class BridgeProofBundleTest {

    @Test
    public void bundleAndBurnBlockProofVerifyAndRejectTampering() throws Exception {
        TestParams params = new TestParams();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        PQKey owner = PQKey.createNew();
        Address address = Address.fromHash160(params, owner.getPubKeyHash());
        Transaction tx = new Transaction(params);
        tx.addOutput(Coin.valueOf(1234, net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID),
                address);
        block.addTransaction(tx);

        Sha256Hash blockHash = block.getHash();
        List<Sha256Hash> confirmed = new ArrayList<>();
        confirmed.add(blockHash);
        confirmed.add(Sha256Hash.of("confirmed-other".getBytes()));
        // MerkleProof.buildProofFor binary-searches the leaf list with
        // Sha256Hash.compareTo (reversed-byte order), so sort naturally.
        confirmed.sort(java.util.Comparator.naturalOrder());
        Sha256Hash root = MerkleProof.computeRoot(confirmed);
        MerkleProof blockProof = MerkleProof.buildProofFor(confirmed, blockHash);
        BlockMerkleProof txProof = BlockMerkleProof.build(
                List.of(tx.getWitnessHash()), 0);

        BridgeProofBundle bundle = new BridgeProofBundle("L0", 1,
                Sha256Hash.of("checkpoint".getBytes()), root, List.of(),
                block.bitcoinSerialize(), 0, txProof, blockProof);
        BridgeProofBundle parsed = BridgeProofBundle.parse(bundle.toByteArray());
        BridgeProofBundle.VerifiedLock verified = parsed.verifyBlock(params);
        assertNotNull(verified);
        assertEquals(blockHash, verified.getBlockHash());
        assertEquals(tx.getHash(), verified.getTransaction().getHash());

        BridgeProofBundle wrongIndex = new BridgeProofBundle("L0", 1,
                Sha256Hash.of("checkpoint".getBytes()), root, List.of(),
                block.bitcoinSerialize(), 1, txProof, blockProof);
        assertNull(wrongIndex.verifyBlock(params));

        BridgeBlockProof blockProofOnly = new BridgeBlockProof(block.bitcoinSerialize(), 0,
                txProof, blockProof);
        BridgeBlockProof parsedBlockProof = BridgeBlockProof.parse(blockProofOnly.toByteArray());
        BridgeBlockProof.VerifiedBlock verifiedBlock = parsedBlockProof.verify(params, root);
        assertNotNull(verifiedBlock);
        assertEquals(blockHash, verifiedBlock.getBlockHash());
        assertEquals(tx.getHash(), verifiedBlock.getTransaction().getHash());
        assertNull(parsedBlockProof.verify(params, Sha256Hash.of("wrong-root".getBytes())));
    }


    private static Transaction paddedTx(TestParams params, int targetSize) throws Exception {
        Transaction tx = new Transaction(params);
        int dataLen = Math.max(0, targetSize - tx.bitcoinSerialize().length);
        for (int i = 0; i < 12; i++) {
            tx.setData(new byte[dataLen]);
            int actual = tx.bitcoinSerialize().length;
            if (actual == targetSize) {
                return tx;
            }
            dataLen += targetSize - actual;
            if (dataLen < 0) {
                throw new IllegalStateException("target transaction size too small: " + targetSize);
            }
        }
        throw new IllegalStateException("could not size transaction to " + targetSize
                + " (got " + tx.bitcoinSerialize().length + ")");
    }

    private static Transaction paddedTx(TestParams params, int targetSize,
            String dataClassName) throws Exception {
        Transaction tx = new Transaction(params);
        tx.setDataClassName(dataClassName);
        int dataLen = Math.max(0, targetSize - tx.bitcoinSerialize().length);
        for (int i = 0; i < 12; i++) {
            tx.setData(new byte[dataLen]);
            int actual = tx.bitcoinSerialize().length;
            if (actual == targetSize) {
                return tx;
            }
            dataLen += targetSize - actual;
            if (dataLen < 0) {
                throw new IllegalStateException("target transaction size too small: " + targetSize);
            }
        }
        throw new IllegalStateException("could not size transaction to " + targetSize
                + " (got " + tx.bitcoinSerialize().length + ")");
    }

    private static Block singletonBlock(TestParams params, BlockType type, Transaction tx) {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(type);
        block.addTransaction(tx);
        return block;
    }

    private static BridgeProofBundle bundleFor(Block block, Transaction tx) throws Exception {
        Sha256Hash blockHash = block.getHash();
        List<Sha256Hash> confirmed = List.of(blockHash);
        Sha256Hash root = MerkleProof.computeRoot(confirmed);
        MerkleProof blockProof = MerkleProof.buildProofFor(confirmed, blockHash);
        BlockMerkleProof txProof = BlockMerkleProof.build(
                List.of(tx.getWitnessHash()), 0);
        return BridgeProofBundle.parse(new BridgeProofBundle("L0", 1,
                Sha256Hash.of("checkpoint".getBytes()), root, List.of(),
                block.bitcoinSerialize(), 0, txProof, blockProof).toByteArray());
    }

    @Test
    public void transferBlockCarryingBurnPayloadIsNotAValidBurnProof() throws Exception {
        TestParams params = new TestParams();
        Transaction tx = new Transaction(params);
        tx.setDataClassName("BridgeBurnInfo");
        tx.setData(new byte[] { 1, 2, 3 });
        Block block = singletonBlock(params, BlockType.BLOCKTYPE_TRANSFER, tx);
        assertNull(bundleFor(block, tx).verifyBlock(params),
                "C1: L0 must never accept a burn proof pointing at an ordinary TRANSFER block");

        Sha256Hash blockHash = block.getHash();
        List<Sha256Hash> confirmed = List.of(blockHash);
        Sha256Hash root = MerkleProof.computeRoot(confirmed);
        MerkleProof blockProof = MerkleProof.buildProofFor(confirmed, blockHash);
        BlockMerkleProof txProof = BlockMerkleProof.build(List.of(tx.getWitnessHash()), 0);
        BridgeBlockProof raw = new BridgeBlockProof(block.bitcoinSerialize(), 0, txProof,
                blockProof);
        assertNull(raw.verify(params, root),
                "C1: the shared proof verifier must reject non-CROSSTANGLE blocks");
    }

    @Test
    public void sourceMessageCapAcceptsMaximumAndRejectsOneByteOver() throws Exception {
        TestParams params = new TestParams();
        Transaction maxTx = paddedTx(params,
                BridgeProofService.MAX_SOURCE_MESSAGE_BYTES);
        Block maxBlock = singletonBlock(params, BlockType.BLOCKTYPE_CROSSTANGLE, maxTx);
        assertNotNull(bundleFor(maxBlock, maxTx).verifyBlock(params),
                "H2: a maximum-size bridge source message must fit the proof budget");

        Transaction overTx = paddedTx(params,
                BridgeProofService.MAX_SOURCE_MESSAGE_BYTES + 1);
        Block overBlock = singletonBlock(params, BlockType.BLOCKTYPE_CROSSTANGLE, overTx);
        assertNull(bundleFor(overBlock, overTx).verifyBlock(params),
                "H2: a source message over the proof budget must be rejected");
    }

    @Test
    public void oversizedLayerAnchorIsProvenByAnchorProofNotLockProof() throws Exception {
        TestParams params = new TestParams();
        Transaction anchorTx = paddedTx(params,
                BridgeProofService.MAX_SOURCE_MESSAGE_BYTES + 1, "LayerAnchor");
        Block anchorBlock = singletonBlock(params, BlockType.BLOCKTYPE_CROSSTANGLE, anchorTx);
        BridgeProofBundle anchorBundle = bundleFor(anchorBlock, anchorTx);
        assertNull(anchorBundle.verifyBlock(params),
                "C1 regression: the lock/burn proof path keeps the 104 KiB source cap");
        BridgeProofBundle.VerifiedLock anchorVerified = anchorBundle.verifyAnchorBlock(params);
        assertNotNull(anchorVerified,
                "C1 regression: LayerAnchor proofs are exempt from the source-message cap");
        assertEquals(anchorBlock.getHash(), anchorVerified.getBlockHash());

        Transaction lockTx = paddedTx(params,
                BridgeProofService.MAX_SOURCE_MESSAGE_BYTES + 1, "PegInInfo");
        Block lockBlock = singletonBlock(params, BlockType.BLOCKTYPE_CROSSTANGLE, lockTx);
        assertNull(bundleFor(lockBlock, lockTx).verifyAnchorBlock(params),
                "verifyAnchorBlock must still require a LayerAnchor transaction");
    }

    @Test
    public void proofBundleProvesTransactionAtIndexOtherThanZero() throws Exception {
        TestParams params = new TestParams();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        PQKey owner = PQKey.createNew();
        Address address = Address.fromHash160(params, owner.getPubKeyHash());
        Transaction first = new Transaction(params);
        first.addOutput(Coin.valueOf(1, net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID),
                address);
        block.addTransaction(first);
        Transaction lock = new Transaction(params);
        lock.addOutput(Coin.valueOf(99, net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID),
                address);
        block.addTransaction(lock);

        Sha256Hash blockHash = block.getHash();
        List<Sha256Hash> confirmed = List.of(blockHash);
        Sha256Hash root = MerkleProof.computeRoot(confirmed);
        MerkleProof blockProof = MerkleProof.buildProofFor(confirmed, blockHash);
        BlockMerkleProof txProof = BlockMerkleProof.build(
                List.of(first.getWitnessHash(), lock.getWitnessHash()), 1);
        BridgeProofBundle bundle = new BridgeProofBundle("L0", 1,
                Sha256Hash.of("checkpoint".getBytes()), root, List.of(),
                block.bitcoinSerialize(), 1, txProof, blockProof);
        BridgeProofBundle parsed = BridgeProofBundle.parse(bundle.toByteArray());
        // C1/H2: a CROSSTANGLE block with more than one transaction is never a
        // valid proof target, even if the inclusion proof itself is correct.
        assertNull(parsed.verifyBlock(params),
                "a multi-message CROSSTANGLE block must not verify as a lock proof");
    }
}
