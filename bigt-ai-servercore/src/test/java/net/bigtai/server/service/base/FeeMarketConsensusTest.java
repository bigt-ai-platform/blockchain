package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.FeeSchedule;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.store.BlockStoreInterface;

/**
 * Full v1 fee-market consensus path tests: per-transaction fee enforcement
 * (including the producer batch shortcut), extra-output pricing and block
 * resource ceilings. Legacy/flat TestParams stay untouched.
 */
class FeeMarketConsensusTest {

    private static NetworkParameters feeParams() {
        TestParams params = new TestParams();
        params.setFeeSchedule(FeeSchedule.v1());
        return params;
    }

    private static NetworkParameters feeParams(FeeSchedule schedule) {
        TestParams params = new TestParams();
        params.setFeeSchedule(schedule);
        return params;
    }

    private record Funding(Sha256Hash blockHash, Sha256Hash txHash, UTXO utxo) {
    }

    private static Funding funding(NetworkParameters params, String seed, long value) {
        Sha256Hash blockHash = Sha256Hash.of((seed + "-block").getBytes());
        Sha256Hash txHash = Sha256Hash.of((seed + "-tx").getBytes());
        Script script = new Script(new byte[] { 0x51 }); // OP_TRUE
        UTXO utxo = new UTXO(txHash, 0, Coin.valueOf(value),
                false, script, "addr", blockHash, "", null,
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);
        return new Funding(blockHash, txHash, utxo);
    }

    private static Transaction spend(NetworkParameters params, Funding f, long outputValue,
            int outputs) {
        Transaction tx = new Transaction(params);
        tx.addInput(f.blockHash(), f.txHash(), 0, new Script(new byte[] {}));
        for (int i = 0; i < outputs; i++) {
            long value = i == outputs - 1 ? outputValue - (long) (outputs - 1) : 1L;
            tx.addOutput(new TransactionOutput(params, tx, Coin.valueOf(value),
                    new byte[] { 0x51 }));
        }
        return tx;
    }

    private static Block transferBlock(NetworkParameters params, Transaction... txs) throws Exception {
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        b.setHeight(1);
        for (Transaction tx : txs) {
            b.addTransaction(tx);
        }
        b.invalidateTransactionHashes();
        return b;
    }

    private static Throwable callBatch(NetworkParameters params, Block block, Funding... fundings)
            throws Exception {
        return call(params, block, true, fundings);
    }

