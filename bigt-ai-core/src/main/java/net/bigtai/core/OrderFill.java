package net.bigtai.core;

import java.math.BigInteger;

import net.bigtai.exception.VerificationException.InvalidTransactionDataException;

/**
 * Applies one match to one order and says what must be refunded.
 *
 * <p>A BUY escrows base (offerValue) and buys quantity (targetValue); when the
 * quantity reaches zero the order is complete, and any remaining base escrow —
 * a price improvement over the limit, or rounding dust — belongs to the buyer
 * and must be paid back in the same settlement. A SELL escrows tokens
 * (offerValue); its targetValue is the expected base at the stated limit, not
 * funds and not a settlement liability. The executable guarantee on a sell is
 * its limit price: each fill is paid the rounded execution proceeds, and a
 * seller that executes better than expected simply keeps a zero remainder.
 * Per-fill truncation can leave the expectation positive when the same order
 * is split across independent buyers; that remainder is not money anyone
 * escrowed, so a completed sell refunds nothing and the order is removed.</p>
 */
public final class OrderFill {

    public final BigInteger offerValue;
    public final BigInteger targetValue;
    /** Base refunded because a BUY completed; ZERO otherwise. */
    public final BigInteger refund;

    private OrderFill(BigInteger offerValue, BigInteger targetValue, BigInteger refund) {
        this.offerValue = offerValue;
        this.targetValue = targetValue;
        this.refund = refund;
    }

    /**
     * @param side BUY or SELL
     * @param offerValue current offer (base escrow for BUY, tokens for SELL)
     * @param targetValue current target (quantity for BUY, expected base for SELL)
     * @param executedAmount traded quantity in this fill
     * @param cost base amount charged for a BUY, or the base actually credited to
     *            a SELL for this fill
     */
    public static OrderFill apply(Side side, BigInteger offerValue, BigInteger targetValue,
            BigInteger executedAmount, BigInteger cost) {
        if (offerValue == null || targetValue == null || executedAmount == null || cost == null) {
            throw new InvalidTransactionDataException("fill with missing amounts");
        }
        if (side == Side.BUY) {
            BigInteger nextTarget = subtract(targetValue, executedAmount, "buy quantity");
            BigInteger nextOffer = subtract(offerValue, cost, "buy escrow");
            if (nextTarget.signum() == 0 && nextOffer.signum() > 0) {
                // Complete: return every remaining unit of the buyer's escrow.
                return new OrderFill(BigInteger.ZERO, nextTarget, nextOffer);
            }
            return new OrderFill(nextOffer, nextTarget, BigInteger.ZERO);
        }
        BigInteger nextOffer = subtract(offerValue, executedAmount, "sell quantity");
        // The target tracks the actual proceeds. Better execution can exceed
        // the expectation (clamped to zero); worse execution leaves a positive
        // expectation, which is informational and never a negative debt.
        BigInteger nextTarget = targetValue.subtract(cost);
        if (nextTarget.signum() < 0) {
            nextTarget = BigInteger.ZERO;
        }
        return new OrderFill(nextOffer, nextTarget, BigInteger.ZERO);
    }

    private static BigInteger subtract(BigInteger current, BigInteger amount, String what) {
        BigInteger next = current.subtract(amount);
        if (next.signum() < 0) {
            throw new InvalidTransactionDataException(
                    "fill leaves a negative " + what + ": " + next + " (escrow does not cover the fill)");
        }
        return next;
    }
}
