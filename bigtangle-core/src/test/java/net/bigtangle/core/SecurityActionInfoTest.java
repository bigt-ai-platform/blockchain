package net.bigtangle.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

public class SecurityActionInfoTest {

    private SecurityActionInfo sample() {
        SecurityActionInfo a = new SecurityActionInfo();
        a.setActionType(SecurityActionType.CASH_DIVIDEND.name());
        a.setAssetClass(SecurityProfile.EQUITY);
        a.setTokenId("token-1");
        a.setSequence(3);
        a.setRecordChainlength(100);
        a.setExChainlength(90);
        a.setPayChainlength(110);
        a.setTermsHash("terms-hash");
        a.setLegalDocHash("legal-hash");
        a.setEntitlementRoot("00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff");
        a.setEntitlementTotal(new BigInteger("1000000"));
        a.setPayoutTokenId("hkd-x");
        a.setPayoutPool(new BigInteger("250000"));
        a.setSuccessorTokenId("");
        a.setNumerator(new BigInteger("2"));
        a.setDenominator(BigInteger.ONE);
        a.setAmountPerUnit(new BigInteger("25"));
        a.setPeriodStart(1);
        a.setPeriodEnd(2);
        a.setCouponRateBps(500);
        a.setDayCount("ACT/365");
        a.setOldPrincipalFactor(new BigInteger("1000000"));
        a.setNewPrincipalFactor(new BigInteger("900000"));
        a.setStrikePrice(BigInteger.TEN);
        a.setConsideration(BigInteger.ONE);
        return a;
    }

    @Test
    public void roundTrip() throws Exception {
        SecurityActionInfo a = sample();
        SecurityActionInfo b = new SecurityActionInfo().parse(a.toByteArray());
        assertArrayEquals(a.toByteArray(), b.toByteArray());
        assertEquals(a.getActionType(), b.getActionType());
        assertEquals(a.getAssetClass(), b.getAssetClass());
        assertEquals(a.getTokenId(), b.getTokenId());
        assertEquals(a.getSequence(), b.getSequence());
        assertEquals(a.getEntitlementTotal(), b.getEntitlementTotal());
        assertEquals(a.getPayoutPool(), b.getPayoutPool());
        assertEquals(a.getNumerator(), b.getNumerator());
        assertEquals(a.getDenominator(), b.getDenominator());
        assertEquals(a.getAmountPerUnit(), b.getAmountPerUnit());
        assertEquals(a.getCouponRateBps(), b.getCouponRateBps());
        assertEquals(a.getDayCount(), b.getDayCount());
        assertEquals(a.getOldPrincipalFactor(), b.getOldPrincipalFactor());
        assertEquals(a.getNewPrincipalFactor(), b.getNewPrincipalFactor());
    }

    @Test
    public void actionIdIsDeterministic() throws Exception {
        SecurityActionInfo a = sample();
        SecurityActionInfo b = new SecurityActionInfo().parse(a.toByteArray());
        assertEquals(a.computeActionId(), b.computeActionId());
        b.setSequence(4);
        assertNotEquals(a.computeActionId(), b.computeActionId());
    }

    @Test
    public void signingHashIsChainScoped() {
        SecurityActionInfo a = sample();
        assertNotEquals(SecurityActionInfo.signingHash("ordermatch", a),
                SecurityActionInfo.signingHash("other-chain", a));
        assertEquals(SecurityActionInfo.signingHash("ordermatch", a),
                SecurityActionInfo.signingHash("ordermatch", a));
    }
}
