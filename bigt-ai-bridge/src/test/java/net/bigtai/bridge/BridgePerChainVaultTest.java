package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
 * H3 (2026-12-25 review): the genesis map is a per-chain vault registry. L0
 * records and restores locks for every bridge chain from the declared chain id
 * even when this node holds custody keys for only one chain; duplicate or
 * invalid genesis vault scripts fail startup; a missing row can be backfilled
 * from the confirmed peg-in block.
 */
class BridgePerChainVaultTest {

    private static final String OTHER_CHAIN = "other-l1";

    private record Fixture(BridgeService bridge, NetworkParameters params,
            TestBridgeStore fake, BlockStoreInterface store, Block block,
            Sha256Hash sourceBlock, Sha256Hash sourceTx, Script vaultScript) {
    }

    private static Fixture fixture(PQKey userKey, PQKey localVault, PQKey otherVault)
            throws Exception {
        Script localScript = ScriptBuilder.createOutputScript(localVault);
        Script otherScript = ScriptBuilder.createOutputScript(otherVault);
        TestParams params = new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return Map.of(getChainId(),
                        Utils.HEX.encode(localScript.getProgram()),
                        OTHER_CHAIN, Utils.HEX.encode(otherScript.getProgram()));
            }
        };
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setVaultPubKeyHex(Utils.HEX.encode(localVault.getPubKey()));
        BridgeService bridge = new BridgeService();
        set(bridge, "bridgeConfiguration", config);
        set(bridge, "networkParameters", params);

        Address userAddress = Address.fromHash160(params, userKey.getPubKeyHash());
        Script userScript = ScriptBuilder.createOutputScript(userAddress);
        Sha256Hash sourceBlock = Sha256Hash.of("per-chain-source-block".getBytes());
        Sha256Hash sourceTx = Sha256Hash.of("per-chain-source-tx".getBytes());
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
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", OTHER_CHAIN)));
        FreeStandingTransactionOutput connected = new FreeStandingTransactionOutput(params, source);
        tx.addInput(sourceBlock, connected);
        tx.getInputs().get(0).getOutpoint().connectedOutput = connected;
        tx.addOutput(new net.bigtai.core.TransactionOutput(params, tx,
                source.getValue(), otherScript.getProgram()));
        Sha256Hash sighash = tx.hashForSignature(0, userScript.getProgram(),
                Transaction.SigHash.ALL, false);
        tx.getInputs().get(0).setScriptSig(
                ScriptBuilder.createInputScriptForPQ(userKey.sign(sighash), userKey));

        Block block = Block.setBlock7(params, Sha256Hash.of("per-chain-prev".getBytes()),
                Sha256Hash.of("per-chain-branch".getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();

        TestBridgeStore fake = new TestBridgeStore();
        fake.outputs.put(sourceBlock + ":" + sourceTx + ":0", source);
        fake.blocks.put(block.getHash(), block);
        return new Fixture(bridge, params, fake, fake.proxy(), block, sourceBlock,
                sourceTx, otherScript);
    }

    @Test
    void vaultScriptResolvesPerChainFromTheGenesisMap() throws Exception {
        Fixture f = fixture(PQKey.createNew(), PQKey.createNew(), PQKey.createNew());
        assertArrayEquals(f.vaultScript().getProgram(),
                f.bridge().vaultScriptForChain(OTHER_CHAIN).getProgram());
        assertNull(f.bridge().vaultScriptForChain("unknown-chain"),
                "a chain absent from the genesis vault map has no vault script");
    }

    @Test
    void restoreRecordsALockForAnotherChainsVaultIdempotently() throws Exception {
        Fixture f = fixture(PQKey.createNew(), PQKey.createNew(), PQKey.createNew());
        f.bridge().restoreVaultsForBlock(f.block(), f.store());
        f.fake().confirmedBlocks.add(f.block().getHash());
        assertTrue(f.bridge().vaultExists(f.store(), OTHER_CHAIN, f.sourceBlock(), 0),
                "L0 must record a lock that pays another chain's genesis vault script");
        assertEquals(1, f.fake().vaults.size());

        f.bridge().restoreVaultsForBlock(f.block(), f.store());
        assertEquals(1, f.fake().vaults.size(),
                "restoring the same confirmed peg-in block is idempotent");
    }

    @Test
    void backfillReconstructsAMissingVaultRowFromTheConfirmedPegInBlock() throws Exception {
        Fixture f = fixture(PQKey.createNew(), PQKey.createNew(), PQKey.createNew());
        f.fake().confirmedBlocks.add(f.block().getHash());
        assertTrue(f.fake().vaults.isEmpty());

        VaultRecord recovered = f.bridge().backfillVaultFromPegInBlock(OTHER_CHAIN,
                f.block().getHash() + ":0", f.store());
        assertNotNull(recovered, "the confirmed peg-in block must reconstruct the missing row");
        assertEquals(OTHER_CHAIN, recovered.getChainId());
        assertEquals(f.block().getHash(), recovered.getPegInBlockHash());
        assertTrue(f.bridge().vaultExists(f.store(), OTHER_CHAIN, f.sourceBlock(), 0));

        VaultRecord again = f.bridge().backfillVaultFromPegInBlock(OTHER_CHAIN,
                f.block().getHash() + ":0", f.store());
        assertEquals(recovered, again);
        assertEquals(1, f.fake().vaults.size(), "backfill is idempotent");
    }

    @Test
    void duplicateGenesisVaultScriptsRefuseStartup() throws Exception {
        PQKey vault = PQKey.createNew();
        String script = Utils.HEX.encode(ScriptBuilder.createOutputScript(vault).getProgram());
        TestParams params = new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return Map.of("chain-a", script, "chain-b", script);
            }
        };
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setVaultPubKeyHex(Utils.HEX.encode(vault.getPubKey()));
        BridgeService bridge = new BridgeService();
        set(bridge, "bridgeConfiguration", config);
        set(bridge, "networkParameters", params);
        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                bridge::validateVaultConfiguration);
        assertTrue(rejected.getMessage().contains("shared by chains"),
                "two chains sharing one vault script must fail startup: " + rejected.getMessage());
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
