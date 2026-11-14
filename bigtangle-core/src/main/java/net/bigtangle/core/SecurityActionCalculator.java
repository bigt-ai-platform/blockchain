package net.bigtangle.core;

import java.math.BigInteger;

/**
 * Computes a holder's entitlement amount for one action type.
 *
 * <p>For bond face value the token profile key {@code asset.faceValue} is used;
 * if it is absent, the holder's unit balance is treated as principal units.</p>
 */
public final class SecurityActionCalculator {

    private SecurityActionCalculator() {
    }

    public static BigInteger entitlement(Token token, SecurityActionInfo action, BigInteger balance) {
        if (action == null || balance == null || balance.signum() <= 0) {
            return BigInteger.ZERO;
        }
        SecurityActionType type = action.actionTypeEnum();
        if (type == null) {
            return balance;
        }
        BigInteger bondUnits = bondUnits(token, balance);
        switch (type) {
        case CASH_DIVIDEND:
            return SecurityMath.cashAmount(balance, action.getAmountPerUnit());
        case TENDER_OFFER:
        case BUYBACK:
        case REDEMPTION:
            return SecurityMath.cashAmount(SecurityProfile.isBond(token) ? bondUnits : balance,
                    action.getAmountPerUnit());
        case STOCK_DIVIDEND:
        case SPIN_OFF:
            return SecurityMath.ratio(balance, action.getNumerator(), action.getDenominator());
        case FORWARD_SPLIT:
            return SecurityMath.forwardSplitBonus(balance, action.getNumerator(), action.getDenominator());
        case REVERSE_SPLIT:
            return SecurityMath.splitUnits(balance, action.getNumerator(), action.getDenominator());
        case RIGHTS_ISSUE:
            return SecurityMath.rightsShares(balance, action.getNumerator(), action.getDenominator(),
                    action.getAmountPerUnit().signum() > 0 ? action.getAmountPerUnit() : BigInteger.ONE);
        case MERGER:
        case CONVERSION:
            return SecurityMath.mergerShares(balance, action.getNumerator(), action.getDenominator());
        case COUPON:
            return SecurityMath.couponAmount(bondUnits, faceValue(token), action.getCouponRateBps(),
                    action.getDayCount(), action.getPeriodStart(), action.getPeriodEnd());
        case AMORTIZATION:
            return SecurityMath.amortizationAmount(bondUnits, faceValue(token),
                    action.getOldPrincipalFactor(), action.getNewPrincipalFactor());
        case SINKING_FUND:
            return SecurityMath.amortizationAmount(bondUnits, faceValue(token),
                    action.getOldPrincipalFactor(), action.getNewPrincipalFactor());
        case CALL:
        case PUT:
            return SecurityMath.callAmount(bondUnits, action.getAmountPerUnit(),
                    action.getOldPrincipalFactor(), BigInteger.ZERO);
        case VOTING:
            if (SecurityProfile.isBond(token)) {
                return bondUnits.multiply(faceValue(token))
                        .multiply(nonZeroFactor(action.getOldPrincipalFactor()))
                        .divide(SecurityMath.FACTOR_SCALE);
            }
            return balance;
        case DEFAULT:
        case CURE:
        case RESTRUCTURING:
        case OTHER:
        default:
            return balance;
        }
    }

    /** Accrued interest per holding at a settlement time. */
    public static BigInteger accruedInterest(Token token, SecurityActionInfo action, BigInteger balance,
            long settlementEpochSeconds) {
        if (action == null || balance == null || balance.signum() <= 0) {
            return BigInteger.ZERO;
        }
        return SecurityMath.couponAmount(bondUnits(token, balance), faceValue(token),
                action.getCouponRateBps(), action.getDayCount(),
                action.getPeriodStart(), settlementEpochSeconds);
    }

    public static BigInteger bondUnits(Token token, BigInteger balance) {
        if (balance == null) {
            return BigInteger.ZERO;
        }
        int decimals = token == null ? 0 : Math.max(0, token.getDecimals());
        if (decimals == 0) {
            return balance;
        }
        return balance.divide(BigInteger.TEN.pow(decimals));
    }

    private static BigInteger nonZeroFactor(BigInteger factor) {
        return factor == null || factor.signum() <= 0 ? SecurityMath.FACTOR_SCALE : factor;
    }

    public static BigInteger faceValue(Token token) {
        String value = SecurityProfile.value(token, "asset.faceValue");
        if (value == null || value.isEmpty()) {
            return BigInteger.ONE;
        }
        try {
            BigInteger parsed = new BigInteger(value);
            return parsed.signum() > 0 ? parsed : BigInteger.ONE;
        } catch (NumberFormatException e) {
            return BigInteger.ONE;
        }
    }
}
