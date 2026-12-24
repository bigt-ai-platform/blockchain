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
        BridgeProofBundle.VerifiedLock verified = parsed.verifyBlock(params);
        assertNotNull(verified);
        assertEquals(blockHash, verified.getBlockHash());
        assertEquals(lock.getHash(), verified.getTransaction().getHash());
    }
}
