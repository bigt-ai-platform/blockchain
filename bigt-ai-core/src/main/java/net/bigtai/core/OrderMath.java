package net.bigtai.core;

import java.math.BigInteger;

/**
 * ORDER price-times-quantity arithmetic. Both operands and the scale are
 * BigInteger-sized: a token can have a decimal scale beyond what long
 * arithmetic can hold, and price/quantity may each exceed 2^63. The rounding
 * rule is the historical one — truncate the division remainder.
 */
public final class OrderMath {

    private OrderMath() {
    }

    /**
     * {@code price * amount / 10^scale}, truncated. The scale must be
     * non-negative.
     */
    public static BigInteger matchedValue(BigInteger price, BigInteger amount, int scale) {
        if (price == null || amount == null) {
            return BigInteger.ZERO;
        }
        if (scale < 0) {
            throw new IllegalArgumentException("negative order scale: " + scale);
        }
        return price.multiply(amount).divide(BigInteger.TEN.pow(scale));
    }
}
