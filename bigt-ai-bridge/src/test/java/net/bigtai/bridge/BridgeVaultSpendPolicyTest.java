package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;

/**
 * C2 (2026-12-25 review): a genesis-fixed vault output may only be spent by a
 * CROSSTANGLE transaction carrying a structurally valid VaultReleaseInfo bound
 * to that outpoint and that chain's vault script. Every other block type or
 * shape is rejected by the chain-agnostic servercore hook.
 */
class BridgeVaultSpendPolicyTest {

    private static final String VAULT_SCRIPT = "76a9140d821cde7b69d01fcfaf14693058f2be299627bf88ac";
    private static final String OTHER_SCRIPT = "76a914000000000000000000000000000000000000000088ac";

    @Test
    void aVaultReleaseCrosstangleSpendIsAllowed() throws Exception {
        TestParams params = params();
        Sha256Hash vaultBlock = Sha256Hash.of("vault-block".getBytes());
        USetup setup = setup(params, BlockType.BLOCKTYPE_CROSSTANGLE, vaultBlock,
                new VaultReleaseInfo("L1", Sha256Hash.of("anchor".getBytes()).toString(),
                        vaultBlock + ":0", "recipient", 1000L, "bc"));
        assertTrue(policy().isVaultOutput(setup.utxo(), params));
        assertTrue(policy().allowsVaultSpend(setup.block(), setup.tx(), setup.input(),
                setup.utxo(), params));
    }

    @Test
    void aNonReleaseChainRejectsEvenAStructurallyValidRelease() throws Exception {
        // F4 (2026-12-26 review): an L1 chain has no confirmed burn-anchor state,
        // so a vault-script spend with a fabricated VaultReleaseInfo is rejected
        // deterministically instead of being accepted on the structural shape.
        TestParams l1 = new TestParams();
        l1.setBridgeVaultScripts(Map.of("L1", VAULT_SCRIPT));
        Sha256Hash vaultBlock = Sha256Hash.of("vault-block-l1".getBytes());
        USetup setup = setup(l1, BlockType.BLOCKTYPE_CROSSTANGLE, vaultBlock,
                new VaultReleaseInfo("L1", Sha256Hash.of("anchor".getBytes()).toString(),
                        vaultBlock + ":0", "recipient", 1000L, "bc"));
        assertTrue(policy().isVaultOutput(setup.utxo(), l1));
        assertFalse(policy().allowsVaultSpend(setup.block(), setup.tx(), setup.input(),
                setup.utxo(), l1),
                "a non-release chain must reject a vault-script spend outright");
    }

    @Test
    void aVaultSpendInATransferBlockIsRejected() throws Exception {
        TestParams params = params();
        Sha256Hash vaultBlock = Sha256Hash.of("vault-block-transfer".getBytes());
        USetup setup = setup(params, BlockType.BLOCKTYPE_TRANSFER, vaultBlock,
                new VaultReleaseInfo("L1", Sha256Hash.of("anchor".getBytes()).toString(),
                        vaultBlock + ":0", "recipient", 1000L, "bc"));
        assertFalse(policy().allowsVaultSpend(setup.block(), setup.tx(), setup.input(),
                setup.utxo(), params),
                "an ordinary transfer must never spend the bridge vault collateral");
    }

    @Test
    void aCrosstangleVaultSpendWithoutReleaseInfoIsRejected() throws Exception {
        TestParams params = params();
        Sha256Hash vaultBlock = Sha256Hash.of("vault-block-no-info".getBytes());
        USetup setup = setup(params, BlockType.BLOCKTYPE_CROSSTANGLE, vaultBlock, null);
        assertFalse(policy().allowsVaultSpend(setup.block(), setup.tx(), setup.input(),
                setup.utxo(), params));
    }

    @Test
    void aReleaseNamingAnotherChainsVaultScriptIsRejected() throws Exception {
        TestParams params = params();
        Sha256Hash vaultBlock = Sha256Hash.of("vault-block-other-chain".getBytes());
        USetup setup = setup(params, BlockType.BLOCKTYPE_CROSSTANGLE, vaultBlock,
                new VaultReleaseInfo("other-chain", Sha256Hash.of("anchor".getBytes()).toString(),
                        vaultBlock + ":0", "recipient", 1000L, "bc"));
        assertFalse(policy().allowsVaultSpend(setup.block(), setup.tx(), setup.input(),
                setup.utxo(), params));
    }

    private record USetup(Block block, Transaction tx, TransactionInput input, UTXO utxo) {
    }

    private static BridgeVaultSpendPolicy policy() {
        return new BridgeVaultSpendPolicy();
    }

    private static TestParams params() {
        TestParams params = new TestParams() {
            @Override
            public boolean isBridgeVaultReleaseChain() {
                return true;
            }
        };
        params.setBridgeVaultScripts(Map.of("L1", VAULT_SCRIPT, "other-chain", OTHER_SCRIPT));
        return params;
    }

    private static USetup setup(TestParams params, BlockType type, Sha256Hash vaultBlock,
            VaultReleaseInfo info) throws Exception {
        UTXO utxo = new UTXO();
        utxo.setScriptHex(VAULT_SCRIPT);
        utxo.setBlockHash(vaultBlock);
        utxo.setIndex(0);
        Block block = Block.setBlock7(params, Sha256Hash.of("prev".getBytes()),
                Sha256Hash.of("branch".getBytes()), type.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(vaultBlock, Sha256Hash.of("vault-tx".getBytes()), 0,
                new net.bigtai.script.Script(Utils.HEX.decode(VAULT_SCRIPT)));
        if (info != null) {
            tx.setDataClassName(VaultReleaseInfo.DATA_CLASS);
            tx.setData(info.toBytes());
        }
        block.addTransaction(tx);
        return new USetup(block, tx, tx.getInput(0), utxo);
    }
}
