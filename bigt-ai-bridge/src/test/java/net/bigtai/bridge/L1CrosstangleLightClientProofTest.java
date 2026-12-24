package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientState;
import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.bridge.lightclient.BridgeLightClientUpdate;
import net.bigtai.bridge.lightclient.BridgeProofBundle;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockMerkleProof;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.Coin;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.Utils;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

class L1CrosstangleLightClientProofTest {

    private static BlockStoreInterface posStore(Map<String, byte[]> pos) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                L1CrosstangleLightClientProofTest.class.getClassLoader(),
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
                        case "getPosStateByServicePrefix":
                            return java.util.Collections.emptyMap();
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

    private static Transaction issuance(NetworkParameters params, Address beneficiary, long amount,
            Sha256Hash lockBlockHash, String proofHex) throws Exception {
        Map<String, Object> data = new HashMap<>();
        data.put("chainId", params.getChainId());
        data.put(L1CrosstangleHandler.LOCK_BLOCK_HASH_KEY, lockBlockHash.toString());
        data.put(L1CrosstangleHandler.LOCK_INDEX_KEY, 0);
        data.put(L1CrosstangleHandler.LOCK_AMOUNT_KEY, amount);
        data.put(L1CrosstangleHandler.LOCK_TOKEN_ID_KEY,
                Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID));
        data.put(L1CrosstangleHandler.LOCK_BENEFICIARY_KEY, beneficiary.toBase58());
        if (proofHex != null) {
            data.put(L1CrosstangleHandler.BRIDGE_PROOF_KEY, proofHex);
        }
        Transaction tx = new Transaction(params);
        tx.setDataClassName(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        tx.addOutput(Coin.valueOf(amount, NetworkParameters.BIGT_AI_TOKENID), beneficiary);
        return tx;
    }

    @Test
    void validLightClientProofAuthorizesIssuanceAndTamperingFails() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set0 = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash checkpoint0 = Sha256Hash.of("genesis-checkpoint".getBytes());
        params.setBridgeBootstrapStates(Map.of("L0",
                "0:" + checkpoint0 + ":" + Utils.HEX.encode(set0.toByteArray())));

        PQKey holder = PQKey.createNew();
        Address beneficiary = Address.fromHash160(params, holder.getPubKeyHash());
        Address vault = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Script vaultScript = ScriptBuilder.createOutputScript(vault);
        params.setBridgeVaultScripts(Map.of(params.getChainId(),
                Utils.HEX.encode(vaultScript.getProgram())));

