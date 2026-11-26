package net.bigtai.server.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Side;
import net.bigtai.ordermatch.OrderBookEvents;

/**
 * Quantities are money (BigInteger) all the way through the book; the price is
 * a bounded long tick. A value that does not fit in 64 bits must match exactly,
 * not truncate.
 */
class OrderBookBigIntegerTest {

    private static final BigInteger HUGE = BigInteger.ONE.shiftLeft(100);

    @Test
    void fullMatchOfAnAmountAboveLong() {
        OrderBookEvents events = new OrderBookEvents();
        OrderBook book = new OrderBook(events);

        book.enter("sell", Side.SELL, BigInteger.valueOf(100), HUGE);
        book.enter("buy", Side.BUY, BigInteger.valueOf(100), HUGE);

        List<OrderBookEvents.Event> matched = events.collect().stream()
                .filter(e -> e instanceof OrderBookEvents.Match).toList();
        assertEquals(1, matched.size());
        OrderBookEvents.Match match = (OrderBookEvents.Match) matched.get(0);
        assertEquals(HUGE, match.executedQuantity);
        assertEquals(BigInteger.ZERO, match.remainingQuantity);
        assertEquals(BigInteger.valueOf(100), match.price);
    }

    @Test
    void partialMatchKeepsTheExactRemainder() {
        OrderBookEvents events = new OrderBookEvents();
        OrderBook book = new OrderBook(events);

        BigInteger sellSize = HUGE;
        BigInteger buySize = HUGE.subtract(BigInteger.valueOf(7));
        book.enter("sell", Side.SELL, BigInteger.valueOf(100), sellSize);
        book.enter("buy", Side.BUY, BigInteger.valueOf(100), buySize);

        OrderBookEvents.Match match = events.collect().stream()
                .filter(e -> e instanceof OrderBookEvents.Match)
                .map(e -> (OrderBookEvents.Match) e)
                .findFirst().orElseThrow();
        assertEquals(buySize, match.executedQuantity);
        assertEquals(BigInteger.valueOf(7), match.remainingQuantity);

        // The rest of the sell is still resting and can be cancelled exactly.
        book.cancel("sell", BigInteger.ZERO);
        OrderBookEvents.Cancel cancel = events.collect().stream()
                .filter(e -> e instanceof OrderBookEvents.Cancel)
                .map(e -> (OrderBookEvents.Cancel) e)
                .findFirst().orElseThrow();
        assertEquals(BigInteger.valueOf(7), cancel.canceledQuantity);
    }

    @Test
    void levelsAreMatchedLazilyInPriceOrderAndOnlyExhaustedOnesRemoved() {
        OrderBookEvents events = new OrderBookEvents();
        OrderBook book = new OrderBook(events);
        book.enter("s10", Side.SELL, BigInteger.TEN, BigInteger.ONE);
        book.enter("s20", Side.SELL, BigInteger.valueOf(20), BigInteger.ONE);
        book.enter("s30", Side.SELL, BigInteger.valueOf(30), BigInteger.ONE);

        book.enter("b25", Side.BUY, BigInteger.valueOf(25), BigInteger.TWO);
        List<OrderBookEvents.Match> matches = events.collect().stream()
                .filter(OrderBookEvents.Match.class::isInstance)
                .map(OrderBookEvents.Match.class::cast)
                .toList();
        assertEquals(2, matches.size(), "only the crossing levels trade");
        assertEquals(BigInteger.TEN, matches.get(0).price);
        assertEquals(BigInteger.valueOf(20), matches.get(1).price);

        // The 30 level was untouched and still trades.
        book.enter("b30", Side.BUY, BigInteger.valueOf(30), BigInteger.ONE);
        List<OrderBookEvents.Match> after = events.collect().stream()
                .filter(OrderBookEvents.Match.class::isInstance)
                .map(OrderBookEvents.Match.class::cast)
                .toList();
        assertEquals(3, after.size());
        assertEquals(BigInteger.valueOf(30), after.get(2).price);
    }

    @Test
    void eventsKeepTheirEventType() {
        OrderBookEvents events = new OrderBookEvents();
        OrderBook book = new OrderBook(events);
        book.enter("sell", Side.SELL, BigInteger.valueOf(5), BigInteger.TEN);
        assertInstanceOf(OrderBookEvents.Add.class, events.collect().get(0));
    }
}
