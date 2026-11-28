package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.store.BlockStoreInterface;

/**
 * Fee accounting must not count an order deposit or a prediction-market
 * collateral offer as fee revenue, and the change must stay out of L0.
 */
class BlockFeeAccountingTest {

    private static final String BIG = NetworkParameters.BIGT_AI_TOKENID_STRING;
    private static final String OTHER = "aa0c";

    private static final class OrderParams extends TestParams {
        OrderParams() {
            setHardeningChainlength(0L);
        }

        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    }

    /** L1 order chain before the prediction fee-split activation. */
    private static final class PreActivationOrderParams extends TestParams {
        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    }

    private static Transaction contractEvent(String offerToken, BigInteger offerValue) throws Exception {
        Transaction tx = new Transaction(TestParams.get());
        tx.setData(new ContractEventInfo("contract", offerValue, offerToken, "addr", null, null,
                "{\"action\":\"split\"}").toByteArray());
        tx.setDataClassName("ContractEventInfo");
        return tx;
    }

    private static Transaction orderOpen() throws Exception {
        Transaction tx = new Transaction(TestParams.get());
        tx.setData(new OrderOpenInfo(BigInteger.TEN, OTHER, new byte[] { 1 }, 1L, 0L, Side.BUY, "addr", BIG,
                BigInteger.ONE, BigInteger.TEN, BIG).toByteArray());
        tx.setDataClassName("OrderOpen");
        return tx;
    }

    private static BigInteger feeOf(NetworkParameters params, Transaction action) throws Exception {
        Sha256Hash fundingBlock = Sha256Hash.of("funding-block".getBytes());
        Sha256Hash fundingTx = Sha256Hash.of("funding-tx".getBytes());
        action.addInput(fundingBlock, fundingTx, 0, new Script(new byte[] {}));
        // 10 escrow/collateral plus FEE_DEFAULT, with 1 BIG change.
        BigInteger netBurn = BigInteger.TEN.add(Coin.FEE_DEFAULT.getValue());
        action.addOutput(new Coin(BigInteger.ONE, Utils.HEX.decode(BIG)), new Script(new byte[] {}));

        UTXO funding = new UTXO(fundingTx, 0, new Coin(netBurn.add(BigInteger.ONE), Utils.HEX.decode(BIG)), false,
                new Script(new byte[] {}), "addr", fundingBlock, "", null, BIG, false, true, false, 1, 0, 0, null);

        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(action);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutputs(any(), any(), anyList())).thenReturn(Map.of(0L, funding));
        when(store.getPosState(eq("fee"), anyString())).thenReturn(null);

        BlockSaveService service = new BlockSaveService();
        service.networkParameters = params;
        service.accumulateBlockFees(block, store);

        ArgumentCaptor<byte[]> value = ArgumentCaptor.forClass(byte[].class);
        verify(store).savePosState(eq("fee"), anyString(), value.capture());
        return new BigInteger(value.getValue());
    }

    @Test
    void bigContractOfferIsCollateralNotFee() throws Exception {
        assertEquals(Coin.FEE_DEFAULT.getValue(), feeOf(new OrderParams(), contractEvent(BIG, BigInteger.TEN)),
                "the BIG declared offer is contract collateral; only the attached fee is revenue");
    }

    @Test
    void preActivationContractOfferKeepsTheHistoricalFeeResult() throws Exception {
        assertEquals(BigInteger.TEN.add(Coin.FEE_DEFAULT.getValue()), feeOf(new PreActivationOrderParams(),
                contractEvent(BIG, BigInteger.TEN)),
                "below activation the executor credits the whole net burn as collateral, so fee accounting must not subtract it");
    }

    @Test
    void bigOrderOfferIsEscrowNotFee() throws Exception {
        assertEquals(Coin.FEE_DEFAULT.getValue(), feeOf(new OrderParams(), orderOpen()),
                "a funded order escrows its BIG offer for the matcher; only the fee is revenue");
    }

    @Test
    void preActivationOrderOfferKeepsTheHistoricalFeeResult() throws Exception {
        assertEquals(BigInteger.TEN.add(Coin.FEE_DEFAULT.getValue()),
                feeOf(new PreActivationOrderParams(), orderOpen()),
                "below activation the order escrow split is not active, so the historical whole-burn fee is kept");
    }

    @Test
    void outcomeDenominatedOfferLeavesTheWholeBigBurnAsFee() throws Exception {
        assertEquals(BigInteger.TEN.add(Coin.FEE_DEFAULT.getValue()), feeOf(new OrderParams(), contractEvent(OTHER, BigInteger.TEN)),
                "without a BIG offer declaration the BIG net burn is entirely fee revenue");
    }

    @Test
    void l0KeepsItsHistoricalFeeAccounting() throws Exception {
        assertEquals(BigInteger.TEN.add(Coin.FEE_DEFAULT.getValue()), feeOf(new TestParams(), contractEvent(BIG, BigInteger.TEN)),
                "L0 has no order escrow and its fee accounting must not change");
    }
}
