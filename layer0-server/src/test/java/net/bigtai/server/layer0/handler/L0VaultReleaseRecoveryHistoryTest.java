package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.bridge.AnchorService;
import net.bigtai.bridge.BridgeBurnInfo;
import net.bigtai.bridge.LayerAnchor;
import net.bigtai.bridge.VaultReleaseInfo;
import net.bigtai.bridge.lightclient.BridgeBlockProof;
import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientState;
import net.bigtai.bridge.lightclient.BridgeLightClientStore;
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
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.store.BlockStoreInterface;

/**
 * Latest review finding 1 regression at the L0 handler: after a recovery
 * bootstrap advance, a pending vault release that revalidates its pre-recovery
 * burn anchor must still pass, and the VaultReleaseInfo binding must validate.
 */
class L0VaultReleaseRecoveryHistoryTest {

    @AfterEach
    void clearSnapshotCache() throws Exception {
        java.lang.reflect.Field cache =
                BridgeLightClientStore.class.getDeclaredField("SNAPSHOT_CACHE");
        cache.setAccessible(true);
        ((Map<?, ?>) cache.get(null)).clear();
    }

    private static BlockStoreInterface posStore(Map<String, byte[]> pos,
            Map<Sha256Hash, Block> blocks) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                L0VaultReleaseRecoveryHistoryTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "get":
                            return blocks.get(args[0]);
                        case "getPosState":
                            return pos.get(args[0] + "\u0000" + args[1]);
                        case "savePosState": {
                            byte[] value = (byte[]) args[2];
                            pos.put(args[0] + "\u0000" + args[1], value == null ? null
                                    : java.util.Arrays.copyOf(value, value.length));
                            return null;
                        }
                        case "deletePosState":
                            pos.remove(args[0] + "\u0000" + args[1]);
                            return null;
                        case "getPosStateByServicePrefix": {
                            String service = (String) args[0];
                            String prefix = (String) args[1];
                            Map<String, byte[]> out = new HashMap<>();
                            for (Map.Entry<String, byte[]> entry : pos.entrySet()) {
                                String key = entry.getKey();
                                int sep = key.indexOf('\u0000');
                                if (sep <= 0) {
                                    continue;
                                }
                                if (key.substring(0, sep).equals(service)
                                        && key.substring(sep + 1).startsWith(prefix)) {
                                    out.put(key.substring(sep + 1), entry.getValue());
                                }
                            }
                            return out;
                        }
                        case "getPosStateKeysByServicePrefix": {
                            String service = (String) args[0];
                            String prefix = (String) args[1];
                            java.util.Set<String> out = new HashSet<>();
                            for (String key : pos.keySet()) {
                                int sep = key.indexOf('\u0000');
                                if (sep <= 0) {
                                    continue;
                                }
                                if (key.substring(0, sep).equals(service)
                                        && key.substring(sep + 1).startsWith(prefix)) {
                                    out.add(key.substring(sep + 1));
                                }
                            }
                            return out;
                        }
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

    private static AnchorService anchorService(TestParams params) throws Exception {
        AnchorService service = new AnchorService();
        java.lang.reflect.Field f = AnchorService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
    }

    @Test
    void vaultReleaseRevalidatesPreRecoveryAnchorAfterRecoveryAdvance() throws Exception {
        TestParams oldParams = new TestParams();
        oldParams.setBridgeLightClientEnabled(true);
        String chainId = oldParams.getChainId();
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("vault-rec-cp0".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("vault-rec-cp2".getBytes());
        Sha256Hash cp5 = Sha256Hash.of("vault-rec-cp5".getBytes());
        String oldSpec = "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray());
        oldParams.setBridgeBootstrapStates(Map.of(chainId, oldSpec));

        // Vault/recipient material shared by the burn, anchor, release and UTXO.
        PQKey vaultKey = PQKey.createNew();
        Address vaultAddress = Address.fromHash160(oldParams, vaultKey.getPubKeyHash());
        PQKey recipientKey = PQKey.createNew();
        Address recipient = Address.fromHash160(oldParams, recipientKey.getPubKeyHash());
        String vaultScriptHex = Utils.HEX
                .encode(net.bigtai.script.ScriptBuilder.createOutputScript(vaultAddress).getProgram());
        oldParams.setBridgeVaultScripts(Map.of(chainId, vaultScriptHex));
        String tokenHex = Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID);
        long amount = 1000L;

        // The historical burn block (its hash is the checkpoint head). A
        // separate peg-in block hash names the vault output being released.
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(oldParams);
        Block pegInBlock = Block.setBlock7(oldParams, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), 1, 0);
        String vaultRef = pegInBlock.getHash() + ":0";
        Block burnBlock = Block.setBlock7(oldParams, pegInBlock.getHash(),
                pegInBlock.getHash(), BlockType.BLOCKTYPE_CROSSTANGLE.name(), 2, 0);
        Transaction burnTx = new Transaction(oldParams);
        burnTx.addInput(TransactionInput.fromScriptBytes(oldParams, burnTx, new byte[0]));
        burnTx.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        burnTx.setData(new BridgeBurnInfo(chainId, vaultRef, recipient.toBase58(), amount,
                tokenHex).toBytes());
        burnBlock.addTransaction(burnTx);
        burnBlock.invalidateTransactionHashes();
        Sha256Hash checkpoint1 = burnBlock.getHash();
        Sha256Hash root1 = MerkleProof.computeRoot(List.of(checkpoint1));
        MerkleProof blockProof = MerkleProof.buildProofFor(List.of(checkpoint1), checkpoint1);
        BlockMerkleProof txProof = BlockMerkleProof.build(
                List.of(burnTx.getWitnessHash()), 0);
        BridgeBlockProof burnProof = new BridgeBlockProof(burnBlock.bitcoinSerialize(), 0,
                txProof, blockProof);
        BridgeCheckpointCertificate c01 = cert(chainId, 0, cp0, 1, checkpoint1, root1,
                set, validator);
        BridgeCheckpointCertificate c12 = cert(chainId, 1, checkpoint1, 2, cp2,
                Sha256Hash.of("vault-rec-root2".getBytes()), set, validator);

