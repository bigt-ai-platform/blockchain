package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.exception.VerificationException.InvalidTransactionDataException;

/** A completed bid must return every remaining unit of its base escrow. */
class OrderFillTest {

    private static final BigInteger HUNDRED = BigInteger.valueOf(100);

    @Test
    void completedOverfundedBidRefundsTheExcess() {
        OrderFill fill = OrderFill.apply(Side.BUY, BigInteger.valueOf(101), HUNDRED, HUNDRED, HUNDRED);
        assertEquals(BigInteger.ZERO, fill.offerValue);
        assertEquals(BigInteger.ZERO, fill.targetValue);
        assertEquals(BigInteger.ONE, fill.refund, "1 unit of price improvement is returned");
    }

    @Test
    void completedBidWithRoundingDustRefundsIt() {
        // quantity 7, cost floor(7*3/10) = 2: the fill leaves 98 of the escrow.
        OrderFill fill = OrderFill.apply(Side.BUY, HUNDRED, BigInteger.valueOf(7), BigInteger.valueOf(7),
                BigInteger.valueOf(2));
        assertEquals(BigInteger.ZERO, fill.targetValue);
        assertEquals(BigInteger.valueOf(98), fill.refund);
    }

    @Test
    void partialBidKeepsItsEscrow() {
        OrderFill fill = OrderFill.apply(Side.BUY, BigInteger.valueOf(101), HUNDRED, BigInteger.valueOf(40),
                BigInteger.valueOf(40));
        assertEquals(BigInteger.valueOf(61), fill.offerValue);
        assertEquals(BigInteger.valueOf(60), fill.targetValue);
        assertEquals(BigInteger.ZERO, fill.refund);
    }

    @Test
    void completedSellRefundsNothing() {
        // The sell's target is a minimum-base expectation, not escrowed funds.
        OrderFill fill = OrderFill.apply(Side.SELL, HUNDRED, BigInteger.valueOf(101), HUNDRED, HUNDRED);
        assertEquals(BigInteger.ZERO, fill.offerValue);
        assertEquals(BigInteger.ONE, fill.targetValue);
        assertEquals(BigInteger.ZERO, fill.refund);
    }

    @Test
    void aSellSplitAcrossIndependentBuyersLeavesAnInformationalRemainder() {
        // price 15 / scale 1: one 2-unit fill pays floor(30/10) = 3, two
        // 1-unit fills pay 1 + 1 = 2. The target is the expectation at the
        // limit, not funds anyone escrowed: the remainder is not a debt.
        OrderFill first = OrderFill.apply(Side.SELL, BigInteger.TWO, BigInteger.valueOf(3), BigInteger.ONE,
                BigInteger.ONE);
        assertEquals(BigInteger.ONE, first.offerValue);
        assertEquals(BigInteger.TWO, first.targetValue);
        assertEquals(BigInteger.ZERO, first.refund);

        OrderFill second = OrderFill.apply(Side.SELL, first.offerValue, first.targetValue, BigInteger.ONE,
                BigInteger.ONE);
        assertEquals(BigInteger.ZERO, second.offerValue, "quantity is fully sold");
        assertEquals(BigInteger.ONE, second.targetValue, "split rounding leaves the expectation positive");
        assertEquals(BigInteger.ZERO, second.refund, "nothing was escrowed against the expectation");
    }

    @Test
    void aSellTargetRoundsDownToZeroWhenExecutionBeatsTheExpectation() {
        OrderFill fill = OrderFill.apply(Side.SELL, BigInteger.TEN, BigInteger.valueOf(5), BigInteger.TEN,
                BigInteger.valueOf(7));
        assertEquals(BigInteger.ZERO, fill.offerValue);
        assertEquals(BigInteger.ZERO, fill.targetValue, "an exceeded expectation is not a negative debt");
    }

    @Test
    void fillBeyondTheEscrowIsRejected() {
        assertThrows(InvalidTransactionDataException.class,
                () -> OrderFill.apply(Side.BUY, HUNDRED, HUNDRED, HUNDRED, BigInteger.valueOf(101)));
        assertThrows(InvalidTransactionDataException.class,
                () -> OrderFill.apply(Side.BUY, HUNDRED, HUNDRED, BigInteger.valueOf(101), HUNDRED));
        assertThrows(InvalidTransactionDataException.class,
                () -> OrderFill.apply(Side.SELL, HUNDRED, HUNDRED, BigInteger.valueOf(101), HUNDRED));
    }
}
