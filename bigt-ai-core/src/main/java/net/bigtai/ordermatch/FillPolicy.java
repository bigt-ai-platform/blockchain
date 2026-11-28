package net.bigtai.ordermatch;

import java.math.BigInteger;

/**
 * Decides whether a candidate fill actually moves base value at the settlement
 * scale. The order book consults it BEFORE mutating a resting order, so a fill
 * that would round the base leg to zero leaves both sides in the book and a
 * later, larger order can still trade the same resting quantity.
 */
@FunctionalInterface
public interface FillPolicy {

    /** @param price execution price (the resting level's price)
     *  @param quantity the quantity that would trade */
    boolean payable(BigInteger price, BigInteger quantity);
}
