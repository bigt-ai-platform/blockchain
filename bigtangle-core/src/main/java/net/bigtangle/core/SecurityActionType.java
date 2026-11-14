package net.bigtangle.core;

/**
 * Corporate-action types carried by a {@link SecurityActionInfo} payload.
 * Persisted by name, so new values may be appended without shifting ordinals.
 */
public enum SecurityActionType {
    CASH_DIVIDEND,
    STOCK_DIVIDEND,
    FORWARD_SPLIT,
    REVERSE_SPLIT,
    RIGHTS_ISSUE,
    MERGER,
    SPIN_OFF,
    TENDER_OFFER,
    BUYBACK,
    REDEMPTION,
    VOTING,
    COUPON,
    AMORTIZATION,
    SINKING_FUND,
    CALL,
    PUT,
    CONVERSION,
    RESTRUCTURING,
    DEFAULT,
    CURE,
    OTHER;

    public static SecurityActionType fromName(String name) {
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
