package net.bigtai.server.remote;

import java.math.BigInteger;

/**
 * Settles the drill's pre-lock {@code vault - supply} baseline before the
 * expected value is used to judge the post-release supply invariant.
 *
 * <p>The baseline is accepted only after the same vault collateral and
 * wrapped L1 supply were observed unchanged across several L1 finalized
 * epochs, with at least one confirmed L1 epoch-start beacon after the baseline
 * was taken. L1 fees are paid only by epoch-start beacons, and a missed
 * epoch-start beacon leaves earlier fees eligible for a later one, so one
 * unchanged reading after a single epoch advance is not sufficient. If a
 * delayed payout changes the reading during settling, the baseline is
 * replaced and the stable-epoch count restarts.</p>
 */
final class BridgeBaselineSettler {

    static final int DEFAULT_REQUIRED_STABLE_L1_EPOCHS = 3;

    private final int requiredStableL1Epochs;
    private BridgeSupplyInvariant.Baseline baseline;
    private long baselineL1ChainLength;
    private long lastL0Epoch;
    private long lastL1Epoch;
    private long maxEpochStartChainLength = -1L;
    private int stableL1Epochs;

    BridgeBaselineSettler(BigInteger vaultLocked, BigInteger wrappedSupply,
            long l0FinalizedEpoch, long l1FinalizedEpoch, long l1ConfirmedChainLength) {
        this(vaultLocked, wrappedSupply, l0FinalizedEpoch, l1FinalizedEpoch,
                l1ConfirmedChainLength, DEFAULT_REQUIRED_STABLE_L1_EPOCHS);
    }

    BridgeBaselineSettler(BigInteger vaultLocked, BigInteger wrappedSupply,
            long l0FinalizedEpoch, long l1FinalizedEpoch, long l1ConfirmedChainLength,
            int requiredStableL1Epochs) {
        if (requiredStableL1Epochs < 2) {
            throw new IllegalArgumentException(
                    "requiredStableL1Epochs must cover several epochs: "
                            + requiredStableL1Epochs);
        }
        if (l1ConfirmedChainLength < 0) {
            throw new IllegalArgumentException(
                    "l1ConfirmedChainLength must be non-negative: " + l1ConfirmedChainLength);
        }
        this.requiredStableL1Epochs = requiredStableL1Epochs;
        this.baseline = BridgeSupplyInvariant.baseline(vaultLocked, wrappedSupply);
        this.baselineL1ChainLength = l1ConfirmedChainLength;
        this.lastL0Epoch = l0FinalizedEpoch;
        this.lastL1Epoch = l1FinalizedEpoch;
    }

    /** Records a confirmed L1 epoch-start beacon found at this reward chainlength. */
    void markEpochStartBeacon(long chainLength) {
        if (chainLength >= 0) {
            maxEpochStartChainLength = Math.max(maxEpochStartChainLength, chainLength);
        }
    }

    /**
     * Applies one observation taken after both chains advanced a finalized
     * epoch. Returns true when the baseline has settled.
     */
    boolean observe(long l0FinalizedEpoch, long l1FinalizedEpoch,
            BigInteger vaultLocked, BigInteger wrappedSupply, long l1ConfirmedChainLength) {
        BridgeSupplyInvariant.Baseline next =
                BridgeSupplyInvariant.baseline(vaultLocked, wrappedSupply);
        if (!next.vault().equals(baseline.vault())
                || !next.supply().equals(baseline.supply())) {
            baseline = next;
            baselineL1ChainLength = l1ConfirmedChainLength;
            lastL0Epoch = l0FinalizedEpoch;
            lastL1Epoch = l1FinalizedEpoch;
            stableL1Epochs = 0;
            return false;
        }
        if (l1FinalizedEpoch <= lastL1Epoch || l0FinalizedEpoch <= lastL0Epoch) {
            return false;
        }
        lastL0Epoch = l0FinalizedEpoch;
        lastL1Epoch = l1FinalizedEpoch;
        stableL1Epochs++;
        return settled();
    }

    boolean settled() {
        return stableL1Epochs >= requiredStableL1Epochs
                && maxEpochStartChainLength > baselineL1ChainLength;
    }

    BridgeSupplyInvariant.Baseline baseline() {
        return baseline;
    }

    long baselineL1ChainLength() {
        return baselineL1ChainLength;
    }

    long lastL0Epoch() {
        return lastL0Epoch;
    }

    long lastL1Epoch() {
        return lastL1Epoch;
    }

    int stableL1Epochs() {
        return stableL1Epochs;
    }

    int requiredStableL1Epochs() {
        return requiredStableL1Epochs;
    }

    String describe() {
        return "baseline(vault=" + baseline.vault() + ", supply=" + baseline.supply()
                + ", gap=" + baseline.gap() + ", baselineL1ChainLength="
                + baselineL1ChainLength + ", epochStartChainLength="
                + maxEpochStartChainLength + ", stableL1Epochs=" + stableL1Epochs
                + "/" + requiredStableL1Epochs + ", L0/L1 finalized epochs="
                + lastL0Epoch + "/" + lastL1Epoch + ")";
    }
}
