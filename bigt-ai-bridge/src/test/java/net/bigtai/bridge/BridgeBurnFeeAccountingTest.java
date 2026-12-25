package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Address;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.service.BridgeBurnFeePolicyRegistry;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.wallet.FreeStandingTransactionOutput;

/**
 * C2: a bridge burn destroys wrapped BIG collateral; it is neither validator
 * fee revenue nor a substitute for paying the chain fee.
 */
class BridgeBurnFeeAccountingTest {

    private static final long BURN = 1000L;
    private static final String ALT = "abababababababababababababababababababababababababababababababab";

    private static Transaction burnTx(NetworkParameters params, String tokenHex) throws Exception {
        String recipient = Address.fromHash160(params, PQKey.createNew().getPubKeyHash()).toBase58();
        Transaction tx = new Transaction(params);
        tx.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        tx.setData(new BridgeBurnInfo(params.getChainId(),
                "1111111111111111111111111111111111111111111111111111111111111111:0",
                recipient, BURN, tokenHex).toBytes());
        return tx;
    }

    @Test
    void bridgeBurnPolicyIdentifiesOnlyNativeBigBurns() throws Exception {
        TestParams params = new TestParams();
        Transaction bigBurn = burnTx(params, NetworkParameters.BIGT_AI_TOKENID_STRING);
        assertEquals(BigInteger.valueOf(BURN),
                BridgeBurnFeePolicyRegistry.burnedBigAmount(bigBurn, params));
        Transaction tokenBurn = burnTx(params, ALT);
        assertEquals(BigInteger.ZERO,
                BridgeBurnFeePolicyRegistry.burnedBigAmount(tokenBurn, params));
    }

    @Test
    void validatorFeeSurplusExcludesBurnedBigAndKeepsExplicitFee() throws Exception {
        TestParams params = new TestParams();
        long fee = 100L;
        Transaction tx = burnTx(params, NetworkParameters.BIGT_AI_TOKENID_STRING);
        UTXO funding = new UTXO();
        funding.setValue(new Coin(BigInteger.valueOf(BURN + fee), NetworkParameters.BIGT_AI_TOKENID));
        funding.setBlockHash(Sha256Hash.of("burn-fee-funding".getBytes()));
        funding.setHash(Sha256Hash.of("burn-fee-tx".getBytes()));
        funding.setIndex(0);
        funding.setScript(new Script(new byte[] { 0x51 }));
        FreeStandingTransactionOutput connected = new FreeStandingTransactionOutput(params, funding);
        tx.addInput(funding.getBlockHash(), connected);
        tx.getInputs().get(0).getOutpoint().connectedOutput = connected;

        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        block.addTransaction(tx);
        BigInteger surplus = SlotService.computeFeeSurplus(block, null, params, 0L);
        assertEquals(0, surplus.compareTo(BigInteger.valueOf(fee)),
                "burned BIG must not be paid to validators; only the explicit fee is revenue, got "
                        + surplus);
    }

    @Test
    void nativeBurnRequiresFeeOnTopOfBurnedAmount() throws Exception {
        TestParams params = new TestParams();
        long fee = params.getDefaultFee();
        ServiceBaseCheck checker = new ServiceBaseCheck(null, params, null, null);
        Method m = ServiceBaseCheck.class.getDeclaredMethod("checkTxInputOutput",
                Transaction.class, Map.class, Map.class, Block.class);
        m.setAccessible(true);
        Transaction burn = burnTx(params, NetworkParameters.BIGT_AI_TOKENID_STRING);
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);

        Map<String, Coin> shortInput = new HashMap<>();
        shortInput.put(NetworkParameters.BIGT_AI_TOKENID_STRING, Coin.valueOf(
                BURN + fee - 1, NetworkParameters.BIGT_AI_TOKENID));
        assertFalse((Boolean) m.invoke(checker, burn, shortInput, new HashMap<>(), block),
                "C2: an input covering only the burn (and not the fee on top) must fail");

        Map<String, Coin> exactInput = new HashMap<>();
        exactInput.put(NetworkParameters.BIGT_AI_TOKENID_STRING, Coin.valueOf(
                BURN + fee, NetworkParameters.BIGT_AI_TOKENID));
        assertTrue((Boolean) m.invoke(checker, burn, exactInput, new HashMap<>(), block),
                "C2: burn plus explicit fee must satisfy the fee rule");

        Transaction tokenBurn = burnTx(params, ALT);
        Map<String, Coin> noFee = new HashMap<>();
        noFee.put(NetworkParameters.BIGT_AI_TOKENID_STRING,
                Coin.valueOf(fee - 1, NetworkParameters.BIGT_AI_TOKENID));
        assertFalse((Boolean) m.invoke(checker, tokenBurn, noFee, new HashMap<>(), block),
                "H3: a non-BIG burn still has to pay the chain fee in BIG");
        Map<String, Coin> withFee = new HashMap<>();
        withFee.put(NetworkParameters.BIGT_AI_TOKENID_STRING,
                Coin.valueOf(fee, NetworkParameters.BIGT_AI_TOKENID));
        assertTrue((Boolean) m.invoke(checker, tokenBurn, withFee, new HashMap<>(), block),
                "H3: a non-BIG burn paying its fee in BIG must pass the fee rule");
    }
}
