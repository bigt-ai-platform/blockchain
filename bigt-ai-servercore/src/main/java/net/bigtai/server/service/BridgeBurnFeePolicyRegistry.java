package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.concurrent.atomic.AtomicReference;

import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;

/** Process-wide registry for the bridge burn fee seam (idempotent per class). */
public final class BridgeBurnFeePolicyRegistry {

    private static final AtomicReference<BridgeBurnFeePolicy> POLICY = new AtomicReference<>();

    private BridgeBurnFeePolicyRegistry() {
    }

    public static void register(BridgeBurnFeePolicy policy) {
        if (policy != null) {
            POLICY.set(policy);
        }
    }

    public static BridgeBurnFeePolicy policy() {
        return POLICY.get();
    }

    public static BigInteger burnedBigAmount(Transaction tx, NetworkParameters params) {
        BridgeBurnFeePolicy policy = POLICY.get();
        if (policy == null || tx == null || params == null) {
            return BigInteger.ZERO;
        }
        try {
            BigInteger amount = policy.burnedBigAmount(tx, params);
            return amount == null || amount.signum() < 0 ? BigInteger.ZERO : amount;
        } catch (RuntimeException malformed) {
            return BigInteger.ZERO;
        }
    }
}