    private static Throwable call(NetworkParameters params, Block block, boolean batch,
            Funding... fundings) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        for (Funding f : fundings) {
            when(store.getTransactionOutput(eq(f.blockHash()), eq(f.txHash()), eq(0L)))
                    .thenReturn(f.utxo());
        }
        when(store.getBlockEvaluationsByhashs(any())).thenReturn(null);
        ServiceBaseCheck check = new ServiceBaseCheck(null, params, null, null);
        Method m = ServiceBaseCheck.class.getDeclaredMethod("checkFullTransactionalSolidity",
                Block.class, long.class, boolean.class, BlockStoreInterface.class, boolean.class);
        m.setAccessible(true);
        try {
            Object result = m.invoke(check, block, 1L, true, store, batch);
            if (result instanceof net.bigtai.server.data.SolidityState state
                    && state.getState() != net.bigtai.server.data.SolidityState.State.Success) {
                throw new AssertionError("validation failed without exception: " + state);
            }
            return null;
        } catch (InvocationTargetException e) {
            return e.getCause();
        }
    }

    private static Transaction tokenMint(NetworkParameters params, Funding f) {
        Transaction tx = new Transaction(params);
        tx.addInput(f.blockHash(), f.txHash(), 0, new Script(new byte[] {}));
        tx.addOutput(new TransactionOutput(params, tx,
                new Coin(BigInteger.valueOf(1_000L), new byte[] { 1 }),
                new byte[] { 0x51 }));
        return tx;
    }

    @Test
    void paidFeeDoesNotBypassTokenValueConservation() throws Exception {
        NetworkParameters params = feeParams();
        Funding f = funding(params, "mint-batch", 1_000_000_000L);
        Throwable batchCause = callBatch(params, transferBlock(params, tokenMint(params, f)), f);
        assertTrue(batchCause instanceof VerificationException.InvalidTransactionException,
                String.valueOf(batchCause));
        assertTrue(batchCause.getMessage().contains("input and output values"),
                batchCause.getMessage());

        Funding fullFunding = funding(params, "mint-full", 1_000_000_000L);
        Throwable fullCause = callFull(params, transferBlock(params, tokenMint(params, fullFunding)),
                fullFunding);
        assertTrue(fullCause instanceof VerificationException.InvalidTransactionException,
                String.valueOf(fullCause));
        assertTrue(fullCause.getMessage().contains("input and output values"),
                fullCause.getMessage());
    }

    @Test
    void exemptProtocolMessageStillCannotMintUnbackedValue() throws Exception {
        NetworkParameters params = feeParams();
        Funding f = funding(params, "mint-exempt", 1_000_000_000L);
        Transaction tx = tokenMint(params, f);
        tx.setDataClassName(net.bigtai.server.fee.FeeExemption.STAKE);
        tx.setData(new byte[] { 1, 2, 3 });
        Block block = transferBlock(params, tx);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Throwable cause = callFull(params, block, f);
        assertTrue(cause instanceof VerificationException.InvalidTransactionException,
                String.valueOf(cause));
        assertTrue(cause.getMessage().contains("input and output values"),
                cause.getMessage());
    }

    @Test
    void batchShortcutAcceptsExactBaseFeeAndRejectsUnderpayment() throws Exception {
        NetworkParameters params = feeParams();
        // 1,000,000 input - 500,000 output = 500,000 BIG fee = 0.5 BIG base.
        Funding okFunding = funding(params, "ok", 1_000_000L);
        Transaction ok = spend(params, okFunding, 500_000L, 1);
        assertEquals(null, callBatch(params, transferBlock(params, ok), okFunding),
                "exact base fee must pass the batch consensus path");

        Funding lowFunding = funding(params, "low", 1_000_000L);
        Transaction low = spend(params, lowFunding, 500_001L, 1);
        Throwable cause = callBatch(params, transferBlock(params, low), lowFunding);
        assertTrue(cause instanceof VerificationException.NoFeeException,
                String.valueOf(cause));
        assertTrue(cause.getMessage().contains("required fee 500000"), cause.getMessage());
    }

    @Test
    void everyTransactionInBatchMustPayItsOwnFee() throws Exception {
        NetworkParameters params = feeParams();
        Funding paidFunding = funding(params, "paid", 1_000_000L);
        Transaction paid = spend(params, paidFunding, 500_000L, 1);
        Funding freeFunding = funding(params, "free", 1_000_000L);
        Transaction free = spend(params, freeFunding, 1_000_000L, 1);

        Throwable cause = callBatch(params, transferBlock(params, paid, free),
                paidFunding, freeFunding);
        assertTrue(cause instanceof VerificationException.NoFeeException,
                String.valueOf(cause));
        assertTrue(cause.getMessage().contains("required fee 500000"), cause.getMessage());
    }

    @Test
    void extraOutputsArePricedIndividuallyAboveTheBaseFee() throws Exception {
        NetworkParameters params = feeParams();
        // 10 outputs -> extraOutputWeight = 9 * 64 = 576 -> extra fee = 5760.
        BigInteger required = BigInteger.valueOf(500_000L)
                .add(net.bigtai.core.TransactionFeePolicy.weightFee(576L, 10_000L));
        assertEquals(505_760L, required.longValueExact());

        Funding okFunding = funding(params, "multi-ok", 2_000_000L);
        Transaction ok = spend(params, okFunding,
                2_000_000L - required.longValueExact(), 10);
        assertEquals(null, callBatch(params, transferBlock(params, ok), okFunding));

        long oneUnitShort = required.longValueExact() - 1L;
        Funding lowFunding = funding(params, "multi-low", 2_000_000L);
        Transaction low = spend(params, lowFunding, 2_000_000L - oneUnitShort, 10);
        Throwable cause = callBatch(params, transferBlock(params, low), lowFunding);
        assertTrue(cause instanceof VerificationException.NoFeeException,
                String.valueOf(cause));
        assertTrue(cause.getLocalizedMessage().contains("required fee 505760")
                || cause.getMessage().contains("required fee 505760"), cause.getMessage());
    }

    @Test
    void persistentPayloadAndPerTxCeilingsAreRejected() throws Exception {
        NetworkParameters params = feeParams();
        Funding f = funding(params, "data", 10_000_000L);
        Transaction tx = spend(params, f, 1_000_000L, 1);
        tx.setDataClassName("UserSettingDataInfo");
        tx.setData(new byte[FeeSchedule.V1_MAX_TX_PERSISTENT_BYTES + 1]);
        Throwable cause = callBatch(params, transferBlock(params, tx), f);
        assertTrue(cause instanceof VerificationException.InvalidTransactionException,
                String.valueOf(cause));
        assertTrue(cause.getMessage().contains("maxTxPersistentBytes"), cause.getMessage());
    }

    @Test
    void blockPersistentByteCeilingIsEnforced() throws Exception {
        NetworkParameters params = feeParams();
        java.util.List<Funding> fundings = new java.util.ArrayList<>();
        Transaction[] txs = new Transaction[11];
        for (int i = 0; i < txs.length; i++) {
            Funding f = funding(params, "p" + i, 10_000_000L);
            fundings.add(f);
            txs[i] = spend(params, f, 1_000_000L, 1);
            txs[i].setDataClassName("UserSettingDataInfo");
            // 11 * 200 KiB = 2.2 MiB > 2 MiB block persistent cap.
            txs[i].setData(new byte[200 * 1024]);
        }
        Throwable cause = callBatch(params, transferBlock(params, txs),
                fundings.toArray(new Funding[0]));
        assertTrue(cause instanceof VerificationException.InvalidTransactionException,
                String.valueOf(cause));
        assertTrue(cause.getMessage().contains("maxBlockPersistentBytes"), cause.getMessage());
    }

    @Test
    void blockWeightCeilingIsEnforcedFromTheSchedule() throws Exception {
        FeeSchedule tight = new FeeSchedule(1, true, 500_000L, 10_000L,
                10_000, 2_000, 10_000, 2_000, 100L);
        NetworkParameters params = feeParams(tight);
        Funding f = funding(params, "weight", 1_000_000L);
        Transaction tx = spend(params, f, 500_000L, 1);
        Throwable cause = callBatch(params, transferBlock(params, tx), f);
        assertTrue(cause instanceof VerificationException.InvalidTransactionException,
                String.valueOf(cause));
        assertTrue(cause.getMessage().contains("maxBlockWeight"), cause.getMessage());
    }

    private static Throwable callFull(NetworkParameters params, Block block, Funding... fundings)
            throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        for (Funding f : fundings) {
            when(store.getTransactionOutput(eq(f.blockHash()), eq(f.txHash()), eq(0L)))
                    .thenReturn(f.utxo());
        }
        when(store.getTransactionOutputs(anyList())).thenAnswer(inv -> {
            java.util.Map<net.bigtai.core.TransactionOutPoint, UTXO> out = new java.util.HashMap<>();
            java.util.List<net.bigtai.core.TransactionOutPoint> ops = inv.getArgument(0);
            for (net.bigtai.core.TransactionOutPoint op : ops) {
                for (Funding f : fundings) {
                    if (f.blockHash().equals(op.getBlockHash()) && f.txHash().equals(op.getTxHash())
                            && op.getIndex() == 0L) {
                        out.put(op, f.utxo());
                    }
                }
            }
            return out;
        });
        when(store.get(any())).thenReturn(null);
        when(store.getBlockEvaluationsByhashs(any())).thenReturn(null);
        ServiceBaseCheck check = new ServiceBaseCheck(null, params, null, null);
        Method m = ServiceBaseCheck.class.getDeclaredMethod("checkFullTransactionalSolidity",
                Block.class, long.class, boolean.class, BlockStoreInterface.class);
        m.setAccessible(true);
        try {
            Object result = m.invoke(check, block, 1L, true, store);
            if (result instanceof net.bigtai.server.data.SolidityState state
                    && state.getState() != net.bigtai.server.data.SolidityState.State.Success) {
                throw new AssertionError("validation failed without exception: " + state);
            }
            return null;
        } catch (InvocationTargetException e) {
            return e.getCause();
        }
    }

    @Test
    void fullValidatorPathEnforcesPerTransactionFee() throws Exception {
        NetworkParameters params = feeParams();
        Funding f = funding(params, "full", 1_000_000L);
        Transaction under = spend(params, f, 500_001L, 1);
        Throwable cause = callFull(params, transferBlock(params, under), f);
        assertTrue(cause instanceof VerificationException.NoFeeException,
                String.valueOf(cause));
        assertTrue(cause.getMessage().contains("required fee 500000"), cause.getMessage());

        Funding okF = funding(params, "full-ok", 1_000_000L);
        Transaction ok = spend(params, okF, 500_000L, 1);
        assertEquals(null, callFull(params, transferBlock(params, ok), okF));
    }

    @Test
    void legacyFlatChainStillUsesOldGate() throws Exception {
        NetworkParameters params = new TestParams(); // schedule disabled
        Funding f = funding(params, "legacy", 1_000_000L);
        Transaction tx = spend(params, f, 999_000L, 1); // pays 1000 flat
        assertEquals(null, callBatch(params, transferBlock(params, tx), f));
    }
}
