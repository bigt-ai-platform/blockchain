package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;

/**
 * Deterministic consensus-side derivation of bridge light-client commitments.
 *
 * <p>Epoch E's checkpoint is the reward beacon at chainlength
 * {@code E * slotsPerEpoch}. Its validator set is the active stake set on the
 * checkpoint's parent ancestry with the epoch-E activation rules and an
 * explicit position bound before the boundary block, so proposers and
 * verifiers derive exactly the same weighted snapshot. The confirmed-block
 * root commits every block confirmed up to that checkpoint and is signed in
 * the bridge transition certificate.</p>
 */
public final class BridgeLightClientCommitments {

    private static final Map<BlockStoreInterface, ConcurrentHashMap<Sha256Hash, Sha256Hash>> ROOT_CACHE =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final int MAX_CACHE_ENTRIES = 256;

    private BridgeLightClientCommitments() {
    }

    public static final class CheckpointFields {
        private final long previousEpoch;
        private final Sha256Hash previousCheckpoint;
        private final long epoch;
        private final Sha256Hash checkpointBlock;
        private final Sha256Hash validatorSetHash;
        private final Sha256Hash confirmedBlocksRoot;
        private final List<StakeRecord> activeValidators;

        CheckpointFields(long previousEpoch, Sha256Hash previousCheckpoint, long epoch,
                Sha256Hash checkpointBlock, Sha256Hash validatorSetHash,
                Sha256Hash confirmedBlocksRoot, List<StakeRecord> activeValidators) {
            this.previousEpoch = previousEpoch;
            this.previousCheckpoint = previousCheckpoint;
            this.epoch = epoch;
            this.checkpointBlock = checkpointBlock;
            this.validatorSetHash = validatorSetHash;
            this.confirmedBlocksRoot = confirmedBlocksRoot;
            this.activeValidators = activeValidators;
        }

        public long getPreviousEpoch() { return previousEpoch; }
        public Sha256Hash getPreviousCheckpoint() { return previousCheckpoint; }
        public long getEpoch() { return epoch; }
        public Sha256Hash getCheckpointBlock() { return checkpointBlock; }
        public Sha256Hash getValidatorSetHash() { return validatorSetHash; }
        public Sha256Hash getConfirmedBlocksRoot() { return confirmedBlocksRoot; }
        public List<StakeRecord> getActiveValidators() { return activeValidators; }
    }

    public static List<StakeRecord> activeValidatorsForBoundary(BlockStoreInterface store,
            long epoch, Sha256Hash prevRewardHash, long boundaryChainlength)
            throws BlockStoreException {
        if (store == null || prevRewardHash == null || epoch < 0 || boundaryChainlength <= 0) {
            return List.of();
        }
        List<StakeRecord> active = store.getActiveStakeDepositsOnAncestryAtPosition(
                epoch, prevRewardHash, boundaryChainlength - 1);
        return active == null ? List.of() : active;
    }

    public static Sha256Hash validatorSetHashForBoundary(BlockStoreInterface store,
            long epoch, Sha256Hash prevRewardHash, long boundaryChainlength)
            throws BlockStoreException {
        List<StakeRecord> active = activeValidatorsForBoundary(store, epoch, prevRewardHash,
                boundaryChainlength);
        if (active.isEmpty()) {
            return null;
        }
        return BridgeValidatorSetCommitment.hashStakeRecords(active);
    }

    /** True when this reward chainlength is an epoch boundary with a bridge checkpoint. */
    public static boolean isCheckpointChainlength(long chainlength, long slotsPerEpoch) {
        return chainlength > 0 && slotsPerEpoch > 0 && chainlength % slotsPerEpoch == 0;
    }

    public static long checkpointChainlength(long epoch, long slotsPerEpoch) {
        if (epoch <= 0 || slotsPerEpoch <= 0) {
            return 0L;
        }
        try {
            return Math.multiplyExact(epoch, slotsPerEpoch);
        } catch (ArithmeticException overflow) {
            return -1L;
        }
    }

