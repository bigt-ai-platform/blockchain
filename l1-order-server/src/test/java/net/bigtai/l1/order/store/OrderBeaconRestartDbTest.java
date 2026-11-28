package net.bigtai.l1.order.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.OrderCancel;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.l1.contract.confirmation.L1ContractExecutionConfirmation;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.l1.order.order.OrderMatchingConfirmation;
import net.bigtai.layer1.handler.OrderCancelHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.layer1.params.OrderMatchL1Params;
import net.bigtai.ordermatch.MatchResult;
import net.bigtai.ordermatch.OrderBookEvents;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.OrderMatchingResult;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.server.service.base.SettlementReferences;
import net.bigtai.server.service.base.handler.OrderConfirmationExtensionRegistry;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;
import net.bigtai.store.OrderPostgreSQLFullBlockStore;

/**
 * Database-backed acceptance test for the settlement rollback invariant:
 * confirm a wide-value fill, restart the store (losing all in-memory
 * settlement context), unconfirm, and reconfirm. The payout transaction hash,
 * virtual UTXOs, remaining order rows and the prediction result/predecessor
 * must be identical throughout.
 */
class OrderBeaconRestartDbTest {

    private static final String SCRATCH_DB = "bigtangle_order_restart_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final NetworkParameters PARAMS = new OrderMatchL1Params();
    private static final NetworkParameters HARDENED = hardenedParams();

    private static NetworkParameters hardenedParams() {
        OrderMatchL1Params p = new OrderMatchL1Params();
        p.setHardeningChainlength(0L);
        return p;
    }
    private static final String BIG = NetworkParameters.BIGT_AI_TOKENID_STRING;
    private static final String TRADED = "0a0b";
    private static final String CONTRACTID = "prediction-1";
    // Both sides exceed Long.MAX_VALUE: the whole payout is wide.
    private static final BigInteger PRICE = BigInteger.TEN.pow(20);
    private static final BigInteger QTY = BigInteger.TEN.pow(20);
    private static final BigInteger ESCROW = PRICE.multiply(QTY); // 10^40
    private static final BigInteger SELL_QTY = QTY.shiftLeft(1); // 2 * 10^20
    private static final BigInteger SELL_TARGET = ESCROW.shiftLeft(1); // 2 * 10^40

    private Connection conn;
    private OrderPostgreSQLFullBlockStore store;

    private static final CacheBlockService CACHE = mock(CacheBlockService.class);

    private static class TestService extends ServiceBaseConnect {
        TestService() {
            this(PARAMS);
        }

        TestService(NetworkParameters params) {
            super(null, params, CACHE, null);
        }

