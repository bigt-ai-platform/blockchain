package net.bigtangle.core;

import net.bigtangle.params.NetworkParameters;

/**
 * Helpers for tokens that carry an equity or bond security profile in
 * {@link TokenKeyValues}. The token wire format is deliberately unchanged.
 */
public final class SecurityProfile {

    public static final String ASSET_CLASS_KEY = "asset.class";
    public static final String EQUITY = "equity";
    public static final String BOND = "bond";

    private SecurityProfile() {
    }

    public static String assetClass(Token token) {
        if (token == null || token.getTokenKeyValues() == null
                || token.getTokenKeyValues().getKeyvalues() == null) {
            return null;
        }
        for (KeyValue kv : token.getTokenKeyValues().getKeyvalues()) {
            if (kv != null && ASSET_CLASS_KEY.equals(kv.getKey())) {
                return kv.getValue();
            }
        }
        return null;
    }

    public static boolean isEquity(Token token) {
        return EQUITY.equals(assetClass(token));
    }

    public static boolean isBond(Token token) {
        return BOND.equals(assetClass(token));
    }

    public static boolean isSecurityToken(Token token) {
        return isEquity(token) || isBond(token);
    }

    public static String value(Token token, String key) {
        if (token == null || token.getTokenKeyValues() == null
                || token.getTokenKeyValues().getKeyvalues() == null) {
            return null;
        }
        for (KeyValue kv : token.getTokenKeyValues().getKeyvalues()) {
            if (kv != null && key.equals(kv.getKey())) {
                return kv.getValue();
            }
        }
        return null;
    }

    /** Hard cap from {@code asset.authorizedShares} or {@code asset.authorizedPrincipal}. */
    public static java.math.BigInteger authorizedAmount(Token token) {
        String value = isEquity(token) ? value(token, "asset.authorizedShares")
                : value(token, "asset.authorizedPrincipal");
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return new java.math.BigInteger(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Minimal issuance profile validation. It deliberately does not make the
     * full legal/registrar decision; it only rejects a security token that
     * cannot be accounted for by the domain handlers.
     */
    public static boolean isValidProfile(Token token) {
        if (!isSecurityToken(token)) {
            return true;
        }
        String issuer = value(token, "asset.issuer");
        String legal = value(token, "asset.legalDocHash");
        java.math.BigInteger authorized = authorizedAmount(token);
        if (issuer == null || issuer.isEmpty() || legal == null || legal.isEmpty()
                || authorized == null || authorized.signum() <= 0) {
            return false;
        }
        if (isBond(token)) {
            String maturity = value(token, "asset.maturityChainlength");
            if (maturity == null || maturity.isEmpty()) {
                maturity = value(token, "asset.maturityDate");
            }
            if (maturity == null || maturity.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * A security token may only be created on a chain that accepts the typed
     * security-action block. This keeps L0 and other L1 chains from accepting
     * a profile they cannot enforce.
     */
    public static boolean securityCreationAllowed(NetworkParameters params, Token token) {
        if (!isSecurityToken(token)) {
            return true;
        }
        return params != null
                && params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_SECURITY_ACTION);
    }
}
