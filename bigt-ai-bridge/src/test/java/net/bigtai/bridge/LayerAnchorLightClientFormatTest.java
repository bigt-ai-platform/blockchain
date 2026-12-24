package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.lightclient.BridgeBlockProof;
import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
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

public class LayerAnchorLightClientFormatTest {

    @Test
    public void version3RoundTripsCertificatesAndBurnProofs() throws Exception {
        TestParams params = new TestParams();
        PQKey key = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(key.getPubKey(), BigInteger.TEN)));
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash checkpoint = Sha256Hash.of("checkpoint".getBytes());
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction burn = new Transaction(params);
        burn.addOutput(Coin.valueOf(10, net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID),
                Address.fromHash160(params, key.getPubKeyHash()));
        block.addTransaction(burn);
        List<Sha256Hash> confirmed = List.of(block.getHash());
        Sha256Hash root = MerkleProof.computeRoot(confirmed);
        MerkleProof blockProof = MerkleProof.buildProofFor(confirmed, block.getHash());
        BlockMerkleProof txProof = BlockMerkleProof.build(
                List.of(burn.getWitnessHash()), 0);
        BridgeBlockProof burnProof = new BridgeBlockProof(block.bitcoinSerialize(), 0,
                txProof, blockProof);
        BridgeCheckpointCertificate unsigned = new BridgeCheckpointCertificate("ordermatch",
                0, prev, 1, checkpoint, set.getHash(), root, set,
                List.of(new BridgeCheckpointCertificate.Signature(key.getPubKey(),
                        new byte[] { 1 })));
        List<BridgeCheckpointCertificate.Signature> sigs = List.of(
                new BridgeCheckpointCertificate.Signature(key.getPubKey(),
                        key.sign(unsigned.signingDigest()).serialize()));
        BridgeCheckpointCertificate cert = new BridgeCheckpointCertificate("ordermatch",
                0, prev, 1, checkpoint, set.getHash(), root, set, sigs);

        LayerAnchor anchor = new LayerAnchor("ordermatch", "ordermatch:32",
                checkpoint, 32, root, null, new MerkleProof(), null);
        anchor.setCheckpointEpoch(1);
        anchor.setCertificates(List.of(cert));
        anchor.setBurns(List.of(new LayerAnchor.AnchorBurn(
                "1111111111111111111111111111111111111111111111111111111111111111:0",
                Address.fromHash160(params, key.getPubKeyHash()).toBase58(), 5,
                "2222222222222222222222222222222222222222222222222222222222222222")));
        anchor.setBurnProofs(List.of(burnProof));
        anchor.setSignature(key.sign(anchor.canonicalDigest()).serialize());

        byte[] encoded = anchor.toByteArray();
        LayerAnchor parsed = LayerAnchor.parseCanonical(encoded);
        assertEquals(anchor, parsed);
        assertEquals(1, parsed.getCheckpointEpoch());
        assertEquals(List.of(cert), parsed.getCertificates());
        assertEquals(1, parsed.getBurnProofs().size());
        assertNotNull(parsed.getBurnProofs().get(0).verify(params, root));
        assertTrue(parsed.verifySignature(key));
    }
}
