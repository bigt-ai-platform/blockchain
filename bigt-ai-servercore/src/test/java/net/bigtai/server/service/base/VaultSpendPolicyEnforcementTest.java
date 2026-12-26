package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.exception.VerificationException.InvalidTransactionException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.handler.VaultSpendPolicy;
import net.bigtai.server.service.base.handler.VaultSpendPolicyRegistry;

/**
 * C2 (2026-12-25 review): the generic transaction validator consults the
 * chain-agnostic vault-spend hook for every block type and rejects a vault
 * spend the module policy does not authorize.
 */
class VaultSpendPolicyEnforcementTest {

    @AfterEach
    void clearRegistry() {
        VaultSpendPolicyRegistry.clear();
    }

    @Test
    void vaultSpendOutsideTheAuthorizedShapeIsRejected() throws Exception {
        TestParams params = new TestParams();
        VaultSpendPolicyRegistry.register(new FakePolicy(false));
        ServiceBaseCheck check = new ServiceBaseCheck(null, params, null, null);
        Fixture f = fixture(params, BlockType.BLOCKTYPE_TRANSFER);
        assertThrows(InvalidTransactionException.class,
                () -> check.enforceVaultSpendPolicy(f.block(), List.of(f.tx()),
                        f.utxoCache(), null),
                "a transfer spending a genesis vault output must be rejected");
    }

    @Test
    void anAuthorizedVaultSpendPasses() throws Exception {
        TestParams params = new TestParams();
        VaultSpendPolicyRegistry.register(new FakePolicy(true));
        ServiceBaseCheck check = new ServiceBaseCheck(null, params, null, null);
        Fixture f = fixture(params, BlockType.BLOCKTYPE_CROSSTANGLE);
        assertDoesNotThrow(() -> check.enforceVaultSpendPolicy(f.block(), List.of(f.tx()),
                f.utxoCache(), null));
    }

    @Test
    void vaultPayingOutputOutsideAnAuthorizedLockIsRejected() throws Exception {
        TestParams params = new TestParams();
        VaultSpendPolicyRegistry.register(new FakeOutputPolicy(false));
        ServiceBaseCheck check = new ServiceBaseCheck(null, params, null, null);
        Fixture f = fixture(params, BlockType.BLOCKTYPE_TRANSFER);
        assertThrows(InvalidTransactionException.class,
                () -> check.enforceVaultSpendPolicy(f.block(), List.of(f.tx()),
                        f.utxoCache(), null),
                "a plain transfer paying the vault script must be rejected");
    }

    @Test
    void authorizedVaultPayingLockOutputPasses() throws Exception {
        TestParams params = new TestParams();
        VaultSpendPolicyRegistry.register(new FakeOutputPolicy(true));
        ServiceBaseCheck check = new ServiceBaseCheck(null, params, null, null);
        Fixture f = fixture(params, BlockType.BLOCKTYPE_CROSSTANGLE);
        assertDoesNotThrow(() -> check.enforceVaultSpendPolicy(f.block(), List.of(f.tx()),
                f.utxoCache(), null));
    }

    private record Fixture(Block block, Transaction tx, Map<String, UTXO> utxoCache) {
    }

    private static Fixture fixture(TestParams params, BlockType type) throws Exception {
        Block block = Block.setBlock7(params, Sha256Hash.of("prev".getBytes()),
                Sha256Hash.of("branch".getBytes()), type.name(), 0, 0);
        Transaction tx = new Transaction(params);
        Sha256Hash vaultBlock = Sha256Hash.of("vault-block".getBytes());
        Sha256Hash vaultTx = Sha256Hash.of("vault-tx".getBytes());
        tx.addInput(vaultBlock, vaultTx, 0, new net.bigtai.script.Script(new byte[] { 0x51 }));
        tx.addOutput(new TransactionOutput(params, tx,
                net.bigtai.core.Coin.valueOf(10L, NetworkParameters.BIGT_AI_TOKENID),
                new byte[] { 0x51 }));
        block.addTransaction(tx);
        UTXO utxo = new UTXO();
        utxo.setScriptHex("51");
        Map<String, UTXO> cache = new HashMap<>();
        cache.put(vaultBlock + ":" + vaultTx + ":0", utxo);
        return new Fixture(block, tx, cache);
    }

    private static final class FakePolicy implements VaultSpendPolicy {
        private final boolean allow;

        FakePolicy(boolean allow) {
            this.allow = allow;
        }

        @Override
        public boolean isVaultOutput(UTXO spentOutput, NetworkParameters params) {
            return spentOutput != null && "51".equals(spentOutput.getScriptHex());
        }

        @Override
        public boolean allowsVaultSpend(Block block, Transaction tx, TransactionInput input,
                UTXO spentOutput, NetworkParameters params) {
            return allow;
        }
    }

    private static final class FakeOutputPolicy implements VaultSpendPolicy {
        private final boolean allow;

        FakeOutputPolicy(boolean allow) {
            this.allow = allow;
        }

        @Override
        public boolean isVaultOutput(UTXO spentOutput, NetworkParameters params) {
            return false;
        }

        @Override
        public boolean isVaultOutput(TransactionOutput output, NetworkParameters params) {
            return output != null && output.getScriptPubKey() != null
                    && java.util.Arrays.equals(new byte[] { 0x51 },
                            output.getScriptPubKey().getProgram());
        }

        @Override
        public boolean allowsVaultOutput(Block block, Transaction tx, TransactionOutput output,
                NetworkParameters params) {
            return allow;
        }

        @Override
        public boolean allowsVaultSpend(Block block, Transaction tx, TransactionInput input,
                UTXO spentOutput, NetworkParameters params) {
            return false;
        }
    }
}
