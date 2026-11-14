package net.bigtangle.core;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

public class SecurityActionRulesTest {

    private Token token(String assetClass) {
        Token token = new Token("token-1", "ACME");
        TokenKeyValues values = new TokenKeyValues();
        add(values, SecurityProfile.ASSET_CLASS_KEY, assetClass);
        add(values, "asset.issuer", "issuer");
        add(values, "asset.legalDocHash", "legal");
        add(values, assetClass.equals(SecurityProfile.BOND)
                ? "asset.authorizedPrincipal" : "asset.authorizedShares", "1000000");
        if (assetClass.equals(SecurityProfile.BOND)) {
            add(values, "asset.maturityChainlength", "1000");
        }
        token.setTokenKeyValues(values);
        return token;
    }

    private void add(TokenKeyValues values, String key, String value) {
        KeyValue kv = new KeyValue();
        kv.setKey(key);
        kv.setValue(value);
        values.addKeyvalue(kv);
    }

    private SecurityActionInfo base(String assetClass, SecurityActionType type) {
        SecurityActionInfo a = new SecurityActionInfo();
        a.setActionType(type.name());
        a.setAssetClass(assetClass);
        a.setTokenId("token-1");
        a.setSequence(1);
        a.setRecordChainlength(10);
        a.setPayChainlength(11);
        a.setTermsHash("terms");
        a.setLegalDocHash("legal");
        a.setEntitlementRoot("00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff");
        a.setPayoutTokenId("hkd-x");
        a.setPayoutPool(BigInteger.TEN);
        return a;
    }

    @Test
    public void validEquityDividend() {
        SecurityActionInfo a = base(SecurityProfile.EQUITY, SecurityActionType.CASH_DIVIDEND);
        a.setAmountPerUnit(BigInteger.ONE);
        assertNull(SecurityActionRules.validate(a, token(SecurityProfile.EQUITY)));
    }

    @Test
    public void equitySplitRequiresRatio() {
        SecurityActionInfo a = base(SecurityProfile.EQUITY, SecurityActionType.FORWARD_SPLIT);
        assertNotNull(SecurityActionRules.validate(a, token(SecurityProfile.EQUITY)));
        a.setNumerator(BigInteger.valueOf(2));
        a.setDenominator(BigInteger.ONE);
        assertNull(SecurityActionRules.validate(a, token(SecurityProfile.EQUITY)));
    }

    @Test
    public void bondCouponRequiresTerms() {
        SecurityActionInfo a = base(SecurityProfile.BOND, SecurityActionType.COUPON);
        assertNotNull(SecurityActionRules.validate(a, token(SecurityProfile.BOND)));
        a.setCouponRateBps(500);
        a.setPeriodStart(1);
        a.setPeriodEnd(2);
        a.setDayCount("ACT/365");
        assertNull(SecurityActionRules.validate(a, token(SecurityProfile.BOND)));
    }

    @Test
    public void bondActionRejectedOnEquity() {
        SecurityActionInfo a = base(SecurityProfile.BOND, SecurityActionType.COUPON);
        a.setCouponRateBps(500);
        a.setPeriodStart(1);
        a.setPeriodEnd(2);
        a.setDayCount("ACT/365");
        assertNotNull(SecurityActionRules.validate(a, token(SecurityProfile.EQUITY)));
    }
}
