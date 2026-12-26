package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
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

    @Test
    void aCompletePegInLockIsAllowed() throws Exception {
        TestParams params = params();
        LockSetup lock = lock(params, BlockType.BLOCKTYPE_CROSSTANGLE, 20, 1000L,
                "L1", VAULT_SCRIPT);
        assertTrue(policy().isVaultOutput(lock.output(), params));
        assertTrue(policy().allowsVaultOutput(lock.block(), lock.tx(), lock.output(), params),
                "a complete CROSSTANGLE PegInInfo lock is the only valid vault-output creator");
    }

    @Test
    void aVaultOutputOutsideACrosstangleLockIsRejected() throws Exception {
        TestParams params = params();
        LockSetup transfer = lock(params, BlockType.BLOCKTYPE_TRANSFER, 20, 1000L,
                "L1", VAULT_SCRIPT);
        assertFalse(policy().allowsVaultOutput(transfer.block(), transfer.tx(),
                transfer.output(), params),
                "a plain transfer to the vault script strands funds and must be rejected");
    }

    @Test
    void aPegInWithoutValidBeneficiaryOrRepresentableAmountIsRejected() throws Exception {
        TestParams params = params();
        for (int beneficiaryLength : new int[] { 0, 19, 21 }) {
            LockSetup badBeneficiary = lock(params, BlockType.BLOCKTYPE_CROSSTANGLE,
                    beneficiaryLength, 1000L, "L1", VAULT_SCRIPT);
            assertFalse(policy().allowsVaultOutput(badBeneficiary.block(), badBeneficiary.tx(),
                    badBeneficiary.output(), params),
                    "a " + beneficiaryLength + "-byte L1 beneficiary cannot be minted");
        }
        LockSetup zero = lock(params, BlockType.BLOCKTYPE_CROSSTANGLE, 20, 0L,
                "L1", VAULT_SCRIPT);
        assertFalse(policy().allowsVaultOutput(zero.block(), zero.tx(), zero.output(), params),
                "a zero-amount lock cannot be released");
        LockSetup overflow = lockOverflow(params);
        assertFalse(policy().allowsVaultOutput(overflow.block(), overflow.tx(),
                overflow.output(), params),
                "an amount above Long.MAX_VALUE cannot be represented by the release path");
    }

    @Test
    void aPegInNamingAnotherChainsVaultIsRejected() throws Exception {
        TestParams params = params();
        LockSetup wrongVault = lock(params, BlockType.BLOCKTYPE_CROSSTANGLE, 20, 1000L,
                "L1", OTHER_SCRIPT);
        assertFalse(policy().allowsVaultOutput(wrongVault.block(), wrongVault.tx(),
                wrongVault.output(), params),
                "the lock output must pay the named chain's genesis-fixed vault");
        LockSetup unknownChain = lock(params, BlockType.BLOCKTYPE_CROSSTANGLE, 20, 1000L,
                "unknown", VAULT_SCRIPT);
        assertFalse(policy().allowsVaultOutput(unknownChain.block(), unknownChain.tx(),
                unknownChain.output(), params),
                "a lock naming a chain with no genesis vault cannot be minted");
        LockSetup noChain = lock(params, BlockType.BLOCKTYPE_CROSSTANGLE, 20, 1000L,
                "", VAULT_SCRIPT);
        assertFalse(policy().allowsVaultOutput(noChain.block(), noChain.tx(),
                noChain.output(), params));
    }

    @Test
    void aLockWithExtraOutputsIsRejected() throws Exception {
        TestParams params = params();
        LockSetup setup = lock(params, BlockType.BLOCKTYPE_CROSSTANGLE, 20, 1000L,
                "L1", VAULT_SCRIPT);
        setup.tx().addOutput(new TransactionOutput(params, setup.tx(),
                Coin.valueOf(1L, NetworkParameters.BIGT_AI_TOKENID), Utils.HEX.decode(OTHER_SCRIPT)));
        assertFalse(policy().allowsVaultOutput(setup.block(), setup.tx(), setup.output(), params),
                "only a one-input one-output lock is a complete peg-in");
    }

    private record LockSetup(Block block, Transaction tx, TransactionOutput output) {
    }

    private static LockSetup lock(TestParams params, BlockType type, int beneficiaryLength,
            long amount, String chainId, String scriptHex) throws Exception {
        return lock(params, type, new byte[beneficiaryLength], amount, chainId, scriptHex);
    }

    private static LockSetup lock(TestParams params, BlockType type, byte[] beneficiary,
            long amount, String chainId, String scriptHex) throws Exception {
        return buildLock(params, type, beneficiary, Coin.valueOf(amount,
                NetworkParameters.BIGT_AI_TOKENID), chainId, scriptHex);
    }

    private static LockSetup lockOverflow(TestParams params) throws Exception {
        return buildLock(params, BlockType.BLOCKTYPE_CROSSTANGLE, new byte[20],
                new Coin(java.math.BigInteger.valueOf(Long.MAX_VALUE)
                        .add(java.math.BigInteger.ONE), NetworkParameters.BIGT_AI_TOKENID),
                "L1", VAULT_SCRIPT);
    }

    private static LockSetup buildLock(TestParams params, BlockType type, byte[] beneficiary,
            Coin amount, String chainId, String scriptHex) throws Exception {
        Block block = Block.setBlock7(params, Sha256Hash.of("lock-prev".getBytes()),
                Sha256Hash.of("lock-branch".getBytes()), type.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.of("funding-block".getBytes()),
                Sha256Hash.of("funding-tx".getBytes()), 0,
                new net.bigtai.script.Script(Utils.HEX.decode(OTHER_SCRIPT)));
        tx.setDataClassName("PegInInfo");
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(
                new java.util.LinkedHashMap<>(Map.of("chainId", chainId))));
        tx.setToAddressInSubtangle(beneficiary);
        TransactionOutput out = tx.addOutput(new TransactionOutput(params, tx, amount,
                Utils.HEX.decode(scriptHex)));
        block.addTransaction(tx);
        return new LockSetup(block, tx, out);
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
