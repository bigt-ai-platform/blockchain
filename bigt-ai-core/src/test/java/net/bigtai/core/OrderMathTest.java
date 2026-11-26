package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

/** Every unit debited from a bid's escrow must be paid out for that fill. */
class OrderMathTest {

    private static final BigInteger ONE = BigInteger.ONE;

    @Test
    void priceImprovedFillAccountsForEveryDebitedUnit() {
        // scale 1, quantity 1, bid 20, execution 15:
        // limit debit = floor(20/10) = 2, seller proceeds = floor(15/10) = 1,
        // improvement = 2 - 1 = 1 (rounding the gap separately gives 0).
        OrderMath.BuyFill fill = OrderMath.buyFill(ONE, BigInteger.valueOf(15), BigInteger.valueOf(20), 1);
        assertEquals(BigInteger.valueOf(2), fill.limitDebit);
        assertEquals(BigInteger.valueOf(1), fill.executionCost);
        assertEquals(BigInteger.valueOf(1), fill.improvement);
        assertEquals(fill.limitDebit, fill.executionCost.add(fill.improvement),
                "seller proceeds + buyer improvement == escrow debit");
    }

    @Test
    void fillAtTheLimitHasNoImprovement() {
        OrderMath.BuyFill fill = OrderMath.buyFill(BigInteger.TEN.pow(20), BigInteger.TEN.pow(20),
                BigInteger.TEN.pow(20), 6);
        assertEquals(BigInteger.TEN.pow(34), fill.limitDebit);
        assertEquals(fill.limitDebit, fill.executionCost);
        assertEquals(BigInteger.ZERO, fill.improvement);
    }

    @Test
    void bigValuesStayExact() {
        BigInteger price = BigInteger.TEN.pow(20);
        BigInteger amount = BigInteger.TEN.pow(20);
        assertEquals(BigInteger.TEN.pow(34), OrderMath.matchedValue(price, amount, 6));
        OrderMath.BuyFill fill = OrderMath.buyFill(amount, price.subtract(ONE), price, 6);
        assertEquals(fill.limitDebit, fill.executionCost.add(fill.improvement));
        assertTrue(fill.improvement.signum() > 0);
    }

    @Test
    void executionAboveTheLimitIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> OrderMath.buyFill(ONE, BigInteger.valueOf(21), BigInteger.valueOf(20), 0));
    }

    @Test
    void aFillThatRoundsTheBaseLegToZeroDoesNotMoveValue() {
        // price 1 x quantity 1 at scale 8 is floor(1 / 10^8) = 0.
        assertFalse(OrderMath.movesBase(BigInteger.ONE, ONE, 8),
                "a positive-price fill that rounds to zero base moves nothing");
        assertTrue(OrderMath.movesBase(BigInteger.ONE, ONE, 0), "scale 0 moves one base unit");
        // The smallest payable quantity is the one that reaches one base unit.
        assertTrue(OrderMath.movesBase(BigInteger.valueOf(15), BigInteger.TWO, 1));
        assertEquals(BigInteger.valueOf(3), OrderMath.matchedValue(BigInteger.valueOf(15), BigInteger.TWO, 1));
        assertFalse(OrderMath.movesBase(BigInteger.valueOf(5), ONE, 1));
    }
}
