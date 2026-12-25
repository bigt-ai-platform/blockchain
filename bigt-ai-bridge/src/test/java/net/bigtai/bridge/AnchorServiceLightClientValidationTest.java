package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientState;
import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.Block;
import net.bigtai.core.BlockMerkleProof;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

class AnchorServiceLightClientValidationTest {

    private static BlockStoreInterface posStore(Map<String, byte[]> pos) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                AnchorServiceLightClientValidationTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "getPosState":
                            return pos.get(args[0] + "\u0000" + args[1]);
                        case "savePosState": {
                            byte[] value = (byte[]) args[2];
                            pos.put(args[0] + "\u0000" + args[1],
                                    value == null ? null : java.util.Arrays.copyOf(value, value.length));
                            return null;
                        }
                        case "deletePosState":
                            pos.remove(args[0] + "\u0000" + args[1]);
                            return null;
                        default:
                            if (method.getReturnType() == boolean.class) {
                                return false;
                            }
                            if (method.getReturnType() == long.class) {
                                return -1L;
                            }
                            if (method.getReturnType() == int.class) {
                                return 0;
                            }
                            return null;
                    }
                });
    }

    private static AnchorService service(TestParams params) throws Exception {
        AnchorService service = new AnchorService();
        Field f = AnchorService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
    }

    @Test
    void validatesCertificateChainAndRejectsStaleAnchorWhileHistoricalRevalidationWorks() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash checkpoint0 = Sha256Hash.of("anchor-genesis".getBytes());
        Sha256Hash checkpoint1 = Sha256Hash.of("anchor-checkpoint-1".getBytes());
        Sha256Hash checkpoint2 = Sha256Hash.of("anchor-checkpoint-2".getBytes());
        Sha256Hash root1 = MerkleProof.computeRoot(List.of(checkpoint1));
        Sha256Hash root2 = MerkleProof.computeRoot(List.of(checkpoint2));
        params.setBridgeBootstrapStates(Map.of("ordermatch",
                "0:" + checkpoint0 + ":" + Utils.HEX.encode(set.toByteArray())));

        Sha256Hash digest = BridgeCheckpointDigest.signingDigest("ordermatch", 0, checkpoint0,
                1, checkpoint1, set.getHash(), root1);
        BridgeCheckpointCertificate cert1 = new BridgeCheckpointCertificate("ordermatch", 0,
                checkpoint0, 1, checkpoint1, set.getHash(), root1, set,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(digest).serialize())));
        // C1: finality of checkpoint 1 needs a further link out of epoch 1.
        Sha256Hash digest2 = BridgeCheckpointDigest.signingDigest("ordermatch", 1, checkpoint1,
                2, checkpoint2, set.getHash(), root2);
        BridgeCheckpointCertificate cert2 = new BridgeCheckpointCertificate("ordermatch", 1,
                checkpoint1, 2, checkpoint2, set.getHash(), root2, set,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(digest2).serialize())));
        LayerAnchor anchor = new LayerAnchor("ordermatch", "ordermatch:32", checkpoint1, 32,
                root1, null, MerkleProof.buildProofFor(List.of(checkpoint1), checkpoint1), null);
        anchor.setCheckpointEpoch(1);
        anchor.setCertificates(List.of(cert1, cert2));

        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        AnchorService service = service(params);
        service.validateNewAnchor(anchor, store);

        // Advance the destination state to epoch 2; a new anchor for epoch 1
        // is stale and must not be accepted into a block, while the historical
        // anchor remains valid for revalidating release transactions.
        BridgeLightClientState state2 = new BridgeLightClientState("ordermatch", 2,
                checkpoint2, root2, set);
        BridgeLightClientStore.apply("ordermatch", state2,
                Sha256Hash.of("later-anchor-block".getBytes()), store);
        service.validateAnchor(anchor, store);
        assertThrows(BlockStoreException.class, () -> service.validateNewAnchor(anchor, store));

        LayerAnchor tampered = new LayerAnchor("ordermatch", "ordermatch:32", checkpoint1, 32,
                Sha256Hash.of("tampered-root".getBytes()), null,
                MerkleProof.buildProofFor(List.of(checkpoint1), checkpoint1), null);
        tampered.setCheckpointEpoch(1);
        tampered.setCertificates(List.of(cert1, cert2));
        assertThrows(Exception.class, () -> service.validateAnchor(tampered, store));
    }

    @Test
    void laggingAnchorCarryingABurnValidatesAndConfirmsDespiteNewerState() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash checkpoint0 = Sha256Hash.of("lag-genesis".getBytes());
        Sha256Hash checkpoint2 = Sha256Hash.of("lag-checkpoint-2".getBytes());
        String vaultRef =
                "1111111111111111111111111111111111111111111111111111111111111111:0";
        String tokenHex =
                "2222222222222222222222222222222222222222222222222222222222222222";
        String recipient = net.bigtai.core.Address.fromHash160(params,
                validator.getPubKeyHash()).toBase58();
        Block burnBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                Sha256Hash.ZERO_HASH, BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction burnTx = new Transaction(params);
        burnTx.addInput(TransactionInput.fromScriptBytes(params, burnTx, new byte[0]));
        burnTx.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        burnTx.setData(new BridgeBurnInfo("ordermatch", vaultRef, recipient, 1000L,
                tokenHex).toBytes());
        burnBlock.addTransaction(burnTx);
        burnBlock.invalidateTransactionHashes();
        Sha256Hash checkpoint1 = burnBlock.getHash();
        Sha256Hash root1 = MerkleProof.computeRoot(List.of(checkpoint1));
        Sha256Hash root2 = MerkleProof.computeRoot(List.of(checkpoint2));
        params.setBridgeBootstrapStates(Map.of("ordermatch",
                "0:" + checkpoint0 + ":" + Utils.HEX.encode(set.toByteArray())));
        Sha256Hash digest1 = BridgeCheckpointDigest.signingDigest("ordermatch", 0, checkpoint0,
                1, checkpoint1, set.getHash(), root1);
        BridgeCheckpointCertificate cert1 = new BridgeCheckpointCertificate("ordermatch", 0,
                checkpoint0, 1, checkpoint1, set.getHash(), root1, set,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(digest1).serialize())));
        Sha256Hash digest2 = BridgeCheckpointDigest.signingDigest("ordermatch", 1, checkpoint1,
                2, checkpoint2, set.getHash(), root2);
        BridgeCheckpointCertificate cert2 = new BridgeCheckpointCertificate("ordermatch", 1,
                checkpoint1, 2, checkpoint2, set.getHash(), root2, set,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(digest2).serialize())));
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        AnchorService service = service(params);
        BridgeLightClientState state2 = new BridgeLightClientState("ordermatch", 2,
                checkpoint2, root2, set);
        BridgeLightClientStore.apply("ordermatch", state2,
                Sha256Hash.of("later-anchor-block".getBytes()), store);

        LayerAnchor lagging = new LayerAnchor("ordermatch", "ordermatch:32", checkpoint1, 32,
                root1, null, MerkleProof.buildProofFor(List.of(checkpoint1), checkpoint1), null);
        lagging.setCheckpointEpoch(1);
        lagging.setCertificates(List.of(cert1, cert2));
        LayerAnchor.AnchorBurn burn = new LayerAnchor.AnchorBurn(
                vaultRef, recipient, 1000L, tokenHex);
        BlockMerkleProof txProof = BlockMerkleProof.build(
                List.of(burnTx.getWitnessHash()), 0);
        MerkleProof blockProof = MerkleProof.buildProofFor(List.of(checkpoint1), checkpoint1);
        lagging.setBurns(List.of(burn));
        lagging.setBurnProofs(List.of(new net.bigtai.bridge.lightclient.BridgeBlockProof(
                burnBlock.bitcoinSerialize(), 0, txProof, blockProof)));

        service.validateNewAnchor(lagging, store);
        service.validateAnchor(lagging, store);

        LayerAnchor emptyLagging = new LayerAnchor("ordermatch", "ordermatch:32", checkpoint1, 32,
                root1, null, MerkleProof.buildProofFor(List.of(checkpoint1), checkpoint1), null);
        emptyLagging.setCheckpointEpoch(1);
        emptyLagging.setCertificates(List.of(cert1, cert2));
        assertThrows(BlockStoreException.class,
                () -> service.validateNewAnchor(emptyLagging, store),
                "R1: an empty anchor behind the latest state must stay invalid");
    }
}
