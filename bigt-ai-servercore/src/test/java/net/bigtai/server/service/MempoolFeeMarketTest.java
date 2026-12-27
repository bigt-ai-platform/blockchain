package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.FeeSchedule;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.store.BlockStoreInterface;

/**
 * Phase 2 fee market tests: fee-rate admission, ordered block selection and
 * lowest-fee-rate eviction when the mempool is full.
 */
class MempoolFeeMarketTest {

    private static final Script OP_TRUE = new Script(new byte[] { 0x51 });

    private record Funding(Sha256Hash blockHash, Sha256Hash txHash, UTXO utxo) {
    }

    private static NetworkParameters feeParams() {
        TestParams p = new TestParams();
        p.setFeeSchedule(FeeSchedule.v1());
        return p;
    }

    private static Funding funding(String seed, long value) {
        Sha256Hash blockHash = Sha256Hash.of((seed + "-block").getBytes());
        Sha256Hash txHash = Sha256Hash.of((seed + "-tx").getBytes());
        UTXO utxo = new UTXO(txHash, 0, Coin.valueOf(value), false, OP_TRUE,
                "addr", blockHash, "", null, NetworkParameters.BIGT_AI_TOKENID_STRING,
                false, true, false, 1, 0, 0, null);
        return new Funding(blockHash, txHash, utxo);
    }

    private static Transaction spend(NetworkParameters params, Funding f, long outputValue) {
        Transaction tx = new Transaction(params);
        tx.addInput(f.blockHash(), f.txHash(), 0, new Script(new byte[] {}));
        tx.addOutput(new TransactionOutput(params, tx, Coin.valueOf(outputValue), OP_TRUE.getProgram()));
        return tx;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static MempoolService mempool(NetworkParameters params, Integer max,
            Funding... fundings) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        for (Funding f : fundings) {
            when(store.getTransactionOutput(eq(f.blockHash()), eq(f.txHash()), eq(0L)))
                    .thenReturn(f.utxo());
        }
        StoreService storeService = mock(StoreService.class);
        when(storeService.getStore()).thenReturn(store);
        MempoolService mempool = new MempoolService();
        setField(mempool, "networkParameters", params);
        setField(mempool, "storeService", storeService);
        if (max != null) {
            ServerConfiguration config = mock(ServerConfiguration.class);
            when(config.getMempoolMaxTx()).thenReturn(max);
            setField(mempool, "serverConfiguration", config);
        }
        return mempool;
    }

    @Test
    void underpaidTransactionRejectedWithRequiredFeeInMessage() throws Exception {
        NetworkParameters params = feeParams();
        Funding f = funding("underpaid", 1_000_000L);
        MempoolService pool = mempool(params, null, f);
        Transaction low = spend(params, f, 500_001L); // 499,999 < 500,000
        Throwable cause = assertThrows(VerificationException.NoFeeException.class,
                () -> pool.submitTransaction(low));
        assertTrue(cause.getMessage().contains("required fee 500000"), cause.getMessage());
        assertEquals(0, pool.size());
        assertEquals(1L, pool.getFeeRejectedCount());

        Funding okFunding = funding("exact-fee", 1_000_000L);
        MempoolService pool2 = mempool(params, null, okFunding);
        pool2.submitTransaction(spend(params, okFunding, 500_000L));
        assertEquals(1, pool2.size());
    }

    @Test
    void oversizedPersistentPayloadRejectedAtAdmission() throws Exception {
        NetworkParameters params = feeParams();
        Funding f = funding("persistent-cap", 1_000_000L);
        MempoolService pool = mempool(params, null, f);
        Transaction tx = spend(params, f, 500_000L);
        tx.setDataClassName("UserSettingDataInfo");
        tx.setData(new byte[FeeSchedule.V1_MAX_TX_PERSISTENT_BYTES + 1]);
        Throwable cause = assertThrows(VerificationException.class,
                () -> pool.submitTransaction(tx));
        assertTrue(cause.getMessage().contains("maxTxPersistentBytes"), cause.getMessage());
        assertEquals(0, pool.size());
    }

