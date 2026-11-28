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
    /**
     * How one buy fill splits the escrow debit between the seller's proceeds and
     * the buyer's price improvement. Rounding each part independently loses a
     * unit (limit debit 2, execution cost 1, improvement floor(1*5/10)=0); the
     * improvement must be the rounded difference: {@code limitDebit -
     * executionCost}. Then {@code executionCost + improvement == limitDebit},
     * so every debited unit is paid out.
     */
    public static final class BuyFill {
        public final BigInteger limitDebit;
        public final BigInteger executionCost;
        public final BigInteger improvement;

        private BuyFill(BigInteger limitDebit, BigInteger executionCost, BigInteger improvement) {
            this.limitDebit = limitDebit;
            this.executionCost = executionCost;
            this.improvement = improvement;
        }
    }

    public static BuyFill buyFill(BigInteger amount, BigInteger executionPrice, BigInteger limitPrice, int scale) {
        BigInteger debit = matchedValue(limitPrice, amount, scale);
        BigInteger cost = matchedValue(executionPrice, amount, scale);
        if (cost.compareTo(debit) > 0) {
            throw new IllegalArgumentException(
                    "execution cost " + cost + " exceeds the limit debit " + debit);
        }
        return new BuyFill(debit, cost, debit.subtract(cost));
    }

    public static BigInteger matchedValue(BigInteger price, BigInteger amount, int scale) {
        if (price == null || amount == null) {
            return BigInteger.ZERO;
        }
        if (scale < 0) {
            throw new IllegalArgumentException("negative order scale: " + scale);
        }
        return price.multiply(amount).divide(BigInteger.TEN.pow(scale));
    }

    /**
     * True when trading {@code amount} at {@code price} moves at least one base
     * unit. A positive price and quantity can still round the base leg to zero
     * once the scale is larger than {@code price * amount}; settling such a
     * fill would hand the seller's tokens over for nothing, so it is not
     * executed.
     */
    public static boolean movesBase(BigInteger price, BigInteger amount, int scale) {
        return matchedValue(price, amount, scale).signum() > 0;
    }
}