        long height = oldParams.getSlotsPerEpoch();
        LayerAnchor anchor = new LayerAnchor(chainId, chainId + ":" + height, checkpoint1,
                height, root1, null,
                MerkleProof.buildProofFor(List.of(checkpoint1), checkpoint1), null);
        anchor.setCheckpointEpoch(1);
        anchor.setCertificates(new ArrayList<>(List.of(c01, c12)));
        anchor.setBurns(List.of(new LayerAnchor.AnchorBurn(vaultRef, recipient.toBase58(),
                amount, tokenHex)));
        anchor.setBurnProofs(List.of(burnProof));
        Block anchorBlock = Block.setBlock7(oldParams, burnBlock.getHash(), burnBlock.getHash(),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 2, 0);
        Transaction anchorTx = new Transaction(oldParams);
        anchorTx.setDataClassName("LayerAnchor");
        anchorTx.setData(anchor.toByteArray());
        anchorBlock.addTransaction(anchorTx);
        anchorBlock.invalidateTransactionHashes();

        // Existing branch snapshot carrying the pre-recovery ancestry base.
        Sha256Hash beacon = Sha256Hash.of("vault-rec-beacon".getBytes());
        BridgeLightClientState boot = new BridgeLightClientState(chainId, 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        Map<String, byte[]> pos = new HashMap<>();
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        blocks.put(pegInBlock.getHash(), pegInBlock);
        blocks.put(burnBlock.getHash(), burnBlock);
        blocks.put(anchorBlock.getHash(), anchorBlock);
        BlockStoreInterface store = posStore(pos, blocks);
        Method save = BridgeLightClientStore.class.getDeclaredMethod("saveSnapshot",
                boolean.class, String.class, Sha256Hash.class, List.class,
                BlockStoreInterface.class);
        save.setAccessible(true);
        save.invoke(null, true, chainId, beacon, List.of(boot), store);
        pos.put("refout\u0000sum|" + Utils.HEX.encode(beacon.getBytes()),
                ReferenceVerdicts.frameSummary("B|1\nA|" + anchorBlock.getHash() + "\n"));

        // Pin epoch-0, then advance to a recovery bootstrap.
        BridgeLightClientStore.assertStoredBootstrapMatches(store, oldParams);
        TestParams recoveryParams = new TestParams();
        recoveryParams.setBridgeLightClientEnabled(true);
        recoveryParams.setBridgeVaultScripts(Map.of(chainId, vaultScriptHex));
        recoveryParams.setBridgeBootstrapStates(Map.of(chainId,
                "5:" + cp5 + ":" + Utils.HEX.encode(set.toByteArray())));
        assertDoesNotThrow(
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                        recoveryParams));

        // Build the pending release spending the historical vault output and
        // carrying VaultReleaseInfo bound to the anchor block.
        UTXO vaultOut = new UTXO();
        vaultOut.setHash(burnTx.getHash());
        vaultOut.setIndex(0);
        vaultOut.setBlockHash(pegInBlock.getHash());
        vaultOut.setValue(new Coin(BigInteger.valueOf(amount),
                NetworkParameters.BIGT_AI_TOKENID));
        vaultOut.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        vaultOut.setScript(net.bigtai.script.ScriptBuilder.createOutputScript(vaultAddress));
        vaultOut.setAddress(vaultAddress.toBase58());
        vaultOut.setConfirmed(true);
        vaultOut.setSpent(false);

        Transaction releaseTx = new Transaction(recoveryParams);
        releaseTx.addInput(pegInBlock.getHash(), burnTx.getHash(), 0,
                new net.bigtai.script.Script(new byte[0]));
        releaseTx.addOutput(new Coin(BigInteger.valueOf(amount),
                NetworkParameters.BIGT_AI_TOKENID), recipient);
        releaseTx.setDataClassName(VaultReleaseInfo.DATA_CLASS);
        releaseTx.setData(new VaultReleaseInfo(chainId, anchorBlock.getHash().toString(),
                vaultRef, recipient.toBase58(), amount, tokenHex).toBytes());
        Block releaseBlock = Block.setBlock7(recoveryParams, beacon, beacon,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 3, 0);

        L0AnchorHandler handler = new L0AnchorHandler(anchorService(recoveryParams), null);
        Method validate = L0AnchorHandler.class.getDeclaredMethod("validateVaultRelease",
                Block.class, Transaction.class, TransactionInput.class, UTXO.class,
                BlockStoreInterface.class, NetworkParameters.class, Sha256Hash.class);
        validate.setAccessible(true);
        assertDoesNotThrow(() -> validate.invoke(handler, releaseBlock, releaseTx,
                releaseTx.getInputs().get(0), vaultOut, store, recoveryParams, beacon),
                "a pending VaultReleaseInfo must still validate its pre-recovery anchor after "
                        + "a recovery bootstrap advance");
    }
}