    /**
     * Builds the fields signed by validators for transition
     * {@code (epoch - 1) -> epoch}. Returns null when the block or its
     * commitments are not yet available.
     */
    public static CheckpointFields fieldsForBoundary(BlockStoreInterface store,
            NetworkParameters params, long epoch, Sha256Hash expectedBlockHash)
            throws BlockStoreException {
        if (store == null || params == null || epoch <= 0) {
            return null;
        }
        long slots = params.getSlotsPerEpoch();
        long chainlength = checkpointChainlength(epoch, slots);
        if (chainlength <= 0) {
            return null;
        }
        TXReward reward = store.getRewardConfirmedAtHeight(chainlength);
        if (reward == null || reward.getBlockHash() == null) {
            return null;
        }
        if (expectedBlockHash != null && !expectedBlockHash.equals(reward.getBlockHash())) {
            return null;
        }
        Sha256Hash boundaryHash = reward.getBlockHash();
        Block boundary = store.get(boundaryHash);
        if (boundary == null || boundary.getTransactions() == null
                || boundary.getTransactions().isEmpty()) {
            return null;
        }
        RewardInfo rewardInfo;
        try {
            rewardInfo = new RewardInfo().parseChecked(
                    boundary.getTransactions().get(0).getData());
        } catch (Exception e) {
            return null;
        }
        if (rewardInfo == null || rewardInfo.getChainlength() != chainlength) {
            return null;
        }
        Sha256Hash prevReward = rewardInfo.getPrevRewardHash();
        List<StakeRecord> active = activeValidatorsForBoundary(store, epoch, prevReward,
                chainlength);
        if (active.isEmpty()) {
            return null;
        }
        Sha256Hash setHash = BridgeValidatorSetCommitment.hashStakeRecords(active);
        if (rewardInfo.getValidatorSetHash() != null
                && !rewardInfo.getValidatorSetHash().equals(setHash)) {
            return null;
        }
        Sha256Hash prevCheckpoint;
        if (epoch == 1) {
            prevCheckpoint = genesisCheckpointHash(store, params);
        } else {
            TXReward prev = store.getRewardConfirmedAtHeight(
                    checkpointChainlength(epoch - 1, slots));
            prevCheckpoint = prev == null ? null : prev.getBlockHash();
        }
        if (prevCheckpoint == null) {
            return null;
        }
        Sha256Hash confirmedRoot = confirmedRootForBoundary(store, boundaryHash, chainlength);
        if (confirmedRoot == null) {
            return null;
        }
        return new CheckpointFields(epoch - 1, prevCheckpoint, epoch, boundaryHash,
                setHash, confirmedRoot, active);
    }

    public static Sha256Hash genesisCheckpointHash(BlockStoreInterface store,
            NetworkParameters params) throws BlockStoreException {
        try {
            TXReward genesisReward = store.getRewardConfirmedAtHeight(0);
            if (genesisReward != null && genesisReward.getBlockHash() != null) {
                return genesisReward.getBlockHash();
            }
        } catch (Exception ignored) {
            // fall through to deterministic genesis construction
        }
        return params == null ? null : UtilGeneseBlock.createGenesis(params).getHash();
    }

    public static List<Sha256Hash> confirmedBlocksAt(BlockStoreInterface store,
            Sha256Hash boundaryHash, long chainlength) throws BlockStoreException {
        if (store == null || boundaryHash == null || chainlength <= 0) {
            return List.of();
        }
        // H2 (latest review): derive the confirmed set from the boundary
        // beacon's own reward ancestry (each ancestor's RewardInfo.blocks), not
        // from this node's mutable blocks.confirmed flag. Two honest validators
        // with different confirmation timing then commit the same root. The
        // walk is a pure function of boundaryHash, so caching by that hash is
        // reorg-safe (a reorg changes the boundary hash).
        java.util.TreeSet<Sha256Hash> sorted = new java.util.TreeSet<>();
        try {
            java.util.Set<Sha256Hash> confirmed =
                    net.bigtai.server.service.base.SettlementReferences
                            .confirmedBlocksOnAncestry(boundaryHash, store, Integer.MAX_VALUE);
            if (confirmed != null) {
                for (Sha256Hash h : confirmed) {
                    if (h != null) {
                        sorted.add(h);
                    }
                }
            }
        } catch (net.bigtai.exception.VerificationException.MissingDependencyException e) {
            throw new BlockStoreException(
                    "confirmed-block ancestry is incomplete for " + boundaryHash, e);
        }
        // The checkpoint block itself is a confirmed reward block.
        sorted.add(boundaryHash);
        return new ArrayList<>(sorted);
    }

    public static Sha256Hash confirmedRootForBoundary(BlockStoreInterface store,
            Sha256Hash boundaryHash, long chainlength) throws BlockStoreException {
        if (store == null || boundaryHash == null || chainlength <= 0) {
            return null;
        }
        ConcurrentHashMap<Sha256Hash, Sha256Hash> cache =
                ROOT_CACHE.computeIfAbsent(store, k -> new ConcurrentHashMap<>());
        Sha256Hash cached = cache.get(boundaryHash);
        if (cached != null) {
            return cached;
        }
        List<Sha256Hash> hashes = confirmedBlocksAt(store, boundaryHash, chainlength);
        if (hashes.isEmpty()) {
            return null;
        }
        Sha256Hash root = MerkleProof.computeRoot(hashes);
        if (cache.size() >= MAX_CACHE_ENTRIES) {
            cache.clear();
        }
        cache.put(boundaryHash, root);
        return root;
    }
}
