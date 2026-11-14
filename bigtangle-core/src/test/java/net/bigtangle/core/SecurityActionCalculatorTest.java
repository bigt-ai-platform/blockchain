package net.bigtangle.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

public class SecurityActionCalculatorTest {

    private Token token() {
        Token token = new Token("token-1", "ACME");
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey("asset.faceValue");
        kv.setValue("1000");
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);
        return token;
    }

    private SecurityActionInfo action(SecurityActionType type) {
        SecurityActionInfo a = new SecurityActionInfo();
        a.setActionType(type.name());
        a.setAssetClass(SecurityProfile.BOND);
        a.setTokenId("token-1");
        a.setAmountPerUnit(BigInteger.valueOf(10));
        a.setNumerator(BigInteger.valueOf(2));
        a.setDenominator(BigInteger.ONE);
        a.setCouponRateBps(500);
        a.setPeriodStart(1);
        a.setPeriodEnd(2);
        a.setDayCount("ACT/365");
        a.setOldPrincipalFactor(BigInteger.valueOf(1_000_000));
        a.setNewPrincipalFactor(BigInteger.valueOf(900_000));
        return a;
    }

    @Test
    public void dividendUsesAmountPerUnit() {
        assertEquals(new BigInteger("100"),
                SecurityActionCalculator.entitlement(token(), action(SecurityActionType.CASH_DIVIDEND),
                        BigInteger.TEN));
    }

    @Test
    public void forwardSplitUsesBonusUnits() {
        assertEquals(new BigInteger("10"),
                SecurityActionCalculator.entitlement(token(), action(SecurityActionType.FORWARD_SPLIT),
                        BigInteger.TEN));
    }

    @Test
    public void amortizationUsesFaceValueAndFactor() {
        assertEquals(new BigInteger("1000"),
                SecurityActionCalculator.entitlement(token(), action(SecurityActionType.AMORTIZATION),
                        BigInteger.TEN));
    }

    @Test
    public void bondMathScalesTokenBaseUnitsToWholeBonds() {
        Token token = token();
        token.setDecimals(2);
        SecurityActionInfo coupon = action(SecurityActionType.COUPON);
        coupon.setPeriodStart(0);
        coupon.setPeriodEnd(365L * 24 * 3600);
        assertEquals(new BigInteger("500"),
                SecurityActionCalculator.entitlement(token, coupon, BigInteger.valueOf(1000)));

        SecurityActionInfo amortization = action(SecurityActionType.AMORTIZATION);
        assertEquals(new BigInteger("1000"),
                SecurityActionCalculator.entitlement(token, amortization, BigInteger.valueOf(1000)));
    }

    @Test
    public void accruedInterestUsesWholeBondUnits() {
        Token token = token();
        token.setDecimals(2);
        SecurityActionInfo coupon = action(SecurityActionType.COUPON);
        coupon.setPeriodStart(0);
        assertEquals(new BigInteger("249"),
                SecurityActionCalculator.accruedInterest(token, coupon,
                        BigInteger.valueOf(1000), 365L * 24 * 3600 / 2));
    }
}
