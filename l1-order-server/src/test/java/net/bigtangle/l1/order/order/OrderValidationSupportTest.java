package net.bigtangle.l1.order.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import net.bigtangle.core.Block;
import net.bigtangle.core.Coin;
import net.bigtangle.core.OrderOpenInfo;
import net.bigtangle.core.OrderRecord;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.Side;
import net.bigtangle.core.Token;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionInput;
import net.bigtangle.core.TransactionOutPoint;
import net.bigtangle.core.UTXO;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.TestParams;
import net.bigtangle.store.BlockStoreInterface;

class OrderValidationSupportTest {

    private final NetworkParameters params = TestParams.get();

    private OrderRecord record(String offerToken, long offerValue, String targetToken, long targetValue,
            int decimals) {
        return new OrderRecord(Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, offerValue, offerToken, false, false,
                null, targetValue, targetToken, new byte[0], 0L, 0L, Side.BUY.name(), "", targetToken, null,
                decimals);
    }

    @Test
    void versionOneBuyPriceUsesOfferOverTarget() {
        OrderRecord r = record(NetworkParameters.BIGTANGLE_TOKENID_STRING, 1_000_000, "target", 2_000_000, 2);
        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(1);
        new OrderValidationSupport(params, null).versionPrice(r, info);
        assertEquals(50L, r.getPrice());
    }

    @Test
    void versionOneSellPriceUsesTargetOverOffer() {
        OrderRecord r = record("offer", 2_000_000, "target", 1_000_000, 2);
        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(1);
        new OrderValidationSupport(params, null).versionPrice(r, info);
        assertEquals(50L, r.getPrice());
    }

    @Test
    void versionTwoPriceIsLeftAlone() {
        OrderRecord r = record(NetworkParameters.BIGTANGLE_TOKENID_STRING, 20, "target", 10, 2);
        r.setPrice(7L);
        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(2);
        new OrderValidationSupport(params, null).versionPrice(r, info);
        assertEquals(7L, r.getPrice());
    }

    @Test
    @SuppressWarnings("unchecked")
    void connectVersionOneOrderDerivesPriceBeforeInsert() throws Exception {
        Block block = mock(Block.class);
        Transaction tx = mock(Transaction.class);
        TransactionInput input = mock(TransactionInput.class);
        TransactionOutPoint outpoint = mock(TransactionOutPoint.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Sha256Hash blockHash = Sha256Hash.of("order-block".getBytes());

        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(1);
        info.setTargetTokenid("target");
        info.setTargetValue(2_000_000);
        info.setBeneficiaryPubKey(new byte[0]);
        info.setBeneficiaryAddress("");
        info.setOrderBaseToken(NetworkParameters.BIGTANGLE_TOKENID_STRING);
        info.setValidFromTime(1L);
        info.setValidToTime(2L);
        info.setPrice(0L);

        UTXO offered = new UTXO();
        offered.setValue(Coin.valueOf(1_000_000L));
        Token targetToken = new Token("target", "Target");
        targetToken.setDecimals(2);

        when(block.getHash()).thenReturn(blockHash);
        when(block.getTransactions()).thenReturn(List.of(tx));
        when(tx.getData()).thenReturn(info.toByteArray());
        when(tx.getInputs()).thenReturn(List.of(input));
        when(tx.getOutputs()).thenReturn(List.of());
        when(input.getOutpoint()).thenReturn(outpoint);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(offered);
        when(store.getTokenID("target")).thenReturn(List.of(targetToken));

        new OrderValidationSupport(params, store).connectOrder(block);

        ArgumentCaptor<Collection<OrderRecord>> inserted = ArgumentCaptor.forClass(Collection.class);
        verify(store).insertOrder(inserted.capture());
        assertEquals(1, inserted.getValue().size());
        assertEquals(50L, inserted.getValue().iterator().next().getPrice());
    }
}
