package net.bigtangle.core;

/**
 * Claim types carried by a {@link SecurityClaimInfo} payload.
 * Persisted by name, so new values may be appended without shifting ordinals.
 */
public enum SecurityClaimType {
    DIVIDEND,
    COUPON,
    PRINCIPAL,
    CONVERSION,
    VOTE,
    OTHER;

    public static SecurityClaimType fromName(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        try {
            return valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
