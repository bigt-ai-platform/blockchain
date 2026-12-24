package net.bigtai.bridge.lightclient;

import java.util.Objects;

import net.bigtai.core.Sha256Hash;

/**
 * Trusted bridge light-client state for one source chain. {@code validatorSet}
 * is the set authorized to sign the transition from this checkpoint to the
 * next epoch.
 */
public final class BridgeLightClientState {
    private final String chainId;
    private final long epoch;
    private final Sha256Hash checkpointHash;
    private final ValidatorSetSnapshot validatorSet;

    public BridgeLightClientState(String chainId, long epoch, Sha256Hash checkpointHash,
            ValidatorSetSnapshot validatorSet) {
        if (chainId == null || chainId.isEmpty()) {
            throw new IllegalArgumentException("chainId is required");
        }
        if (epoch < 0 || checkpointHash == null || validatorSet == null) {
            throw new IllegalArgumentException("invalid light-client state");
        }
        this.chainId = chainId;
        this.epoch = epoch;
        this.checkpointHash = checkpointHash;
        this.validatorSet = validatorSet;
    }

    public String getChainId() {
        return chainId;
    }

    public long getEpoch() {
        return epoch;
    }

    public Sha256Hash getCheckpointHash() {
        return checkpointHash;
    }

    public ValidatorSetSnapshot getValidatorSet() {
        return validatorSet;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof BridgeLightClientState)) {
            return false;
        }
        BridgeLightClientState that = (BridgeLightClientState) other;
        return epoch == that.epoch && chainId.equals(that.chainId)
                && checkpointHash.equals(that.checkpointHash)
                && validatorSet.equals(that.validatorSet);
    }

    @Override
    public int hashCode() {
        return Objects.hash(chainId, epoch, checkpointHash, validatorSet);
    }
}
