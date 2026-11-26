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

    /** Price in scaled base units: a rate, BigInteger like the amounts, ordered by value. */
    private BigInteger price;

    private ArrayList<Order> orders;

    public PriceLevel(Side side, BigInteger price) {
        this.side   = side;
        this.price  = price;
        this.orders = new ArrayList<>();
    }

    public Side getSide() {
        return side;
    }

    public BigInteger getPrice() {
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
        return match(orderId, side, quantity, listener, null);
    }

    /**
     * Match the incoming quantity against this price level.
     *
     * <p>When a {@link FillPolicy} rejects a candidate fill, the resting order
     * is left untouched and the walk moves to the next order at this level: a
     * fill that rounds the base leg to zero must not consume the resting
     * quantity, or a later order that could pay for a larger lot would find it
     * already gone. A rejected order stays in the book for the next incoming
     * order.</p>
     */
    public BigInteger match(String orderId, Side side, BigInteger quantity, OrderBookListener listener,
            FillPolicy fillPolicy) {
        int index = 0;
        while (quantity.signum() > 0 && index < orders.size()) {
            Order order = orders.get(index);

            BigInteger orderQuantity = order.getRemainingQuantity();
            BigInteger fill = orderQuantity.min(quantity);
            if (fillPolicy != null && !fillPolicy.payable(price, fill)) {
                index++;
                continue;
            }

            if (orderQuantity.compareTo(quantity) > 0) {
                order.reduce(quantity);

                listener.match(order.getId(), orderId, side, price, quantity, order.getRemainingQuantity());

                quantity = BigInteger.ZERO;
            } else {
                orders.remove(index);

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