        @Override
        public Block getBlock(Sha256Hash hash, BlockStoreInterface blockStore) {
            try {
                return blockStore.get(hash);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface blockStore) {
            try {
                return blockStore.getBlockWrap(hash);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        reset(CACHE);
        OrderConfirmationExtensionRegistry.clear();
        Connection maintenance = openOrSkip();
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        }
        maintenance.close();
        conn = DriverManager.getConnection(jdbcUrl(), USER, PASSWORD);
        store = new OrderPostgreSQLFullBlockStore(PARAMS, conn);
        store.create();
    }

    @AfterEach
    void tearDown() throws Exception {
        OrderConfirmationExtensionRegistry.clear();
        if (store != null) {
            store.close();
            store = null;
        }
        if (conn != null) {
            conn.close();
            conn = null;
        }
    }

    @Test
    void confirmRestartUnconfirmReconfirmKeepsPayoutUtxosOrdersAndPrediction() throws Exception {
        TestService service = new TestService();
        long nowMs = System.currentTimeMillis();
        String beneficiary = "beneficiary";
        net.bigtai.core.PQKey buyerKey = net.bigtai.core.PQKey.createNew();
        net.bigtai.core.PQKey sellerKey = net.bigtai.core.PQKey.createNew();

        // Previous reward block.
        Block prevBeacon = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction prevTx = new Transaction(PARAMS);
        prevTx.setData("previous-reward".getBytes(StandardCharsets.UTF_8));
        prevBeacon.addTransaction(prevTx);
        store.put(prevBeacon);

        // Confirmed funding transfer with a real BIG output.
        Sha256Hash anchor = Sha256Hash.of("anchor".getBytes(StandardCharsets.UTF_8));
        Block transfer = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction transferTx = new Transaction(PARAMS);
        transferTx.addInput(anchor, Sha256Hash.of("anchor-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        transferTx.addOutput(new Coin(ESCROW, Utils.HEX.decode(BIG)),
                new net.bigtai.script.Script(new byte[] {}));
        transfer.addTransaction(transferTx);
        store.put(transfer);
        store.updateBlockEvaluationConfirmed(transfer.getHash(), true);
        store.updateBlockEvaluationChainlength(transfer.getHash(), 9);
        store.updateBlockEvaluationSolid(transfer.getHash(), 2);

        // New BUY order: 100 BIG for 1 traded at price 100.
        OrderOpenInfo info = new OrderOpenInfo(QTY, TRADED, buyerKey.getPubKey(), nowMs + 3_600_000L,
                nowMs - 60_000L, Side.BUY, beneficiary, BIG, PRICE, ESCROW, BIG);
        Block orderOpen = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        Transaction orderTx = new Transaction(PARAMS);
        orderTx.setDataClassName("OrderOpen");
        orderTx.setData(info.toByteArray());
        orderTx.addInput(transfer.getHash(), transferTx.getHash(), 0,
                new net.bigtai.script.Script(new byte[] {}));
        orderOpen.addTransaction(orderTx);
        store.put(orderOpen);

        Sha256Hash orderBlockHash = orderOpen.getHash();
        store.insertOrder(List.of(new OrderRecord(orderBlockHash, Sha256Hash.ZERO_HASH, ESCROW, BIG,
                false, false, null, QTY, TRADED, buyerKey.getPubKey(), info.getValidToTime(),
                info.getValidFromTime(), Side.BUY.name(), beneficiary, BIG, PRICE, 0)));

        // Resting SELL: 2 traded for 200 BIG. The new buy takes half.
        Sha256Hash restingHash = Sha256Hash.of("resting-order".getBytes(StandardCharsets.UTF_8));
        long nowSeconds = nowMs / 1000;
        store.insertOrder(List.of(new OrderRecord(restingHash, prevBeacon.getHash(), SELL_QTY, TRADED, false,
                false, null, SELL_TARGET, BIG, sellerKey.getPubKey(), nowSeconds + 3600, 1L,
                Side.SELL.name(), "seller", BIG, PRICE, 0)));

        // Prediction event carried by the beacon.
        ContractEventInfo eventInfo = new ContractEventInfo(CONTRACTID, BigInteger.ONE, "offer", "addr", null, null,
                "system");
        Block event = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        Transaction eventTx = new Transaction(PARAMS);
        eventTx.setDataClassName("ContractEvent");
        eventTx.setData(eventInfo.toByteArray());
        event.addTransaction(eventTx);
        store.put(event);
        Sha256Hash eventHash = event.getHash();

        RewardInfo rewardInfo = new RewardInfo(prevBeacon.getHash(),
                Set.of(transfer.getHash(), orderBlockHash, eventHash), 10);
        Block beacon = Block.setBlock7(PARAMS, prevBeacon.getHash(), prevBeacon.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction beaconTx = new Transaction(PARAMS);
        beaconTx.setData(rewardInfo.toByteArray());
        beacon.addTransaction(beaconTx);
        store.put(beacon);
        BlockWrap beaconWrap = new BlockWrap(beacon,
                BlockEvaluation.build(beacon.getHash(), 0, 10, 0, 0, 2, true), PARAMS);

        // Derive the accepted set with the production selector (the funding
        // transfer is confirmed earlier; the order and event are new work).
        List<Sha256Hash> selected = SettlementReferences.select(rewardInfo.getBlocks(), store, 10);
        assertEquals(Set.of(orderBlockHash, eventHash), new HashSet<>(selected),
                "production selection accepts the order and event, not the historical transfer");
        Set<Sha256Hash> accepted = new HashSet<>(selected);
        service.recordSettlementReferences(beacon.getHash(), accepted, store);
        service.beginSettlement(beacon.getHash());

        OrderMatchingResult first = service.generateOrderMatching(beacon, rewardInfo, store);
        Sha256Hash payoutHash = first.getOutputTx().getHash();
        service.calculateBlockOrderMatchingResult(beacon, store);

        // Two prior surviving fills for the same pair from ONE payout batch
        // (same txhash, different prices). The forward ticker keeps the first
        // fill; rollback must restore that exact fill, not whichever row the
        // timestamp/hash tie-break happens to return.
        store.insertMatchingEvent(List.of(
                new MatchResult("prior-batch", TRADED, BIG, PRICE.subtract(BigInteger.ONE), BigInteger.ONE, 1L),
                new MatchResult("prior-batch", TRADED, BIG, PRICE.subtract(BigInteger.TWO), BigInteger.TWO, 2L)));
        assertEquals("prior-batch", store.getLastMatchingEvents(Set.of(TRADED), BIG).get(0).getTxhash(),
                "the forward ticker keeps the batch");
        assertEquals(PRICE.subtract(BigInteger.ONE),
                store.getLastMatchingEvents(Set.of(TRADED), BIG).get(0).getPrice(),
                "the forward ticker keeps the FIRST fill of the batch");

        OrderMatchingConfirmation confirmation = new OrderMatchingConfirmation();
        confirmation.confirmOrderMatching(service, beaconWrap, true, store);
        service.endSettlement();
        assertTrue(store.getOrder(orderBlockHash, Sha256Hash.ZERO_HASH).isSpent(),
                "the new order is spent by the forward confirmation");

        assertTrue(PRICE.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0);
        assertTrue(QTY.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0);
        assertTrue(ESCROW.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0);
        Map<Long, Outpoint> utxosBefore = payoutUtxos(beacon.getHash(), payoutHash);
        assertEquals(2, utxosBefore.size(), "two payout outputs: base and traded");
        assertEquals(Set.of(ESCROW, QTY),
                new HashSet<>(utxosBefore.values().stream().map(Outpoint::value).toList()),
                "each payout outpoint carries the exact wide value");
        assertEquals(1, matchingRows(payoutHash), "one trade event");
        assertEquals(payoutHash.toString(),
                store.getLastMatchingEvents(Set.of(TRADED), BIG).get(0).getTxhash(),
                "the ticker points at the new fill");

        // Forward prediction state: result confirmed, predecessor spent by it.
        Sha256Hash resultKey = contractResultKey(beacon.getHash(), CONTRACTID);
        Sha256Hash predecessorKey = Sha256Hash.of("prediction-previous".getBytes(StandardCharsets.UTF_8));
        applyPredictionSettlement(resultKey, predecessorKey);
        assertTrue(ContractBlockStore.of(store).getContractresult(predecessorKey).isSpent());

        // Restart: close the store/connection and reopen from the database. The
        // in-memory settlement context is gone; only the persisted record
        // remains.
        store.close();
        store = null;
        conn.close();
        conn = DriverManager.getConnection(jdbcUrl(), USER, PASSWORD);
        store = new OrderPostgreSQLFullBlockStore(PARAMS, conn);
        TestService restarted = new TestService();

        OrderMatchingResult replay = restarted.generateOrderMatching(beacon, rewardInfo, store);
        assertEquals(payoutHash, replay.getOutputTx().getHash(), "rollback reproduces the payout hash");

        confirmation.confirmOrderMatching(restarted, beaconWrap, false, store);
        assertEquals(0, matchingRows(payoutHash), "trade events are removed on rollback");
        OrderRecord restoredSell = store.getOrder(restingHash, prevBeacon.getHash());
        assertNotNull(restoredSell);
        assertFalse(restoredSell.isSpent(), "the resting order's spend is undone");
        assertEquals(SELL_QTY, restoredSell.getOfferValue(), "the full resting quantity is back");
        assertEquals(SELL_TARGET, restoredSell.getTargetValue(), "the full base expectation is back");
        assertFalse(store.getOrder(orderBlockHash, Sha256Hash.ZERO_HASH).isSpent(),
                "the new order's spend is undone");
        assertEquals(PRICE.subtract(BigInteger.ONE),
                store.getLastMatchingEvents(Set.of(TRADED), BIG).get(0).getPrice(),
                "the latest-price ticker is restored to the first fill of the previous surviving batch");

        new L1ContractExecutionConfirmation().confirmContractExecution(restarted, beaconWrap, false, store);
        Contractresult rolledBack = ContractBlockStore.of(store).getContractresult(resultKey);
        assertFalse(rolledBack.isConfirmed(), "the discarded-branch result is unconfirmed");
        assertEquals(-1, rolledBack.getRewardchainlength());
        assertFalse(ContractBlockStore.of(store).getContractresult(predecessorKey).isSpent(),
                "the predecessor is restored only because this result spent it");

        // Reconfirm: same payout hash, same virtual UTXOs, rows and events.
        OrderMatchingResult again = restarted.generateOrderMatching(beacon, rewardInfo, store);
        assertEquals(payoutHash, again.getOutputTx().getHash(), "reconfirmation reproduces the payout hash");
        assertTrue(again.getSpentOrders().stream().anyMatch(o -> o.getBlockHash().equals(orderBlockHash)),
                "the new order is part of the reconfirmed match");
        restarted.calculateBlockOrderMatchingResult(beacon, store);
        confirmation.confirmOrderMatching(restarted, beaconWrap, true, store);

        assertEquals(utxosBefore, payoutUtxos(beacon.getHash(), payoutHash),
                "the payout UTXOs are unchanged after reconfirmation");
        assertEquals(1, matchingRows(payoutHash), "the trade event is restored once");
        assertEquals(payoutHash.toString(),
                store.getLastMatchingEvents(Set.of(TRADED), BIG).get(0).getTxhash(),
                "the ticker points at the reconfirmed fill again");
        assertTrue(store.getOrder(restingHash, prevBeacon.getHash()).isSpent(),
                "the resting order is spent again");
        assertTrue(store.getOrder(orderBlockHash, Sha256Hash.ZERO_HASH).isSpent(),
                "the new order is spent again");

        // Reconstitute the prediction position and confirm the predecessor
        // spend is restored (the forward write is deterministic).
        applyPredictionSettlement(resultKey, predecessorKey);
        assertTrue(ContractBlockStore.of(store).getContractresult(resultKey).isConfirmed());
        assertTrue(ContractBlockStore.of(store).getContractresult(predecessorKey).isSpent());
    }

    @Test
    void aConfirmedCancellationOfADeferredOrderIsAppliedWhenItSettles() throws Exception {
        TestService service = new TestService(HARDENED);
        long nowMs = System.currentTimeMillis();
        String beneficiary = "cancel-beneficiary";
        net.bigtai.core.PQKey buyerKey = net.bigtai.core.PQKey.createNew();

        Block prevBeacon = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction prevTx = new Transaction(PARAMS);
        prevTx.setData("previous-reward".getBytes(StandardCharsets.UTF_8));
        prevBeacon.addTransaction(prevTx);
        store.put(prevBeacon);

        // Funding was confirmed by an earlier beacon; the order itself is new.
        Sha256Hash anchor = Sha256Hash.of("cancel-anchor".getBytes(StandardCharsets.UTF_8));
        Block transfer = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction transferTx = new Transaction(PARAMS);
        transferTx.addInput(anchor, Sha256Hash.of("cancel-anchor-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        transferTx.addOutput(new Coin(ESCROW, Utils.HEX.decode(BIG)),
                new net.bigtai.script.Script(new byte[] {}));
        transfer.addTransaction(transferTx);
        store.put(transfer);
        store.updateBlockEvaluationConfirmed(transfer.getHash(), true);
        store.updateBlockEvaluationChainlength(transfer.getHash(), 9);
        store.updateBlockEvaluationSolid(transfer.getHash(), 2);

        OrderOpenInfo info = new OrderOpenInfo(QTY, TRADED, buyerKey.getPubKey(), nowMs + 3_600_000L,
                nowMs - 60_000L, Side.BUY, beneficiary, BIG, PRICE, ESCROW, BIG);
        Block orderOpen = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        Transaction orderTx = new Transaction(PARAMS);
        orderTx.setDataClassName("OrderOpen");
        orderTx.setData(info.toByteArray());
        orderTx.addInput(transfer.getHash(), transferTx.getHash(), 0,
                new net.bigtai.script.Script(new byte[] {}));
        orderOpen.addTransaction(orderTx);
        store.put(orderOpen);
        Sha256Hash orderBlockHash = orderOpen.getHash();
        store.insertOrder(List.of(new OrderRecord(orderBlockHash, Sha256Hash.ZERO_HASH, ESCROW, BIG,
                false, false, null, QTY, TRADED, buyerKey.getPubKey(), info.getValidToTime(),
                info.getValidFromTime(), Side.BUY.name(), beneficiary, BIG, PRICE, 0)));

        // The cancellation confirmed in an earlier beacon while the order was
        // still deferred for its funding.
        Block cancelBlock = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        Transaction cancelTx = new Transaction(PARAMS);
        cancelTx.setDataClassName("OrderCancelInfo");
        var authorization = buyerKey.sign(OrderCancelInfo.authorizationHash(orderBlockHash));
        cancelTx.setData(new OrderCancelInfo(orderBlockHash, buyerKey.getPubKey(), authorization.serialize())
                .toByteArray());
        cancelBlock.addTransaction(cancelTx);
        store.put(cancelBlock);
        store.updateBlockEvaluationConfirmed(cancelBlock.getHash(), true);
        store.updateBlockEvaluationChainlength(cancelBlock.getHash(), 9);
        store.updateBlockEvaluationSolid(cancelBlock.getHash(), 2);
        OrderCancel cancel = new OrderCancel(orderBlockHash);
        cancel.setBlockHash(cancelBlock.getHash());
        store.insertCancelOrder(cancel);

        RewardInfo rewardInfo = new RewardInfo(prevBeacon.getHash(), Set.of(orderBlockHash), 10);
        Block beacon = Block.setBlock7(PARAMS, prevBeacon.getHash(), prevBeacon.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction beaconTx = new Transaction(PARAMS);
        beaconTx.setData(rewardInfo.toByteArray());
        beacon.addTransaction(beaconTx);
        store.put(beacon);
        service.recordSettlementReferences(beacon.getHash(), Set.of(orderBlockHash), store);
        service.beginSettlement(beacon.getHash());
        try {
            OrderMatchingResult result = service.generateOrderMatching(beacon, rewardInfo, store);
            assertFalse(result.getRemainingOrders().stream()
                    .anyMatch(o -> o.getBlockHash().equals(orderBlockHash)),
                    "the already-confirmed cancellation must not let the deferred order rest");
            assertTrue(result.getOutputTx().getOutputs().stream()
                    .anyMatch(out -> ESCROW.equals(out.getValue().getValue())
                            && BIG.equals(Utils.HEX.encode(out.getValue().getTokenid()))),
                    "the cancelled order's escrow is refunded");
        } finally {
            service.endSettlement();
        }
    }

    @Test
    void aVetoedLocalCancellationWritesNoRefundAndLeavesTheOrderAvailable() throws Exception {
        TestService service = new TestService(HARDENED);
        long nowMs = System.currentTimeMillis();
        String beneficiary = "veto-beneficiary";
        net.bigtai.core.PQKey buyerKey = net.bigtai.core.PQKey.createNew();

        Block prevBeacon = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction prevTx = new Transaction(PARAMS);
        prevTx.setData("previous-reward".getBytes(StandardCharsets.UTF_8));
        prevBeacon.addTransaction(prevTx);
        store.put(prevBeacon);

        Sha256Hash anchor = Sha256Hash.of("veto-anchor".getBytes(StandardCharsets.UTF_8));
        Block transfer = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction transferTx = new Transaction(PARAMS);
        transferTx.addInput(anchor, Sha256Hash.of("veto-anchor-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        transferTx.addOutput(new Coin(ESCROW, Utils.HEX.decode(BIG)),
                new net.bigtai.script.Script(new byte[] {}));
        transfer.addTransaction(transferTx);
        store.put(transfer);
        store.updateBlockEvaluationConfirmed(transfer.getHash(), true);
        store.updateBlockEvaluationChainlength(transfer.getHash(), 9);
        store.updateBlockEvaluationSolid(transfer.getHash(), 2);

        OrderOpenInfo info = new OrderOpenInfo(QTY, TRADED, buyerKey.getPubKey(), nowMs + 3_600_000L,
                nowMs - 60_000L, Side.BUY, beneficiary, BIG, PRICE, ESCROW, BIG);
        Block orderOpen = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        Transaction orderTx = new Transaction(PARAMS);
        orderTx.setDataClassName("OrderOpen");
        orderTx.setData(info.toByteArray());
        orderTx.addInput(transfer.getHash(), transferTx.getHash(), 0,
                new net.bigtai.script.Script(new byte[] {}));
        orderOpen.addTransaction(orderTx);
        store.put(orderOpen);
        Sha256Hash orderBlockHash = orderOpen.getHash();
        store.insertOrder(List.of(new OrderRecord(orderBlockHash, Sha256Hash.ZERO_HASH, ESCROW, BIG,
                false, false, null, QTY, TRADED, buyerKey.getPubKey(), info.getValidToTime(),
                info.getValidFromTime(), Side.BUY.name(), beneficiary, BIG, PRICE, 0)));

        // Legacy-only signature: above activation the pre-confirm vetoes it.
        Block cancelBlock = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        Transaction cancelTx = new Transaction(PARAMS);
        cancelTx.setDataClassName("OrderCancelInfo");
        cancelTx.setData(new OrderCancelInfo(orderBlockHash).toByteArray());
        cancelTx.setDataSignature(buyerKey.sign(cancelTx.getHash()).serialize());
        cancelBlock.addTransaction(cancelTx);
        store.put(cancelBlock);

        RewardInfo rewardInfo = new RewardInfo(prevBeacon.getHash(),
                Set.of(orderBlockHash, cancelBlock.getHash()), 10);
        Block beacon = Block.setBlock7(PARAMS, prevBeacon.getHash(), prevBeacon.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction beaconTx = new Transaction(PARAMS);
        beaconTx.setData(rewardInfo.toByteArray());
        beacon.addTransaction(beaconTx);
        store.put(beacon);
        assertFalse(new OrderCancelHandler().checkPreConfirm(SolidityContext.builder()
                .block(cancelBlock).store(store).base(service).chainlength(10).build()),
                "the hardened pre-confirm vetoes the legacy-only cancellation");
        service.recordSettlementReferences(beacon.getHash(), Set.of(orderBlockHash, cancelBlock.getHash()), store);
        service.beginSettlement(beacon.getHash());
        try {
            OrderMatchingResult result = service.generateOrderMatching(beacon, rewardInfo, store);
            assertTrue(result.getRemainingOrders().stream()
                    .anyMatch(o -> o.getBlockHash().equals(orderBlockHash)),
                    "the order stays available after the vetoed cancellation");
            assertFalse(result.getOutputTx().getOutputs().stream()
                    .anyMatch(out -> ESCROW.equals(out.getValue().getValue())
                            && BIG.equals(Utils.HEX.encode(out.getValue().getTokenid()))),
                    "no refund outpoint is written for a cancellation confirmation will veto");
        } finally {
            service.endSettlement();
        }
    }

    @Test
    void failedOwnedBatchRestoresClearedOrderSpend() throws Exception {
        Sha256Hash orderHash = Sha256Hash.of("tx-rollback-order".getBytes(StandardCharsets.UTF_8));
        Sha256Hash spender = Sha256Hash.of("tx-rollback-beacon".getBytes(StandardCharsets.UTF_8));
        store.insertOrder(List.of(new OrderRecord(orderHash, Sha256Hash.ZERO_HASH, ESCROW, BIG,
                true, true, spender, QTY, TRADED, new byte[0], 0L, 0L, Side.BUY.name(), "beneficiary",
                BIG, PRICE, 0)));
        assertTrue(store.getOrder(orderHash, Sha256Hash.ZERO_HASH).isSpent());

        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> BlockStoreService.runInOwnedBatch(store, () -> {
                    OrderRecord cleared = store.getOrder(orderHash, Sha256Hash.ZERO_HASH);
                    cleared.setSpent(false);
                    cleared.setSpenderBlockHash(null);
                    store.updateOrderSpent(Set.of(cleared));
                    throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                            "simulated unwind dependency");
                }));

        OrderRecord after = store.getOrder(orderHash, Sha256Hash.ZERO_HASH);
        assertTrue(after.isSpent(), "a failed owned batch restores the cleared spend flag");
        assertEquals(spender, after.getSpenderBlockHash());
    }

    @Test
    void failedReorgReconnectRestoresOrderSpendTickerAndHead() throws Exception {
        TestService service = new TestService();
        long nowMs = System.currentTimeMillis();
        net.bigtai.core.PQKey buyerKey = net.bigtai.core.PQKey.createNew();
        net.bigtai.core.PQKey sellerKey = net.bigtai.core.PQKey.createNew();

        // Shared reward ancestor A (cl 1).
        Block ancestor = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction ancestorTx = new Transaction(PARAMS);
        ancestorTx.setData(new RewardInfo(Sha256Hash.ZERO_HASH, Set.of(), 1).toByteArray());
        ancestor.addTransaction(ancestorTx);
        store.put(ancestor);
        store.insertReward(ancestor.getHash(), Sha256Hash.ZERO_HASH, 1);
        store.updateBlockEvaluationChainlength(ancestor.getHash(), 1);
        store.updateBlockEvaluationSolid(ancestor.getHash(), 2);
        store.updateBlockEvaluationConfirmed(ancestor.getHash(), true);

        // Funding transfer confirmed by the ancestor beacon.
        Block transfer = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction transferTx = new Transaction(PARAMS);
        transferTx.addInput(Sha256Hash.of("reorg-anchor".getBytes(StandardCharsets.UTF_8)),
                Sha256Hash.of("reorg-anchor-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        transferTx.addOutput(new Coin(ESCROW, Utils.HEX.decode(BIG)),
                new net.bigtai.script.Script(new byte[] {}));
        transfer.addTransaction(transferTx);
        store.put(transfer);
        store.updateBlockEvaluationConfirmed(transfer.getHash(), true);
        store.updateBlockEvaluationChainlength(transfer.getHash(), 1);
        store.updateBlockEvaluationSolid(transfer.getHash(), 2);

        // Order open funded by that transfer, plus a resting sell.
        OrderOpenInfo info = new OrderOpenInfo(QTY, TRADED, buyerKey.getPubKey(), nowMs + 3_600_000L,
                nowMs - 60_000L, Side.BUY, "reorg-beneficiary", BIG, PRICE, ESCROW, BIG);
        Block orderOpen = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        Transaction orderTx = new Transaction(PARAMS);
        orderTx.setDataClassName("OrderOpen");
        orderTx.setData(info.toByteArray());
        orderTx.addInput(transfer.getHash(), transferTx.getHash(), 0,
                new net.bigtai.script.Script(new byte[] {}));
        orderOpen.addTransaction(orderTx);
        store.put(orderOpen);
        Sha256Hash orderBlockHash = orderOpen.getHash();
        store.insertOrder(List.of(new OrderRecord(orderBlockHash, Sha256Hash.ZERO_HASH, ESCROW, BIG,
                false, false, null, QTY, TRADED, buyerKey.getPubKey(), info.getValidToTime(),
                info.getValidFromTime(), Side.BUY.name(), "reorg-beneficiary", BIG, PRICE, 0)));
        Sha256Hash restingHash = Sha256Hash.of("reorg-resting-order".getBytes(StandardCharsets.UTF_8));
        long nowSeconds = nowMs / 1000;
        store.insertOrder(List.of(new OrderRecord(restingHash, ancestor.getHash(), SELL_QTY, TRADED, false,
                false, null, SELL_TARGET, BIG, sellerKey.getPubKey(), nowSeconds + 3600, 1L,
                Side.SELL.name(), "reorg-seller", BIG, PRICE, 0)));

        // Old confirmed head B (cl 2) settles that order.
        RewardInfo oldInfo = new RewardInfo(ancestor.getHash(), Set.of(transfer.getHash(), orderBlockHash), 2);
        Block oldHead = Block.setBlock7(PARAMS, ancestor.getHash(), ancestor.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction oldTx = new Transaction(PARAMS);
        oldTx.setData(oldInfo.toByteArray());
        oldHead.addTransaction(oldTx);
        // A spendable transaction on the old branch: on a failed reconnect it must
        // not be re-admitted to the in-memory pending pool.
        Transaction oldSpend = new Transaction(PARAMS);
        oldSpend.addInput(transfer.getHash(), transferTx.getHash(), 1,
                new net.bigtai.script.Script(new byte[] {}));
        oldHead.addTransaction(oldSpend);
        store.put(oldHead);
        store.insertReward(oldHead.getHash(), ancestor.getHash(), 2);
        store.updateRewardConfirmed(oldHead.getHash(), true);
        store.updateBlockEvaluationChainlength(oldHead.getHash(), 2);
        store.updateBlockEvaluationSolid(oldHead.getHash(), 2);
        store.updateBlockEvaluationConfirmed(oldHead.getHash(), true);
        BlockWrap oldWrap = new BlockWrap(oldHead,
                BlockEvaluation.build(oldHead.getHash(), 0, 2, 0, 0, 2, true), PARAMS);

        List<Sha256Hash> selected = SettlementReferences.select(oldInfo.getBlocks(), store, 2);
        assertEquals(List.of(orderBlockHash), selected, "the funded order settles in B");
        service.recordSettlementReferences(oldHead.getHash(), new HashSet<>(selected), store);
        service.beginSettlement(oldHead.getHash());
        OrderMatchingResult oldResult;
        try {
            oldResult = service.generateOrderMatching(oldHead, oldInfo, store);
            service.calculateBlockOrderMatchingResult(oldHead, store);
            new OrderMatchingConfirmation().confirmOrderMatching(service, oldWrap, true, store);
        } finally {
            service.endSettlement();
        }
        Sha256Hash oldPayoutHash = oldResult.getOutputTx().getHash();
        assertTrue(store.getOrder(orderBlockHash, Sha256Hash.ZERO_HASH).isSpent(),
                "precondition: B spends the order");
        assertEquals(oldPayoutHash.toString(),
                store.getLastMatchingEvents(Set.of(TRADED), BIG).get(0).getTxhash(),
                "precondition: the ticker points at B's fill");

        when(CACHE.getMaxConfirmedReward(store))
                .thenReturn(new net.bigtai.core.TXReward(oldHead.getHash(), true, false, ancestor.getHash(), null, 2));
        when(CACHE.getBlock(any(Sha256Hash.class), any(BlockStoreInterface.class)))
                .thenAnswer(inv -> store.getByte(inv.getArgument(0)));

        OrderConfirmationExtensionRegistry.register(new OrderMatchingConfirmation());
        java.util.List<String> reorgEvents = new java.util.ArrayList<>();
        net.bigtai.server.service.MempoolService pool = mock(net.bigtai.server.service.MempoolService.class);
        ServiceVerifyReward verifier = new ServiceVerifyReward(null, PARAMS, CACHE, null, pool) {
            @Override
            protected net.bigtai.server.data.SolidityState probeWinnerSolidity(Block winning,
                    BlockStoreInterface blockStore) {
                return net.bigtai.server.data.SolidityState.getSuccessState();
            }

            @Override
            public void verifyRewardChainConfirmReferenced(Block winning, BlockStoreInterface blockStore) {
                throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "simulated dependency unavailable after unwind");
            }
        };
        verifier.setReconnectHook(reorgEvents::add);

        // A winner whose DAG parent is absent must defer BEFORE any unwind. The
        // reconcile caller must not clean up checkpoints or log an adoption for
        // this outcome.
        Sha256Hash missingParent = Sha256Hash.of("reorg-missing-parent".getBytes(StandardCharsets.UTF_8));
        Block deferredCandidate = Block.setBlock7(PARAMS, missingParent, missingParent,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction deferredTx = new Transaction(PARAMS);
        deferredTx.setData(new RewardInfo(ancestor.getHash(), Set.of(), 2).toByteArray());
        deferredCandidate.addTransaction(deferredTx);
        store.put(deferredCandidate);
        ServiceVerifyReward.ReorgOutcome deferred = BlockStoreService.adoptBranchInOwnedBatch(store, PARAMS,
                verifier, deferredCandidate, List.of());
        assertTrue(deferred.deferred(), "a missing parent must be reported as deferred, not adopted");
        assertFalse(deferred.adopted());
        assertFalse(reorgEvents.contains("unwind-start"), "a deferred reorg unwinds nothing");
        assertTrue(store.getOrder(orderBlockHash, Sha256Hash.ZERO_HASH).isSpent(),
                "the deferred reorg leaves the order spend intact");
        assertEquals(oldPayoutHash.toString(),
                store.getLastMatchingEvents(Set.of(TRADED), BIG).get(0).getTxhash(),
                "the deferred reorg leaves the ticker intact");
        assertTrue(store.getRewardConfirmed(oldHead.getHash()),
                "the deferred reorg leaves the confirmed head intact");

        // New sibling C (same embedded cl 2, stored cl -1 so B's unwind
        // interval does not include it).
        Block candidate = Block.setBlock7(PARAMS, ancestor.getHash(), ancestor.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction candidateTx = new Transaction(PARAMS);
        candidateTx.setData(new RewardInfo(ancestor.getHash(), Set.of(), 2).toByteArray());
        candidate.addTransaction(candidateTx);
        store.put(candidate);

        assertThrows(BlockStoreService.ReorgAbortedException.class,
                () -> BlockStoreService.adoptBranchInOwnedBatch(store, PARAMS, verifier, candidate, List.of()),
                "a failed reconnect must abort the owned batch");
        assertTrue(reorgEvents.contains("unwind-start"),
                "the test must fail after the old branch was really unwound");
        assertTrue(reorgEvents.stream().anyMatch(event -> event.startsWith("reconnect-failed:")),
                "handleNewBestChain must report the reconnect failure instead of returning normally");

        OrderRecord restored = store.getOrder(orderBlockHash, Sha256Hash.ZERO_HASH);
        assertTrue(restored.isSpent(), "the aborted batch restores the order spend");
        assertEquals(oldHead.getHash(), restored.getSpenderBlockHash());
        assertEquals(oldPayoutHash.toString(),
                store.getLastMatchingEvents(Set.of(TRADED), BIG).get(0).getTxhash(),
                "the aborted batch restores the ticker");
        assertTrue(store.getRewardConfirmed(oldHead.getHash()),
                "the aborted batch restores the confirmed head");
        assertEquals(2L, store.getRewardChainLength(oldHead.getHash()));

        // The connect path (saveChainConnected) already owns the batch around
        // connectRewardBlock. The same failure must propagate so that owner
        // aborts, not commit an unwound branch.
        store.beginDatabaseBatchWrite();
        try {
            assertThrows(BlockStoreService.ReorgAbortedException.class,
                    () -> BlockStoreService.adoptBranchInOwnedBatch(store, PARAMS, verifier, candidate, List.of()),
                    "connect must receive the reconnect failure for its owner to abort");
            store.abortDatabaseBatchWrite();
        } finally {
            store.defaultDatabaseBatchWrite();
        }
        assertTrue(store.getOrder(orderBlockHash, Sha256Hash.ZERO_HASH).isSpent(),
                "the connect-owned abort restores the order spend");
        assertEquals(oldPayoutHash.toString(),
                store.getLastMatchingEvents(Set.of(TRADED), BIG).get(0).getTxhash(),
                "the connect-owned abort restores the ticker");
        assertTrue(store.getRewardConfirmed(oldHead.getHash()),
                "the connect-owned abort restores the confirmed head");
        verify(pool, never()).reSubmit(any(), any());
    }

    @Test
    void missingPrerequisiteDefersInsteadOfQuarantiningAValidWinner() throws Exception {
        Block ancestor = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction ancestorTx = new Transaction(PARAMS);
        ancestorTx.setData(new RewardInfo(Sha256Hash.ZERO_HASH, Set.of(), 1).toByteArray());
        ancestor.addTransaction(ancestorTx);
        store.put(ancestor);
        store.insertReward(ancestor.getHash(), Sha256Hash.ZERO_HASH, 1);
        store.updateBlockEvaluationChainlength(ancestor.getHash(), 1);
        store.updateBlockEvaluationSolid(ancestor.getHash(), 2);
        store.updateBlockEvaluationConfirmed(ancestor.getHash(), true);

        Block oldHead = Block.setBlock7(PARAMS, ancestor.getHash(), ancestor.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction oldTx = new Transaction(PARAMS);
        oldTx.setData(new RewardInfo(ancestor.getHash(), Set.of(), 2).toByteArray());
        oldHead.addTransaction(oldTx);
        store.put(oldHead);
        store.insertReward(oldHead.getHash(), ancestor.getHash(), 2);
        store.updateRewardConfirmed(oldHead.getHash(), true);
        store.updateBlockEvaluationChainlength(oldHead.getHash(), 2);
        store.updateBlockEvaluationSolid(oldHead.getHash(), 2);
        store.updateBlockEvaluationConfirmed(oldHead.getHash(), true);

        // A readable referenced block whose own input source is absent: the
        // winner is valid but not yet materializable.
        Sha256Hash missingSource = Sha256Hash.of("missing-prerequisite".getBytes(StandardCharsets.UTF_8));
        Block referenced = Block.setBlock7(PARAMS, missingSource, missingSource,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction referencedTx = new Transaction(PARAMS);
        referencedTx.addInput(missingSource,
                Sha256Hash.of("missing-prerequisite-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        referenced.addTransaction(referencedTx);
        store.put(referenced);

        Block candidate = Block.setBlock7(PARAMS, ancestor.getHash(), ancestor.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction candidateTx = new Transaction(PARAMS);
        candidateTx.setData(new RewardInfo(ancestor.getHash(), Set.of(referenced.getHash()), 2).toByteArray());
        candidate.addTransaction(candidateTx);
        store.put(candidate);

        when(CACHE.getMaxConfirmedReward(store))
                .thenReturn(new net.bigtai.core.TXReward(oldHead.getHash(), true, false, ancestor.getHash(), null, 2));
        when(CACHE.getBlock(any(Sha256Hash.class), any(BlockStoreInterface.class)))
                .thenAnswer(inv -> store.getByte(inv.getArgument(0)));

        ServiceVerifyReward verifier = new ServiceVerifyReward(null, PARAMS, CACHE, null,
                mock(net.bigtai.server.service.MempoolService.class)) {
            @Override
            protected net.bigtai.server.data.SolidityState probeWinnerSolidity(Block winning,
                    BlockStoreInterface blockStore) {
                return net.bigtai.server.data.SolidityState.getSuccessState();
            }
        };

        BlockStoreService.ReorgAbortedException abort = assertThrows(BlockStoreService.ReorgAbortedException.class,
                () -> BlockStoreService.adoptBranchInOwnedBatch(store, PARAMS, verifier, candidate, List.of()),
                "the owned batch must abort after the unwind");
        assertTrue(store.getRewardConfirmed(oldHead.getHash()),
                "the aborted reconnect restores the old confirmed head");
        assertNull(abort.rejected(),
                "a readable referenced block with a missing prerequisite is retryable, not invalid");
    }

    @Test
    void multiTransactionOrderCrossingActivationWritesNoPayout() throws Exception {
        TestService service = new TestService(HARDENED);
        long nowMs = System.currentTimeMillis();
        net.bigtai.core.PQKey buyerKey = net.bigtai.core.PQKey.createNew();

        Block prevBeacon = Block.setBlock7(HARDENED, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction prevTx = new Transaction(HARDENED);
        prevTx.setData("previous-reward-activation".getBytes(StandardCharsets.UTF_8));
        prevBeacon.addTransaction(prevTx);
        store.put(prevBeacon);

        // Admitted below activation, settled above it: tx zero is a valid order
        // open, but the block carries a second transaction. The matcher must
        // reach the same veto as hardened confirmation and write no payout.
        OrderOpenInfo info = new OrderOpenInfo(QTY, TRADED, buyerKey.getPubKey(), nowMs + 3_600_000L,
                nowMs - 60_000L, Side.BUY, "activation-beneficiary", BIG, PRICE, ESCROW, BIG);
        Block orderBlock = Block.setBlock7(HARDENED, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        Transaction orderTx = new Transaction(HARDENED);
        orderTx.setDataClassName("OrderOpen");
        orderTx.setData(info.toByteArray());
        orderBlock.addTransaction(orderTx);
        Transaction second = new Transaction(HARDENED);
        second.setData("second-action".getBytes(StandardCharsets.UTF_8));
        orderBlock.addTransaction(second);
        store.put(orderBlock);

        RewardInfo reward = new RewardInfo(prevBeacon.getHash(), Set.of(orderBlock.getHash()), 10);
        Block beacon = Block.setBlock7(HARDENED, prevBeacon.getHash(), prevBeacon.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction beaconTx = new Transaction(HARDENED);
        beaconTx.setData(reward.toByteArray());
        beacon.addTransaction(beaconTx);
        store.put(beacon);

        OrderMatchingResult result = service.generateOrderMatching(beacon, reward, store);
        service.calculateBlockOrderMatchingResult(beacon, store);

        assertNull(store.getOrder(orderBlock.getHash(), Sha256Hash.ZERO_HASH),
                "the multi-transaction order must not be connected");
        assertNull(store.getTransactionOutput(beacon.getHash(), result.getOutputTx().getHash(), 0),
                "no persisted payout outpoint may be written for the vetoed block");
    }

    // ---- helpers -----------------------------------------------------------

    private Sha256Hash contractResultKey(Sha256Hash beacon, String contractid) {
        return Sha256Hash.of((beacon.toString() + ":" + contractid).getBytes(StandardCharsets.UTF_8));
    }

    private record Outpoint(BigInteger value, String token, String script, boolean spendable) {
    }

    private Map<Long, Outpoint> payoutUtxos(Sha256Hash beacon, Sha256Hash payoutTx) throws Exception {
        Map<Long, Outpoint> values = new TreeMap<>();
        for (long index = 0; index < 8; index++) {
            UTXO utxo = store.getTransactionOutput(beacon, payoutTx, index);
            if (utxo == null) {
                continue;
            }
            values.put(index, new Outpoint(utxo.getValue().getValue(),
                    Utils.HEX.encode(utxo.getValue().getTokenid()),
                    Utils.HEX.encode(utxo.getScript().getProgram()),
                    !utxo.isSpent() && !utxo.isSpendPending()));
        }
        return values;
    }

    private int matchingRows(Sha256Hash payoutHash) throws SQLException {
        try (PreparedStatement ps = conn
                .prepareStatement("SELECT count(*) FROM matching WHERE txhash = ?")) {
            ps.setString(1, payoutHash.toString());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** Simulate the forward prediction write through the real contract store. */
    private void applyPredictionSettlement(Sha256Hash resultKey, Sha256Hash predecessorKey) throws Exception {
        ContractExecutionResult result = new ContractExecutionResult(CONTRACTID, Sha256Hash.ZERO_HASH,
                new Transaction(PARAMS), predecessorKey, Set.of(), Set.of(), 0L, Set.of(), Set.of(), 10);
        result.setConfirmed(true);
        result.setSpent(false);
        ContractBlockStore.of(store).insertContractResult(result, resultKey);

        ContractExecutionResult predecessor = new ContractExecutionResult(CONTRACTID, Sha256Hash.ZERO_HASH,
                new Transaction(PARAMS), Sha256Hash.ZERO_HASH, Set.of(), Set.of(), 0L, Set.of(), Set.of(), 9);
        predecessor.setConfirmed(true);
        predecessor.setSpent(false);
        ContractBlockStore.of(store).insertContractResult(predecessor, predecessorKey);
        // The forward path sets the result height/confirmation and spends the
        // predecessor with explicit updates; the insert is ON CONFLICT DO
        // NOTHING and cannot restore those fields after a rollback.
        ContractBlockStore.of(store).updateContractresultChainlength(resultKey, 10);
        ContractBlockStore.of(store).updateContractResultConfirmed(resultKey, true);
        ContractBlockStore.of(store).updateContractResultSpent(predecessorKey, resultKey, true);
    }

    private static String jdbcUrl() {
        return "jdbc:postgresql://" + HOST + ":" + PORT + "/" + SCRATCH_DB;
    }

    private static Connection openOrSkip() {
        try {
            return DriverManager.getConnection("jdbc:postgresql://" + HOST + ":" + PORT + "/postgres", USER,
                    PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("no PostgreSQL at " + HOST + ":" + PORT + ": " + e.getMessage());
            throw new IllegalStateException(e);
        }
    }
}
