package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.params.MainNetParams;
import net.bigtai.params.TestParams;

class TransactionFeePolicyTest {

    private static Transaction emptyTx() {
        return new Transaction(new TestParams());
    }

    @Test
    void simplestEcPaymentPaysExactlyBaseFee() {
        Transaction tx = emptyTx();
        tx.addOutput(Coin.valueOf(1_000_000L), PQKey.createNew());
        TransactionFeePolicy.Breakdown b =
                TransactionFeePolicy.analyze(tx, FeeSchedule.v1());
        assertTrue(b.weight() <= FeeSchedule.INCLUDED_WEIGHT, "weight=" + b.weight());
        assertEquals(0L, b.chargeableWeight());
        assertEquals(0L, b.extraOutputWeight());
        assertEquals(500_000L, b.requiredFee().longValueExact());
    }

    @Test
    void includedWeightBoundary() {
        Transaction tx = emptyTx();
        tx.addOutput(Coin.valueOf(1_000_000L), PQKey.createNew());
        TransactionFeePolicy.Breakdown b =
                TransactionFeePolicy.analyze(tx, FeeSchedule.v1());
        long sock = FeeSchedule.INCLUDED_WEIGHT - b.weight();
        // Add data approximately to reach 13000/13001 total weight. Data is
        // persistent, so each byte adds 2 to weight.
        tx.setData(new byte[(int) (sock / 2)]);
        TransactionFeePolicy.Breakdown at =
                TransactionFeePolicy.analyze(tx, FeeSchedule.v1());
        assertEquals(FeeSchedule.INCLUDED_WEIGHT, at.weight());
        assertEquals(500_000L, at.requiredFee().longValueExact());

        tx.setData(new byte[(int) (sock / 2) + 1]);
        TransactionFeePolicy.Breakdown above =
                TransactionFeePolicy.analyze(tx, FeeSchedule.v1());
        assertEquals(FeeSchedule.INCLUDED_WEIGHT + 2L, above.weight());
        assertEquals(2L, above.chargeableWeight());
        assertEquals(20L, above.weightFee().longValueExact());
        assertEquals(500_020L, above.requiredFee().longValueExact());
    }

    @Test
    void extraOutputsAreChargedEvenBelowIncludedWeight() {
        Transaction tx = emptyTx();
        PQKey key = PQKey.createNew();
        for (int i = 0; i < 10; i++) {
            tx.addOutput(Coin.valueOf(1_000L), key);
        }
        TransactionFeePolicy.Breakdown b =
                TransactionFeePolicy.analyze(tx, FeeSchedule.v1());
        assertEquals(10L, b.outputCount());
        assertEquals(9L, b.extraOutputs());
        assertEquals(576L, b.extraOutputWeight());
        assertTrue(b.weight() < FeeSchedule.INCLUDED_WEIGHT || b.chargeableWeight() == b.weight() - FeeSchedule.INCLUDED_WEIGHT);
        BigInteger expected = BigInteger.valueOf(500_000L)
                .add(TransactionFeePolicy.weightFee(
                        b.chargeableWeight() + 576L, FeeSchedule.V1_FEE_RATE_PER_KB));
        assertEquals(expected, b.requiredFee());
    }

    @Test
    void persistentPayloadBytesAreChargedTwice() {
        Transaction tx = emptyTx();
        tx.setDataClassName(DataClassName.UserSettingDataInfo.name());
        tx.setData(new byte[100]);
        tx.addOutput(Coin.valueOf(1_000L), PQKey.createNew());
        TransactionFeePolicy.Breakdown b =
                TransactionFeePolicy.analyze(tx, FeeSchedule.v1());
        assertEquals(100L, b.persistentPayloadBytes());
        assertTrue(b.weight() >= b.canonicalTxBytes() + 100L);

        Transaction protocol = emptyTx();
        protocol.setDataClassName("LayerAnchor");
        protocol.setData(new byte[100]);
        protocol.addOutput(Coin.valueOf(1_000L), PQKey.createNew());
        assertEquals(0L, TransactionFeePolicy.analyze(protocol, FeeSchedule.v1())
                .persistentPayloadBytes());
    }

    @Test
    void dualSuiteSignaturePaysExcessWeight() {
        // Model the plan's measured 71,746-weight dual-suite payment without
        // allocating the full signature: weight = bytes + 64*sigops.
        TransactionFeePolicy.Breakdown b = new TransactionFeePolicy.Breakdown(
                1, true, 71_682L, 1L, 0L, 1L, 0L, 71_746L, 13_000L,
                58_746L, 0L, 58_746L, BigInteger.valueOf(500_000L), 10_000L,
                TransactionFeePolicy.weightFee(58_746L, 10_000L),
                BigInteger.valueOf(500_000L).add(TransactionFeePolicy.weightFee(58_746L, 10_000L)));
        assertEquals(587_460L, b.weightFee().longValueExact());
        assertEquals(1_087_460L, b.requiredFee().longValueExact());
    }

