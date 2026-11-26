package net.bigtai.l1.order.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.OrderLimits;
import net.bigtai.core.OrderMath;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.layer1.params.OrderMatchL1Params;
import net.bigtai.ordermatch.OrderBookEvents;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.utils.OrderBook;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * End-to-end money test for one ORDER trade whose price and quantity both
 * exceed {@code Long.MAX_VALUE}: persist the order, partially fill it, cancel
 * the remainder, replay the same operations from the re-read row, and compare
 * exact amounts and payouts. Also proves the 1 .. 2^256-1 bound and that L0's
 * schema is not widened.
 *
 * <p>Runs against a scratch PostgreSQL database and is skipped when no server
 * is reachable (same convention as {@code AdditiveSchemaMigrationDbTest}).</p>
 */
class OrderMoneyDbTest {

    private static final String SCRATCH_DB = "bigtangle_order_money_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final BigInteger PRICE = BigInteger.ONE.shiftLeft(200);
    private static final BigInteger QUANTITY = BigInteger.ONE.shiftLeft(190);
    private static final int SCALE = 6;

    private Connection conn;
    private PostgreSQLFullBlockStore store;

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
    void bigTradePersistsFillsCancelsAndReplaysIdentically() throws Exception {
        store = newOrderStore();
        OrderRecord order = hugeOrder();
        store.insertOrder(List.of(order));

        OrderRecord loaded = store.getOrder(order.getBlockHash(), Sha256Hash.ZERO_HASH);
        assertNotNull(loaded, "ORDER store must return the persisted order");
        assertEquals(PRICE, loaded.getPrice());
        assertEquals(QUANTITY, loaded.getOfferValue());
        assertEquals(QUANTITY.subtract(BigInteger.ONE), loaded.getTargetValue());

        Outcome first = fillCancelAndPayout(loaded, QUANTITY.subtract(BigInteger.valueOf(7)));
        assertEquals(QUANTITY.subtract(BigInteger.valueOf(7)), first.executed);
        assertEquals(BigInteger.valueOf(7), first.remaining);
        assertEquals(BigInteger.valueOf(7), first.canceled);
        assertEquals(OrderMath.matchedValue(PRICE, first.executed, SCALE), first.payout);
        assertTrue(first.payout.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0,
                "the payout itself is above Long.MAX_VALUE");

        // Replay: the same row read again must produce byte-identical fills and
        // the same payout. This is the deterministic recomputation a validator
        // does when it re-executes the same block.
        OrderRecord replayed = store.getOrder(order.getBlockHash(), Sha256Hash.ZERO_HASH);
        Outcome second = fillCancelAndPayout(replayed, QUANTITY.subtract(BigInteger.valueOf(7)));
        assertEquals(first.executed, second.executed);
        assertEquals(first.remaining, second.remaining);
        assertEquals(first.canceled, second.canceled);
        assertEquals(first.payout, second.payout);
    }

    @Test
    void maximumValueIsAcceptedAndOneAboveIsRejected() {
        assertTrue(OrderLimits.isValid(OrderLimits.MAX));
        assertTrue(OrderLimits.isValid(BigInteger.ONE));
        assertFalse(OrderLimits.isValid(OrderLimits.MAX.add(BigInteger.ONE)), "2^256 must be rejected");
        assertFalse(OrderLimits.isValid(BigInteger.ZERO));
        assertFalse(OrderLimits.isValid(BigInteger.valueOf(-1)));
        // The same shared bound is what both mempool and block validation call.
        assertTrue(net.bigtai.l1.order.order.OrderValidationSupport.isValidAmount(OrderLimits.MAX));
        assertFalse(net.bigtai.l1.order.order.OrderValidationSupport
                .isValidAmount(OrderLimits.MAX.add(BigInteger.ONE)));
    }

