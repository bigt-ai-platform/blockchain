package net.bigtangle.core;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * Deterministic corporate-action math for equity and bond terms.
 *
 * <p>All methods use integer/rational arithmetic with floor rounding. Callers
 * must decide how to handle the remainder (reserve, cash-in-lieu, treasury).
 * Bond principal factors are scaled by {@link #FACTOR_SCALE}.</p>
 */
public final class SecurityMath {

    public static final BigInteger FACTOR_SCALE = BigInteger.valueOf(1_000_000L);
    public static final BigInteger BPS_SCALE = BigInteger.valueOf(10_000L);

    private SecurityMath() {
    }

    public static BigInteger ratio(BigInteger balance, BigInteger numerator, BigInteger denominator) {
        if (balance == null || numerator == null || denominator == null
                || numerator.signum() <= 0 || denominator.signum() <= 0) {
            return BigInteger.ZERO;
        }
        return balance.multiply(numerator).divide(denominator);
    }

    /** New units minted by a forward split: balance * (num - den) / den. */
    public static BigInteger forwardSplitBonus(BigInteger balance, BigInteger numerator, BigInteger denominator) {
        if (numerator == null || denominator == null || numerator.signum() <= 0
                || denominator.signum() <= 0 || numerator.compareTo(denominator) <= 0) {
            return BigInteger.ZERO;
        }
        return balance.multiply(numerator.subtract(denominator)).divide(denominator);
    }

    /** Units after a reverse/forward split. */
    public static BigInteger splitUnits(BigInteger balance, BigInteger numerator, BigInteger denominator) {
        return ratio(balance, numerator, denominator);
    }

    public static BigInteger cashAmount(BigInteger balance, BigInteger amountPerUnit) {
        if (balance == null || amountPerUnit == null || amountPerUnit.signum() <= 0) {
            return BigInteger.ZERO;
        }
        return balance.multiply(amountPerUnit);
    }

    /**
     * Coupon for a bond holding. {@code balanceBonds} is whole-bond units
     * scaled by {@code 10^decimals}; {@code faceValue} is principal per whole
     * bond. The rate is annual bps; the day-count factor is applied as a
     * rational.
     */
    public static BigInteger couponAmount(BigInteger balanceBonds, BigInteger faceValue, int couponRateBps,
            String dayCount, long periodStartEpochSeconds, long periodEndEpochSeconds) {
        if (balanceBonds == null || faceValue == null || couponRateBps <= 0
                || periodEndEpochSeconds <= periodStartEpochSeconds) {
            return BigInteger.ZERO;
        }
        DayFraction fraction = dayFraction(dayCount, periodStartEpochSeconds, periodEndEpochSeconds);
        return balanceBonds.multiply(faceValue)
                .multiply(BigInteger.valueOf(couponRateBps))
                .multiply(fraction.numerator)
                .divide(BPS_SCALE.multiply(fraction.denominator));
    }

    public static BigInteger amortizationAmount(BigInteger balanceBonds, BigInteger faceValue,
            BigInteger oldFactor, BigInteger newFactor) {
        if (balanceBonds == null || faceValue == null || oldFactor == null || newFactor == null
                || oldFactor.compareTo(newFactor) <= 0 || newFactor.signum() < 0) {
            return BigInteger.ZERO;
        }
        return balanceBonds.multiply(faceValue)
                .multiply(oldFactor.subtract(newFactor))
                .divide(FACTOR_SCALE);
    }

    public static BigInteger callAmount(BigInteger balanceBonds, BigInteger pricePerWholeBond,
            BigInteger principalFactor, BigInteger accruedPerWholeBond) {
        if (balanceBonds == null || pricePerWholeBond == null) {
            return BigInteger.ZERO;
        }
        BigInteger factor = principalFactor == null || principalFactor.signum() <= 0
                ? FACTOR_SCALE : principalFactor;
        BigInteger principal = balanceBonds.multiply(pricePerWholeBond).multiply(factor).divide(FACTOR_SCALE);
        BigInteger accrued = accruedPerWholeBond == null ? BigInteger.ZERO
                : balanceBonds.multiply(accruedPerWholeBond);
        return principal.add(accrued);
    }

    public static BigInteger rightsShares(BigInteger balance, BigInteger numerator, BigInteger denominator,
            BigInteger sharesPerRight) {
        if (sharesPerRight == null || sharesPerRight.signum() <= 0) {
            return BigInteger.ZERO;
        }
        return ratio(balance, numerator, denominator).multiply(sharesPerRight);
    }

    public static BigInteger mergerShares(BigInteger oldBalance, BigInteger exchangeNumerator,
            BigInteger exchangeDenominator) {
        return ratio(oldBalance, exchangeNumerator, exchangeDenominator);
    }

    public static BigInteger haircutAmount(BigInteger balance, int haircutBps) {
        if (balance == null || haircutBps <= 0) {
            return balance == null ? BigInteger.ZERO : balance;
        }
        if (haircutBps >= 10_000) {
            return BigInteger.ZERO;
        }
        return balance.multiply(BigInteger.valueOf(10_000 - haircutBps)).divide(BPS_SCALE);
    }

    public static DayFraction dayFraction(String convention, long startEpochSeconds, long endEpochSeconds) {
        if (endEpochSeconds <= startEpochSeconds) {
            return new DayFraction(BigInteger.ZERO, BigInteger.ONE);
        }
        String c = convention == null ? "ACT/365" : convention.toUpperCase();
        LocalDate start = Instant.ofEpochSecond(startEpochSeconds).atZone(ZoneOffset.UTC).toLocalDate();
        LocalDate end = Instant.ofEpochSecond(endEpochSeconds).atZone(ZoneOffset.UTC).toLocalDate();
        long actualDays = end.toEpochDay() - start.toEpochDay();
        switch (c) {
        case "30/360":
            int d1 = Math.min(start.getDayOfMonth(), 30);
            int d2 = Math.min(end.getDayOfMonth(), 30);
            long days360 = 360L * (end.getYear() - start.getYear())
                    + 30L * (end.getMonthValue() - start.getMonthValue()) + (d2 - d1);
            return new DayFraction(BigInteger.valueOf(Math.max(0, days360)), BigInteger.valueOf(360));
        case "ACT/360":
            return new DayFraction(BigInteger.valueOf(actualDays), BigInteger.valueOf(360));
        case "ACT/365":
        default:
            return new DayFraction(BigInteger.valueOf(actualDays), BigInteger.valueOf(365));
        }
    }

    public static final class DayFraction {
        public final BigInteger numerator;
        public final BigInteger denominator;

        public DayFraction(BigInteger numerator, BigInteger denominator) {
            this.numerator = numerator;
            this.denominator = denominator;
        }
    }
}
