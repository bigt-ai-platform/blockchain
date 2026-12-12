package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-20 review item 24: a CROSSTANGLE block was fee-exempt when it paid the
 * vault script at least {@code BRIDGE_VAULT_MIN_AMOUNT}. A 1-unit payment with a
 * large input therefore bought free block space. A peg-in is a 1:1 lock; the
 * output must equal the spent input in amount and token.
 */
class VaultSpendFeeExemptionTest {

    private static final String VAULT_SCRIPT = "76a9140d821cde7b69d01fcfaf14693058f2be299627bf88ac";
    private static final byte[] TOKEN = Utils.HEX.decode("ab12cd34");

    @Test
    void aOneToOneLockIsFeeExempt() throws Exception {
        assertTrue(ServiceBaseCheck.isVaultSpend(block(BigInteger.valueOf(1_000), BigInteger.valueOf(1_000)),
                params(), store(BigInteger.valueOf(1_000))));
    }

    @Test
    void aOneUnitPaymentWithALargeInputIsNotFeeExempt() throws Exception {
        assertFalse(ServiceBaseCheck.isVaultSpend(block(BigInteger.valueOf(1_000), BigInteger.ONE),
                params(), store(BigInteger.valueOf(1_000))),
                "a 1-in/1-out 1-unit payment must not buy free block space");
    }

    @Test
    void aOneToOneTransferWithoutPegInInfoIsNotFeeExempt() throws Exception {
        Block block = block(BigInteger.valueOf(1_000), BigInteger.valueOf(1_000));
        block.getTransactions().get(0).setDataClassName("Transfer");
        assertFalse(ServiceBaseCheck.isVaultSpend(block, params(), store(BigInteger.valueOf(1_000))),
                "the vault shape is a bridge protocol message, not a free transfer");
    }

    private NetworkParameters params() {
        return new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return Map.of(getChainId(), VAULT_SCRIPT);
            }

            @Override
            public long getBridgeVaultMinAmount() {
                return 1L;
            }
        };
    }

    private Block block(BigInteger inputValue, BigInteger outputValue) throws Exception {
        Block block = Block.setBlock7(new TestParams(), Sha256Hash.of("prev".getBytes()),
                Sha256Hash.of("branch".getBytes()), BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(new TestParams());
        TransactionOutPoint outpoint = TransactionOutPoint.fromTransactionOutPoint4(new TestParams(), 0,
                Sha256Hash.of("in-block".getBytes()), Sha256Hash.of("in-tx".getBytes()));
        tx.addInput(TransactionInput.fromOutpoint4(new TestParams(), null, new byte[0], outpoint));
        tx.setDataClassName("PegInInfo");
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(
                Map.of("chainId", new TestParams().getChainId())));
        tx.addOutput(new TransactionOutput(new TestParams(), tx, new Coin(outputValue, TOKEN),
                Utils.HEX.decode(VAULT_SCRIPT)));
        block.addTransaction(tx);
        return block;
    }

    private BlockStoreInterface store(BigInteger inputValue) {
        UTXO prev = new UTXO();
        prev.setValue(new Coin(inputValue, TOKEN));
        prev.setScript(new net.bigtai.script.Script(new byte[] { 0x51 }));
        return (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if ("getTransactionOutput".equals(method.getName())) {
                        return prev;
                    }
                    if ("toString".equals(method.getName())) {
                        return "VaultSpendStore";
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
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
                });
    }
}