    @Test
    void nonAsciiDataClassNameIsRejected() {
        Transaction tx = emptyTx();
        tx.setDataClassName("Order\u00e9");
        TransactionFeePolicy.InvalidFeeTransaction ex = assertThrows(
                TransactionFeePolicy.InvalidFeeTransaction.class,
                () -> TransactionFeePolicy.analyze(tx, FeeSchedule.v1()));
        assertTrue(ex.getMessage().contains("ASCII"));
    }

    @Test
    void capsAndFeeFreeSchedule() {
        Transaction tx = emptyTx();
        tx.setData(new byte[FeeSchedule.V1_MAX_TX_PERSISTENT_BYTES + 1]);
        assertThrows(TransactionFeePolicy.InvalidFeeTransaction.class,
                () -> TransactionFeePolicy.analyze(tx, FeeSchedule.v1()));

        TransactionFeePolicy.Breakdown disabled =
                TransactionFeePolicy.analyze(emptyTx(), FeeSchedule.disabled());
        assertFalse(disabled.policyEnabled());
        assertEquals(BigInteger.ZERO, disabled.requiredFee());

        TestParams legacy = new TestParams();
        assertFalse(legacy.isFeeScheduleActive());
        assertEquals(BigInteger.ZERO, TransactionFeePolicy.requiredFee(
                emptyTx(), legacy.getFeeSchedule()));
    }

    @Test
    void productionParamsUseV1WhileSocialStaysFeeFree() {
        MainNetParams main = new MainNetParams();
        assertTrue(main.isFeeScheduleActive());
        assertEquals(500_000L, main.getFeeSchedule().getBaseFee());
        assertEquals(10_000L, main.getFeeSchedule().getFeeRatePerKb());
        assertEquals(13_000L, main.getFeeSchedule().getIncludedWeight());

        TestParams free = new TestParams();
        free.setDefaultFee(0L);
        free.setFeeSchedule(FeeSchedule.v1());
        assertFalse(free.isFeeScheduleActive(), "defaultFee=0 must disable the schedule");
    }

    @Test
    void feeAndWeightOverflowAreRejected() {
        Transaction tx = emptyTx();
        tx.addOutput(Coin.valueOf(1_000L), PQKey.createNew());
        tx.setData(new byte[10_000]);
        FeeSchedule hugeRate = new FeeSchedule(1, true, 500_000L, Long.MAX_VALUE,
                100_000, 100_000, 100_000, 100_000, 1_000_000L);
        assertThrows(TransactionFeePolicy.InvalidFeeTransaction.class,
                () -> TransactionFeePolicy.analyze(tx, hugeRate));
    }

    @Test
    void walletEstimatorUsesTheSamePolicy() {
        TestParams params = new TestParams();
        params.setFeeSchedule(FeeSchedule.v1());
        net.bigtai.wallet.Wallet wallet = new net.bigtai.wallet.Wallet(params);
        Transaction tx = emptyTx();
        tx.addOutput(Coin.valueOf(1_000_000L), PQKey.createNew());
        assertEquals(500_000L, wallet.estimateNetworkFee(tx).getValue().longValueExact());
        assertEquals(Coin.FEE_DEFAULT,
                new net.bigtai.wallet.Wallet(new TestParams()).estimateNetworkFee(tx));
    }

    @Test
    void feeRateComparisonUsesIntegerCrossMultiplicationAndTxidTieBreak() {
        Sha256Hash a = Sha256Hash.of(new byte[] { 1 });
        Sha256Hash b = Sha256Hash.of(new byte[] { 2 });
        assertTrue(TransactionFeePolicy.compareFeeRate(
                BigInteger.valueOf(10), 2, a,
                BigInteger.valueOf(9), 2, b) > 0);
        assertTrue(TransactionFeePolicy.compareFeeRate(
                BigInteger.valueOf(10), 3, a,
                BigInteger.valueOf(10), 2, b) < 0);
        int tie = TransactionFeePolicy.compareFeeRate(
                BigInteger.valueOf(5), 5, a, BigInteger.valueOf(5), 5, b);
        assertEquals(a.toString().compareTo(b.toString()) < 0 ? 1 : -1, tie);
    }
}