    @Test
    void orderSchemaIsWidenedButL0SchemaIsNot() throws Exception {
        // L0: fresh schema stays bigint, and the startup migration must not touch it.
        store = newStore(TestParams.get());
        assertEquals("bigint", columnType("orders", "offercoinvalue"));
        assertEquals("bigint", columnType("orders", "price"));
        store.updateDatabse();
        assertEquals("bigint", columnType("orders", "offercoinvalue"), "L0 must not be migrated");
        assertEquals("bigint", columnType("orders", "price"), "L0 must not be migrated");
        // The store closes its connection; reopen for the ORDER migration step.
        store.close();
        store = null;
        conn.close();
        conn = DriverManager.getConnection(jdbcUrl(), USER, PASSWORD);

        // ORDER: a database created by an older (bigint) release is widened on open.
        store = new PostgreSQLFullBlockStore(new OrderMatchL1Params(), conn);
        store.updateDatabse();
        assertEquals("numeric", columnType("orders", "offercoinvalue"));
        assertEquals("numeric", columnType("orders", "price"));
        assertEquals("numeric", columnType("matching", "executedquantity"));
        assertEquals("numeric", columnType("matching", "price"));
    }

    @Test
    void moneyFormatIsHeightGated() {
        OrderMatchL1Params params = new OrderMatchL1Params();
        params.setMoneyFormatChainlength(100);
        assertFalse(params.isMoneyFormatActive(99));
        assertTrue(params.isMoneyFormatActive(100));
        assertTrue(params.isMoneyFormatActive(101));
    }

    // ---- helpers -----------------------------------------------------------

    private record Outcome(BigInteger executed, BigInteger remaining, BigInteger canceled, BigInteger payout) {
    }

    private Outcome fillCancelAndPayout(OrderRecord maker, BigInteger takerSize) {
        OrderBookEvents events = new OrderBookEvents();
        OrderBook book = new OrderBook(events);
        // maker sells QUANTITY at PRICE; the taker buys slightly less.
        book.enter("maker", Side.SELL, maker.getPrice(), maker.getOfferValue());
        book.enter("taker", Side.BUY, maker.getPrice(), takerSize);

        OrderBookEvents.Match match = events.collect().stream()
                .filter(e -> e instanceof OrderBookEvents.Match)
                .map(e -> (OrderBookEvents.Match) e)
                .findFirst().orElseThrow();
        BigInteger payout = OrderMath.matchedValue(match.price, match.executedQuantity, SCALE);

        book.cancel("maker", BigInteger.ZERO);
        OrderBookEvents.Cancel cancel = events.collect().stream()
                .filter(e -> e instanceof OrderBookEvents.Cancel)
                .map(e -> (OrderBookEvents.Cancel) e)
                .findFirst().orElseThrow();
        return new Outcome(match.executedQuantity, match.remainingQuantity, cancel.canceledQuantity, payout);
    }

    private OrderRecord hugeOrder() {
        return new OrderRecord(Sha256Hash.of("big-order".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Sha256Hash.ZERO_HASH, QUANTITY, "offerToken", true, false, null,
                QUANTITY.subtract(BigInteger.ONE), "targetToken", new byte[] { 1 }, 1L, 0L, Side.SELL.name(),
                "addr", "targetToken", PRICE, SCALE);
    }

    private PostgreSQLFullBlockStore newOrderStore() throws Exception {
        return newStore(new OrderMatchL1Params());
    }

    private PostgreSQLFullBlockStore newStore(NetworkParameters params) throws Exception {
        PostgreSQLFullBlockStore s = new PostgreSQLFullBlockStore(params, conn);
        s.create();
        return s;
    }

    private String columnType(String table, String column) throws SQLException {
        try (PreparedStatement s = conn.prepareStatement(
                "SELECT data_type FROM information_schema.columns"
                        + " WHERE table_schema = current_schema() AND table_name = ? AND column_name = ?")) {
            s.setString(1, table);
            s.setString(2, column);
            try (ResultSet rs = s.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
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
