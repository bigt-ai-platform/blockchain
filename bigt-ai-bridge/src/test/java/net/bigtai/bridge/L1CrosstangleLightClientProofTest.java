package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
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
import net.bigtai.core.RewardInfo;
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

    @AfterEach
    void clearSnapshotCache() throws Exception {
        Field cache = BridgeLightClientStore.class.getDeclaredField("SNAPSHOT_CACHE");
        cache.setAccessible(true);
        ((Map<?, ?>) cache.get(null)).clear();
    }

    private static BlockStoreInterface posStore(Map<String, byte[]> pos,
            Map<Sha256Hash, Block> blocks) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                L1CrosstangleLightClientProofTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "get":
                            return blocks.get(args[0]);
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
    void junkLayerAnchorOnL1IsRejected() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Map<String, byte[]> pos = new HashMap<>();
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        BlockStoreInterface store = posStore(pos, blocks);
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), params);

        Block junk = Block.createBlock(params, genesis, genesis);
        junk.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction junkTx = new Transaction(params);
        junkTx.setDataClassName("LayerAnchor");
        junkTx.setData(new byte[] { 1, 2, 3, 4 });
        junk.addTransaction(junkTx);
        assertTrue(handler.checkFull(SolidityContext.builder().block(junk).store(store)
                .branchAnchor(genesis.getHash()).throwExceptions(true).build()).isFailState(),
                "H3: arbitrary LayerAnchor bytes must not be accepted for free on L1");

        Block wrongChain = Block.createBlock(params, genesis, genesis);
        wrongChain.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        LayerAnchor anchor = new LayerAnchor("other-chain", "other-chain:32",
                Sha256Hash.of("head".getBytes()), 32, Sha256Hash.of("root".getBytes()), null,
                new net.bigtai.core.MerkleProof(), null);
        Transaction anchorTx = new Transaction(params);
        anchorTx.setDataClassName("LayerAnchor");
        anchorTx.setData(anchor.toByteArray());
        wrongChain.addTransaction(anchorTx);
        assertTrue(handler.checkFull(SolidityContext.builder().block(wrongChain).store(store)
                .branchAnchor(genesis.getHash()).throwExceptions(true).build()).isFailState(),
                "H3: a LayerAnchor naming another chain must not be valid on L1");

        Block noProof = Block.createBlock(params, genesis, genesis);
        noProof.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        LayerAnchor bare = new LayerAnchor(params.getChainId(),
                params.getChainId() + ":32", Sha256Hash.of("bare-head".getBytes()), 32,
                Sha256Hash.of("bare-root".getBytes()), null, null, null);
        bare.setCheckpointEpoch(1);
        Transaction bareTx = new Transaction(params);
        bareTx.setDataClassName("LayerAnchor");
        bareTx.setData(bare.toByteArray());
        noProof.addTransaction(bareTx);
        assertTrue(handler.checkFull(SolidityContext.builder().block(noProof).store(store)
                .branchAnchor(genesis.getHash()).throwExceptions(true).build()).isFailState(),
                "H3: a canonical LayerAnchor without a valid SPV proof must be rejected on L1");

        // H3: certificates that are structurally well-formed and signed by a
        // random validator key still must not validate a made-up anchor head.
        PQKey fakeValidator = PQKey.createNew();
        ValidatorSetSnapshot fakeSet = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(fakeValidator.getPubKey(), BigInteger.TEN)));
        Sha256Hash fakeHead = genesis.getHash();
        Sha256Hash fakeNext = Sha256Hash.of("fake-anchor-next".getBytes());
        Sha256Hash fakeRoot = Sha256Hash.of("fake-anchor-root".getBytes());
        BridgeCheckpointCertificate fake1 = cert(params.getChainId(), 0,
                Sha256Hash.of("fake-genesis".getBytes()), 1, fakeHead, fakeRoot, fakeSet,
                fakeValidator);
        BridgeCheckpointCertificate fake2 = cert(params.getChainId(), 1, fakeHead, 2,
                fakeNext, Sha256Hash.of("fake-root-2".getBytes()), fakeSet, fakeValidator);
        long fakeSlots = params.getSlotsPerEpoch();
        LayerAnchor fakeAnchor = new LayerAnchor(params.getChainId(),
                params.getChainId() + ":" + fakeSlots, fakeHead, fakeSlots, fakeRoot, null,
                new net.bigtai.core.MerkleProof(), null);
        fakeAnchor.setCheckpointEpoch(1);
        fakeAnchor.setCertificates(new ArrayList<>(List.of(fake1, fake2)));
        Block fakeBlock = Block.createBlock(params, genesis, genesis);
        fakeBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction fakeTx = new Transaction(params);
        fakeTx.setDataClassName("LayerAnchor");
        fakeTx.setData(fakeAnchor.toByteArray());
        fakeBlock.addTransaction(fakeTx);
        assertTrue(handler.checkFull(SolidityContext.builder().block(fakeBlock).store(store)
                .branchAnchor(genesis.getHash()).throwExceptions(true).build()).isFailState(),
                "H3: a well-formed fake certificate chain must not self-anchor on L1");

        // H3 data-only gate: only known bridge data classes may be free
        // zero-input, zero-output messages.
        Block unknownData = Block.createBlock(params, genesis, genesis);
        unknownData.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction unknownTx = new Transaction(params);
        unknownTx.setDataClassName("FreeDataMessage");
        unknownTx.setData(new byte[] { 9, 9 });
        unknownData.addTransaction(unknownTx);
        assertTrue(handler.checkFull(SolidityContext.builder().block(unknownData).store(store)
                .branchAnchor(genesis.getHash()).throwExceptions(true).build()).isFailState(),
                "H3: an unknown zero-input zero-output data class must not be free");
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
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        BlockStoreInterface store = posStore(pos, blocks);
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), params);
        Block mintBlock = Block.createBlock(params, genesis, genesis);
        mintBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        mintBlock.addTransaction(issuance(params, beneficiary, amount, lockBlockHash, proofHex));
        SolidityState accepted = handler.checkFull(SolidityContext.builder()
                .block(mintBlock).store(store).branchAnchor(genesis.getHash())
                .throwExceptions(true).build());
        assertFalse(accepted.isFailState(), "a valid L0 finality/inclusion proof must authorize minting");

        // Justified-but-not-final must be rejected by L1 mint validation.
        BridgeProofBundle nonFinal = new BridgeProofBundle("L0", 1, lockBlockHash, root,
                List.of(certificate), lockBlock.bitcoinSerialize(), 0, txProof, blockProof);
        Block nonFinalBlock = Block.createBlock(params, genesis, genesis);
        nonFinalBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        nonFinalBlock.addTransaction(issuance(params, beneficiary, amount, lockBlockHash,
                Utils.HEX.encode(nonFinal.toByteArray())));
        assertTrue(handler.checkFull(SolidityContext.builder().block(nonFinalBlock)
                .store(store).branchAnchor(genesis.getHash())
                .throwExceptions(true).build()).isFailState(),
                "a justified but non-final checkpoint must not authorize a mint");

        Block missingProofBlock = Block.createBlock(params, genesis, genesis);
        missingProofBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        missingProofBlock.addTransaction(issuance(params, beneficiary, amount, lockBlockHash, null));
        assertTrue(handler.checkFull(SolidityContext.builder().block(missingProofBlock)
                .store(store).branchAnchor(genesis.getHash())
                .throwExceptions(true).build()).isFailState(),
                "light-client issuance without a proof must fail closed");

        Block wrongAmountBlock = Block.createBlock(params, genesis, genesis);
        wrongAmountBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        wrongAmountBlock.addTransaction(issuance(params, beneficiary, amount + 1, lockBlockHash, proofHex));
        assertTrue(handler.checkFull(SolidityContext.builder().block(wrongAmountBlock)
                .store(store).branchAnchor(genesis.getHash())
                .throwExceptions(true).build()).isFailState(),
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
                .store(store).branchAnchor(genesis.getHash())
                .throwExceptions(true).build()).isFailState(),
                "a valid standalone light-client update must be accepted");

        // A tampered update target must still be rejected against branch state.
        BridgeLightClientUpdate tamperedUpdate = new BridgeLightClientUpdate("L0", 1,
                Sha256Hash.of("wrong-target".getBytes()), root,
                List.of(certificate, finalityLink));
        Block tamperedUpdateBlock = Block.createBlock(params, genesis, genesis);
        tamperedUpdateBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction tamperedUpdateTx = new Transaction(params);
        tamperedUpdateTx.setDataClassName(L1CrosstangleHandler.BRIDGE_UPDATE_DATA_CLASS);
        tamperedUpdateTx.setData(tamperedUpdate.toByteArray());
        tamperedUpdateBlock.addTransaction(tamperedUpdateTx);
        assertTrue(handler.checkFull(SolidityContext.builder().block(tamperedUpdateBlock)
                .store(store).branchAnchor(genesis.getHash())
                .throwExceptions(true).build()).isFailState(),
                "a light-client update whose target does not match its proof must be rejected");

        // C3: a node that lost its bootstrap configuration must defer a valid
        // mint, not permanently mark the block invalid.
        params.setBridgeBootstrapStates(Map.of());
        Block missingBootstrapBlock = Block.createBlock(params, genesis, genesis);
        missingBootstrapBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        missingBootstrapBlock.addTransaction(
                issuance(params, beneficiary, amount, lockBlockHash, proofHex));
        SolidityState deferred = handler.checkFull(SolidityContext.builder()
                .block(missingBootstrapBlock).store(store).branchAnchor(genesis.getHash())
                .throwExceptions(true).build());
        assertFalse(deferred.isFailState(),
                "a missing bootstrap must defer a valid mint, not mark it invalid");
        assertTrue(deferred.notSuccessState(),
                "a missing bootstrap must not accept the mint either");
    }

    @Test
    void oldProofIsRejectedForMintAndUpdateAtBranchEpoch5000() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set0 = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("old-mint-cp0".getBytes());
        params.setBridgeBootstrapStates(Map.of("L0",
                "0:" + cp0 + ":" + Utils.HEX.encode(set0.toByteArray())));

        PQKey holder = PQKey.createNew();
        Address beneficiary = Address.fromHash160(params, holder.getPubKeyHash());
        Address vault = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Script vaultScript = ScriptBuilder.createOutputScript(vault);
        params.setBridgeVaultScripts(Map.of(params.getChainId(),
                Utils.HEX.encode(vaultScript.getProgram())));
        long amount = 4321L;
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
        BlockMerkleProof txProof = BlockMerkleProof.build(List.of(lock.getWitnessHash()), 0);
        Sha256Hash cp4 = Sha256Hash.of("old-mint-cp4".getBytes());
        Sha256Hash root4 = MerkleProof.computeRoot(List.of(cp4));
        BridgeCheckpointCertificate c03 = cert("L0", 0, cp0, 3, lockBlockHash, root,
                set0, validator);
        BridgeCheckpointCertificate c34 = cert("L0", 3, lockBlockHash, 4, cp4, root4,
                set0, validator);
        BridgeProofBundle bundle = new BridgeProofBundle("L0", 3, lockBlockHash, root,
                List.of(c03, c34), lockBlock.bitcoinSerialize(), 0, txProof, blockProof);

        Map<String, byte[]> pos = new HashMap<>();
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        BlockStoreInterface store = posStore(pos, blocks);
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set0);
        BridgeLightClientState far = new BridgeLightClientState("L0", 5000,
                Sha256Hash.of("old-mint-cp5000".getBytes()),
                Sha256Hash.of("old-mint-r5000".getBytes()), set0);
        seedIssuanceSnapshot("L0", genesis.getHash(), List.of(boot, far), store);

        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), params);
        Block mintBlock = Block.createBlock(params, genesis, genesis);
        mintBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        mintBlock.addTransaction(issuance(params, beneficiary, amount, lockBlockHash,
                Utils.HEX.encode(bundle.toByteArray())));
        assertTrue(handler.checkFull(SolidityContext.builder().block(mintBlock).store(store)
                .branchAnchor(genesis.getHash()).throwExceptions(true).build()).isFailState(),
                "F1: a 0 -> 3 -> 4 proof must not mint when the branch is at epoch 5000");

        BridgeLightClientUpdate update = new BridgeLightClientUpdate("L0", 3, lockBlockHash,
                root, List.of(c03, c34));
        assertTrue(handler.checkFull(SolidityContext.builder()
                .block(updateBlock(params, genesis, update)).store(store)
                .branchAnchor(genesis.getHash()).throwExceptions(true).build()).isFailState(),
                "F1: a 0 -> 3 -> 4 proof must not advance a branch at epoch 5000");
    }

    @Test
    void updateValidationEnforcesTheConfirmationWindowAndConflictRules() throws Exception {
        // F3a: out-of-window start. With 8192-slot epochs the window is one
        // epoch; the update advances (4 > branch latest 2) but starts at 0.
        TestParams windowed = new TestParams();
        windowed.setBridgeLightClientEnabled(true);
        windowed.setSlotsPerEpoch(8192);
        PQKey wValidator = PQKey.createNew();
        ValidatorSetSnapshot wSet = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(wValidator.getPubKey(), BigInteger.TEN)));
        Sha256Hash wcp0 = Sha256Hash.of("f3-win-cp0".getBytes());
        Sha256Hash wcp1 = Sha256Hash.of("f3-win-cp1".getBytes());
        Sha256Hash wcp2 = Sha256Hash.of("f3-win-cp2".getBytes());
        Sha256Hash wcp3 = Sha256Hash.of("f3-win-cp3".getBytes());
        Sha256Hash wcp4 = Sha256Hash.of("f3-win-cp4".getBytes());
        Sha256Hash wr1 = Sha256Hash.of("f3-win-r1".getBytes());
        Sha256Hash wr2 = Sha256Hash.of("f3-win-r2".getBytes());
        Sha256Hash wr3 = Sha256Hash.of("f3-win-r3".getBytes());
        Sha256Hash wr4 = Sha256Hash.of("f3-win-r4".getBytes());
        windowed.setBridgeBootstrapStates(Map.of("L0",
                "0:" + wcp0 + ":" + Utils.HEX.encode(wSet.toByteArray())));
        Block genesis = UtilGeneseBlock.createGenesis(windowed);
        Map<String, byte[]> pos = new HashMap<>();
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        BlockStoreInterface store = posStore(pos, blocks);
        seedIssuanceSnapshot("L0", genesis.getHash(), List.of(
                new BridgeLightClientState("L0", 0, wcp0, Sha256Hash.ZERO_HASH, wSet),
                new BridgeLightClientState("L0", 2, wcp2, wr2, wSet)), store);
        BridgeLightClientUpdate outOfWindow = new BridgeLightClientUpdate("L0", 3, wcp3, wr3,
                List.of(cert("L0", 0, wcp0, 1, wcp1, wr1, wSet, wValidator),
                        cert("L0", 1, wcp1, 3, wcp3, wr3, wSet, wValidator),
                        cert("L0", 3, wcp3, 4, wcp4, wr4, wSet, wValidator)));
        L1CrosstangleHandler windowedHandler =
                new L1CrosstangleHandler(new BridgeConfiguration(), windowed);
        assertTrue(windowedHandler.checkFull(SolidityContext.builder()
                .block(updateBlock(windowed, genesis, outOfWindow)).store(store)
                .branchAnchor(genesis.getHash()).throwExceptions(true).build()).isFailState(),
                "F3: validation must reject an update with an out-of-window start");

        // F3b: a checkpoint that conflicts with a proven branch checkpoint.
        TestParams conflict = new TestParams();
        conflict.setBridgeLightClientEnabled(true);
        PQKey cValidator = PQKey.createNew();
        ValidatorSetSnapshot cSet = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(cValidator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("f3-conf-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("f3-conf-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("f3-conf-cp2".getBytes());
        Sha256Hash cp1Alt = Sha256Hash.of("f3-conf-cp1-alt".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("f3-conf-cp3".getBytes());
        Sha256Hash cp4 = Sha256Hash.of("f3-conf-cp4".getBytes());
        Sha256Hash r1 = Sha256Hash.of("f3-conf-r1".getBytes());
        Sha256Hash r2 = Sha256Hash.of("f3-conf-r2".getBytes());
        Sha256Hash r1Alt = Sha256Hash.of("f3-conf-r1-alt".getBytes());
        Sha256Hash r3 = Sha256Hash.of("f3-conf-r3".getBytes());
        Sha256Hash r4 = Sha256Hash.of("f3-conf-r4".getBytes());
        conflict.setBridgeBootstrapStates(Map.of("L0",
                "0:" + cp0 + ":" + Utils.HEX.encode(cSet.toByteArray())));
        Block cGenesis = UtilGeneseBlock.createGenesis(conflict);
        Map<String, byte[]> cPos = new HashMap<>();
        Map<Sha256Hash, Block> cBlocks = new HashMap<>();
        cBlocks.put(cGenesis.getHash(), cGenesis);
        BlockStoreInterface cStore = posStore(cPos, cBlocks);
        seedIssuanceSnapshot("L0", cGenesis.getHash(), List.of(
                new BridgeLightClientState("L0", 0, cp0, Sha256Hash.ZERO_HASH, cSet),
                new BridgeLightClientState("L0", 1, cp1, r1, cSet),
                new BridgeLightClientState("L0", 2, cp2, r2, cSet)), cStore);
        BridgeLightClientUpdate conflicting = new BridgeLightClientUpdate("L0", 3, cp3, r3,
                List.of(cert("L0", 0, cp0, 1, cp1Alt, r1Alt, cSet, cValidator),
                        cert("L0", 1, cp1Alt, 3, cp3, r3, cSet, cValidator),
                        cert("L0", 3, cp3, 4, cp4, r4, cSet, cValidator)));
        L1CrosstangleHandler conflictHandler =
                new L1CrosstangleHandler(new BridgeConfiguration(), conflict);
        assertTrue(conflictHandler.checkFull(SolidityContext.builder()
                .block(updateBlock(conflict, cGenesis, conflicting)).store(cStore)
                .branchAnchor(cGenesis.getHash()).throwExceptions(true).build()).isFailState(),
                "F3: validation must reject an update that conflicts with a proven branch checkpoint");
    }

    private static BridgeCheckpointCertificate cert(String chainId, long prevEpoch,
            Sha256Hash prevCheckpoint, long epoch, Sha256Hash checkpoint, Sha256Hash root,
            ValidatorSetSnapshot set, PQKey signer) {
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(chainId, prevEpoch,
                prevCheckpoint, epoch, checkpoint, set.getHash(), root);
        return new BridgeCheckpointCertificate(chainId, prevEpoch, prevCheckpoint, epoch,
                checkpoint, set.getHash(), root, set,
                List.of(new BridgeCheckpointCertificate.Signature(signer.getPubKey(),
                        signer.sign(digest).serialize())));
    }

    private static Block updateBlock(TestParams params, Block genesis,
            BridgeLightClientUpdate update) throws Exception {
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(L1CrosstangleHandler.BRIDGE_UPDATE_DATA_CLASS);
        tx.setData(update.toByteArray());
        block.addTransaction(tx);
        return block;
    }

    private static Block rewardBeacon(TestParams params, Sha256Hash prevReward, long chainlength) {
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), chainlength, 0);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setDataClassName("RewardInfo");
        rewardTx.setData(new RewardInfo(prevReward, new HashSet<>(), chainlength).toByteArray());
        beacon.addTransaction(rewardTx);
        return beacon;
    }

    private static SolidityContext confirmCtx(Block block, BlockStoreInterface store,
            Sha256Hash confirmingBeacon, boolean confirm) {
        return SolidityContext.builder().block(block).blockHash(block.getHash()).chainlength(1)
                .confirmation(confirm).confirmingBeacon(confirmingBeacon).store(store).build();
    }

    private static void seedIssuanceSnapshot(String sourceChainId, Sha256Hash beaconHash,
            List<BridgeLightClientState> states, BlockStoreInterface store) throws Exception {
        Method m = BridgeLightClientStore.class.getDeclaredMethod("saveSnapshot",
                boolean.class, String.class, Sha256Hash.class, List.class,
                BlockStoreInterface.class);
        m.setAccessible(true);
        m.invoke(null, false, sourceChainId, beaconHash, states, store);
    }

    @Test
    void standaloneUpdatesConfirmInEitherOrderAndReorgRestoresState() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("upd-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("upd-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("upd-cp2".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("upd-cp3".getBytes());
        Sha256Hash cp4 = Sha256Hash.of("upd-cp4".getBytes());
        Sha256Hash cp5 = Sha256Hash.of("upd-cp5".getBytes());
        Sha256Hash cp6 = Sha256Hash.of("upd-cp6".getBytes());
        Sha256Hash r1 = Sha256Hash.of("upd-r1".getBytes());
        Sha256Hash r2 = Sha256Hash.of("upd-r2".getBytes());
        Sha256Hash r3 = Sha256Hash.of("upd-r3".getBytes());
        Sha256Hash r4 = Sha256Hash.of("upd-r4".getBytes());
        Sha256Hash r5 = Sha256Hash.of("upd-r5".getBytes());
        Sha256Hash r6 = Sha256Hash.of("upd-r6".getBytes());
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + cp0 + ":"
                + Utils.HEX.encode(set.toByteArray())));

        BridgeCheckpointCertificate c01 = cert("L0", 0, cp0, 1, cp1, r1, set, validator);
        BridgeCheckpointCertificate c12 = cert("L0", 1, cp1, 2, cp2, r2, set, validator);
        BridgeCheckpointCertificate c23 = cert("L0", 2, cp2, 3, cp3, r3, set, validator);
        BridgeCheckpointCertificate c34 = cert("L0", 3, cp3, 4, cp4, r4, set, validator);
        BridgeCheckpointCertificate c45 = cert("L0", 4, cp4, 5, cp5, r5, set, validator);
        BridgeCheckpointCertificate c56 = cert("L0", 5, cp5, 6, cp6, r6, set, validator);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        BridgeLightClientUpdate u2 = new BridgeLightClientUpdate("L0", 1, cp1, r1,
                List.of(c01, c12));
        BridgeLightClientUpdate u4 = new BridgeLightClientUpdate("L0", 3, cp3, r3,
                List.of(c01, c12, c23, c34));
        BridgeLightClientUpdate u6 = new BridgeLightClientUpdate("L0", 5, cp5, r5,
                List.of(c45, c56));
        Block b2 = updateBlock(params, genesis, u2);
        Block b4 = updateBlock(params, genesis, u4);
        Block b6 = updateBlock(params, genesis, u6);
        Block beacon1 = rewardBeacon(params, genesis.getHash(), 1);
        Block beacon2 = rewardBeacon(params, beacon1.getHash(), 2);

        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), params);
        TestBridgeStore fake1 = new TestBridgeStore();
        fake1.blocks.put(genesis.getHash(), genesis);
        fake1.blocks.put(beacon1.getHash(), beacon1);
        fake1.blocks.put(beacon2.getHash(), beacon2);
        handler.confirm(confirmCtx(b2, fake1.proxy(), beacon1.getHash(), true));
        handler.confirm(confirmCtx(b4, fake1.proxy(), beacon1.getHash(), true));

        TestBridgeStore fake2 = new TestBridgeStore();
        fake2.blocks.put(genesis.getHash(), genesis);
        fake2.blocks.put(beacon1.getHash(), beacon1);
        fake2.blocks.put(beacon2.getHash(), beacon2);
        handler.confirm(confirmCtx(b4, fake2.proxy(), beacon1.getHash(), true));
        handler.confirm(confirmCtx(b2, fake2.proxy(), beacon1.getHash(), true));

        BridgeLightClientState state4 = BridgeLightClientStore.current("L0", params,
                fake1.proxy());
        assertEquals(4, state4.getEpoch());
        assertEquals(cp4, state4.getCheckpointHash());
        assertEquals(state4, BridgeLightClientStore.current("L0", params, fake2.proxy()),
                "C4: L1 update confirmation order must not change the resulting branch state");

        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        List<BridgeLightClientState> snapshot = List.of(
                boot, new BridgeLightClientState("L0", 2, cp2, r2, set), state4);
        seedIssuanceSnapshot("L0", beacon1.getHash(), snapshot, fake1.proxy());
        seedIssuanceSnapshot("L0", beacon1.getHash(), snapshot, fake2.proxy());
        handler.confirm(confirmCtx(b6, fake1.proxy(), beacon2.getHash(), true));
        handler.confirm(confirmCtx(b6, fake2.proxy(), beacon2.getHash(), true));
        BridgeLightClientState state6 = BridgeLightClientStore.current("L0", params,
                fake1.proxy());
        assertEquals(6, state6.getEpoch());
        assertEquals(cp6, state6.getCheckpointHash());
        assertEquals(state6, BridgeLightClientStore.current("L0", params, fake2.proxy()));

        handler.confirm(confirmCtx(b6, fake1.proxy(), beacon2.getHash(), false));
        handler.confirm(confirmCtx(b6, fake2.proxy(), beacon2.getHash(), false));
        assertEquals(state4, BridgeLightClientStore.current("L0", params, fake1.proxy()));
        assertEquals(state4, BridgeLightClientStore.current("L0", params, fake2.proxy()),
                "C4: unconfirming the L1 update restores the earlier branch state identically");
    }

}
