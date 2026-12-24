package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.ECKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * Item 2 (2026-12-19 review): the vault exemption is a pure function of the
 * block and the UTXOs it references, using the GENESIS-FIXED vault script.
 * The node-local {@code vault} table must not decide the verdict: it only ever
 * exists on the node that served the peg-in.
 */
class CrosstangleFeeExemptionTest {

    private static final String VAULT_SCRIPT = "51";

    @Test
    void aPlainCrosstangleSpendIsNotFeeExempt() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.isVaultOutput(any(), anyLong())).thenReturn(true);
        assertFalse(ServiceBaseCheck.isVaultSpend(spend(), params(Map.of()), store),
                "with no configured vault script nothing is exempt, whatever the vault table says");
    }

    @Test
    void aReleaseSpendingAVaultOutputIsFeeExempt() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        UTXO vault = new UTXO();
        vault.setScriptHex(VAULT_SCRIPT);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(vault);
        assertTrue(ServiceBaseCheck.isVaultSpend(spend(), params(Map.of("L1", VAULT_SCRIPT)), store));
    }

    @Test
    void theVaultTableDoesNotDecideTheVerdict() throws Exception {
        UTXO vault = new UTXO();
        vault.setScriptHex(VAULT_SCRIPT);
        BlockStoreInterface withRow = mock(BlockStoreInterface.class);
        when(withRow.isVaultOutput(any(), anyLong())).thenReturn(true);
        when(withRow.getTransactionOutput(any(), any(), anyLong())).thenReturn(vault);
        BlockStoreInterface withoutRow = mock(BlockStoreInterface.class);
        when(withoutRow.isVaultOutput(any(), anyLong())).thenReturn(false);
        when(withoutRow.getTransactionOutput(any(), any(), anyLong())).thenReturn(vault);

        NetworkParameters params = params(Map.of("L1", VAULT_SCRIPT));
        assertEquals(ServiceBaseCheck.isVaultSpend(spend(), params, withRow),
                ServiceBaseCheck.isVaultSpend(spend(), params, withoutRow),
                "two stores must agree: the verdict is the block + referenced script, not the vault table");
    }

    @Test
    void aPegInPayingTheVaultScriptIsFeeExempt() throws Exception {
        TestParams params = params(Map.of("L1", VAULT_SCRIPT));
        Block pegIn = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.of("user-block".getBytes()), Sha256Hash.of("user-tx".getBytes()), 0,
                new net.bigtai.script.Script(new byte[] { 0x51 }));
        tx.setDataClassName("PegInInfo");
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(
                java.util.Map.of("chainId", "L1")));
        tx.addOutput(new net.bigtai.core.TransactionOutput(params, tx, Coin.COIN,
                net.bigtai.core.Utils.HEX.decode(VAULT_SCRIPT)));
        pegIn.addTransaction(tx);
        // A peg-in is a 1:1 lock: the spent output carries the same value.
        UTXO lock = new UTXO();
        lock.setValue(Coin.COIN);
        lock.setScriptHex("51");
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(lock);
        assertTrue(ServiceBaseCheck.isVaultSpend(pegIn, params, store));
    }

    @Test
    void aPegInBelowTheMinimumIsNotExempt() throws Exception {
        TestParams params = params(Map.of("L1", VAULT_SCRIPT));
        params.setBridgeVaultMinAmount(Long.MAX_VALUE);
        Block pegIn = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.of("user-block".getBytes()), Sha256Hash.of("user-tx".getBytes()), 0,
                new net.bigtai.script.Script(new byte[] { 0x51 }));
        tx.addOutput(new net.bigtai.core.TransactionOutput(params, tx, Coin.COIN,
                net.bigtai.core.Utils.HEX.decode(VAULT_SCRIPT)));
        pegIn.addTransaction(tx);
        assertFalse(ServiceBaseCheck.isVaultSpend(pegIn, params, mock(BlockStoreInterface.class)));
    }

    @Test
    void aSoleLightClientUpdateBlockIsFeeExempt() {
        TestParams params = new TestParams();
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("BridgeLightClientUpdate");
        tx.setData(new byte[] { 1, 2, 3 });
        block.addTransaction(tx);
        assertTrue(ServiceBaseCheck.isSoleBridgeUpdateMessage(block),
                "a data-only light-client update has no input to pay a fee from");

        // The same data class carrying value must still pay the normal fee.
        Block valued = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction valuedTx = new Transaction(params);
        valuedTx.setDataClassName("BridgeLightClientUpdate");
        valuedTx.setData(new byte[] { 1, 2, 3 });
        valuedTx.addInput(Sha256Hash.of("b".getBytes()), Sha256Hash.of("t".getBytes()), 0,
                new net.bigtai.script.Script(new byte[] { 0x51 }));
        valued.addTransaction(valuedTx);
        assertFalse(ServiceBaseCheck.isSoleBridgeUpdateMessage(valued),
                "a value-bearing transaction is not a data-only protocol message");
    }

    private static TestParams params(Map<String, String> vaultScripts) {
        TestParams params = new TestParams();
        params.setBridgeVaultScripts(vaultScripts);
        return params;
    }

    private static Block spend() {
        TestParams params = new TestParams();
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.of("vault-block".getBytes()), Sha256Hash.of("vault-tx".getBytes()), 0,
                new net.bigtai.script.Script(new byte[] { 0x51 }));
        block.addTransaction(tx);
        return block;
    }
}
