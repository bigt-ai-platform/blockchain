package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.wallet.FreeStandingTransactionOutput;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-21 review item 4 (ORDER chain): an ORDER_OPEN burns
 * {@code offerValue + fee}; the reward pool counted the whole burn as fee and
 * minted the escrow to validators. A validator could self-fund by opening and
 * cancelling its own orders.
 */
class OrderEscrowFeeSurplusTest {

    @Test
    void aBigOfferIsEscrowNotFeeRevenue() throws Exception {
        NetworkParameters params = new TestParams() {
            @Override
            public boolean orderSettlementChain() {
                return true;
            }

            @Override
            public boolean isHardeningActive(long chainlength) {
                return true;
            }
        };
        BigInteger offer = BigInteger.valueOf(1_000_000);
        BigInteger fee = BigInteger.valueOf(1_000);
        BigInteger burned = offer.add(fee);

        UTXO funding = new UTXO();
        funding.setValue(new Coin(burned, NetworkParameters.BIGT_AI_TOKENID));
        funding.setBlockHash(Sha256Hash.of("funding-block".getBytes()));
        funding.setHash(Sha256Hash.of("funding-tx".getBytes()));
        funding.setIndex(0);
        funding.setScript(new net.bigtai.script.Script(new byte[] { 0x51 }));

        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(3);
        info.setOfferTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setOfferValue(offer);
        info.setTargetValue(BigInteger.ONE);
        info.setPrice(BigInteger.ONE);
        info.setTargetTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setOrderBaseToken(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setBeneficiaryPubKey(new byte[] { 1, 2, 3 });
        info.setBeneficiaryAddress("addr");
        info.setValidFromTime(0L);
        info.setValidToTime(1L);

        Transaction tx = new Transaction(params);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        tx.addInput(funding.getBlockHash(), new FreeStandingTransactionOutput(params, funding));
        tx.getInputs().get(0).getOutpoint().connectedOutput =
                new FreeStandingTransactionOutput(params, funding);

        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);

        OrderOpenInfo reparsed = new OrderOpenInfo().parseChecked(tx.getData());
        assertEquals(0, reparsed.getOfferValue().compareTo(offer), "precondition: the payload parses");
        assertEquals(NetworkParameters.BIGT_AI_TOKENID_STRING, reparsed.getOfferTokenid());
        org.junit.jupiter.api.Assertions.assertTrue(params.orderSettlementChain());
        org.junit.jupiter.api.Assertions.assertTrue(params.isHardeningActive(0));

        BigInteger surplus = SlotService.computeFeeSurplus(block, mock(BlockStoreInterface.class), params);
        assertEquals(0, surplus.compareTo(fee),
                "only the attached fee is revenue; the offer is escrow. got " + surplus);
    }

    @Test
    void aVersionOneBigOrderIsEscrowNotFeeRevenue() throws Exception {
        NetworkParameters params = new TestParams() {
            @Override
            public boolean orderSettlementChain() {
                return true;
            }

            @Override
            public boolean isHardeningActive(long chainlength) {
                return true;
            }
        };
        BigInteger fee = BigInteger.valueOf(1_000);
        BigInteger burned = BigInteger.valueOf(1_001_000);

        net.bigtai.core.OrderOpenInfo info = new net.bigtai.core.OrderOpenInfo();
        info.setVersion(1); // no offer fields in the payload
        info.setTargetValue(BigInteger.ONE);
        info.setTargetTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setOrderBaseToken(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setBeneficiaryPubKey(new byte[] { 1, 2, 3 });
        info.setBeneficiaryAddress("addr");
        info.setValidFromTime(0L);
        info.setValidToTime(1L);

        UTXO funding = new UTXO();
        funding.setValue(new Coin(burned, NetworkParameters.BIGT_AI_TOKENID));
        funding.setBlockHash(Sha256Hash.of("v1-block".getBytes()));
        funding.setHash(Sha256Hash.of("v1-tx".getBytes()));
        funding.setIndex(0);
        funding.setScript(new net.bigtai.script.Script(new byte[] { 0x51 }));

        Transaction tx = new Transaction(params);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        tx.addInput(funding.getBlockHash(), new FreeStandingTransactionOutput(params, funding));
        tx.getInputs().get(0).getOutpoint().connectedOutput =
                new FreeStandingTransactionOutput(params, funding);

        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);

        BigInteger surplus = SlotService.computeFeeSurplus(block, mock(BlockStoreInterface.class), params);
        assertEquals(0, surplus.compareTo(fee),
                "a v1 BIG order's escrow is burn-fee; only the fee is revenue. got " + surplus);
    }
}
