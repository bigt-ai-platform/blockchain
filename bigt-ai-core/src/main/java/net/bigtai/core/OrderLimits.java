package net.bigtai.core;

import java.math.BigInteger;

/**
 * The single ORDER numeric bound: every order amount and price is
 * {@code 1 .. 2^256 - 1}. Mempool validation and block validation both use this
 * so a transaction accepted into the mempool cannot be rejected on-chain for a
 * different range.
 */
public final class OrderLimits {

    /** 2^256 - 1, the largest unsigned 256-bit value (same bound as the wire field). */
    public static final BigInteger MAX = BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE);

    private OrderLimits() {
    }

    public static boolean isValid(BigInteger value) {
        return value != null && value.signum() > 0 && value.compareTo(MAX) <= 0;
    }
}