        long amount = 1234L;
        Transaction lock = new Transaction(params);
        lock.addInput(TransactionInput.fromScriptBytes(params, lock, new byte[0]));
        lock.addOutput(Coin.valueOf(amount, NetworkParameters.BIGT_AI_TOKENID), vault);
        lock.setDataClassName("PegInInfo");
        lock.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", params.getChainId())));
        lock.setToAddressInSubtangle(beneficiary.getHash160());

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block lockBlock = Block.createBlock(params, genesis, genesis);
        lockBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        lockBlock.addTransaction(lock);
        Sha256Hash lockBlockHash = lockBlock.getHash();
        Sha256Hash root = MerkleProof.computeRoot(List.of(lockBlockHash));
        MerkleProof blockProof = MerkleProof.buildProofFor(List.of(lockBlockHash), lockBlockHash);
        BlockMerkleProof txProof = BlockMerkleProof.build(
                List.of(lock.getWitnessHash()), 0);
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest("L0", 0, checkpoint0, 1,
                lockBlockHash, set0.getHash(), root);
        BridgeCheckpointCertificate certificate = new BridgeCheckpointCertificate("L0", 0,
                checkpoint0, 1, lockBlockHash, set0.getHash(), root, set0,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(digest).serialize())));
        // C1: a link into epoch 1 only JUSTIFIES it. Finality needs a further
        // supermajority link out of epoch 1 (1 -> 2).
        Sha256Hash checkpoint2 = Sha256Hash.of("checkpoint-2".getBytes());
        Sha256Hash root2 = MerkleProof.computeRoot(List.of(checkpoint2));
        Sha256Hash digest2 = BridgeCheckpointDigest.signingDigest("L0", 1, lockBlockHash, 2,
                checkpoint2, set0.getHash(), root2);
        BridgeCheckpointCertificate finalityLink = new BridgeCheckpointCertificate("L0", 1,
                lockBlockHash, 2, checkpoint2, set0.getHash(), root2, set0,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(digest2).serialize())));
        BridgeProofBundle bundle = new BridgeProofBundle("L0", 1, lockBlockHash, root,
                List.of(certificate, finalityLink), lockBlock.bitcoinSerialize(), 0, txProof,
                blockProof);
        String proofHex = Utils.HEX.encode(bundle.toByteArray());

        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), params);
        Block mintBlock = Block.createBlock(params, genesis, genesis);
        mintBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        mintBlock.addTransaction(issuance(params, beneficiary, amount, lockBlockHash, proofHex));
        SolidityState accepted = handler.checkFull(SolidityContext.builder()
                .block(mintBlock).store(store).throwExceptions(true).build());
        assertFalse(accepted.isFailState(), "a valid L0 finality/inclusion proof must authorize minting");

        // Justified-but-not-final must be rejected by L1 mint validation.
        BridgeProofBundle nonFinal = new BridgeProofBundle("L0", 1, lockBlockHash, root,
                List.of(certificate), lockBlock.bitcoinSerialize(), 0, txProof, blockProof);
        Block nonFinalBlock = Block.createBlock(params, genesis, genesis);
        nonFinalBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        nonFinalBlock.addTransaction(issuance(params, beneficiary, amount, lockBlockHash,
                Utils.HEX.encode(nonFinal.toByteArray())));
        assertTrue(handler.checkFull(SolidityContext.builder().block(nonFinalBlock)
                .store(store).throwExceptions(true).build()).isFailState(),
                "a justified but non-final checkpoint must not authorize a mint");

        Block missingProofBlock = Block.createBlock(params, genesis, genesis);
        missingProofBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        missingProofBlock.addTransaction(issuance(params, beneficiary, amount, lockBlockHash, null));
        assertTrue(handler.checkFull(SolidityContext.builder().block(missingProofBlock)
                .store(store).throwExceptions(true).build()).isFailState(),
                "light-client issuance without a proof must fail closed");

        Block wrongAmountBlock = Block.createBlock(params, genesis, genesis);
        wrongAmountBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        wrongAmountBlock.addTransaction(issuance(params, beneficiary, amount + 1, lockBlockHash, proofHex));
        assertTrue(handler.checkFull(SolidityContext.builder().block(wrongAmountBlock)
                .store(store).throwExceptions(true).build()).isFailState(),
                "a proof for a different lock amount must not authorize a larger mint");

        // C2: a standalone data-only light-client update advances the L1 view of
        // L0 without a mint, and a non-advancing replay is rejected.
        BridgeLightClientUpdate update = new BridgeLightClientUpdate("L0", 1,
                lockBlockHash, root, List.of(certificate, finalityLink));
        Block updateBlock = Block.createBlock(params, genesis, genesis);
        updateBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction updateTx = new Transaction(params);
        updateTx.setDataClassName(L1CrosstangleHandler.BRIDGE_UPDATE_DATA_CLASS);
        updateTx.setData(update.toByteArray());
        updateBlock.addTransaction(updateTx);
        assertFalse(handler.checkFull(SolidityContext.builder().block(updateBlock)
                .store(store).throwExceptions(true).build()).isFailState(),
                "a valid standalone light-client update must be accepted");

        BridgeLightClientStore.apply("L0",
                new BridgeLightClientState("L0", 2, checkpoint2, root2, set0),
                Sha256Hash.of("update-confirmed".getBytes()), store);
        assertTrue(handler.checkFull(SolidityContext.builder().block(updateBlock)
                .store(store).throwExceptions(true).build()).isFailState(),
                "a light-client update that does not advance the state must be rejected");
    }
}
