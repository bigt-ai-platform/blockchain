package net.bigtai.server.service;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * Chain-derived confirmation reads shared by consensus verdicts.
 *
 * <p>A per-hash {@code txreward.confirmed} or {@code blocks.confirmed} flag is
 * node-local mutable state. The canonical confirmation fact is the unique
 * confirmed reward row at the block's own reward chainlength, derived from the
 * block's {@link RewardInfo} (or, for a pruned body, the durable reward-row
 * chainlength). Read failures are deferrals ({@link TransientCheckException}),
 * never {@code false}.
 */
public final class CanonicalConfirmation {

    private CanonicalConfirmation() {
    }

    /**
     * Reward chainlength of {@code hash}: 0 for genesis, the {@code RewardInfo}
     * chainlength for a beacon, or the durable reward-row chainlength when the
     * body is pruned. {@code -1} when the hash is not a reward block / has no
     * reward row. Store read failures throw {@link TransientCheckException}.
     */
    public static long rewardChainlengthOf(Sha256Hash hash, BlockStoreInterface store) {
        if (hash == null || store == null) {
            return -1L;
        }
        Block block;
        try {
            block = store.get(hash);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("reward block is unreadable at " + hash, e);
        }
        if (block != null) {
            if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return 0L;
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                try {
                    if (block.getTransactions() == null || block.getTransactions().isEmpty()
                            || block.getTransactions().get(0) == null
                            || block.getTransactions().get(0).getData() == null) {
                        return -1L;
                    }
                    RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
                    return ri == null ? -1L : ri.getChainlength();
                } catch (TransientCheckException e) {
                    throw e;
                } catch (Exception malformed) {
                    return -1L;
                }
            }
        }
        // Body pruned or absent: the reward row carries the block's immutable
        // reward chainlength, so a pruned confirmed marker is still classifiable.
        try {
            return store.getRewardChainLength(hash);
        } catch (UnsupportedOperationException unsupported) {
            return -1L;
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("reward position is unreadable at " + hash, e);
        }
    }

    /** Canonical confirmation derived from the unique confirmed reward row at the block's height. */
    public static boolean isConfirmed(Sha256Hash hash, BlockStoreInterface store) {
        return isConfirmed(hash, store, -1L);
    }

    public static boolean isConfirmed(Sha256Hash hash, BlockStoreInterface store, long chainlengthHint) {
        if (hash == null || store == null) {
            return false;
        }
        long chainlength = chainlengthHint;
        if (chainlength < 0) {
            chainlength = rewardChainlengthOf(hash, store);
        }
        if (chainlength < 0) {
            return false;
        }
        TXReward confirmed;
        try {
            confirmed = store.getRewardConfirmedAtHeight(chainlength);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "canonical confirmation is unreadable for " + hash + " at chainlength " + chainlength, e);
        }
        return confirmed != null && hash.equals(confirmed.getBlockHash());
    }

    /**
     * The canonical reward position at which {@code hash} is confirmed, or
     * {@code -1} when only node-local flags say it is confirmed. For a reward
     * block/genesis this is its own confirmed reward position; for a referenced
     * block it is the reward position of its durably recorded confirming beacon
     * when that beacon itself is canonically confirmed. Read failures defer via
     * {@link TransientCheckException}.
     */
    public static long confirmedChainlength(Sha256Hash hash, BlockStoreInterface store) {
        if (hash == null || store == null) {
            return -1L;
        }
        long own = rewardChainlengthOf(hash, store);
        if (own >= 0 && isConfirmed(hash, store, own)) {
            return own;
        }
        Sha256Hash confirmingBeacon;
        try {
            confirmingBeacon = store.getConfirmingBeacon(hash);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "confirming-beacon provenance is unreadable for " + hash, e);
        }
        if (confirmingBeacon == null) {
            return -1L;
        }
        long beaconChainlength = rewardChainlengthOf(confirmingBeacon, store);
        if (beaconChainlength < 0) {
            return -1L;
        }
        return isConfirmed(confirmingBeacon, store, beaconChainlength) ? beaconChainlength : -1L;
    }

    /**
     * True when a non-beacon block (STAKE/SLASHING/EXIT/...) is still confirmed
     * on the canonical branch: its durable confirming-beacon provenance names a
     * beacon that is itself canonically confirmed. Read failures defer.
     */
    public static boolean isBlockConfirmedOnCanonicalBranch(Sha256Hash blockHash, BlockStoreInterface store) {
        return confirmedChainlength(blockHash, store) >= 0;
    }
}
