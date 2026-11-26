/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.ordermatch;

import java.math.BigInteger;
import java.util.ArrayList;

import net.bigtai.core.Side;

public class PriceLevel {

    private Side side;

    /**
     * Price in scaled base units. It is an ordering tick, not money: the
     * amount (quantity) is {@link BigInteger}, the price stays a bounded long.
     */
    private long price;

    private ArrayList<Order> orders;

    public PriceLevel(Side side, long price) {
        this.side   = side;
        this.price  = price;
        this.orders = new ArrayList<>();
    }

    public Side getSide() {
        return side;
    }

    public long getPrice() {
        return price;
    }

    public boolean isEmpty() {
        return orders.isEmpty();
    }

    public Order add(String orderId, BigInteger size) {
        Order order = new Order(this, orderId, size);

        orders.add(order);

        return order;
    }

    public BigInteger match(String orderId, Side side, BigInteger quantity, OrderBookListener listener) {
        while (quantity.signum() > 0 && !orders.isEmpty()) {
            Order order = orders.get(0);

            BigInteger orderQuantity = order.getRemainingQuantity();

            if (orderQuantity.compareTo(quantity) > 0) {
                order.reduce(quantity);

                listener.match(order.getId(), orderId, side, price, quantity, order.getRemainingQuantity());

                quantity = BigInteger.ZERO;
            } else {
                orders.remove(0);

                listener.match(order.getId(), orderId, side, price, orderQuantity, BigInteger.ZERO);

                quantity = quantity.subtract(orderQuantity);
            }
        }

        return quantity;
    }

    public void delete(Order order) {
        orders.remove(order);
    }

}
