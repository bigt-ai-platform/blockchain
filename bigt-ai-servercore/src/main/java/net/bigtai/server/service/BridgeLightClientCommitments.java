package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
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
import net.bigtai.core.Utils;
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

    /**
     * F4: bounded root cache keyed by chain id and boundary block hash, so a
     * new store instance (or a reorg to a different boundary) misses instead
     * of returning a store-identity-scoped cached root.
     */
    private static final Map<String, Sha256Hash> ROOT_CACHE =
            Collections.synchronizedMap(
                    new java.util.LinkedHashMap<String, Sha256Hash>(128, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<String, Sha256Hash> eldest) {
                            return size() > MAX_CACHE_ENTRIES;
                        }
                    });
    private static final int MAX_CACHE_ENTRIES = 512;
    private static final String CONFIRM_SERVICE = "bridge_confirm";
    private static final String CONFIRM_PREFIX = "c|";
    /**
     * C3 (2026-12-25 review): version the cumulative key. A row written by the
     * previous implementation could be a PARTIAL snapshot (the delta walk
     * stopped at a missing row and still saved), and such a row must never be
     * trusted again. Rows under the old prefix are ignored (and cleared on
     * rollback).
     */
    private static final String CUMULATIVE_PREFIX = "cs2|";
    private static final String LEGACY_CUMULATIVE_PREFIX = "cs|";
    /**
     * F4: a cumulative confirmed-reference snapshot every this many beacon
     * chainlengths bounds the delta-chain walk to a fixed number of rows.
     */
    private static final int CUMULATIVE_SNAPSHOT_INTERVAL = 256;
    private static final Sha256Hash NO_PARENT = Sha256Hash.ZERO_HASH;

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
        try {
            return BridgeValidatorSetCommitment.hashStakeRecords(active);
        } catch (IllegalArgumentException tooMany) {
            // H2: an over-limit validator set has no valid bridge commitment;
            // the caller treats the missing commitment deterministically.
            return null;
        }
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
        Sha256Hash setHash;
        try {
            setHash = BridgeValidatorSetCommitment.hashStakeRecords(active);
        } catch (IllegalArgumentException tooMany) {
            return null;
        }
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

    /**
     * Persist only the references THIS beacon confirmed (a small per-beacon
     * delta) plus its reward parent. {@link #confirmedBlocksAt} folds these
     * rows without walking old beacon bodies, so the confirmed set grows
     * linearly in storage instead of re-deriving a cumulative list at every
     * checkpoint.
     */
    public static void recordConfirmedReferences(Block beacon,
            Collection<Sha256Hash> acceptedReferences, NetworkParameters params,
            BlockStoreInterface store) {
        if (beacon == null || beacon.getHash() == null || store == null) {
            return;
        }
        try {
            Sha256Hash parent = null;
            long chainlength = -1L;
            if (beacon.getTransactions() != null && !beacon.getTransactions().isEmpty()
                    && beacon.getTransactions().get(0) != null
                    && beacon.getTransactions().get(0).getData() != null) {
                try {
                    RewardInfo ri = new RewardInfo().parseChecked(
                            beacon.getTransactions().get(0).getData());
                    parent = ri == null ? null : ri.getPrevRewardHash();
                    chainlength = ri == null ? -1L : ri.getChainlength();
                } catch (Exception ignored) {
                    parent = null;
                }
            }
            if (parent == null || parent.equals(Sha256Hash.ZERO_HASH)) {
                parent = NO_PARENT;
            } else {
                Sha256Hash genesis = null;
                try {
                    genesis = genesisCheckpointHash(store, params);
                } catch (Exception ignored) {
                    genesis = null;
                }
                if (genesis != null && genesis.equals(parent)) {
                    parent = NO_PARENT;
                }
            }
            TreeSet<Sha256Hash> unique = new TreeSet<>();
            if (acceptedReferences != null) {
                for (Sha256Hash hash : acceptedReferences) {
                    if (hash != null) {
                        unique.add(hash);
                    }
                }
            }
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream out = new java.io.DataOutputStream(baos);
            out.writeInt(1);
            out.write(parent.getBytes());
            out.writeInt(unique.size());
            for (Sha256Hash hash : unique) {
                out.write(hash.getBytes());
            }
            out.flush();
            store.savePosState(CONFIRM_SERVICE,
                    CONFIRM_PREFIX + Utils.HEX.encode(beacon.getHash().getBytes()),
                    baos.toByteArray());
            if (chainlength > 0
                    && chainlength % CUMULATIVE_SNAPSHOT_INTERVAL == 0) {
                saveCumulativeSnapshot(store, beacon.getHash());
            }
        } catch (UnsupportedOperationException ignored) {
            // minimal fixture store: body fallback remains
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(BridgeLightClientCommitments.class)
                    .debug("confirmed-reference delta not recorded for {}: {}",
                            beacon.getHash(), e.getMessage());
        }
    }

    /** Drop the per-beacon confirmed-reference delta when a beacon is unconfirmed. */
    public static void clearConfirmedReferences(Sha256Hash beacon, BlockStoreInterface store) {
        if (beacon == null || store == null) {
            return;
        }
        try {
            store.deletePosState(CONFIRM_SERVICE,
                    CONFIRM_PREFIX + Utils.HEX.encode(beacon.getBytes()));
            store.deletePosState(CONFIRM_SERVICE,
                    CUMULATIVE_PREFIX + Utils.HEX.encode(beacon.getBytes()));
            store.deletePosState(CONFIRM_SERVICE,
                    LEGACY_CUMULATIVE_PREFIX + Utils.HEX.encode(beacon.getBytes()));
        } catch (UnsupportedOperationException ignored) {
            // minimal fixture store
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(BridgeLightClientCommitments.class)
                    .debug("confirmed-reference delta not cleared for {}: {}",
                            beacon, e.getMessage());
        }
    }

    private record ConfirmDelta(Sha256Hash parent, List<Sha256Hash> references) {
    }

    /**
     * Cumulative confirmed references through {@code beacon} (excluding beacon
     * hashes), or {@code null} when the delta chain is incomplete and the full
     * reward-ancestry walk is unavailable. Callers must never persist a
     * partial result: an incomplete cumulative row would silently change every
     * later confirmed-block root.
     */
    private static TreeSet<Sha256Hash> cumulativeReferencesThrough(BlockStoreInterface store,
            Sha256Hash beacon) {
        TreeSet<Sha256Hash> sorted = new TreeSet<>();
        Sha256Hash cursor = beacon;
        java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
        while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor)) {
            if (!visited.add(cursor)) {
                return null; // cycle: incomplete/corrupt delta chain
            }
            List<Sha256Hash> snapshot = readCumulativeSnapshot(store, cursor);
            if (snapshot != null) {
                sorted.addAll(snapshot);
                return sorted;
            }
            ConfirmDelta delta = readConfirmDelta(store, cursor);
            if (delta == null) {
                // Missing delta (for example a beacon confirmed before this
                // row existed, or a reorg/prune). Fall back to the full
                // deterministic reward-ancestry walk; if that is unavailable
                // report incomplete instead of saving what we have.
                try {
                    java.util.Set<Sha256Hash> full =
                            net.bigtai.server.service.base.SettlementReferences
                                    .confirmedBlocksOnAncestry(cursor, store, Integer.MAX_VALUE);
                    if (full == null) {
                        return null;
                    }
                    for (Sha256Hash hash : full) {
                        if (hash != null) {
                            sorted.add(hash);
                        }
                    }
                    return sorted;
                } catch (Exception unavailable) {
                    return null;
                }
            }
            sorted.addAll(delta.references());
            cursor = delta.parent();
        }
        return sorted;
    }

    private static void saveCumulativeSnapshot(BlockStoreInterface store, Sha256Hash beacon) {
        try {
            TreeSet<Sha256Hash> sorted = cumulativeReferencesThrough(store, beacon);
            if (sorted == null) {
                org.slf4j.LoggerFactory.getLogger(BridgeLightClientCommitments.class)
                        .debug("cumulative confirmed-reference snapshot not saved for {}: "
                                + "delta ancestry is incomplete", beacon);
                return;
            }
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream out = new java.io.DataOutputStream(baos);
            out.writeInt(1);
            out.writeInt(sorted.size());
            for (Sha256Hash hash : sorted) {
                out.write(hash.getBytes());
            }
            out.flush();
            store.savePosState(CONFIRM_SERVICE,
                    CUMULATIVE_PREFIX + Utils.HEX.encode(beacon.getBytes()),
                    baos.toByteArray());
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(BridgeLightClientCommitments.class)
                    .debug("cumulative confirmed-reference snapshot not saved for {}: {}",
                            beacon, e.getMessage());
        }
    }

    private static List<Sha256Hash> readCumulativeSnapshot(BlockStoreInterface store,
            Sha256Hash beacon) {
        if (store == null || beacon == null) {
            return null;
        }
        try {
            byte[] raw = store.getPosState(CONFIRM_SERVICE,
                    CUMULATIVE_PREFIX + Utils.HEX.encode(beacon.getBytes()));
            if (raw == null || raw.length < 8) {
                return null;
            }
            java.io.DataInputStream in =
                    new java.io.DataInputStream(new java.io.ByteArrayInputStream(raw));
            if (in.readInt() != 1) {
                return null;
            }
            int count = in.readInt();
            if (count < 0 || count > 5_000_000
                    || (long) count * Sha256Hash.LENGTH > in.available()) {
                return null;
            }
            List<Sha256Hash> out = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] hash = new byte[Sha256Hash.LENGTH];
                in.readFully(hash);
                out.add(Sha256Hash.wrap(hash));
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private static ConfirmDelta readConfirmDelta(BlockStoreInterface store, Sha256Hash beacon) {
        if (store == null || beacon == null) {
            return null;
        }
        byte[] raw;
        try {
            raw = store.getPosState(CONFIRM_SERVICE,
                    CONFIRM_PREFIX + Utils.HEX.encode(beacon.getBytes()));
        } catch (UnsupportedOperationException ignored) {
            return null;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirmed-reference delta is unreadable at " + beacon, e);
        }
        if (raw == null || raw.length < 40) {
            return null;
        }
        try {
            java.io.DataInputStream in = new java.io.DataInputStream(
                    new java.io.ByteArrayInputStream(raw));
            int version = in.readInt();
            if (version != 1) {
                return null;
            }
            byte[] parentBytes = new byte[Sha256Hash.LENGTH];
            in.readFully(parentBytes);
            Sha256Hash parent = Sha256Hash.wrap(parentBytes);
            int count = in.readInt();
            if (count < 0 || count > 100_000) {
                return null;
            }
            List<Sha256Hash> refs = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] hash = new byte[Sha256Hash.LENGTH];
                in.readFully(hash);
                refs.add(Sha256Hash.wrap(hash));
            }
            return new ConfirmDelta(NO_PARENT.equals(parent) ? null : parent, refs);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirmed-reference delta is malformed at " + beacon, e);
        }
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
            Sha256Hash cursor = boundaryHash;
            java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
            while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor)
                    && visited.add(cursor)) {
                List<Sha256Hash> snapshot = readCumulativeSnapshot(store, cursor);
                if (snapshot != null) {
                    for (Sha256Hash h : snapshot) {
                        if (h != null) {
                            sorted.add(h);
                        }
                    }
                    break;
                }
                ConfirmDelta delta = readConfirmDelta(store, cursor);
                if (delta == null) {
                    // Legacy beacon without a recorded delta: fall back to the
                    // deterministic reward-ancestry walk from here.
                    java.util.Set<Sha256Hash> confirmed =
                            net.bigtai.server.service.base.SettlementReferences
                                    .confirmedBlocksOnAncestry(cursor, store, Integer.MAX_VALUE);
                    if (confirmed != null) {
                        for (Sha256Hash h : confirmed) {
                            if (h != null) {
                                sorted.add(h);
                            }
                        }
                    }
                    break;
                }
                sorted.addAll(delta.references());
                cursor = delta.parent();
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
        String cacheKey = rootCacheKey(store, boundaryHash);
        Sha256Hash cached = ROOT_CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        List<Sha256Hash> hashes = confirmedBlocksAt(store, boundaryHash, chainlength);
        if (hashes.isEmpty()) {
            return null;
        }
        Sha256Hash root = MerkleProof.computeRoot(hashes);
        ROOT_CACHE.put(cacheKey, root);
        return root;
    }

    private static String rootCacheKey(BlockStoreInterface store, Sha256Hash boundaryHash) {
        String chainId = "";
        try {
            NetworkParameters params = store.getParams();
            if (params != null && params.getChainId() != null) {
                chainId = params.getChainId();
            }
        } catch (Exception ignored) {
            // fixture store without params: hash still identifies the block
        }
        return chainId + "|" + boundaryHash;
    }
}
