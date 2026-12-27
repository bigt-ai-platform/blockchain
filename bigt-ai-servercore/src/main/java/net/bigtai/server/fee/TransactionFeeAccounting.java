package net.bigtai.server.fee;

import java.math.BigInteger;

import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionFeePolicy;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.BridgeBurnFeePolicyRegistry;

/**
 * One canonical fee-surplus calculation shared by block validation, mempool
 * admission, epoch reward accounting and fee-pool accumulation.
 */
public final class TransactionFeeAccounting {

    private TransactionFeeAccounting() {
    }

    /**
     * The BIG-denominated escrow a transaction declares: an ORDER_OPEN offer or
     * a BIG-collateral contract event. Zero on chains/blocks where the hardened
     * split is not active.
     */
    public static BigInteger declaredBigEscrow(Transaction tx, NetworkParameters params,
            long settlementChainlength, BigInteger netBurn) {
        if (tx == null || tx.getData() == null || params == null || !params.orderSettlementChain()) {
            return BigInteger.ZERO;
        }
        if (!params.isHardeningActive(settlementChainlength)) {
            return BigInteger.ZERO;
        }
        try {
            String className = tx.getDataClassName();
            if ("OrderOpen".equals(className)) {
                OrderOpenInfo info = new OrderOpenInfo().parseChecked(tx.getData());
                if (info.getVersion() == 1) {
                    BigInteger fee = attachedFee(tx, params);
                    return netBurn.subtract(fee).max(BigInteger.ZERO);
                }
                if (NetworkParameters.BIGT_AI_TOKENID_STRING.equals(info.getOfferTokenid())
                        && info.getOfferValue() != null && info.getOfferValue().signum() > 0) {
                    return info.getOfferValue();
                }
            } else if ("ContractEventInfo".equals(className)) {
                ContractEventInfo info = new ContractEventInfo().parseChecked(tx.getData());
                if (NetworkParameters.BIGT_AI_TOKENID_STRING.equals(info.getOfferTokenid())
                        && info.getOfferValue() != null && info.getOfferValue().signum() > 0) {
                    return info.getOfferValue();
                }
            }
        } catch (Exception ignore) {
            return BigInteger.ZERO;
        }
        return BigInteger.ZERO;
    }

    /**
     * The fee attached to an action transaction under the chain's active rule:
     * the transaction's own scheduled fee, or the legacy flat default when the
     * schedule is disabled. Shared by order validation/derivation and
     * fee-surplus accounting so they agree on the split.
     */
    public static BigInteger attachedFee(Transaction tx, NetworkParameters params) {
        if (params == null) {
            return BigInteger.ZERO;
        }
        if (params.isFeeScheduleActive()) {
            try {
                return TransactionFeePolicy.requiredFee(tx, params.getFeeSchedule());
            } catch (RuntimeException malformed) {
                // The pending handler rejects malformed payloads; accounting
                // falls back to the flat floor rather than guessing.
            }
        }
        return BigInteger.valueOf(params.getDefaultFee());
    }

    /** Declared escrow plus bridge burn: value that is never fee revenue. */
    public static BigInteger nonFeeBigBurn(Transaction tx, NetworkParameters params,
            long settlementChainlength, BigInteger netBurn) {
        BigInteger escrow = declaredBigEscrow(tx, params, settlementChainlength, netBurn);
        BigInteger bridgeBurn = BridgeBurnFeePolicyRegistry.burnedBigAmount(tx, params);
        return escrow.add(bridgeBurn);
    }

    /** Canonical per-transaction BIG fee surplus after non-fee burn separation. */
    public static BigInteger feeSurplus(Transaction tx, BigInteger bigIn, BigInteger bigOut,
            NetworkParameters params, long settlementChainlength) {
        BigInteger raw = (bigIn == null ? BigInteger.ZERO : bigIn)
                .subtract(bigOut == null ? BigInteger.ZERO : bigOut);
        if (raw.signum() <= 0) {
            return BigInteger.ZERO;
        }
        return raw.subtract(nonFeeBigBurn(tx, params, settlementChainlength, raw))
                .max(BigInteger.ZERO);
    }
}
