package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

/**
 * A sell order's {@code targetValue} is the expected base at its stated limit,
 * not escrowed funds. The executable guarantee is the limit price; per-fill
 * truncation can leave a positive expectation when the order is split across
 * independent buyers, and no buyer escrowed that remainder.
 */
class SellSettlementRoundingTest {

    private static final BigInteger PRICE = BigInteger.valueOf(15);
    private static final int SCALE = 1;

    @Test
    void oneBuyerForTheWholeQuantityCanFundTheSingleFillValue() {
        BigInteger quantity = BigInteger.TWO;
        BigInteger buyerEscrow = OrderMath.matchedValue(PRICE, quantity, SCALE);
        assertEquals(BigInteger.valueOf(3), buyerEscrow,
                "one 2-unit fill pays floor(30/10) = 3 and that buyer escrowed 3");
    }

    @Test
    void twoIndependentBuyersOnlyFundTheirOwnRoundedShares() {
        BigInteger perBuyer = OrderMath.matchedValue(PRICE, BigInteger.ONE, SCALE);
        BigInteger funded = perBuyer.add(perBuyer);
        assertEquals(BigInteger.ONE, perBuyer);
        assertEquals(BigInteger.TWO, funded);
        assertTrue(funded.compareTo(OrderMath.matchedValue(PRICE, BigInteger.TWO, SCALE)) < 0,
                "the 3-unit expectation was never funded by two 1-unit buyer escrows");
        // Cumulative rounding cannot pay out money that was not escrowed, so
        // the target must be informational; the limit price is the guarantee.
    }
}
