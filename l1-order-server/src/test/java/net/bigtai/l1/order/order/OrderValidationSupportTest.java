package net.bigtai.l1.order.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import net.bigtai.core.Block;
import net.bigtai.core.Coin;
import net.bigtai.core.BlockType;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.OrderRecordDerivation;
import net.bigtai.l1.order.store.OrderBlockStore;
import net.bigtai.store.BlockStoreInterface;

class OrderValidationSupportTest {

    private final NetworkParameters params = TestParams.get();

    private static final Sha256Hash TOKEN_ISSUANCE_BLOCK =
            Sha256Hash.of("token-issuance-block".getBytes());

    /** Branch beacon whose reward ancestry confirms TOKEN_ISSUANCE_BLOCK. */
    private Block branchAnchorBeacon() {
        Block genesis = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
        Block beacon = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        RewardInfo reward = new RewardInfo(genesis.getHash(),
                new java.util.HashSet<>(java.util.Set.of(TOKEN_ISSUANCE_BLOCK)), 10L);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("RewardInfo");
        tx.setData(reward.toByteArray());
        beacon.addTransaction(tx);
        return beacon;
    }

    private Sha256Hash stubBranchAnchor(BlockStoreInterface store) throws Exception {
        Block anchor = branchAnchorBeacon();
        when(store.get(anchor.getHash())).thenReturn(anchor);
        String summary = "B|1\nA|" + TOKEN_ISSUANCE_BLOCK + "\n";
        when(store.getPosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(anchor.getHash().getBytes())))
                .thenReturn(ReferenceVerdicts.frameSummary(summary));
        return anchor.getHash();
    }

    private Token branchToken(String tokenid, int decimals) {
        Token token = new Token(tokenid, tokenid);
        token.setDecimals(decimals);
        token.setBlockHash(TOKEN_ISSUANCE_BLOCK);
        return token;
    }

    private OrderRecord record(String offerToken, long offerValue, String targetToken, long targetValue,
            int decimals) {
        return new OrderRecord(Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, java.math.BigInteger.valueOf(offerValue),
                offerToken, false, false, null, java.math.BigInteger.valueOf(targetValue), targetToken, new byte[0],
                0L, 0L, Side.BUY.name(), "", targetToken, null, decimals);
    }

    @Test
    void orderActionBlocksMustContainExactlyOneTransaction() {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(new Transaction(params));
        block.addTransaction(new Transaction(params));
        TestParams hardened = TestParams.get();
        hardened.setHardeningChainlength(0L);
        OrderValidationSupport hardenedSupport = new OrderValidationSupport(hardened,
                mock(BlockStoreInterface.class));
        assertThrows(net.bigtai.exception.VerificationException.InvalidTransactionDataException.class,
                () -> hardenedSupport.checkFormalOrderOpen(block, 10, true),
                "a multi-transaction ORDER_OPEN would connect only tx zero");
        assertThrows(net.bigtai.exception.VerificationException.InvalidTransactionDataException.class,
                () -> hardenedSupport.checkFormalOrderCancel(block, 10, true),
                "a multi-transaction ORDER_CANCEL must be rejected on receipt");
    }

    @Test
    void legacyVersionOneBigEscrowUsesBurnMinusFeeAtValidationAndConnection() throws Exception {
        PQKey key = PQKey.createNew();
        java.math.BigInteger escrow = java.math.BigInteger.valueOf(1_000_000);
        java.math.BigInteger burn = escrow.add(
                java.math.BigInteger.valueOf(params.getDefaultFee()));
        assertEquals(escrow, OrderValidationSupport.legacyVersionOneEscrow(
                new Coin(burn, Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)),
                params.getDefaultFee()),
                "the attached BIG fee is not escrow");

        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(1);
        info.setTargetTokenid("target");
        info.setTargetValue(java.math.BigInteger.valueOf(2_000_000));
        info.setBeneficiaryPubKey(key.getPubKey());
        info.setBeneficiaryAddress(key.toAddressString(params));
        info.setOrderBaseToken(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setValidFromTime(1L);
        info.setValidToTime(2L);

        Transaction tx = new Transaction(params);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.of("legacy-big-funding".getBytes()), 0,
                new net.bigtai.script.Script(new byte[] {}));
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);

        UTXO funding = new UTXO(Sha256Hash.of("legacy-big-funding".getBytes()), 0,
                new Coin(burn, Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)), false,
                new net.bigtai.script.Script(new byte[] {}), "", Sha256Hash.ZERO_HASH, "", null,
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(funding);
        Token target = branchToken("target", 2);
        when(store.getTokenID("target")).thenReturn(List.of(target));
        Sha256Hash anchor = stubBranchAnchor(store);

        OrderValidationSupport support = new OrderValidationSupport(params, store);
        assertEquals(SolidityState.State.Success, support.checkFullOrderOpen(block, 10, true).getState(),
                "a v1 BIG order funds fee + escrow from one burn");

        support.connectOrder(block, anchor);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<OrderRecord>> inserted = ArgumentCaptor.forClass(Collection.class);
        verify(store).insertOrder(inserted.capture());
        assertEquals(escrow, inserted.getValue().iterator().next().getOfferValue(),
                "connection records the same legacy escrow validation accepted");
    }

    @Test
    void versionOneBuyPriceUsesOfferOverTarget() {
        OrderRecord r = record(NetworkParameters.BIGT_AI_TOKENID_STRING, 1_000_000, "target", 2_000_000, 2);
        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(1);
        new OrderValidationSupport(params, null).versionPrice(r, info);
        assertEquals(java.math.BigInteger.valueOf(50), r.getPrice());
    }

    @Test
    void connectRepairsExistingStaleOrderRowInsteadOfKeepingOldDerivedFields() throws Exception {
        PQKey key = PQKey.createNew();
        java.math.BigInteger escrow = java.math.BigInteger.valueOf(1_000_000);
        java.math.BigInteger burn = escrow.add(
                java.math.BigInteger.valueOf(params.getDefaultFee()));
        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(1);
        info.setTargetTokenid("target");
        info.setTargetValue(java.math.BigInteger.valueOf(2_000_000));
        info.setBeneficiaryPubKey(key.getPubKey());
        info.setBeneficiaryAddress(key.toAddressString(params));
        info.setOrderBaseToken(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setValidFromTime(1L);
        info.setValidToTime(2L);

        Transaction tx = new Transaction(params);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.of("stale-funding".getBytes()), 0,
                new net.bigtai.script.Script(new byte[] {}));
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);

        UTXO funding = new UTXO(Sha256Hash.of("stale-funding".getBytes()), 0,
                new Coin(burn, Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)), false,
                new net.bigtai.script.Script(new byte[] {}), "", Sha256Hash.ZERO_HASH, "", null,
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);
        OrderBlockStore store = mock(OrderBlockStore.class);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(funding);
        Token target = branchToken("target", 2);
        when(store.getTokenID("target")).thenReturn(List.of(target));
        Sha256Hash anchor = stubBranchAnchor(store);
        OrderRecord stale = new OrderRecord(block.getHash(), Sha256Hash.ZERO_HASH,
                java.math.BigInteger.ONE, "bogus", false, false, null, java.math.BigInteger.ONE,
                "bogus", new byte[] { 9 }, 1L, 1L, Side.SELL.name(), "wrong", "bogus",
                java.math.BigInteger.ZERO, 99);
        when(store.getOrder(block.getHash(), Sha256Hash.ZERO_HASH)).thenReturn(stale);

        new OrderValidationSupport(params, store).connectOrder(block, anchor);

        ArgumentCaptor<OrderRecord> repaired = ArgumentCaptor.forClass(OrderRecord.class);
        verify(store).updateOrderDerivedFields(repaired.capture());
        verify(store, never()).insertOrder(any());
        OrderRecord expected = OrderRecordDerivation.derive(block, params, store, false, anchor);
        assertTrue(OrderRecordDerivation.sameDerivedFields(expected, repaired.getValue()),
                "an existing stale row must be repaired to the deterministic derivation");
        assertEquals(escrow, repaired.getValue().getOfferValue());
        assertEquals(2, repaired.getValue().getTokenDecimals());
    }

    @Test
    void versionOneSellPriceUsesTargetOverOffer() {
        OrderRecord r = record("offer", 2_000_000, "target", 1_000_000, 2);
        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(1);
        new OrderValidationSupport(params, null).versionPrice(r, info);
        assertEquals(java.math.BigInteger.valueOf(50), r.getPrice());
    }

    @Test
    void escrowMustCoverQuantityAtTheLimitPrice() {
        java.math.BigInteger price = java.math.BigInteger.TEN.pow(20);
        java.math.BigInteger quantity = java.math.BigInteger.TEN.pow(20);
        java.math.BigInteger escrow = java.math.BigInteger.TEN.pow(34);
        assertEquals(escrow, net.bigtai.core.OrderMath.matchedValue(price, quantity, 6));
        assertTrue(OrderValidationSupport.coversLimitPrice(escrow, quantity, price, 6));
        assertFalse(OrderValidationSupport.coversLimitPrice(escrow.subtract(java.math.BigInteger.ONE),
                quantity, price, 6));
        // Same truncating rounding as settlement: 7 * 3 / 10 = 2.
        assertTrue(OrderValidationSupport.coversLimitPrice(java.math.BigInteger.valueOf(2),
                java.math.BigInteger.valueOf(7), java.math.BigInteger.valueOf(3), 1));
        assertFalse(OrderValidationSupport.coversLimitPrice(java.math.BigInteger.ONE,
                java.math.BigInteger.valueOf(7), java.math.BigInteger.valueOf(3), 1));
    }

    @Test
    void sellTargetMayNotExceedTheLimitProceeds() {
        // price 15 / scale 1: two units yield floor(30/10) = 3.
        assertTrue(OrderValidationSupport.sellTargetWithinLimit(java.math.BigInteger.valueOf(3),
                java.math.BigInteger.TWO, java.math.BigInteger.valueOf(15), 1));
        assertTrue(OrderValidationSupport.sellTargetWithinLimit(java.math.BigInteger.TWO,
                java.math.BigInteger.TWO, java.math.BigInteger.valueOf(15), 1),
                "asking for less than the limit yields is allowed (informational)");
        assertFalse(OrderValidationSupport.sellTargetWithinLimit(java.math.BigInteger.valueOf(4),
                java.math.BigInteger.TWO, java.math.BigInteger.valueOf(15), 1),
                "asking for more than the limit can yield is inconsistent");
    }

    @Test
    void versionTwoPriceIsLeftAlone() {
        OrderRecord r = record(NetworkParameters.BIGT_AI_TOKENID_STRING, 20, "target", 10, 2);
        r.setPrice(java.math.BigInteger.valueOf(7));
        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(2);
        new OrderValidationSupport(params, null).versionPrice(r, info);
        assertEquals(java.math.BigInteger.valueOf(7), r.getPrice());
    }

    @Test
    void orderCancelAcceptsCommittedAuthorizationAndKeepsLegacyReplay() throws Exception {
        PQKey key = PQKey.createNew();
        Sha256Hash target = Sha256Hash.of("cancel-target".getBytes());
        OrderRecord order = mock(OrderRecord.class);
        when(order.getBeneficiaryPubKey()).thenReturn(key.getPubKey());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getOrder(target, Sha256Hash.ZERO_HASH)).thenReturn(order);

        var authorization = key.sign(OrderCancelInfo.authorizationHash(target));
        Transaction committed = new Transaction(params);
        committed.setDataClassName("OrderCancelInfo");
        committed.setData(new OrderCancelInfo(target, key.getPubKey(), authorization.serialize()).toByteArray());
        committed.setDataSignature(key.sign(committed.getHash()).serialize());
        Block committedBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        committedBlock.addTransaction(committed);

        OrderValidationSupport support = new OrderValidationSupport(params, store);
        assertEquals(SolidityState.State.Success,
                support.checkFullOrderCancel(committedBlock, 10, true).getState());
        assertTrue(support.checkOrderCancelAuthorized(committedBlock, true));
        assertTrue(support.checkOrderCancelAuthorized(committedBlock, false),
                "the wallet block also carries the legacy signature");

        // Committed-only is the hardened rule: full validation no longer uses
        // dataSignature, so this copy is valid above activation and has no
        // legacy verdict below it.
        Transaction committedOnly = new Transaction(params);
        committedOnly.setDataClassName("OrderCancelInfo");
        committedOnly.setData(new OrderCancelInfo(target, key.getPubKey(), authorization.serialize()).toByteArray());
        Block committedOnlyBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        committedOnlyBlock.addTransaction(committedOnly);
        assertEquals(SolidityState.State.Success,
                support.checkFullOrderCancel(committedOnlyBlock, 10, true).getState());
        assertTrue(support.checkOrderCancelAuthorized(committedOnlyBlock, true));
        assertFalse(support.checkOrderCancelAuthorized(committedOnlyBlock, false));

        Transaction legacy = new Transaction(params);
        legacy.setDataClassName("OrderCancelInfo");
        legacy.setData(new OrderCancelInfo(target).toByteArray());
        legacy.setDataSignature(key.sign(legacy.getHash()).serialize());
        Block legacyBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        legacyBlock.addTransaction(legacy);

        assertEquals(SolidityState.State.Success,
                support.checkFullOrderCancel(legacyBlock, 10, true).getState());
        assertTrue(support.checkOrderCancelAuthorized(legacyBlock, false));
        assertFalse(support.checkOrderCancelAuthorized(legacyBlock, true),
                "the hardened rule requires the committed authorization");
    }

    @Test
    void aMissingOrderOwnerIsRetryableInBothAuthorizationRules() throws Exception {
        PQKey key = PQKey.createNew();
        Sha256Hash target = Sha256Hash.of("missing-order-target".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getOrder(target, Sha256Hash.ZERO_HASH)).thenReturn(null);

        var authorization = key.sign(OrderCancelInfo.authorizationHash(target));
        Transaction committed = new Transaction(params);
        committed.setDataClassName("OrderCancelInfo");
        committed.setData(new OrderCancelInfo(target, key.getPubKey(), authorization.serialize()).toByteArray());
        Block committedBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        committedBlock.addTransaction(committed);
        OrderValidationSupport support = new OrderValidationSupport(params, store);

        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> support.checkOrderCancelAuthorized(committedBlock, true));
        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> support.checkOrderCancelAuthorized(committedBlock, false));

        Transaction legacy = new Transaction(params);
        legacy.setDataClassName("OrderCancelInfo");
        legacy.setData(new OrderCancelInfo(target).toByteArray());
        legacy.setDataSignature(key.sign(legacy.getHash()).serialize());
        Block legacyBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        legacyBlock.addTransaction(legacy);
        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> support.checkOrderCancelAuthorized(legacyBlock, false));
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
        info.setTargetValue(java.math.BigInteger.valueOf(2_000_000));
        info.setBeneficiaryPubKey(new byte[0]);
        info.setBeneficiaryAddress("");
        info.setOrderBaseToken(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setValidFromTime(1L);
        info.setValidToTime(2L);
        info.setPrice(java.math.BigInteger.ZERO);

        UTXO offered = new UTXO();
        offered.setValue(Coin.valueOf(1_000_000L));
        Token targetToken = branchToken("target", 2);
        Sha256Hash anchor = stubBranchAnchor(store);

        when(block.getHash()).thenReturn(blockHash);
        when(block.getTransactions()).thenReturn(List.of(tx));
        when(tx.getData()).thenReturn(info.toByteArray());
        when(tx.getInputs()).thenReturn(List.of(input));
        when(tx.getOutputs()).thenReturn(List.of());
        when(input.getOutpoint()).thenReturn(outpoint);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(offered);
        when(store.getTokenID("target")).thenReturn(List.of(targetToken));

        new OrderValidationSupport(params, store).connectOrder(block, anchor);

        ArgumentCaptor<Collection<OrderRecord>> inserted = ArgumentCaptor.forClass(Collection.class);
        verify(store).insertOrder(inserted.capture());
        assertEquals(1, inserted.getValue().size());
        // The v1 BIG burn includes the attached fee, so escrow is
        // 1_000_000 - FEE_DEFAULT; the derived price uses that escrow.
        java.math.BigInteger escrow = java.math.BigInteger.valueOf(1_000_000)
                .subtract(Coin.FEE_DEFAULT.getValue());
        assertEquals(java.math.BigInteger.valueOf(49),
                inserted.getValue().iterator().next().getPrice());
        assertEquals(escrow, inserted.getValue().iterator().next().getOfferValue(),
                "connection uses the same burn-minus-fee escrow as validation");
    }

    @Test
    void connectWithoutResolvableBranchAnchorDefersInsteadOfUsingSingleLocalRow() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("target")).thenReturn(List.of(branchToken("target", 2)));
        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(1);
        info.setTargetTokenid("target");
        info.setTargetValue(java.math.BigInteger.valueOf(2_000_000));
        info.setBeneficiaryPubKey(new byte[0]);
        info.setBeneficiaryAddress("");
        info.setOrderBaseToken(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setValidFromTime(1L);
        info.setValidToTime(2L);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.of("no-anchor-funding".getBytes()), 0,
                new net.bigtai.script.Script(new byte[] {}));
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);
        UTXO funding = new UTXO(Sha256Hash.of("no-anchor-funding".getBytes()), 0,
                new Coin(java.math.BigInteger.valueOf(2_000_000),
                        Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)),
                false, new net.bigtai.script.Script(new byte[] {}), "", Sha256Hash.ZERO_HASH, "", null,
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(funding);

        OrderValidationSupport support = new OrderValidationSupport(params, store);
        assertThrows(TransientCheckException.class, () -> support.connectOrder(block),
                "no resolvable branch anchor must defer instead of deriving from one local row");
        verify(store, never()).insertOrder(any());
    }

    @Test
    void connectOrderRebuildsDeletedRowOnceAndSecondDeliveryIsNoOp() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Map<Sha256Hash, OrderRecord> rows = new java.util.LinkedHashMap<>();
        when(store.getTokenID("target")).thenReturn(List.of(branchToken("target", 2)));
        Sha256Hash anchor = stubBranchAnchor(store);
        UTXO funding = new UTXO(Sha256Hash.of("delete-repair-funding".getBytes()), 0,
                new Coin(java.math.BigInteger.valueOf(2_000_000),
                        Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)),
                false, new net.bigtai.script.Script(new byte[] {}), "", Sha256Hash.ZERO_HASH, "", null,
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(funding);
        when(store.getOrder(any(), any())).thenAnswer(inv -> rows.get(inv.getArgument(0)));
        org.mockito.Mockito.doAnswer(inv -> {
            Collection<OrderRecord> inserted = inv.getArgument(0);
            for (OrderRecord r : inserted) {
                rows.putIfAbsent(r.getBlockHash(), r);
            }
            return null;
        }).when(store).insertOrder(any());

        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(1);
        info.setTargetTokenid("target");
        info.setTargetValue(java.math.BigInteger.valueOf(2_000_000));
        info.setBeneficiaryPubKey(new byte[0]);
        info.setBeneficiaryAddress("");
        info.setOrderBaseToken(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setValidFromTime(1L);
        info.setValidToTime(2L);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.of("delete-repair-funding".getBytes()), 0,
                new net.bigtai.script.Script(new byte[] {}));
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);

        OrderValidationSupport support = new OrderValidationSupport(params, store);
        support.connectOrder(block, anchor);
        assertEquals(1, rows.size(), "a deleted/missing row must be rebuilt exactly once");
        support.connectOrder(block, anchor);
        assertEquals(1, rows.size(), "second delivery must be a no-op");
        assertEquals(2, rows.get(block.getHash()).getTokenDecimals());
    }

    @Test
    void activeFeeScheduleUsesTheScheduledFeeForVersionOneEscrow() throws Exception {
        TestParams active = new TestParams();
        active.setDefaultFee(500_000L);
        active.setFeeSchedule(net.bigtai.core.FeeSchedule.v1());
        java.math.BigInteger escrow = java.math.BigInteger.valueOf(1_000_000);
        PQKey key = PQKey.createNew();

        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(1);
        info.setTargetTokenid("target");
        info.setTargetValue(java.math.BigInteger.valueOf(2_000_000));
        info.setBeneficiaryPubKey(key.getPubKey());
        info.setBeneficiaryAddress(key.toAddressString(active));
        info.setOrderBaseToken(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setValidFromTime(1L);
        info.setValidToTime(2L);

        Transaction tx = new Transaction(active);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        Sha256Hash fundingTx = Sha256Hash.of("active-fee-funding".getBytes());
        tx.addInput(Sha256Hash.ZERO_HASH, fundingTx, 0, new net.bigtai.script.Script(new byte[] {}));
        java.math.BigInteger fee = net.bigtai.server.fee.TransactionFeeAccounting
                .attachedFee(tx, active);
        UTXO funding = new UTXO(fundingTx, 0,
                new Coin(escrow.add(fee), Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)),
                false, new net.bigtai.script.Script(new byte[] {}), "", Sha256Hash.ZERO_HASH, "", null,
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);
        Block block = Block.setBlock7(active, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(funding);
        when(store.getTokenID("target")).thenReturn(List.of(branchToken("target", 2)));
        Sha256Hash anchor = stubBranchAnchor(store);
        OrderValidationSupport support = new OrderValidationSupport(active, store);
        assertEquals(SolidityState.State.Success,
                support.checkFullOrderOpen(block, 10, true).getState());
        OrderRecord record = OrderRecordDerivation.derive(block, active, store, false, anchor);
        assertEquals(escrow, record.getOfferValue(),
                "the scheduled fee, not the flat default, is excluded from escrow");
    }

    @Test
    void activeFeeScheduleAllowsAnOverpaidBigOrderFee() throws Exception {
        TestParams active = new TestParams();
        active.setDefaultFee(500_000L);
        active.setFeeSchedule(net.bigtai.core.FeeSchedule.v1());
        PQKey key = PQKey.createNew();
        java.math.BigInteger offer = java.math.BigInteger.valueOf(1_000_000);

        OrderOpenInfo info = new OrderOpenInfo(java.math.BigInteger.TEN, "target",
                key.getPubKey(), 0L, 0L, Side.BUY, key.toAddressString(active),
                NetworkParameters.BIGT_AI_TOKENID_STRING, java.math.BigInteger.ONE,
                offer, NetworkParameters.BIGT_AI_TOKENID_STRING);
        assertEquals(3, info.getVersion());

        Transaction tx = new Transaction(active);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        Sha256Hash fundingTx = Sha256Hash.of("active-v3-order-funding".getBytes());
        tx.addInput(Sha256Hash.ZERO_HASH, fundingTx, 0, new net.bigtai.script.Script(new byte[] {}));
        java.math.BigInteger fee = net.bigtai.server.fee.TransactionFeeAccounting
                .attachedFee(tx, active);
        java.math.BigInteger burn = offer.add(fee).add(java.math.BigInteger.valueOf(640));
        UTXO funding = new UTXO(fundingTx, 0,
                new Coin(burn, Utils.HEX.decode(NetworkParameters.BIGT_AI_TOKENID_STRING)),
                false, new net.bigtai.script.Script(new byte[] {}), "", Sha256Hash.ZERO_HASH, "", null,
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, true, false, 1, 0, 0, null);
        Block block = Block.setBlock7(active, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(funding);
        when(store.getTokenID("target")).thenReturn(List.of(branchToken("target", 2)));
        OrderValidationSupport support = new OrderValidationSupport(active, store);
        assertEquals(SolidityState.State.Success,
                support.checkFullOrderOpen(block, 10, true).getState(),
                "a wallet overpaying the scheduled fee still has enough BIG for the declared offer");
    }
}
