package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Transaction;
import net.bigtai.ordermatch.OrderBookEvents;
import net.bigtai.ordermatch.TradePair;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.utils.OrderBook;
import net.bigtai.store.BlockStoreInterface;

/**
 * Only a fill that moves at least one base unit is settled. A positive price
 * and quantity can still round the base leg to zero once the scale is larger
 * than {@code price * quantity}; settling it would hand the seller's tokens to
 * the buyer for nothing.
 */
class OrderFillValueTest {

    private static final String TRADED = "tradedToken";

    private final NetworkParameters params = new TestParams();

    private static class TestService extends ServiceBaseOrder {
        TestService(NetworkParameters params) {
            super(null, params, null, null);
        }

        @Override
        protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface store) {
        }

        @Override
        protected void connectUTXOs(Block block, BlockStoreInterface store) {
        }

        @Override
        protected void connectUTXOs(Block block, List<Transaction> transactions, BlockStoreInterface store) {
        }

        @Override
        public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface store) {
        }
    }

    private OrderRecord record(Side side, String offerToken, int decimals) {
        return new OrderRecord(Sha256Hash.of((side.name() + offerToken + decimals).getBytes()), Sha256Hash.ZERO_HASH,
                BigInteger.ONE, offerToken, false, false, null, BigInteger.ONE, side == Side.BUY ? TRADED : "base",
                new byte[] { 1 }, 2_000_000L, 1_000_000L, side.name(), "beneficiary", "base", BigInteger.ONE,
                decimals);
    }

    private Outcome settle(String baseToken, int decimals, int scale) throws Exception {
        OrderRecord restingSell = record(Side.SELL, TRADED, decimals);
        OrderRecord incomingBuy = record(Side.BUY, baseToken, decimals);

        OrderBookEvents events = new OrderBookEvents();
        OrderBook book = new OrderBook(events);
        // The book consults the same payability rule ServiceBaseOrder installs.
        net.bigtai.ordermatch.FillPolicy policy =
                (price, quantity) -> net.bigtai.core.OrderMath.movesBase(price, quantity, scale);
        book.enter("0", Side.SELL, BigInteger.ONE, BigInteger.ONE, policy);
        book.enter("1", Side.BUY, BigInteger.ONE, BigInteger.ONE, policy);

        TreeMap<TradePair, OrderBook> books = new TreeMap<>();
        books.put(new TradePair(TRADED, baseToken), book);

        ArrayList<OrderRecord> orderId2Order = new ArrayList<>();
        orderId2Order.add(restingSell);
        orderId2Order.add(incomingBuy);

        HashMap<Sha256Hash, OrderRecord> remaining = new HashMap<>();
        remaining.put(restingSell.getBlockHash(), restingSell);
        remaining.put(incomingBuy.getBlockHash(), incomingBuy);

        TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts = new TreeMap<>();
        Map<TradePair, List<OrderBookEvents.Event>> tradeEvents = new HashMap<>();

        new TestService(params).processOrderBook(payouts, remaining, orderId2Order, tradeEvents,
                books.entrySet().iterator().next());

        return new Outcome(payouts, remaining, tradeEvents, restingSell, incomingBuy);
    }

    private record Outcome(TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts,
            HashMap<Sha256Hash, OrderRecord> remaining,
            Map<TradePair, List<OrderBookEvents.Event>> events, OrderRecord sell, OrderRecord buy) {
    }

    @Test
    void aFillWhoseBaseLegRoundsToZeroIsNotSettled() throws Exception {
        // TestParams shifts a non-BIG base by 6 places, so decimals 2 gives
        // scale 8: floor(1 * 1 / 10^8) = 0 for a one-unit fill at price 1.
        Outcome outcome = settle("base", 2, 8);

        assertTrue(outcome.payouts.isEmpty(), "no value moves for a zero base leg");
        assertTrue(outcome.events.values().stream().flatMap(List::stream)
                .noneMatch(OrderBookEvents.Match.class::isInstance),
                "a skipped fill is not recorded as a trade");
        assertEquals(BigInteger.ONE, outcome.sell.getOfferValue(), "the seller keeps its tokens");
        assertEquals(BigInteger.ONE, outcome.buy.getTargetValue(), "the buyer keeps its escrow");
        assertTrue(outcome.remaining.containsKey(outcome.sell.getBlockHash()), "the sell stays resting");
        assertTrue(outcome.remaining.containsKey(outcome.buy.getBlockHash()), "the bid stays resting");
    }

    @Test
    void aSkippedSmallFillDoesNotConsumeTheAskForALaterPayableLot() {
        // Reviewer's scenario: a 2-unit ask at tick 5, then a 1-unit bid and a
        // 2-unit bid at tick 10, scale 1. The first fill (5*1/10) pays zero and
        // must not reduce the ask; the second buyer can then buy both units
        // (5*2/10 = 1).
        OrderBookEvents events = new OrderBookEvents();
        OrderBook book = new OrderBook(events);
        net.bigtai.ordermatch.FillPolicy policy =
                (price, quantity) -> net.bigtai.core.OrderMath.movesBase(price, quantity, 1);

        book.enter("ask", Side.SELL, BigInteger.valueOf(5), BigInteger.TWO, policy);
        book.enter("bid1", Side.BUY, BigInteger.TEN, BigInteger.ONE, policy);
        assertTrue(events.collect().stream().noneMatch(e -> e instanceof OrderBookEvents.Match),
                "the zero-value fill is not executed");

        book.enter("bid2", Side.BUY, BigInteger.TEN, BigInteger.TWO, policy);
        List<OrderBookEvents.Match> matches = events.collect().stream()
                .filter(OrderBookEvents.Match.class::isInstance)
                .map(OrderBookEvents.Match.class::cast)
                .toList();
        assertEquals(1, matches.size(), "only the payable fill is emitted");
        OrderBookEvents.Match match = matches.get(0);
        assertEquals("ask", match.restingOrderId);
        assertEquals("bid2", match.incomingOrderId);
        assertEquals(BigInteger.TWO, match.executedQuantity, "the second buyer gets both units");
        assertEquals(BigInteger.ZERO, match.remainingQuantity, "the ask is fully consumed");
    }

    @Test
    void aPayableFillIsSettledAndRecorded() throws Exception {
        // Native BIG has no price shift, so decimals 0 leaves scale 0 and the
        // one-unit fill moves one base unit.
        Outcome outcome = settle(NetworkParameters.BIGT_AI_TOKENID_STRING, 0, 0);

        assertFalse(outcome.payouts.isEmpty(), "a payable fill moves value");
        assertEquals(1, outcome.events.values().stream().flatMap(List::stream)
                .filter(OrderBookEvents.Match.class::isInstance).count(),
                "the settled fill is recorded once");
    }
}
