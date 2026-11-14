package net.bigtangle.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

public class SecurityMathTest {

    @Test
    public void splitAndDividendMath() {
        assertEquals(new BigInteger("100"), SecurityMath.forwardSplitBonus(
                new BigInteger("100"), BigInteger.valueOf(2), BigInteger.ONE));
        assertEquals(new BigInteger("200"), SecurityMath.splitUnits(
                new BigInteger("100"), BigInteger.valueOf(2), BigInteger.ONE));
        assertEquals(new BigInteger("50"), SecurityMath.splitUnits(
                new BigInteger("100"), BigInteger.ONE, BigInteger.valueOf(2)));
        assertEquals(new BigInteger("300"), SecurityMath.cashAmount(
                new BigInteger("300"), BigInteger.ONE));
    }

    @Test
    public void amortizationAndCallMath() {
        assertEquals(new BigInteger("100"), SecurityMath.amortizationAmount(
                new BigInteger("1"), new BigInteger("1000"),
                SecurityMath.FACTOR_SCALE, BigInteger.valueOf(900_000)));
        assertEquals(new BigInteger("1020"), SecurityMath.callAmount(
                new BigInteger("1"), new BigInteger("1020"), SecurityMath.FACTOR_SCALE, BigInteger.ZERO));
    }

    @Test
    public void dayCountFractions() {
        long start = 0;
        long oneYear = 365L * 24 * 3600;
        assertEquals(new BigInteger("365"), SecurityMath.dayFraction("ACT/365", start, oneYear).numerator);
        assertEquals(new BigInteger("365"), SecurityMath.dayFraction("ACT/365", start, oneYear).denominator);
        assertTrue(SecurityMath.dayFraction("30/360", start, oneYear).numerator.compareTo(BigInteger.ZERO) > 0);
    }

    @Test
    public void rightsAndMergerMath() {
        assertEquals(new BigInteger("500"), SecurityMath.rightsShares(
                new BigInteger("1000"), BigInteger.ONE, BigInteger.valueOf(2), BigInteger.ONE));
        assertEquals(new BigInteger("500"), SecurityMath.mergerShares(
                new BigInteger("1000"), BigInteger.ONE, BigInteger.valueOf(2)));
    }
}
