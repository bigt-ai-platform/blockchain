package net.bigtangle.core;

import java.math.BigInteger;

/**
 * Action-type validation for equity/bond security actions. This is deliberately
 * separate from the wire payload so the rules can be unit-tested and reused by
 * the snapshot/payout services.
 */
public final class SecurityActionRules {

    private SecurityActionRules() {
    }

    public static String validate(SecurityActionInfo action, Token token) {
        if (action == null || token == null) {
            return "missing action or token";
        }
        SecurityActionType type = action.actionTypeEnum();
        if (type == null) {
            return "unknown action type";
        }
        if (action.getTokenId() == null || action.getTokenId().isEmpty()
                || action.getSequence() <= 0 || action.getRecordChainlength() <= 0
                || action.getPayChainlength() < action.getRecordChainlength()
                || (action.getExChainlength() > 0 && action.getExChainlength() > action.getRecordChainlength())) {
            return "invalid action ids/dates";
        }
        if ((!SecurityProfile.EQUITY.equals(action.getAssetClass())
                && !SecurityProfile.BOND.equals(action.getAssetClass()))
                || !action.getAssetClass().equals(SecurityProfile.assetClass(token))) {
            return "asset class mismatch";
        }
        if (action.getTermsHash() == null || action.getTermsHash().isEmpty()
                || action.getLegalDocHash() == null || action.getLegalDocHash().isEmpty()
                || !SecurityActionSupportHex.isHex32(action.getEntitlementRoot())
                || action.getEntitlementTotal() == null || action.getEntitlementTotal().signum() < 0
                || action.getPayoutPool() == null || action.getPayoutPool().signum() < 0) {
            return "invalid action commitment";
        }
        if (action.getPayoutPool().signum() > 0
                && (action.getPayoutTokenId() == null || action.getPayoutTokenId().isEmpty())) {
            return "payout token required";
        }
        if (requiresPayoutToken(type)
                && (action.getPayoutTokenId() == null || action.getPayoutTokenId().isEmpty())) {
            return "payout token required";
        }
        if (!allowedForAssetClass(type, action.getAssetClass())) {
            return "action not allowed for asset class";
        }
        switch (type) {
        case FORWARD_SPLIT:
        case REVERSE_SPLIT:
            if (!positiveRatio(action)) {
                return "split ratio required";
            }
            break;
        case RIGHTS_ISSUE:
            if (!positiveRatio(action) || action.getStrikePrice().signum() < 0) {
                return "rights ratio/strike required";
            }
            break;
        case MERGER:
            if (action.getSuccessorTokenId() == null || action.getSuccessorTokenId().isEmpty()
                    || !positiveRatio(action)) {
                return "merger successor/ratio required";
            }
            break;
        case CASH_DIVIDEND:
        case SINKING_FUND:
        case CALL:
        case PUT:
        case REDEMPTION:
        case TENDER_OFFER:
        case BUYBACK:
            if (action.getAmountPerUnit().signum() <= 0 && action.getPayoutPool().signum() <= 0) {
                return "amount or pool required";
            }
            break;
        case STOCK_DIVIDEND:
        case SPIN_OFF:
        case CONVERSION:
            if (!positiveRatio(action)) {
                return "ratio required";
            }
            break;
        case COUPON:
            if (action.getCouponRateBps() <= 0 || action.getPeriodEnd() <= action.getPeriodStart()
                    || action.getDayCount() == null || action.getDayCount().isEmpty()
                    || action.getPayoutTokenId() == null || action.getPayoutTokenId().isEmpty()) {
                return "coupon terms required";
            }
            break;
        case AMORTIZATION:
            if (action.getOldPrincipalFactor().signum() <= 0
                    || action.getNewPrincipalFactor().signum() < 0
                    || action.getOldPrincipalFactor().compareTo(action.getNewPrincipalFactor()) <= 0
                    || action.getPayoutPool().signum() <= 0) {
                return "amortization factors/pool required";
            }
            break;
        case VOTING:
        case DEFAULT:
        case CURE:
        case RESTRUCTURING:
        case OTHER:
            break;
        default:
            break;
        }
        return null;
    }

    private static boolean positiveRatio(SecurityActionInfo action) {
        return action.getNumerator() != null && action.getDenominator() != null
                && action.getNumerator().signum() > 0 && action.getDenominator().signum() > 0;
    }

    private static boolean requiresPayoutToken(SecurityActionType type) {
        switch (type) {
        case CASH_DIVIDEND:
        case STOCK_DIVIDEND:
        case COUPON:
        case AMORTIZATION:
        case CALL:
        case PUT:
        case REDEMPTION:
        case TENDER_OFFER:
        case BUYBACK:
            return true;
        default:
            return false;
        }
    }

    private static boolean allowedForAssetClass(SecurityActionType type, String assetClass) {
        boolean equity = SecurityProfile.EQUITY.equals(assetClass);
        boolean bond = SecurityProfile.BOND.equals(assetClass);
        switch (type) {
        case CASH_DIVIDEND:
        case STOCK_DIVIDEND:
        case FORWARD_SPLIT:
        case REVERSE_SPLIT:
        case RIGHTS_ISSUE:
        case SPIN_OFF:
            return equity;
        case COUPON:
        case AMORTIZATION:
        case SINKING_FUND:
        case CALL:
        case PUT:
            return bond;
        case MERGER:
        case TENDER_OFFER:
        case BUYBACK:
        case REDEMPTION:
        case VOTING:
        case CONVERSION:
        case RESTRUCTURING:
        case DEFAULT:
        case CURE:
        case OTHER:
            return equity || bond;
        default:
            return false;
        }
    }

    /** Small local helper to keep the core rules independent of server code. */
    private static final class SecurityActionSupportHex {
        private static boolean isHex32(String value) {
            if (value == null || value.length() != 64) {
                return false;
            }
            try {
                return Utils.HEX.decode(value).length == 32;
            } catch (RuntimeException e) {
                return false;
            }
        }
    }

    public static BigInteger nonNegative(BigInteger value) {
        return value == null ? BigInteger.ZERO : value.max(BigInteger.ZERO);
    }
}