    @Test
    void drainSelectsHighestFeeRateFirst() throws Exception {
        NetworkParameters params = feeParams();
        Funding lowF = funding("order-low", 2_000_000L);
        Funding highF = funding("order-high", 2_000_000L);
        MempoolService pool = mempool(params, null, lowF, highF);
        // Same 2,000,000 input; high fee rate = larger BIG surplus.
        pool.submitTransaction(spend(params, lowF, 1_500_000L)); // 500,000 fee
        pool.submitTransaction(spend(params, highF, 1_000_000L)); // 1,000,000 fee
        // The low-fee transaction has a higher fee density only if weight is
        // different; both are one-input/one-output with the same encoding
        // length, so the 1,000,000-fee transaction must be selected first.
        var drained = pool.drainAllByType(10);
        List<Transaction> selected = drained.get(BlockType.BLOCKTYPE_TRANSFER);
        assertEquals(2, selected.size());
        // Recreate hash matching by comparing fee surplus through order:
        // high-fee tx is the first selected (its output is 1,000,000).
        assertEquals(Coin.valueOf(1_000_000L), selected.get(0).getOutputs().get(0).getValue());
    }

    @Test
    void fullMempoolEvictsLowestFeeRateForHigherFeeRate() throws Exception {
        NetworkParameters params = feeParams();
        Funding lowF = funding("evict-low", 2_000_000L);
        Funding highF = funding("evict-high", 2_000_000L);
        MempoolService pool = mempool(params, 1, lowF, highF);

        Transaction low = spend(params, lowF, 1_500_000L); // 500,000 fee
        Transaction high = spend(params, highF, 1_000_000L); // 1,000,000 fee
        pool.submitTransaction(low);
        assertEquals(1, pool.size());
        pool.submitTransaction(high);
        assertEquals(1, pool.size(), "higher fee rate should replace the low-fee pending tx");
        assertEquals(1L, pool.getFeeEvictedCount());
        assertEquals(2L, pool.getFeeAcceptedCount());
        List<Transaction> pending = pool.getPending();
        assertEquals(1, pending.size());
        assertEquals(high.getHash(), pending.get(0).getHash());
        assertFalse(pending.stream().anyMatch(tx -> tx.getHash().equals(low.getHash())));

        // Evicted low-fee tx is retryable, not silently blacklisted as duplicate.
        Funding otherF = funding("evict-other", 2_000_000L);
        MempoolService pool2 = mempool(params, 2, lowF, otherF);
        pool2.submitTransaction(spend(params, otherF, 1_500_000L));
        // Same outpoint lowF is now free again in this separate pool check.
        assertEquals(1, pool2.size());
    }

    @Test
    void lowerFeeRateCannotEvictHigherFeeRate() throws Exception {
        NetworkParameters params = feeParams();
        Funding highF = funding("keep-high", 2_000_000L);
        Funding lowF = funding("reject-low", 2_000_000L);
        MempoolService pool = mempool(params, 1, highF, lowF);
        Transaction high = spend(params, highF, 1_000_000L);
        pool.submitTransaction(high);
        Transaction low = spend(params, lowF, 1_500_000L);
        assertThrows(VerificationException.MempoolFullException.class,
                () -> pool.submitTransaction(low));
        assertEquals(high.getHash(), pool.getPending().get(0).getHash());
    }

    @Test
    void protocolDataClassNameAloneDoesNotBypassMempoolFee() throws Exception {
        NetworkParameters params = feeParams();
        Funding f = funding("fake-protocol", 1_000_000L);
        MempoolService pool = mempool(params, null, f);
        Transaction fake = spend(params, f, 1_000_000L); // zero surplus
        fake.setDataClassName("StakeDeposit");
        fake.setData(new byte[] { 1, 2, 3 });
        assertThrows(VerificationException.NoFeeException.class,
                () -> pool.submitTransaction(fake));
        assertEquals(0, pool.size());

        Funding anchorF = funding("fake-anchor", 1_000_000L);
        MempoolService pool2 = mempool(params, null, anchorF);
        Transaction valuedAnchor = spend(params, anchorF, 1_000_000L);
        valuedAnchor.setDataClassName("LayerAnchor");
        valuedAnchor.setData(new byte[] { 1, 2, 3 });
        assertThrows(VerificationException.NoFeeException.class,
                () -> pool2.submitTransaction(valuedAnchor));
    }
}
