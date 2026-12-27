package net.bigtai.wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Coin;
import net.bigtai.core.FeeSchedule;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.InsufficientMoneyException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;

/**
 * Token-only/action transactions must fund their own BIG fee under the v1
 * schedule; a wallet with no BIG UTXO fails explicitly with sponsor guidance
 * instead of silently submitting an underpaid transaction.
 */
class WalletFeeSponsorTest {

    private static TestParams feeParams() {
        TestParams p = new TestParams();
        p.setFeeSchedule(FeeSchedule.v1());
        return p;
    }

    private static FreeStandingTransactionOutput bigOutput(TestParams params, PQKey key, long value) {
        Address addr = Address.fromHash160(params, Utils.sha256hash160(key.getPubKey()));
        Script script = ScriptBuilder.createOutputScript(addr);
        Sha256Hash blockHash = Sha256Hash.of("fee-funding-block".getBytes());
        Sha256Hash txHash = Sha256Hash.of("fee-funding-tx".getBytes());
        UTXO utxo = new UTXO(txHash, 0, Coin.valueOf(value), false, script,
                addr.toBase58(), blockHash, "", null,
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);
        return new FreeStandingTransactionOutput(params, utxo);
    }

    private static boolean attach(Wallet wallet, Transaction tx,
            List<FreeStandingTransactionOutput> candidates) throws Throwable {
        Method m = Wallet.class.getDeclaredMethod("attachBigFee", Transaction.class,
                org.bouncycastle.crypto.params.KeyParameter.class, List.class);
        m.setAccessible(true);
        try {
            return (Boolean) m.invoke(wallet, tx, null, candidates);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    void activeScheduleAttachesBigFeeInputAndChangeToDataTransaction() throws Throwable {
        TestParams params = feeParams();
        PQKey key = PQKey.createNew();
        Wallet wallet = Wallet.fromKeys(params, key);
        FreeStandingTransactionOutput feeOutput = bigOutput(params, key, 1_000_000L);

        Transaction tx = new Transaction(params);
        tx.setDataClassName("UserSettingDataInfo");
        tx.setData(new byte[] { 1, 2, 3 });

        assertTrue(attach(wallet, tx, List.of(feeOutput)));
        assertEquals(1, tx.getInputs().size());
        assertEquals(1, tx.getOutputs().size());
        BigInteger bigIn = feeOutput.getValue().getValue();
        BigInteger bigOut = tx.getOutputs().get(0).getValue().getValue();
        assertEquals(500_000L, bigIn.subtract(bigOut).longValueExact());
        net.bigtai.core.TransactionFeePolicy.Breakdown b =
                net.bigtai.core.TransactionFeePolicy.analyze(tx, FeeSchedule.v1());
        assertTrue(bigIn.subtract(bigOut).compareTo(b.requiredFee()) >= 0);
    }

    @Test
    void tokenOnlyWalletFailsExplicitlyWithSponsorGuidance() throws Exception {
        TestParams params = feeParams();
        PQKey key = PQKey.createNew();
        Wallet wallet = Wallet.fromKeys(params, key);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("UserSettingDataInfo");
        tx.setData(new byte[] { 1 });
        Throwable cause = assertThrows(Throwable.class, () -> attach(wallet, tx, List.of()));
        assertTrue(cause instanceof InsufficientMoneyException,
                String.valueOf(cause));
        assertTrue(cause.getMessage().contains("BIG network fee"), cause.getMessage());
        assertTrue(cause.getMessage().contains("sponsor"), cause.getMessage());
    }

    @Test
    void legacyFlatChainKeepsSeparateFeeFlow() throws Throwable {
        TestParams params = new TestParams(); // schedule disabled
        PQKey key = PQKey.createNew();
        Wallet wallet = Wallet.fromKeys(params, key);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("UserSettingDataInfo");
        tx.setData(new byte[] { 1 });
        assertEquals(false, attach(wallet, tx, List.of()));
    }

    @Test
    void feeRefinementDoesNotReduceUnmarkedRecipientOutputs() throws Throwable {
        TestParams params = feeParams();
        PQKey key = PQKey.createNew();
        Wallet wallet = Wallet.fromKeys(params, key);
        FreeStandingTransactionOutput fundingOutput = bigOutput(params, key, 1_000_000L);

        Transaction tx = new Transaction(params);
        tx.addInput(fundingOutput.getUTXO().getBlockHash(), fundingOutput.getUTXO().getTxHash(), 0,
                new Script(new byte[] {}));
        tx.getInputs().get(0).getOutpoint().connectedOutput = fundingOutput;
        tx.addOutput(new Coin(BigInteger.valueOf(300_000L), NetworkParameters.BIGT_AI_TOKENID),
                new Script(new byte[] { 0x51 }));
        tx.addOutput(new Coin(BigInteger.valueOf(200_000L), NetworkParameters.BIGT_AI_TOKENID),
                new Script(new byte[] { 0x51 }));

        Method adjust = Wallet.class.getDeclaredMethod("adjustFeeAfterSigning", Transaction.class,
                org.bouncycastle.crypto.params.KeyParameter.class,
                net.bigtai.wallet.WalletBase.MissingSigsMode.class);
        adjust.setAccessible(true);
        adjust.invoke(wallet, tx, null, net.bigtai.wallet.WalletBase.MissingSigsMode.THROW);

        assertEquals(300_000L, tx.getOutputs().get(0).getValue().getValue().longValueExact());
        assertEquals(200_000L, tx.getOutputs().get(1).getValue().getValue().longValueExact(),
                "an unmarked recipient output must never be silently shorted");
    }

    @Test
    void orderCancelFeeAttachmentRemainsOutputFree() throws Throwable {
        TestParams params = feeParams();
        PQKey key = PQKey.createNew();
        Wallet wallet = Wallet.fromKeys(params, key);
        FreeStandingTransactionOutput feeOutput = bigOutput(params, key, 1_000_000L);
        Transaction cancel = new Transaction(params);
        cancel.setDataClassName("OrderCancelInfo");
        cancel.setData(new byte[] { 1, 2, 3 });

        assertTrue(attach(wallet, cancel, List.of(feeOutput)));
        assertTrue(cancel.getOutputs().isEmpty(),
                "ORDER_CANCEL rejects outputs, so the fee input cannot create change");
        net.bigtai.core.TransactionFeePolicy.Breakdown b =
                net.bigtai.core.TransactionFeePolicy.analyze(cancel, FeeSchedule.v1());
        BigInteger bigIn = feeOutput.getValue().getValue();
        assertTrue(bigIn.compareTo(b.requiredFee()) >= 0,
                "the output-free cancel transaction must still cover its signed fee");
    }
}
