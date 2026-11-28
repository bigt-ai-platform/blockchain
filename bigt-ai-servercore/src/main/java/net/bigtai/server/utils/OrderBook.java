/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.server.utils;

import java.math.BigInteger;
import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectRBTreeMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.bigtai.core.Side;
import net.bigtai.ordermatch.FillPolicy;
import net.bigtai.ordermatch.Order;
import net.bigtai.ordermatch.OrderBookListener;
import net.bigtai.ordermatch.PriceLevel;

/**
 * An order book.
 *
 * <p>Price and quantity are both {@link BigInteger}: a scaled rate and money
 * respectively, matching the {@code Coin}/UTXO layer. The book orders by
 * numeric price (reverse for bids, natural for asks), so priority among orders
 * at the same price is preserved by the price-level list.</p>
 */
public class OrderBook {

    private Object2ObjectRBTreeMap<BigInteger, PriceLevel> bids;
    private Object2ObjectRBTreeMap<BigInteger, PriceLevel> asks;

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
        // Bids descend (best = highest), asks ascend (best = lowest). Same-price
        // orders stay in one PriceLevel list, preserving time priority.
        this.bids = new Object2ObjectRBTreeMap<>(Comparator.<BigInteger>reverseOrder());
        this.asks = new Object2ObjectRBTreeMap<>(Comparator.naturalOrder());
//        this.orders = new Long2ObjectOpenHashMap<>();
        this.orders = new ConcurrentHashMap<>();
        this.listener = listener;
    }
    
    public void enter(long orderId_, Side side, BigInteger price, BigInteger size) {
        this.enter(String.valueOf(orderId_), side, price, size);
    }

    public void enter(long orderId_, Side side, BigInteger price, BigInteger size, FillPolicy fillPolicy) {
        this.enter(String.valueOf(orderId_), side, price, size, fillPolicy);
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
    public void enter(String orderId, Side side, BigInteger price, BigInteger size) {
        enter(orderId, side, price, size, null);
    }

    /**
     * Enter an order, matching only fills the policy declares payable. The
     * policy is consulted before a resting order is reduced or removed, so a
     * rejected fill leaves the book unchanged for a later, larger order.
     */
    public void enter(String orderId, Side side, BigInteger price, BigInteger size, FillPolicy fillPolicy) {
        try {
            this.lock();
            if (orders.containsKey(orderId)) {
                return;
            }
            if (side == Side.BUY)
                buy(orderId, price, size, fillPolicy);
            else
                sell(orderId, price, size, fillPolicy);
        }
        finally {
            this.unlock();
        }
    }

    private void buy(String orderId, BigInteger price, BigInteger size, FillPolicy fillPolicy) {
        BigInteger remainingQuantity = size;

        // Traverse levels lazily in price order. A skipped (non-payable) level
        // stays in the map and does not block later prices; an exhausted level
        // is removed through the iterator, so rebuilding the book does not
        // copy the whole opposite side.
        ObjectIterator<Object2ObjectMap.Entry<BigInteger, PriceLevel>> it =
                asks.object2ObjectEntrySet().iterator();
        while (remainingQuantity.signum() > 0 && it.hasNext()) {
            PriceLevel level = it.next().getValue();
            if (level.getPrice().compareTo(price) > 0) {
                break;
            }
            remainingQuantity = level.match(orderId, Side.BUY, remainingQuantity, listener, fillPolicy);
            if (level.isEmpty())
                it.remove();
        }

        if (remainingQuantity.signum() > 0) {
            orders.put(orderId, add(bids, orderId, Side.BUY, price, remainingQuantity));

            listener.add(orderId, Side.BUY, price, remainingQuantity);
        }
    }

    private void sell(String orderId, BigInteger price, BigInteger size, FillPolicy fillPolicy) {
        BigInteger remainingQuantity = size;

        ObjectIterator<Object2ObjectMap.Entry<BigInteger, PriceLevel>> it =
                bids.object2ObjectEntrySet().iterator();
        while (remainingQuantity.signum() > 0 && it.hasNext()) {
            PriceLevel level = it.next().getValue();
            if (level.getPrice().compareTo(price) < 0) {
                break;
            }
            remainingQuantity = level.match(orderId, Side.SELL, remainingQuantity, listener, fillPolicy);
            if (level.isEmpty())
                it.remove();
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

    private Order add(Object2ObjectRBTreeMap<BigInteger, PriceLevel> levels, String orderId, Side side,
            BigInteger price, BigInteger size) {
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
