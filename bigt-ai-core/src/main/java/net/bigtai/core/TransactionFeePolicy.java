package net.bigtai.core;

import java.math.BigInteger;

/**
 * Pure, deterministic v1 transaction weight and fee calculation
 * (plan/fee-market.md §5.1–5.2, §8.2).
 *
 * <p>No node-local properties and no wall-clock state are read here. Both
 * mempool admission, block validation and the authoritative fee endpoint call
 * this class.</p>
 */
public final class TransactionFeePolicy {

    private static final BigInteger RATE_DENOMINATOR =
            BigInteger.valueOf(FeeSchedule.FEE_RATE_DENOMINATOR);

    private TransactionFeePolicy() {
    }

    /** Raised when a transaction violates the schedule's canonical/weight limits. */
    public static final class InvalidFeeTransaction extends RuntimeException {
        public InvalidFeeTransaction(String message) {
            super(message);
        }

        public InvalidFeeTransaction(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Complete fee breakdown used by validation, mempool and /fee/calculate. */
    public record Breakdown(
            int policyVersion,
            boolean policyEnabled,
            long canonicalTxBytes,
            long outputCount,
            long extraOutputs,
            long sigOps,
            long persistentPayloadBytes,
            long weight,
            long includedWeight,
            long chargeableWeight,
            long extraOutputWeight,
            long billableWeight,
            BigInteger baseFee,
            long feeRatePerKb,
            BigInteger weightFee,
            BigInteger requiredFee) {
    }

    /**
     * Analyze and validate a transaction against {@code schedule}.
     *
     * <p>Rejects non-ASCII dataClassName (ambiguous wire encoding across
     * clients), malformed scripts, overflow, and per-transaction byte /
     * persistent-byte / block-weight ceilings.</p>
     */
    public static Breakdown analyze(Transaction tx, FeeSchedule schedule) {
        if (tx == null) {
            throw new InvalidFeeTransaction("transaction is null");
        }
        if (schedule == null) {
            throw new InvalidFeeTransaction("fee schedule is null");
        }
        if (!schedule.isEnabled()) {
            return new Breakdown(schedule.getVersion(), false, 0L, 0L, 0L, 0L, 0L, 0L,
                    schedule.getIncludedWeight(), 0L, 0L, 0L, BigInteger.ZERO,
                    schedule.getFeeRatePerKb(), BigInteger.ZERO, BigInteger.ZERO);
        }
        String dataClassName = tx.getDataClassName();
        if (dataClassName != null) {
            for (int i = 0; i < dataClassName.length(); i++) {
                if (dataClassName.charAt(i) > 0x7F) {
                    throw new InvalidFeeTransaction(
                            "dataClassName must be ASCII for canonical fee calculation");
                }
            }
        }

        long canonicalBytes;
        try {
            canonicalBytes = tx.bitcoinSerialize().length;
        } catch (RuntimeException e) {
            throw new InvalidFeeTransaction("transaction is not canonically serializable", e);
        }
        if (canonicalBytes > schedule.getMaxTxBytes()) {
            throw new InvalidFeeTransaction("transaction exceeds maxTxBytes: " + canonicalBytes
                    + " > " + schedule.getMaxTxBytes());
        }

        long outputCount = tx.getOutputs() == null ? 0L : tx.getOutputs().size();
        long extraOutputs = Math.max(0L, outputCount - 1L);
        long extraOutputWeight;
        try {
            extraOutputWeight = Math.multiplyExact(FeeSchedule.EXTRA_OUTPUT_WEIGHT, extraOutputs);
        } catch (ArithmeticException e) {
            throw new InvalidFeeTransaction("extra-output weight overflow");
        }

        long sigOps;
        try {
            sigOps = tx.getSigOpCount();
        } catch (Exception e) {
            throw new InvalidFeeTransaction("transaction sigops are not derivable", e);
        }

        long persistentBytes = schedule.persistentPayloadBytes(tx);
        if (persistentBytes > schedule.getMaxTxPersistentBytes()) {
            throw new InvalidFeeTransaction("transaction exceeds maxTxPersistentBytes: "
                    + persistentBytes + " > " + schedule.getMaxTxPersistentBytes());
        }

        long weight;
        try {
            long sigopWeight = Math.multiplyExact(FeeSchedule.SIGOP_WEIGHT, sigOps);
            weight = Math.addExact(Math.addExact(canonicalBytes, persistentBytes), sigopWeight);
        } catch (ArithmeticException e) {
            throw new InvalidFeeTransaction("transaction weight overflow");
        }
        if (weight > schedule.getMaxBlockWeight()) {
            throw new InvalidFeeTransaction("transaction weight exceeds maxBlockWeight: "
                    + weight + " > " + schedule.getMaxBlockWeight());
        }

        long includedWeight = schedule.getIncludedWeight();
        long chargeableWeight = Math.max(0L, weight - includedWeight);
        long billableWeight;
        try {
            billableWeight = Math.addExact(chargeableWeight, extraOutputWeight);
        } catch (ArithmeticException e) {
            throw new InvalidFeeTransaction("billable weight overflow");
        }

        BigInteger weightFee = weightFee(billableWeight, schedule.getFeeRatePerKb());
        BigInteger baseFee = BigInteger.valueOf(schedule.getBaseFee());
        BigInteger requiredFee = baseFee.add(weightFee);
        if (requiredFee.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            throw new InvalidFeeTransaction("required fee exceeds the bounded chain value");
        }
        return new Breakdown(schedule.getVersion(), true, canonicalBytes, outputCount,
                extraOutputs, sigOps, persistentBytes, weight, includedWeight,
                chargeableWeight, extraOutputWeight, billableWeight, baseFee,
                schedule.getFeeRatePerKb(), weightFee, requiredFee);
    }

    /** ceil(billableWeight * feeRatePerKb / 1000), all integer arithmetic. */
    public static BigInteger weightFee(long billableWeight, long feeRatePerKb) {
        if (billableWeight <= 0L || feeRatePerKb <= 0L) {
            return BigInteger.ZERO;
        }
        BigInteger product = BigInteger.valueOf(billableWeight)
                .multiply(BigInteger.valueOf(feeRatePerKb));
        return product.add(RATE_DENOMINATOR.subtract(BigInteger.ONE))
                .divide(RATE_DENOMINATOR);
    }

    /** Required fee only, validating transaction caps as a side effect. */
    public static BigInteger requiredFee(Transaction tx, FeeSchedule schedule) {
        return analyze(tx, schedule).requiredFee();
    }

    /**
     * Compare fee-rate priority of two transactions by integer
     * cross-multiplication: surplus_a / weight_a vs surplus_b / weight_b.
     * Higher-surplus-per-weight wins; canonical txid is the deterministic
     * tie-break (lexicographically smaller hash first).
     */
    public static int compareFeeRate(BigInteger surplusA, long weightA, Sha256Hash hashA,
            BigInteger surplusB, long weightB, Sha256Hash hashB) {
        BigInteger safeSurplusA = surplusA == null || surplusA.signum() < 0
                ? BigInteger.ZERO : surplusA;
        BigInteger safeSurplusB = surplusB == null || surplusB.signum() < 0
                ? BigInteger.ZERO : surplusB;
        BigInteger left = safeSurplusA.multiply(BigInteger.valueOf(Math.max(1L, weightB)));
        BigInteger right = safeSurplusB.multiply(BigInteger.valueOf(Math.max(1L, weightA)));
        int cmp = left.compareTo(right);
        if (cmp != 0) {
            return cmp;
        }
        // Deterministic tie-break: smaller txid is higher priority.
        String ha = hashA == null ? "" : hashA.toString();
        String hb = hashB == null ? "" : hashB.toString();
        return Integer.compare(0, ha.compareTo(hb));
    }
}
