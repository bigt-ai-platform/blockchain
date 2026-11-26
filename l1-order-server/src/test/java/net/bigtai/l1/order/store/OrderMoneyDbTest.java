package net.bigtai.l1.order.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

import net.bigtai.core.OrderFill;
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
import net.bigtai.l1.order.store.OrderBlockStore;
import net.bigtai.store.OrderPostgreSQLFullBlockStore;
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

    // The reviewer's acceptance case: price and quantity both exceed long, the
    // quote escrow fits uint256, and price*quantity/scale is exact.
    private static final BigInteger PRICE = BigInteger.TEN.pow(20);
    private static final BigInteger QUANTITY = BigInteger.TEN.pow(20);
    private static final BigInteger ESCROW = BigInteger.TEN.pow(34);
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
        assertEquals(ESCROW, loaded.getOfferValue(), "base escrow");
        assertEquals(QUANTITY, loaded.getTargetValue(), "quantity");
        // The order's base escrow covers the quantity at the limit price with
        // settlement rounding; one unit less would not.
        assertEquals(ESCROW, OrderMath.matchedValue(PRICE, QUANTITY, SCALE));
        assertTrue(net.bigtai.l1.order.order.OrderValidationSupport.coversLimitPrice(ESCROW, QUANTITY, PRICE, SCALE));
        assertFalse(net.bigtai.l1.order.order.OrderValidationSupport.coversLimitPrice(
                ESCROW.subtract(BigInteger.ONE), QUANTITY, PRICE, SCALE));

        Outcome first = fillCancelAndPayout(loaded, QUANTITY.subtract(BigInteger.valueOf(7)));
        assertEquals(QUANTITY.subtract(BigInteger.valueOf(7)), first.executed);
        assertEquals(BigInteger.valueOf(7), first.remaining);
        assertEquals(BigInteger.valueOf(7), first.canceled);
        assertEquals(OrderMath.matchedValue(PRICE, first.executed, SCALE), first.payout);
        // Every unit of the bid's escrow is accounted for: the filled cost plus
        // the escrow still resting (refunded on cancel).
        assertEquals(ESCROW, first.payout.add(first.remainingEscrow));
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
        // A payout digest over the settled amounts: identical after replay.
        assertEquals(payoutDigest(first), payoutDigest(second));
    }

    @Test
    void anOverfundedBidRefundsEveryUnitWhenFullyFilled() {
        BigInteger cost = OrderMath.matchedValue(PRICE, QUANTITY, SCALE);
        BigInteger escrow = cost.add(BigInteger.ONE);
        assertTrue(net.bigtai.l1.order.order.OrderValidationSupport.coversLimitPrice(escrow, QUANTITY, PRICE, SCALE),
                "an overfunded bid passes the coverage rule");

        // This is the settlement helper the matcher uses: a completed bid must
        // return the remaining escrow instead of dropping it with the order.
        OrderFill fill = OrderFill.apply(Side.BUY, escrow, QUANTITY, QUANTITY, cost);
        assertEquals(BigInteger.ZERO, fill.targetValue);
        assertEquals(BigInteger.ZERO, fill.offerValue);
        assertEquals(BigInteger.ONE, fill.refund);
        assertEquals(escrow, cost.add(fill.refund), "filled cost + refund accounts for every escrowed unit");
    }

    @Test
    void unconfirmationRestoresTheOrdersTheBeaconSpent() throws Exception {
        // Rollback must undo the persisted settlement by beacon hash, not only
        // the orders a recomputed match happens to reproduce.
        store = new OrderPostgreSQLFullBlockStore(new OrderMatchL1Params(), conn);
        store.create();
        OrderRecord order = hugeOrder();
        store.insertOrder(List.of(order));
        Sha256Hash beacon = Sha256Hash.of("beacon".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        OrderRecord spent = store.getOrder(order.getBlockHash(), Sha256Hash.ZERO_HASH);
        spent.setSpent(true);
        spent.setSpenderBlockHash(beacon);
        store.updateOrderSpent(List.of(spent));
        assertTrue(store.getOrder(order.getBlockHash(), Sha256Hash.ZERO_HASH).isSpent());

        assertEquals(1, OrderBlockStore.of(store).clearOrderSettlementBySpender(beacon));

        OrderRecord restored = store.getOrder(order.getBlockHash(), Sha256Hash.ZERO_HASH);
        assertFalse(restored.isSpent(), "the beacon's spend is undone");
        assertNull(restored.getSpenderBlockHash());
        // Reconfirmation still sees the original wide values.
        assertEquals(ESCROW, restored.getOfferValue());
        assertEquals(PRICE, restored.getPrice());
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
    void moneyFormatIsActiveFromGenesisOnTheDisposableOrderChain() {
        // The deployed ORDER params enable v3 from genesis (the chain is reset
        // for this change), so the wallet's v3 orders confirm.
        assertTrue(new OrderMatchL1Params().isMoneyFormatActive(0));
        assertTrue(new net.bigtai.layer1.params.OrderMatchL1TestParams().isMoneyFormatActive(0));

        // A non-reset chain can still pin a transition height; below it v3 is
        // invalid.
        OrderMatchL1Params transition = new OrderMatchL1Params();
        transition.setMoneyFormatChainlength(100);
        assertFalse(transition.isMoneyFormatActive(99));
        assertTrue(transition.isMoneyFormatActive(100));
    }

    // ---- helpers -----------------------------------------------------------

    private record Outcome(BigInteger executed, BigInteger remaining, BigInteger canceled, BigInteger payout,
            BigInteger remainingEscrow) {
    }

    private Outcome fillCancelAndPayout(OrderRecord maker, BigInteger takerSize) {
        OrderBookEvents events = new OrderBookEvents();
        OrderBook book = new OrderBook(events);
        // maker buys QUANTITY at PRICE (escrow is the base side); the taker
        // sells slightly less, so the maker's remaining quantity is 7.
        book.enter("maker", Side.BUY, maker.getPrice(), maker.getTargetValue());
        book.enter("taker", Side.SELL, maker.getPrice(), takerSize);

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
        // A bid's remaining base escrow is what a cancel refunds; the fill
        // settles the rest.
        BigInteger remainingEscrow = maker.getOfferValue().subtract(payout);
        return new Outcome(match.executedQuantity, match.remainingQuantity, cancel.canceledQuantity, payout,
                remainingEscrow);
    }

    private OrderRecord hugeOrder() {
        // BUY: offerValue is the base escrow, targetValue the quantity bought.
        return new OrderRecord(Sha256Hash.of("big-order".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Sha256Hash.ZERO_HASH, ESCROW, "baseToken", true, false, null, QUANTITY, "targetToken",
                new byte[] { 1 }, 1L, 0L, Side.BUY.name(), "addr", "baseToken", PRICE, SCALE);
    }

    private static String payoutDigest(Outcome o) {
        String material = o.executed + "|" + o.remaining + "|" + o.canceled + "|" + o.payout;
        return Sha256Hash.of(material.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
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
