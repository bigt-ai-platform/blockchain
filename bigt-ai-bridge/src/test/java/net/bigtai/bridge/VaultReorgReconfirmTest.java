package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;
import net.bigtai.wallet.FreeStandingTransactionOutput;

/**
 * H-2/F2/F3 regressions: a reorg must be two-way for vault state.
 *
 * <ul>
 * <li>unconfirm deletes the peg-in row, and re-confirming the same block (or a
 *     block carrying the same peg-in) must restore it, or the collateral can
 *     never be released;</li>
 * <li>unconfirming a vault-release block must clear the spent marker so the
 *     still-confirmed burn can be retried; re-confirming must re-mark it.</li>
 * </ul>
 */
class VaultReorgReconfirmTest {

    private static final String CHAIN_ID = "L1";
    private final NetworkParameters params = TestParams.get();

    private BridgeService bridge(PQKey vaultKey) throws Exception {
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setVaultPubKeyHex(Utils.HEX.encode(vaultKey.getPublicKeyBytes()));
        BridgeService bridge = new BridgeService();
        set(bridge, "bridgeConfiguration", config);
        set(bridge, "networkParameters", params);
        return bridge;
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = BridgeService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private record PegInFixture(Transaction tx, UTXO source, Block block) {
    }

    private PegInFixture pegIn(BridgeService bridge, PQKey userKey, Sha256Hash sourceBlock,
            Sha256Hash sourceTx, String seed) throws Exception {
        Address userAddress = Address.fromHash160(params, userKey.getPubKeyHash());
        Script userScript = ScriptBuilder.createOutputScript(userAddress);
        UTXO source = new UTXO();
        source.setBlockHash(sourceBlock);
        source.setHash(sourceTx);
        source.setIndex(0);
        source.setValue(Coin.valueOf(10_000L, NetworkParameters.BIGT_AI_TOKENID));
        source.setTokenid(Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID));
        source.setAddress(userAddress.toBase58());
        source.setScript(userScript);
        source.setConfirmed(true);
        source.setSpent(false);

        Transaction tx = new Transaction(params);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        tx.setToAddressInSubtangle(userAddress.getHash160());
        tx.setDataClassName("PegInInfo");
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", CHAIN_ID)));
        FreeStandingTransactionOutput connected = new FreeStandingTransactionOutput(params, source);
        tx.addInput(sourceBlock, connected);
        tx.getInputs().get(0).getOutpoint().connectedOutput = connected;
        tx.addOutput(source.getValue(), bridge.vaultAddress());
        Sha256Hash sighash = tx.hashForSignature(0, userScript.getProgram(),
                Transaction.SigHash.ALL, false);
        tx.getInputs().get(0).setScriptSig(
                ScriptBuilder.createInputScriptForPQ(userKey.sign(sighash), userKey));

        Block block = Block.setBlock7(params,
                Sha256Hash.of((seed + "-prev").getBytes()),
                Sha256Hash.of((seed + "-branch").getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return new PegInFixture(tx, source, block);
    }

    @Test
    void reConfirmingAReorgedPegInRestoresTheVaultRecord() throws Exception {
        PQKey userKey = PQKey.createNew();
        PQKey vaultKey = PQKey.createNew();
        BridgeService bridge = bridge(vaultKey);
        TestBridgeStore fake = new TestBridgeStore();
        BlockStoreInterface store = fake.proxy();

        Sha256Hash sourceBlock = Sha256Hash.of("source-block".getBytes());
        Sha256Hash sourceTx = Sha256Hash.of("source-tx".getBytes());
        PegInFixture fixture = pegIn(bridge, userKey, sourceBlock, sourceTx, "peg-in");
        fake.outputs.put(sourceBlock + ":" + sourceTx + ":0", fixture.source());
        fake.blocks.put(fixture.block().getHash(), fixture.block());

        // Confirm: the vault row is present and live.
        bridge.restoreVaultsForBlock(fixture.block(), store);
        fake.confirmedBlocks.add(fixture.block().getHash());
        assertTrue(bridge.vaultExists(store, CHAIN_ID, sourceBlock, 0));
        assertNotNull(bridge.findVault(CHAIN_ID, fixture.block().getHash() + ":0", store));

        // Reorg out: unconfirm deletes the row.
        bridge.rollbackVaultsForBlock(fixture.block(), store);
        fake.confirmedBlocks.remove(fixture.block().getHash());
        assertFalse(bridge.vaultExists(store, CHAIN_ID, sourceBlock, 0));
        assertNull(bridge.findVault(CHAIN_ID, fixture.block().getHash() + ":0", store));

        // Reorg back: re-confirm must recreate the row from the block tx.
        bridge.restoreVaultsForBlock(fixture.block(), store);
        fake.confirmedBlocks.add(fixture.block().getHash());
        assertTrue(bridge.vaultExists(store, CHAIN_ID, sourceBlock, 0),
                "re-confirming the peg-in block must restore its vault row");
        VaultRecord restored = bridge.findVault(CHAIN_ID, fixture.block().getHash() + ":0", store);
        assertNotNull(restored, "the restored vault must be resolvable for a later peg-out");
        assertFalse(restored.isSpent());
        assertTrue(store.getVaultUTXOsByChainId(CHAIN_ID, false).size() == 1);
    }

    @Test
    void unConfirmingAReleaseBlockClearsTheSpentMarkerAndReConfirmRestoresIt() throws Exception {
        PQKey vaultKey = PQKey.createNew();
        BridgeService bridge = bridge(vaultKey);
        TestBridgeStore fake = new TestBridgeStore();
        BlockStoreInterface store = fake.proxy();

        Sha256Hash sourceBlock = Sha256Hash.of("release-source".getBytes());
        Sha256Hash pegInBlock = Sha256Hash.of("peg-in-block".getBytes());
        String tokenId = Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID);
        fake.blocks.put(pegInBlock, Block.setBlock7(params, Sha256Hash.of("p".getBytes()),
                Sha256Hash.of("b".getBytes()), BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0));
        fake.confirmedBlocks.add(pegInBlock);

        VaultRecord vault = new VaultRecord(CHAIN_ID, sourceBlock, 0, pegInBlock,
                10_000L, tokenId, "owner", false);
        store.saveVaultUTXO(vault);

        String vaultRef = pegInBlock + ":0";
        Block releaseBlock = Block.setBlock7(params, Sha256Hash.of("rel-prev".getBytes()),
                Sha256Hash.of("rel-branch".getBytes()), BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction releaseTx = new Transaction(params);
        VaultReleaseInfo info = new VaultReleaseInfo(CHAIN_ID, Sha256Hash.of("anchor".getBytes()).toString(),
                vaultRef, "recipient", 10_000L, tokenId);
        releaseTx.setDataClassName(VaultReleaseInfo.DATA_CLASS);
        releaseTx.setData(info.toBytes());
        releaseBlock.addTransaction(releaseTx);
        releaseBlock.invalidateTransactionHashes();

        // The release marks the vault spent; findVault only returns unspent rows.
        store.markVaultUTXOSpent(CHAIN_ID, sourceBlock, 0);
        assertNull(bridge.findVault(CHAIN_ID, vaultRef, store), "a spent vault is not resolvable");

        // Reorg the release block out: the spend marker must be cleared so the
        // still-confirmed burn can be retried.
        bridge.rollbackVaultsForBlock(releaseBlock, store);
        assertNotNull(bridge.findVault(CHAIN_ID, vaultRef, store),
                "unconfirming the release block must make the vault releasable again");
        assertFalse(store.getVaultUTXOsByChainId(CHAIN_ID, false).get(0).isSpent());

        // Re-confirm the same release: the spend marker is restored.
        bridge.restoreVaultsForBlock(releaseBlock, store);
        assertNull(bridge.findVault(CHAIN_ID, vaultRef, store));
        assertTrue(store.getVaultUTXOsByChainId(CHAIN_ID, true).get(0).isSpent());
    }
}
