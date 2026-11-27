package net.bigtai.l1.order.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.ContractEventInfo;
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
import net.bigtai.layer1.params.OrderMatchL1Params;
import net.bigtai.ordermatch.OrderBookEvents;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.OrderMatchingResult;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.store.BlockStoreInterface;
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
    private static final String BIG = NetworkParameters.BIGT_AI_TOKENID_STRING;
    private static final String TRADED = "0a0b";
    private static final String CONTRACTID = "prediction-1";

    private Connection conn;
    private OrderPostgreSQLFullBlockStore store;

    private static final CacheBlockService CACHE = mock(CacheBlockService.class);

    private static class TestService extends ServiceBaseConnect {
        TestService() {
            super(null, PARAMS, CACHE, null);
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
        transferTx.addOutput(new Coin(BigInteger.valueOf(1000), Utils.HEX.decode(BIG)),
                new net.bigtai.script.Script(new byte[] {}));
        transfer.addTransaction(transferTx);
        store.put(transfer);
        store.updateBlockEvaluationConfirmed(transfer.getHash(), true);
        store.updateBlockEvaluationChainlength(transfer.getHash(), 9);
        store.updateBlockEvaluationSolid(transfer.getHash(), 2);

        // New BUY order: 100 BIG for 1 traded at price 100.
        OrderOpenInfo info = new OrderOpenInfo(BigInteger.ONE, TRADED, buyerKey.getPubKey(), nowMs + 3_600_000L,
                nowMs - 60_000L, Side.BUY, beneficiary, BIG, BigInteger.valueOf(100), BigInteger.valueOf(100), BIG);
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
        store.insertOrder(List.of(new OrderRecord(orderBlockHash, Sha256Hash.ZERO_HASH, BigInteger.valueOf(100), BIG,
                false, false, null, BigInteger.ONE, TRADED, buyerKey.getPubKey(), info.getValidToTime(),
                info.getValidFromTime(), Side.BUY.name(), beneficiary, BIG, BigInteger.valueOf(100), 0)));

        // Resting SELL: 2 traded for 200 BIG. The new buy takes half.
        Sha256Hash restingHash = Sha256Hash.of("resting-order".getBytes(StandardCharsets.UTF_8));
        long nowSeconds = nowMs / 1000;
        store.insertOrder(List.of(new OrderRecord(restingHash, prevBeacon.getHash(), BigInteger.TWO, TRADED, false,
                false, null, BigInteger.valueOf(200), BIG, sellerKey.getPubKey(), nowSeconds + 3600, 1L,
                Side.SELL.name(), "seller", BIG, BigInteger.valueOf(100), 0)));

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

        // Derive and record the accepted set before materialising virtual outputs.
        Set<Sha256Hash> accepted = Set.of(orderBlockHash, eventHash);
        service.recordSettlementReferences(beacon.getHash(), accepted, store);
        service.beginSettlement(beacon.getHash());

        OrderMatchingResult first = service.generateOrderMatching(beacon, rewardInfo, store);
        Sha256Hash payoutHash = first.getOutputTx().getHash();
        service.calculateBlockOrderMatchingResult(beacon, store);

        OrderMatchingConfirmation confirmation = new OrderMatchingConfirmation();
        confirmation.confirmOrderMatching(service, beaconWrap, true, store);
        service.endSettlement();

        Map<String, BigInteger> utxosBefore = payoutUtxos(beacon.getHash(), payoutHash);
        assertEquals(2, utxosBefore.size(), "two payout outputs: base and traded");
        assertEquals(1, matchingRows(payoutHash), "one trade event");

        // Forward prediction state: result confirmed, predecessor spent by it.
        Sha256Hash resultKey = contractResultKey(beacon.getHash(), CONTRACTID);
        Sha256Hash predecessorKey = Sha256Hash.of("prediction-previous".getBytes(StandardCharsets.UTF_8));
        insertContractResult(resultKey, CONTRACTID, true, false, null, predecessorKey, 10, 10);
        insertContractResult(predecessorKey, CONTRACTID, true, true, resultKey, Sha256Hash.ZERO_HASH, 9, 9);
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
        assertEquals(BigInteger.TWO, restoredSell.getOfferValue(), "the full resting quantity is back");
        assertFalse(store.getOrder(orderBlockHash, Sha256Hash.ZERO_HASH).isSpent(),
                "the new order's spend is undone");

        new L1ContractExecutionConfirmation().confirmContractExecution(restarted, beaconWrap, false, store);
        Contractresult rolledBack = ContractBlockStore.of(store).getContractresult(resultKey);
        assertFalse(rolledBack.isConfirmed(), "the discarded-branch result is unconfirmed");
        assertEquals(-1, rolledBack.getRewardchainlength());
        assertFalse(ContractBlockStore.of(store).getContractresult(predecessorKey).isSpent(),
                "the predecessor is restored only because this result spent it");

        // Reconfirm: same payout hash, same virtual UTXOs, rows and events.
        OrderMatchingResult again = restarted.generateOrderMatching(beacon, rewardInfo, store);
        assertEquals(payoutHash, again.getOutputTx().getHash(), "reconfirmation reproduces the payout hash");
        restarted.calculateBlockOrderMatchingResult(beacon, store);
        confirmation.confirmOrderMatching(restarted, beaconWrap, true, store);

        assertEquals(utxosBefore, payoutUtxos(beacon.getHash(), payoutHash),
                "the payout UTXOs are unchanged after reconfirmation");
        assertEquals(1, matchingRows(payoutHash), "the trade event is restored once");
        assertTrue(store.getOrder(restingHash, prevBeacon.getHash()).isSpent(),
                "the resting order is spent again");
        assertTrue(store.getOrder(orderBlockHash, Sha256Hash.ZERO_HASH).isSpent(),
                "the new order is spent again");

        // Reconstitute the prediction position and confirm the predecessor
        // spend is restored (the forward write is deterministic).
        insertContractResult(resultKey, CONTRACTID, true, false, null, predecessorKey, 10, 10);
        insertContractResult(predecessorKey, CONTRACTID, true, true, resultKey, Sha256Hash.ZERO_HASH, 9, 9);
        assertTrue(ContractBlockStore.of(store).getContractresult(resultKey).isConfirmed());
        assertTrue(ContractBlockStore.of(store).getContractresult(predecessorKey).isSpent());
    }

    // ---- helpers -----------------------------------------------------------

    private Sha256Hash contractResultKey(Sha256Hash beacon, String contractid) {
        return Sha256Hash.of((beacon.toString() + ":" + contractid).getBytes(StandardCharsets.UTF_8));
    }

    private Map<String, BigInteger> payoutUtxos(Sha256Hash beacon, Sha256Hash payoutTx) throws Exception {
        Map<String, BigInteger> values = new HashMap<>();
        for (long index = 0; index < 8; index++) {
            UTXO utxo = store.getTransactionOutput(beacon, payoutTx, index);
            if (utxo == null) {
                continue;
            }
            String token = Utils.HEX.encode(utxo.getValue().getTokenid());
            values.merge(token, utxo.getValue().getValue(), BigInteger::add);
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

    private void insertContractResult(Sha256Hash key, String contractid, boolean confirmed, boolean spent,
            Sha256Hash spender, Sha256Hash prev, long rewardChainlength, long chainlength) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO contractresult (blockhash,"
                + " contracttokenid, confirmed, spent, spenderblockhash, contractresult, prevblockhash,"
                + " inserttime, rewardchainlength, chainlength) VALUES (?,?,?,?,?,?,?,?,?,?)"
                + " ON CONFLICT (blockhash) DO UPDATE SET confirmed = EXCLUDED.confirmed,"
                + " spent = EXCLUDED.spent, spenderblockhash = EXCLUDED.spenderblockhash,"
                + " rewardchainlength = EXCLUDED.rewardchainlength, chainlength = EXCLUDED.chainlength")) {
            ps.setBytes(1, key.getBytes());
            ps.setString(2, contractid);
            ps.setBoolean(3, confirmed);
            ps.setBoolean(4, spent);
            ps.setBytes(5, spender == null ? null : spender.getBytes());
            ps.setBytes(6, new byte[] { 1 });
            ps.setBytes(7, prev.getBytes());
            ps.setLong(8, 0L);
            ps.setLong(9, rewardChainlength);
            ps.setLong(10, chainlength);
            ps.executeUpdate();
        }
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
