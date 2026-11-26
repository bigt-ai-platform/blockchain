/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.server.utils;

import java.math.BigInteger;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import it.unimi.dsi.fastutil.longs.Long2ObjectRBTreeMap;
import it.unimi.dsi.fastutil.longs.LongComparators;
import net.bigtai.core.Side;
import net.bigtai.ordermatch.Order;
import net.bigtai.ordermatch.OrderBookListener;
import net.bigtai.ordermatch.PriceLevel;

/**
 * An order book.
 *
 * <p>The price is a bounded, scaled ordering tick and stays a {@code long}
 * (fastutil's long-specialized tree, no boxing). Quantities are money and are
 * {@link BigInteger}, matching the {@code Coin}/UTXO layer: an order may escrow
 * any amount the chain can carry, without a silent 64-bit narrowing.</p>
 */
public class OrderBook {

    private Long2ObjectRBTreeMap<PriceLevel> bids;
    private Long2ObjectRBTreeMap<PriceLevel> asks;

    private ConcurrentHashMap<String, Order> orders;

    private OrderBookListener listener;

    private Lock lock = new ReentrantLock();

    public void lock() {
        this.lock.lock();
    }
  


    public void unlock() {
        this.lock.unlock();
    }

    /**
     * Create an order book.
     *
     * @param listener a listener for outbound events from the order book
     */
    public OrderBook(OrderBookListener listener) {
        this.bids = new Long2ObjectRBTreeMap<>(LongComparators.OPPOSITE_COMPARATOR);
        this.asks = new Long2ObjectRBTreeMap<>(LongComparators.NATURAL_COMPARATOR);
//        this.orders = new Long2ObjectOpenHashMap<>();
        this.orders = new ConcurrentHashMap<>();
        this.listener = listener;
    }
    
    public void enter(long orderId_, Side side, long price, BigInteger size) {
        this.enter(String.valueOf(orderId_), side, price, size);
    }

    /**
     * Enter an order to this order book.
     *
     * <p>The incoming order is first matched against resting orders in this
     * order book. This operation results in zero or more Match events.</p>
     *
     * <p>If the remaining quantity is not zero after the matching operation,
     * the remaining quantity is added to this order book and an Add event is
     * triggered.</p>
     *
     * <p>If the order identifier is known, do nothing.</p>
     *
     * @param orderId an order identifier
     * @param side the side
     * @param price the limit price
     * @param size the size
     */
    public void enter(String orderId, Side side, long price, BigInteger size) {
        try {
            this.lock();
            if (orders.containsKey(orderId)) {
                return;
            }
            if (side == Side.BUY)
                buy(orderId, price, size);
            else
                sell(orderId, price, size);
        }
        finally {
            this.unlock();
        }
    }

    private void buy(String orderId, long price, BigInteger size) {
        BigInteger remainingQuantity = size;

        PriceLevel bestLevel = getBestLevel(asks);

        while (remainingQuantity.signum() > 0 && bestLevel != null && bestLevel.getPrice() <= price) {
            remainingQuantity = bestLevel.match(orderId, Side.BUY, remainingQuantity, listener);

            if (bestLevel.isEmpty())
                asks.remove(bestLevel.getPrice());

            bestLevel = getBestLevel(asks);
        }

        if (remainingQuantity.signum() > 0) {
            orders.put(orderId, add(bids, orderId, Side.BUY, price, remainingQuantity));

            listener.add(orderId, Side.BUY, price, remainingQuantity);
        }
    }

    private void sell(String orderId, long price, BigInteger size) {
        BigInteger remainingQuantity = size;

        PriceLevel bestLevel = getBestLevel(bids);

        while (remainingQuantity.signum() > 0 && bestLevel != null && bestLevel.getPrice() >= price) {
            remainingQuantity = bestLevel.match(orderId, Side.SELL, remainingQuantity, listener);

            if (bestLevel.isEmpty())
                bids.remove(bestLevel.getPrice());

            bestLevel = getBestLevel(bids);
        }

        if (remainingQuantity.signum() > 0) {
            orders.put(orderId, add(asks, orderId, Side.SELL, price, remainingQuantity));

            listener.add(orderId, Side.SELL, price, remainingQuantity);
        }
    }
    
    public void cancel(long orderId, BigInteger size) {
        this.cancel(String.valueOf(orderId), size);
    }

    /**
     * Cancel a quantity of an order in this order book. The size refers
     * to the new order size. If the new order size is set to zero, the
     * order is deleted from this order book.
     *
     * <p>A Cancel event is triggered.</p>
     *
     * <p>If the order identifier is unknown, do nothing.</p>
     *
     * @param orderId the order identifier
     * @param size the new size
     */
    public void cancel(String orderId, BigInteger size) {
        try {
            this.lock();
            Order order = orders.get(orderId);
            if (order == null) {
                return;
            }
            BigInteger remainingQuantity = order.getRemainingQuantity();

            if (size.compareTo(remainingQuantity) >= 0) {
                return;
            }
            if (size.signum() > 0) {
                order.resize(size);
            } else {
                delete(order);

                orders.remove(orderId);
            }

            listener.cancel(orderId, remainingQuantity.subtract(size), size);
        }
        finally {
            this.unlock();
        }
    }

    private PriceLevel getBestLevel(Long2ObjectRBTreeMap<PriceLevel> levels) {
        if (levels.isEmpty())
            return null;

        return levels.get(levels.firstLongKey());
    }

    private Order add(Long2ObjectRBTreeMap<PriceLevel> levels, String orderId, Side side, long price, BigInteger size) {
        PriceLevel level = levels.get(price);
        if (level == null) {
            level = new PriceLevel(side, price);
            levels.put(price, level);
        }

        return level.add(orderId, size);
    }

    private void delete(Order order) {
        PriceLevel level = order.getLevel();

        level.delete(order);

        if (level.isEmpty())
            delete(level);
    }

    private void delete(PriceLevel level) {
        switch (level.getSide()) {
        case BUY:
            bids.remove(level.getPrice());
            break;
        case SELL:
            asks.remove(level.getPrice());
            break;
        }
    }

    public OrderBookListener listener() {
        return this.listener;
    }
}
