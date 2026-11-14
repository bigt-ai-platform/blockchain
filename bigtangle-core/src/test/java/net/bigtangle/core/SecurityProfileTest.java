package net.bigtangle.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

public class SecurityProfileTest {

    private Token token(String assetClass) {
        Token token = new Token("token-1", "ACME");
        TokenKeyValues values = new TokenKeyValues();
        add(values, SecurityProfile.ASSET_CLASS_KEY, assetClass);
        add(values, "asset.issuer", "issuer-1");
        add(values, "asset.legalDocHash", "legal-hash");
        if (SecurityProfile.EQUITY.equals(assetClass)) {
            add(values, "asset.authorizedShares", "1000000");
        } else {
            add(values, "asset.authorizedPrincipal", "1000000");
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

    @Test
    public void equityProfileIsDetectedAndValid() {
        Token token = token(SecurityProfile.EQUITY);
        assertTrue(SecurityProfile.isEquity(token));
        assertFalse(SecurityProfile.isBond(token));
        assertEquals(new BigInteger("1000000"), SecurityProfile.authorizedAmount(token));
        assertTrue(SecurityProfile.isValidProfile(token));
    }

    @Test
    public void bondProfileIsDetectedAndValid() {
        Token token = token(SecurityProfile.BOND);
        assertFalse(SecurityProfile.isEquity(token));
        assertTrue(SecurityProfile.isBond(token));
        assertEquals(new BigInteger("1000000"), SecurityProfile.authorizedAmount(token));
        assertTrue(SecurityProfile.isValidProfile(token));
    }

    @Test
    public void missingAuthorizedAmountIsInvalid() {
        Token token = token(SecurityProfile.EQUITY);
        token.getTokenKeyValues().getKeyvalues().removeIf(kv -> "asset.authorizedShares".equals(kv.getKey()));
        assertFalse(SecurityProfile.isValidProfile(token));
    }
}
