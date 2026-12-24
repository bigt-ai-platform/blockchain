package net.bigtai.core;

import java.math.BigInteger;

/**
 * Canonical stake weight rules shared by consensus finality and bridge
 * light-client validator-set commitments. Keeping one implementation prevents
 * a light client from weighting a validator differently from the source
 * chain's own PoS supermajority.
 */
public final class StakeWeights {

    public static final BigInteger MIN_STAKE = BigInteger.valueOf(32_000_000_000L);
    /** Bounded influence per validator (32 BIG base units). */
    public static final BigInteger MAX_EFFECTIVE_BALANCE = MIN_STAKE;

    private StakeWeights() {
    }

    public static BigInteger effectiveBalance(BigInteger amount) {
        if (amount == null || amount.signum() <= 0) {
            return BigInteger.ZERO;
        }
        return amount.min(MAX_EFFECTIVE_BALANCE);
    }

    public static BigInteger effectiveBalance(StakeRecord record) {
        return record == null ? BigInteger.ZERO : effectiveBalance(record.getAmount());
    }
}
