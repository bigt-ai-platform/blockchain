/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.ordermatch;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import net.bigtai.core.Side;

public class OrderBookEvents implements OrderBookListener {

    private List<Event> events;

    public OrderBookEvents() {
        this.events = new ArrayList<>();
    }

    public List<Event> collect() {
        return events;
    }

    @Override
    public void match(String restingOrderId, String incomingOrderId, Side incomingSide, BigInteger price,
            BigInteger executedQuantity, BigInteger remainingQuantity) {
        events.add(
                new Match(restingOrderId, incomingOrderId, incomingSide, price, executedQuantity, remainingQuantity));
    }

    @Override
    public void add(String orderId, Side side, BigInteger price, BigInteger size) {
        events.add(new Add(orderId, side, price, size));
    }

    @Override
    public void cancel(String orderId, BigInteger canceledQuantity, BigInteger remainingQuantity) {
        events.add(new Cancel(orderId, canceledQuantity, remainingQuantity));
    }

    public interface Event {
    }

    public static class Match implements Event {
        public final String restingOrderId;
        public final String incomingOrderId;
        public final Side incomingSide;
        public final BigInteger price;
        public final BigInteger executedQuantity;
        public final BigInteger remainingQuantity;

        public Match(String restingOrderId, String incomingOrderId, Side incomingSide, BigInteger price,
                BigInteger executedQuantity, BigInteger remainingQuantity) {
            this.restingOrderId = restingOrderId;
            this.incomingOrderId = incomingOrderId;
            this.incomingSide = incomingSide;
            this.price = price;
            this.executedQuantity = executedQuantity;
            this.remainingQuantity = remainingQuantity;
        }

        public Match(long restingOrderId, long incomingOrderId, Side incomingSide, BigInteger price,
                BigInteger executedQuantity, BigInteger remainingQuantity) {
            this(String.valueOf(restingOrderId), String.valueOf(incomingOrderId), incomingSide, price, executedQuantity,
                    remainingQuantity);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o)
                return true;
            if (o == null || getClass() != o.getClass())
                return false;
            return o.toString().equals(toString());
        }

        @Override
        public String toString() {
            return "Match [restingOrderId=" + restingOrderId + ", incomingOrderId=" + incomingOrderId
                    + ", incomingSide=" + incomingSide + ", price=" + price + ", executedQuantity=" + executedQuantity
                    + ", remainingQuantity=" + remainingQuantity + "]";
        }
    }

    public static class Add implements Event {
        public final String orderId;
        public final Side side;
        public final BigInteger price;
        public final BigInteger size;

        public Add(String orderId, Side side, BigInteger price, BigInteger size) {
            this.orderId = orderId;
            this.side = side;
            this.price = price;
            this.size = size;
        }

        public Add(long orderId, Side side, BigInteger price, BigInteger size) {
            this(String.valueOf(orderId), side, price, size);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o)
                return true;
            if (o == null || getClass() != o.getClass())
                return false;
            return o.toString().equals(toString());
        }

        @Override
        public String toString() {
            return "Add [orderId=" + orderId + ", side=" + side + ", price=" + price + ", size=" + size + "]";
        }
    }

    public static class Cancel implements Event {
        public final String orderId;
        public final BigInteger canceledQuantity;
        public final BigInteger remainingQuantity;

        public Cancel(String orderId, BigInteger canceledQuantity, BigInteger remainingQuantity) {
            this.orderId = orderId;
            this.canceledQuantity = canceledQuantity;
            this.remainingQuantity = remainingQuantity;
        }

        public Cancel(long orderId, BigInteger canceledQuantity, BigInteger remainingQuantity) {
            this(String.valueOf(orderId), canceledQuantity, remainingQuantity);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o)
                return true;
            if (o == null || getClass() != o.getClass())
                return false;
            return o.toString().equals(toString());
        }

        @Override
        public String toString() {
            return "Cancel [orderId=" + orderId + ", canceledQuantity=" + canceledQuantity
                    + ", remainingQuantity=" + remainingQuantity + "]";
        }
    }
}
