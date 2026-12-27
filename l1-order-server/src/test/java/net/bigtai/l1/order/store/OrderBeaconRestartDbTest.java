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
import net.bigtai.core.KeyValue;
import net.bigtai.core.OrderCancel;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.l1.contract.confirmation.L1ContractExecutionConfirmation;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.l1.contract.handler.ContractConnectHelper;
import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.l1.contract.executor.ContractExecutorRegistry;
import net.bigtai.l1.order.order.OrderMatchingConfirmation;
import net.bigtai.l1.prediction.contract.PredictionContractExecutor;
import net.bigtai.layer1.handler.OrderCancelHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.service.base.handler.ContractExecutionExtensionRegistry;
import net.bigtai.layer1.params.OrderMatchL1Params;
import net.bigtai.ordermatch.MatchResult;
import net.bigtai.ordermatch.OrderBookEvents;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.OrderMatchingResult;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.BranchFactTestSupport;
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
    private static final String PRED_YES = "0cc1";
    private static final String PRED_NO = "0cc2";
    private static final BigInteger PRED_SUPPLY = new BigInteger("1000");
    private static final BigInteger PRED_COLLATERAL = new BigInteger("100");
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
            // This fixture seeds the order row directly and uses synthetic
            // blocks without a derivable branch anchor. Register an explicit
            // connect handler so the fail-closed connect path sees the same
            // stateful handler shape as production without re-deriving the
            // fixture row from a synthetic branch.
            handlerRegistry().register(BlockType.BLOCKTYPE_ORDER_OPEN,
                    new net.bigtai.server.service.base.handler.BlockTypeHandler() {
                        @Override
                        public void connect(
                                net.bigtai.server.service.base.handler.SolidityContext ctx) {
                        }
                    });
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

        @Override
        public ServiceBaseConnect newServiceBaseConnect() {
            return new TestService();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        reset(CACHE);
        OrderConfirmationExtensionRegistry.clear();
        ContractExecutionExtensionRegistry.clear();
        OrderConfirmationExtensionRegistry.register(new OrderMatchingConfirmation());
        ContractExecutorRegistry.register(PredictionContractExecutor.CLASSNAME,
                new PredictionContractExecutor());
        ContractExecutionExtensionRegistry.register(new L1ContractExecutionConfirmation());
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
        ContractExecutionExtensionRegistry.clear();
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
        // The combined fixture must exercise the hardened rules: prediction
        // rollback restores the event funding and the checkpoint predecessor
        // only at/above activation.
        TestService service = new TestService(HARDENED);
        long nowMs = System.currentTimeMillis();
        String beneficiary = "beneficiary";
        net.bigtai.core.PQKey buyerKey = net.bigtai.core.PQKey.createNew();
        net.bigtai.core.PQKey sellerKey = net.bigtai.core.PQKey.createNew();

        // Previous reward block.
        Block prevBeacon = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction prevTx = new Transaction(PARAMS);
        prevTx.setData(new RewardInfo(Sha256Hash.ZERO_HASH, Set.of(), 9).toByteArray());
        prevBeacon.addTransaction(prevTx);
        store.put(prevBeacon);
        store.insertReward(prevBeacon.getHash(), Sha256Hash.ZERO_HASH, 9);
        store.updateRewardConfirmed(prevBeacon.getHash(), true);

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
        markConfirmedBy(transfer, prevBeacon, 9);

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

        // Funded prediction market events carried by the beacon: a create
        // (escrows one complete set of outcome tokens) and a split (burns BIG
        // collateral and pays out one of every outcome). Both are authenticated
        // by the owner key so the hardener's rules apply.
        insertPredictionTokens();
        PQKey marketOwner = PQKey.createNew();
        Script marketScript = ScriptBuilder.createOutputScript(marketOwner);
        String marketAddress = marketOwner.toAddressString(PARAMS);

        Block predictionFunding = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction predictionFundingTx = new Transaction(PARAMS);
        predictionFundingTx.addInput(anchor,
                Sha256Hash.of("prediction-funding-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new Script(new byte[] {}));
        predictionFundingTx.addOutput(new Coin(PRED_SUPPLY, Utils.HEX.decode(PRED_YES)), marketScript);
        predictionFundingTx.addOutput(new Coin(PRED_SUPPLY, Utils.HEX.decode(PRED_NO)), marketScript);
        // The split declares PRED_COLLATERAL, so its BIG funding also covers
        // the attached native fee.
        predictionFundingTx.addOutput(new Coin(PRED_COLLATERAL.add(
                java.math.BigInteger.valueOf(PARAMS.getDefaultFee())),
                Utils.HEX.decode(BIG)), marketScript);
        predictionFunding.addTransaction(predictionFundingTx);
        store.put(predictionFunding);
        service.connectUTXOs(predictionFunding, store);
        markConfirmedBy(predictionFunding, prevBeacon, 9);

        ContractEventInfo createInfo = new ContractEventInfo(CONTRACTID, PRED_SUPPLY, PRED_YES, marketAddress, null,
                null, "{\"action\":\"create\"}");
        Transaction createTx = new Transaction(PARAMS);
        createTx.addInput(predictionFunding.getHash(), predictionFundingTx.getHash(), 0, new Script(new byte[] {}));
        createTx.addInput(predictionFunding.getHash(), predictionFundingTx.getHash(), 1, new Script(new byte[] {}));
        createTx.setDataClassName("ContractEventInfo");
        createTx.setData(createInfo.toByteArray());
        signFirstInput(createTx, marketOwner, marketScript);
        Block createEvent = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        createEvent.addTransaction(createTx);
        store.put(createEvent);
        ContractConnectHelper.connectContractEvent(createEvent, store);

        ContractEventInfo splitInfo = new ContractEventInfo(CONTRACTID, PRED_COLLATERAL, BIG, marketAddress, null,
                null, "{\"action\":\"split\"}");
        Transaction splitTx = new Transaction(PARAMS);
        splitTx.addInput(predictionFunding.getHash(), predictionFundingTx.getHash(), 2, new Script(new byte[] {}));
        splitTx.setDataClassName("ContractEventInfo");
        splitTx.setData(splitInfo.toByteArray());
        signFirstInput(splitTx, marketOwner, marketScript);
        Block splitEvent = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        splitEvent.addTransaction(splitTx);
        store.put(splitEvent);
        ContractConnectHelper.connectContractEvent(splitEvent, store);
        Sha256Hash createHash = createEvent.getHash();
        Sha256Hash splitHash = splitEvent.getHash();

        RewardInfo rewardInfo = new RewardInfo(prevBeacon.getHash(),
                Set.of(transfer.getHash(), orderBlockHash, createHash, splitHash), 10);
        Block beacon = Block.setBlock7(PARAMS, prevBeacon.getHash(), prevBeacon.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction beaconTx = new Transaction(PARAMS);
        beaconTx.setData(rewardInfo.toByteArray());
        beacon.addTransaction(beaconTx);
        store.put(beacon);
        store.insertReward(beacon.getHash(), prevBeacon.getHash(), 10);
        BlockWrap beaconWrap = new BlockWrap(beacon,
                BlockEvaluation.build(beacon.getHash(), 0, 10, 0, 0, 2, true), PARAMS);

        // Derive the accepted set with the production selector (the funding
        // transfer is confirmed earlier; the order and event are new work).
        List<Sha256Hash> selected = SettlementReferences.select(rewardInfo.getBlocks(), store, 10);
        assertEquals(Set.of(orderBlockHash, createHash, splitHash), new HashSet<>(selected),
                "production selection accepts the order and both prediction events, not the historical transfers");
        Set<Sha256Hash> accepted = new HashSet<>(selected);
        service.recordSettlementReferences(beacon.getHash(), accepted, store);
        service.beginSettlement(beacon.getHash());

        // Preview the deterministic payout before the production entry point
        // runs; generateOrderMatching is read-only.
        OrderMatchingResult first = service.generateOrderMatching(beacon, rewardInfo, store);
        Sha256Hash payoutHash = first.getOutputTx().getHash();
        // The production solidify pass materialises the virtual payout outputs
        // before confirmReward/confirmBlocksSorted; reproduce that step so the
        // beacon entry point has the same pre-state as a live node.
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

        // Production beacon entry point: confirmReward + the registered order
        // and prediction extensions in one pass.
        service.confirmBlocksSorted(store, 10, List.of(beaconWrap), new HashSet<>());
        service.endSettlement();
        assertTrue(store.getOrder(orderBlockHash, Sha256Hash.ZERO_HASH).isSpent(),
                "the new order is spent by the forward confirmation");
        assertTrue(store.getBlockEvaluationsByhashs(beacon.getHash()).isConfirmed());
        assertEquals(beacon.getHash(), store.getMaxConfirmedReward().getBlockHash(),
                "the beacon becomes the confirmed head");
        assertEquals(prevBeacon.getHash(), store.getRewardPrevBlockHash(beacon.getHash()),
                "the beacon records its reward predecessor");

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

        // Forward prediction state: the registered extension wrote the real
        // market checkpoint and a payout transaction with one output per
        // outcome during the production confirm above.
        Sha256Hash resultKey = contractResultKey(beacon.getHash(), CONTRACTID);
        Contractresult predictionForward = ContractBlockStore.of(store).getContractresult(resultKey);
        assertNotNull(predictionForward);
        assertTrue(predictionForward.isConfirmed(), "the beacon confirms the prediction result");
        Sha256Hash predictionPayoutHash = predictionPayoutHash(predictionForward);
        Map<Long, Outpoint> predictionUtxosBefore = payoutUtxos(beacon.getHash(), predictionPayoutHash);
        assertEquals(2, predictionUtxosBefore.size(),
                "the split pays one output of every outcome");
        assertEquals(Set.of(PRED_YES, PRED_NO), new HashSet<>(
                predictionUtxosBefore.values().stream().map(Outpoint::token).toList()));
        for (Outpoint outpoint : predictionUtxosBefore.values()) {
            assertEquals(PRED_COLLATERAL, outpoint.value(),
                    "the split pays exactly the burned collateral in each outcome");
            assertEquals(Utils.HEX.encode(marketScript.getProgram()), outpoint.script(),
                    "the payout reaches the authenticated owner's destination");
        }

        // Restart: close the store/connection and reopen from the database. The
        // in-memory settlement context is gone; only the persisted record
        // remains.
        store.close();
        store = null;
        conn.close();
        conn = DriverManager.getConnection(jdbcUrl(), USER, PASSWORD);
        store = new OrderPostgreSQLFullBlockStore(PARAMS, conn);
        TestService restarted = new TestService(HARDENED);

        OrderMatchingResult replay = restarted.generateOrderMatching(beacon, rewardInfo, store);
        assertEquals(payoutHash, replay.getOutputTx().getHash(), "rollback reproduces the payout hash");
        assertEquals(beacon.getHash(), store.getMaxConfirmedReward().getBlockHash(),
                "the confirmed head survives the restart");
        assertEquals(prevBeacon.getHash(), store.getRewardPrevBlockHash(beacon.getHash()),
                "the predecessor link survives the restart");

        // A missing dependency between the two feature unwinds must abort the
        // WHOLE beacon unwind, not leave the order spend cleared while the
        // prediction checkpoint/result is still advanced.
        BlockEvaluation createEvaluation = store.getBlockEvaluationsByhashs(createHash);
        try (PreparedStatement delete = conn.prepareStatement("DELETE FROM blocks WHERE hash = ?")) {
            delete.setBytes(1, createHash.getBytes());
            delete.executeUpdate();
        }
        restarted.beginSettlement(beacon.getHash());
        try {
            assertThrows(net.bigtai.exception.VerificationException.L1RollbackDependencyException.class,
                    () -> restarted.unconfirmBlocksSorted(store, Set.of(beaconWrap), new HashSet<>()),
                    "a missing prediction dependency aborts the combined unwind");
        } finally {
            restarted.endSettlement();
        }
        assertTrue(store.getBlockEvaluationsByhashs(beacon.getHash()).isConfirmed(),
                "the failed unwind did not unconfirm the beacon");
        assertEquals(beacon.getHash(), store.getMaxConfirmedReward().getBlockHash(),
                "the failed unwind did not move the confirmed head");
        assertEquals(prevBeacon.getHash(), store.getRewardPrevBlockHash(beacon.getHash()));
        assertTrue(store.getOrder(orderBlockHash, Sha256Hash.ZERO_HASH).isSpent(),
                "the order spend was rolled back with the rest of the failed unwind");
        assertTrue(ContractBlockStore.of(store).getContractresult(resultKey).isConfirmed(),
                "the prediction result was not partially unwound");
        assertTrue(store.getTransactionOutput(predictionFunding.getHash(), predictionFundingTx.getHash(), 0)
                .isSpent(), "the event funding was not partially released");
        assertEquals(1, matchingRows(payoutHash), "the ticker still points at the confirmed fill");

        // Restore the missing block and retry the same production unwind.
        store.put(createEvent);
        store.updateBlockEvaluationSolid(createHash, createEvaluation.getSolid());
        store.updateBlockEvaluationChainlength(createHash, createEvaluation.getChainlength());
        store.updateBlockEvaluationConfirmed(createHash, createEvaluation.isConfirmed());

        restarted.beginSettlement(beacon.getHash());
        try {
            restarted.unconfirmBlocksSorted(store, Set.of(beaconWrap), new HashSet<>());
        } finally {
            restarted.endSettlement();
        }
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
        assertEquals(prevBeacon.getHash(), store.getMaxConfirmedReward().getBlockHash(),
                "the unwind restores the predecessor as the head");

        Contractresult rolledBack = ContractBlockStore.of(store).getContractresult(resultKey);
        assertFalse(rolledBack.isConfirmed(), "the discarded-branch prediction result is unconfirmed");
        assertEquals(-1, rolledBack.getRewardchainlength());
        assertFalse(store.getTransactionOutput(beacon.getHash(), predictionPayoutHash, 0).isConfirmed(),
                "the payout output is unconfirmed with its beacon");
        assertFalse(store.getTransactionOutput(predictionFunding.getHash(), predictionFundingTx.getHash(), 0)
                .isSpent(), "rollback restores the create event's funding");
        assertFalse(store.getTransactionOutput(predictionFunding.getHash(), predictionFundingTx.getHash(), 2)
                .isSpent(), "rollback restores the split event's funding");

        // Reconfirm: same payout hash, same virtual UTXOs, rows and events.
        OrderMatchingResult again = restarted.generateOrderMatching(beacon, rewardInfo, store);
        assertEquals(payoutHash, again.getOutputTx().getHash(), "reconfirmation reproduces the payout hash");
        assertTrue(again.getSpentOrders().stream().anyMatch(o -> o.getBlockHash().equals(orderBlockHash)),
                "the new order is part of the reconfirmed match");
        restarted.beginSettlement(beacon.getHash());
        try {
            restarted.confirmBlocksSorted(store, 10, List.of(beaconWrap), new HashSet<>());
        } finally {
            restarted.endSettlement();
        }
        assertEquals(beacon.getHash(), store.getMaxConfirmedReward().getBlockHash(),
                "reconfirmation advances the head again");
        assertEquals(prevBeacon.getHash(), store.getRewardPrevBlockHash(beacon.getHash()));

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

        // Prediction replay must reproduce the first settlement exactly: the
        // same result, payout hash and virtual UTXOs, with the same funding
        // spent once.
        Contractresult predictionReplayed = ContractBlockStore.of(store).getContractresult(resultKey);
        assertTrue(predictionReplayed.isConfirmed());
        assertEquals(predictionPayoutHash, predictionPayoutHash(predictionReplayed),
                "reconfirmation reproduces the prediction payout hash");
        assertEquals(predictionUtxosBefore, payoutUtxos(beacon.getHash(), predictionPayoutHash),
                "the prediction payout UTXOs are unchanged after reconfirmation");
        assertTrue(store.getTransactionOutput(predictionFunding.getHash(), predictionFundingTx.getHash(), 0)
                .isSpent(), "the create event's funding is spent again");
        assertTrue(store.getTransactionOutput(predictionFunding.getHash(), predictionFundingTx.getHash(), 2)
                .isSpent(), "the split event's funding is spent again");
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
        prevTx.setData(new RewardInfo(Sha256Hash.ZERO_HASH, Set.of(), 9).toByteArray());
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

        // The earlier beacon confirms the cancellation and carries a readable
        // reward ancestry summary, matching production confirmation.
        prevTx.setData(new RewardInfo(Sha256Hash.ZERO_HASH, Set.of(cancelBlock.getHash()), 9).toByteArray());
        prevBeacon.invalidateTransactionHashes();
        store.put(prevBeacon);
        store.insertReward(prevBeacon.getHash(), Sha256Hash.ZERO_HASH, 9);
        store.updateRewardConfirmed(prevBeacon.getHash(), true);
        BranchFactTestSupport.recordConfirmed(prevBeacon, List.of(cancelBlock), store);
        markConfirmedBy(transfer, prevBeacon, 9);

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
        prevTx.setData(new RewardInfo(Sha256Hash.ZERO_HASH, Set.of(), 9).toByteArray());
        prevBeacon.addTransaction(prevTx);
        store.put(prevBeacon);
        store.insertReward(prevBeacon.getHash(), Sha256Hash.ZERO_HASH, 9);
        store.updateRewardConfirmed(prevBeacon.getHash(), true);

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
        markConfirmedBy(transfer, prevBeacon, 9);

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
        store.updateRewardConfirmed(ancestor.getHash(), true);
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
        markConfirmedBy(transfer, ancestor, 1);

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
        net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry reorgRegistry =
                new net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry();
        reorgRegistry.register(BlockType.BLOCKTYPE_ORDER_OPEN,
                new net.bigtai.server.service.base.handler.BlockTypeHandler() {
                    @Override
                    public void connect(net.bigtai.server.service.base.handler.SolidityContext ctx) {
                    }
                });
        ServiceVerifyReward verifier = new ServiceVerifyReward(null, PARAMS, CACHE, null, pool,
                reorgRegistry) {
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
                verifier, deferredCandidate, new java.util.ArrayList<>());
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
                () -> BlockStoreService.adoptBranchInOwnedBatch(store, PARAMS, verifier, candidate,
                        new java.util.ArrayList<>()),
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
                    () -> BlockStoreService.adoptBranchInOwnedBatch(store, PARAMS, verifier, candidate,
                        new java.util.ArrayList<>()),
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
                () -> BlockStoreService.adoptBranchInOwnedBatch(store, PARAMS, verifier, candidate,
                        new java.util.ArrayList<>()),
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
        // The order-settlement ancestry index reads every ancestor's RewardInfo
        // header, so the fixture's parent must be a real reward beacon rooted at
        // genesis (a raw placeholder payload is correctly rejected as unreadable).
        Block settlementGenesis = net.bigtai.core.UtilGeneseBlock.createGenesis(HARDENED);
        store.put(settlementGenesis);
        Transaction prevTx = new Transaction(HARDENED);
        prevTx.setData(new RewardInfo(settlementGenesis.getHash(), Set.of(), 1).toByteArray());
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

    private void markConfirmedBy(Block block, Block beacon, long chainlength) throws Exception {
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationSolid(block.getHash(), 2);
        store.updateBlockEvaluationConfirmedBatch(List.of(block.getHash()), List.of(chainlength),
                List.of(beacon.getHash()));
    }

    private static void signFirstInput(Transaction tx, PQKey key, Script script) {
        Sha256Hash sighash = tx.hashForSignature(0, script.getProgram(), Transaction.SigHash.ALL, false);
        tx.getInputs().get(0).setScriptSig(ScriptBuilder.createInputScriptForPQ(key.sign(sighash), key));
    }

    private static Sha256Hash predictionPayoutHash(Contractresult result) {
        return new ContractExecutionResult().parseChecked(result.getContractExecutionResult()).getOutputTxHash();
    }

    private void insertPredictionTokens() throws Exception {
        Token contract = new Token(CONTRACTID, "Prediction");
        contract.setAmount(BigInteger.ONE);
        contract.setDomainNameBlockHash(Sha256Hash.ZERO_HASH.toString());
        TokenKeyValues values = new TokenKeyValues();
        put(values, "classname", PredictionContractExecutor.CLASSNAME);
        put(values, "S", PRED_SUPPLY.toString());
        put(values, "collateralTokenid", BIG);
        put(values, "yesTokenid", PRED_YES);
        put(values, "noTokenid", PRED_NO);
        put(values, "resolutionTimeSec", "1000");
        put(values, "disputeWindowSec", "100");
        put(values, "autoInvalidSec", "500");
        put(values, "committee", base58Address() + "," + base58Address() + "," + base58Address());
        contract.setTokenKeyValues(values);
        store.insertToken(Sha256Hash.of("prediction-contract-token".getBytes(StandardCharsets.UTF_8)), contract);

        for (String outcome : List.of(PRED_YES, PRED_NO)) {
            Token token = new Token(outcome, outcome);
            token.setAmount(PRED_SUPPLY);
            token.setTokenstop(true);
            token.setDomainNameBlockHash(Sha256Hash.ZERO_HASH.toString());
            store.insertToken(Sha256Hash.of((outcome + "-token").getBytes(StandardCharsets.UTF_8)), token);
        }
    }

    private static String base58Address() {
        return new net.bigtai.core.ECKey().toAddress(PARAMS).toBase58();
    }

    private static void put(TokenKeyValues values, String key, String value) {
        KeyValue kv = new KeyValue();
        kv.setKey(key);
        kv.setValue(value);
        values.addKeyvalue(kv);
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
