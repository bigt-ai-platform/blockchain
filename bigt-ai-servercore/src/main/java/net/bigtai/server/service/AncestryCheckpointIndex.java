package net.bigtai.server.service;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.core.Block;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * Durable checkpoint index for deep reward ancestries.
 *
 * <p>2026-12-18 review C6: a bounded walk may not defer forever on a mature
 * chain. When a confirmed beacon reaches a fixed chainlength interval, the
 * confirmation path persists an immutable, branch-local snapshot of the
 * ancestor fold (beacons, confirmed references, confirming beacons, lifecycle
 * events) plus the chain-derived finality result and the cumulative reference
 * outcome summary at that exact beacon. Every confirmed beacon also records a
 * tiny index row naming the latest checkpoint on its own reward branch, so a
 * reader can jump to the checkpoint instead of walking every block.
 *
 * <p>The snapshots live in {@code pos_state} under the dedicated service, so
 * no schema change is required, and are cleared with the branch effect facts on
 * unwind. A missing/malformed snapshot is missing state for this optimization:
 * readers fall back to the deterministic bounded walk rather than inventing
 * partial state.
 */
public final class AncestryCheckpointIndex {

    static final String SERVICE = "ancckpt";
    private static final String FOLD_PREFIX = "fold_";
    private static final String INDEX_PREFIX = "idx_";
    private static final String OUTCOME_SUMMARY_PREFIX = "osum_";

    /** Chainlength interval between durable checkpoint snapshots. */
    public static final long CHECKPOINT_STRIDE = 1024L;

    private AncestryCheckpointIndex() {
    }

    /** One lifecycle event stored in a checkpoint snapshot. */
    public record FoldEvent(long position, Sha256Hash blockHash, char kind, byte[] pubkey,
            BigInteger amount, byte[] withdrawalCredentials, Sha256Hash txHash, long activation,
            long evaluationEpoch, Sha256Hash confirmingBeacon, long bondOutputIndex, boolean applied) {

        static FoldEvent from(BranchFacts.LifecycleFact f) {
            return new FoldEvent(f.position(), f.blockHash(), f.kind(), f.pubkey(), f.amount(),
                    f.withdrawalCredentials(), f.txHash(), f.activation(), f.evaluationEpoch(),
                    f.confirmingBeacon(), f.bondOutputIndex(), f.applied());
        }

        BranchFacts.LifecycleFact toLifecycleFact() {
            return new BranchFacts.LifecycleFact(position, blockHash, kind, pubkey, amount,
                    withdrawalCredentials, txHash, activation, evaluationEpoch, confirmingBeacon,
                    bondOutputIndex, applied);
        }
    }

    /**
     * One durable checkpoint snapshot. {@code historyStart} is 0 for a
     * snapshot of the complete ancestry; a positive value marks a windowed
     * fold whose reward chain is contiguous only from that chainlength.
     * {@code completeHistory} is the explicit completeness proof written by
     * format {@code V|2} only when a live walk proved the fold covers the
     * complete ancestry from genesis (or a proven cumulative checkpoint). A
     * {@code V|1} row, or any row without that proof, is a legacy/unproven
     * snapshot: it must never answer a live consensus read (see
     * {@link #usableForLiveConsensus}). A windowed checkpoint is only used by
     * the snapshot-root floor-window readers.
     */
    public record Fold(Sha256Hash beacon, long chainlength, long finalizedEpoch,
            long highestFinalizedEpoch, boolean finalityComplete,
            List<AncestryFold.Beacon> beacons, Map<Sha256Hash, Long> confirmed,
            Map<Sha256Hash, Sha256Hash> confirmingBeacons, List<FoldEvent> events,
            long historyStart, boolean completeHistory) {
        /** Convenience constructor for an unproven (legacy) fold. */
        public Fold(Sha256Hash beacon, long chainlength, long finalizedEpoch,
                long highestFinalizedEpoch, boolean finalityComplete,
                List<AncestryFold.Beacon> beacons, Map<Sha256Hash, Long> confirmed,
                Map<Sha256Hash, Sha256Hash> confirmingBeacons, List<FoldEvent> events,
                long historyStart) {
            this(beacon, chainlength, finalizedEpoch, highestFinalizedEpoch, finalityComplete,
                    beacons, confirmed, confirmingBeacons, events, historyStart, false);
        }

        /**
         * True only when this persisted fold carries an explicit completeness
         * proof (written by a live walk that reached genesis or a proven
         * cumulative checkpoint) and is complete from genesis. A windowed
         * ({@code historyStart > 0}) fold, including a pre-fix shortened row,
         * and any legacy {@code V|1} or otherwise unproven row, is never
         * usable.
         */
        public boolean usableForLiveConsensus() {
            return completeHistory && historyStart == 0L;
        }
    }

    /** Result of a checkpoint index row for one confirmed beacon. */
    public record Index(long chainlength, Sha256Hash prevReward, Sha256Hash checkpoint,
            long finalizedEpoch) {
    }

    private static String foldKey(Sha256Hash beacon) {
        return FOLD_PREFIX + Utils.HEX.encode(beacon.getBytes());
    }

    private static String indexPathKey(Sha256Hash beacon) {
        return INDEX_PREFIX + Utils.HEX.encode(beacon.getBytes());
    }

    private static String outcomeSummaryKey(Sha256Hash beacon) {
        return OUTCOME_SUMMARY_PREFIX + Utils.HEX.encode(beacon.getBytes());
    }

    private static String hex(Sha256Hash hash) {
        return hash == null ? "-" : hash.toString();
    }

    private static String hex(byte[] bytes) {
        return bytes == null ? "-" : Utils.HEX.encode(bytes);
    }

    private static Sha256Hash parseHash(String value) {
        if (value == null || value.isEmpty() || "-".equals(value)) {
            return null;
        }
        return Sha256Hash.wrap(value);
    }

    private static byte[] parseBytes(String value) {
        if (value == null || value.isEmpty() || "-".equals(value)) {
            return null;
        }
        return Utils.HEX.decode(value);
    }

    /**
     * Persist the checkpoint index for one confirmed beacon. Best effort: a
     * minimal fixture store that does not implement {@code pos_state} simply
     * keeps the bounded-walk fallback, and no consensus state is derived from
     * this index alone.
     */
    public static void recordConfirmedBeacon(Block beacon, long chainlength, long finalizedEpoch,
            long slotsPerEpoch, BlockStoreInterface store) {
        if (beacon == null || beacon.getHash() == null || store == null || chainlength < 0) {
            return;
        }
        try {
            String idxKey = indexPathKey(beacon.getHash());
            if (store.getPosState(SERVICE, idxKey) != null) {
                // Idempotent confirmation replay: the checkpoint snapshot on the
                // stride boundary may still be missing if the first attempt was
                // interrupted after the index write.
                if (chainlength > 0 && chainlength % CHECKPOINT_STRIDE == 0) {
                    ensureSnapshot(beacon.getHash(), chainlength, finalizedEpoch, slotsPerEpoch, store);
                }
                return;
            }
            Sha256Hash prevReward = rewardParent(beacon);
            Sha256Hash checkpoint = null;
            if (chainlength > 0 && chainlength % CHECKPOINT_STRIDE == 0) {
                if (ensureSnapshot(beacon.getHash(), chainlength, finalizedEpoch, slotsPerEpoch,
                        store)) {
                    checkpoint = beacon.getHash();
                }
            } else if (prevReward != null) {
                Index parentIndex = loadIndex(store, prevReward);
                if (parentIndex != null && parentIndex.checkpoint() != null) {
                    try {
                        if (isUsableLiveCheckpoint(store, parentIndex.checkpoint())) {
                            checkpoint = parentIndex.checkpoint();
                        }
                    } catch (TransientCheckException unusable) {
                        checkpoint = null;
                    }
                }
            }
            // The checkpoint pointer is propagated from the parent's own
            // branch index. A canonical-height row is deliberately not used
            // here: on a side branch it could name a different chain.
            StringBuilder sb = new StringBuilder("I|1|").append(chainlength).append('|')
                    .append(hex(prevReward)).append('|').append(hex(checkpoint)).append('|')
                    .append(finalizedEpoch).append('\n');
            store.savePosState(SERVICE, idxKey, sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (UnsupportedOperationException ignored) {
            // Minimal fixture store: bounded-walk fallback remains.
        } catch (Exception e) {
            // This index is a performance/depth shortcut. The confirmation
            // facts written around it remain authoritative; readers fall back
            // to the deterministic bounded walk if it is absent. Do not turn a
            // missing index row into a failed confirmation on a fixture store.
            org.slf4j.LoggerFactory.getLogger(AncestryCheckpointIndex.class)
                    .debug("checkpoint index not recorded for {}: {}", beacon.getHash(), e.getMessage());
        }
    }

    private static Sha256Hash rewardParent(Block beacon) {
        try {
            if (beacon.getTransactions() == null || beacon.getTransactions().isEmpty()
                    || beacon.getTransactions().get(0).getData() == null) {
                return null;
            }
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            if (ri == null || ri.getPrevRewardHash() == null
                    || Sha256Hash.ZERO_HASH.equals(ri.getPrevRewardHash())) {
                return null;
            }
            return ri.getPrevRewardHash();
        } catch (Exception e) {
            return null;
        }
    }

    static boolean ensureSnapshot(Sha256Hash beaconHash, long chainlength, long finalizedEpoch,
            long slotsPerEpoch, BlockStoreInterface store) {
        if (beaconHash == null || chainlength <= 0 || store == null) {
            return false;
        }
        try {
            if (store.getPosState(SERVICE, foldKey(beaconHash)) != null) {
                return isUsableLiveCheckpoint(store, beaconHash);
            }
            net.bigtai.params.NetworkParameters params = store.getParams();
            if (params == null) {
                params = new net.bigtai.params.TestParams();
            }
            AncestryFold fold = AncestryFold.walk(beaconHash, -1L, store, params);
            if (!fold.isComplete()) {
                return false;
            }
            if (!fold.completeHistory() || fold.historyStart() > 0L) {
                // A windowed fold is not a cumulative checkpoint: never persist
                // it as if it covered the complete ancestry. A walk that did
                // not prove complete history is never marked as a live
                // checkpoint either.
                return false;
            }
            CasperService.AncestryFinality finality = null;
            if (slotsPerEpoch > 0) {
                try {
                    finality = CasperService.finalityOnAncestry(beaconHash, chainlength, store,
                            slotsPerEpoch, chainlength / slotsPerEpoch);
                } catch (TransientCheckException e) {
                    throw e;
                } catch (Exception ignore) {
                    finality = null;
                }
            }
            long highestFinalized = finality == null ? -1L : finality.highestFinalizedEpoch;
            boolean finalityComplete = finality != null && finality.complete;
            // The ancestry fold only keeps the raw event list for the fact
            // walk; rebuild the immutable lifecycle events from the same facts
            // when present. For body-only fixtures the fold's derived events
            // are not stored, so an empty list is a valid checkpoint: readers
            // still get the confirmed-reference and beacon index.
            List<FoldEvent> events = new ArrayList<>();
            for (BranchFacts.LifecycleFact f : fold.factEventsOrEmpty()) {
                events.add(FoldEvent.from(f));
            }
            saveFold(store, new Fold(beaconHash, chainlength, finalizedEpoch, highestFinalized,
                    finalityComplete, fold.beacons(), fold.confirmedBlocks(),
                    fold.confirmingBeacons(), events, fold.historyStart(), true));
            try {
                byte[] outcome = store.getPosState(
                        net.bigtai.server.service.base.ReferenceVerdicts.OUTCOME_SERVICE,
                        "sum|" + Utils.HEX.encode(beaconHash.getBytes()));
                if (outcome != null) {
                    store.savePosState(SERVICE, outcomeSummaryKey(beaconHash), outcome);
                }
            } catch (Exception ignored) {
                // A fixture may not have a reference summary.
            }
            return true;
        } catch (UnsupportedOperationException ignored) {
            // Minimal fixture store.
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(AncestryCheckpointIndex.class)
                    .debug("checkpoint snapshot not recorded for {}: {}", beaconHash, e.getMessage());
        }
        return false;
    }

    /** True when a cumulative live-usable fold is stored at {@code beaconHash}. */
    static boolean isUsableLiveCheckpoint(BlockStoreInterface store, Sha256Hash beaconHash) {
        if (store == null || beaconHash == null) {
            return false;
        }
        try {
            Fold fold = load(store, beaconHash);
            return fold != null && fold.usableForLiveConsensus();
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "checkpoint snapshot is not readable at " + beaconHash, e);
        }
    }

    static void saveFold(BlockStoreInterface store, Fold fold)
            throws net.bigtai.exception.BlockStoreException {
        StringBuilder sb = new StringBuilder();
        sb.append("V|2\n");
        sb.append("H|").append(hex(fold.beacon())).append('|').append(fold.chainlength()).append('|')
                .append(fold.finalizedEpoch()).append('|').append(fold.highestFinalizedEpoch())
                .append('|').append(fold.finalityComplete() ? '1' : '0').append('\n');
        if (fold.completeHistory()) {
            // Explicit completeness proof: only a live walk that reached
            // genesis/a proven cumulative checkpoint writes this line.
            sb.append("G|1\n");
        }
        if (fold.historyStart() > 0L) {
            sb.append("W|").append(fold.historyStart()).append('\n');
        }
        for (AncestryFold.Beacon b : fold.beacons()) {
            sb.append("B|").append(hex(b.hash())).append('|').append(b.chainlength()).append('|')
                    .append(b.epoch()).append('|').append(b.epochStart() ? '1' : '0').append('\n');
        }
        for (Map.Entry<Sha256Hash, Long> e : fold.confirmed().entrySet()) {
            sb.append("C|").append(hex(e.getKey())).append('|').append(e.getValue()).append('|')
                    .append(hex(fold.confirmingBeacons().get(e.getKey()))).append('\n');
        }
        for (FoldEvent f : fold.events()) {
            sb.append("E|").append(f.position()).append('|').append(hex(f.blockHash())).append('|')
                    .append(f.kind()).append('|').append(hex(f.pubkey())).append('|')
                    .append(f.amount() == null ? "0" : f.amount().toString()).append('|')
                    .append(hex(f.withdrawalCredentials())).append('|').append(hex(f.txHash()))
                    .append('|').append(f.activation()).append('|').append(f.evaluationEpoch())
                    .append('|').append(hex(f.confirmingBeacon())).append('|')
                    .append(f.bondOutputIndex()).append('|').append(f.applied() ? '1' : '0').append('\n');
        }
        store.savePosState(SERVICE, foldKey(fold.beacon()),
                sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static final String FLOOR_PREFIX = "floor_";

    /**
     * R17/§5.2 verified floor terminator record (distinct from a cumulative
     * {@link Fold}; never treated as a fold by {@link #load}).
     */
    public record FloorTerminator(Sha256Hash checkpoint, long chainlength, long epoch, long slot,
            long highestFinalizedEpoch, boolean finalityComplete, byte[] stateRoot,
            byte[] snapshotId, byte[] snapshotCommitment, byte[] coverageDigest,
            List<AncestryFold.Beacon> beacons, Map<Sha256Hash, Long> confirmed,
            Map<Sha256Hash, Sha256Hash> confirmingBeacons, List<FoldEvent> events) {
    }

    /**
     * A verified current floor terminator together with the verified baseline
     * (excluding any floor identity/evidence that did not verify). Callers that
     * need the authenticated lookback finality fact use the baseline; callers
     * that only need the fold rows use the terminator.
     */
    public record FloorBaseline(FloorTerminator terminator,
            net.bigtai.store.VerifiedFloorBaseline baseline) {
    }

    /** State key {@code floor_<checkpointHashHex>}. */
    public static String floorKey(Sha256Hash checkpoint) {
        return FLOOR_PREFIX + Utils.HEX.encode(checkpoint.getBytes());
    }

    /**
     * Loads the verified floor terminator that belongs to the <em>current</em>
     * persisted verified floor at exactly {@code checkpoint}, or {@code null}
     * when no terminator for a non-current checkpoint or no floor exists.
     *
     * <p>A terminator is node-local state and is only trusted through
     * {@link net.bigtai.store.VerifiedFloorBaseline}: the persisted
     * {@code snapfloor/floor}, its membership images, durable header-chain
     * anchor and {@code floor_<C>} terminator, the authenticated
     * {@code lookback} leaves and the persisted verified completion evidence
     * must all verify. The caller's {@code slotsPerEpoch} must match the
     * verified store parameters. A caller that knows the locally configured
     * snapshot era passes it through the era-aware overload; without a
     * configured era a non-default-era floor is ignored (returned as
     * {@code null}) so the deterministic ancestry walk remains the fallback
     * instead of throwing a transient failure into finality reads.</p>
     *
     * <p>A terminator stored at any other checkpoint (stale/orphan) is not used
     * as an ancestry shortcut; the deterministic walk remains the fallback.
     * A corrupt/unbound current terminator, an unreadable floor or a missing
     * local chain identity fails closed with
     * {@link TransientCheckException}.</p>
     */
    public static FloorTerminator loadFloor(BlockStoreInterface store, Sha256Hash checkpoint,
            long slotsPerEpoch) {
        return loadFloor(store, checkpoint, slotsPerEpoch, (Long) null);
    }

    /**
     * Era-aware overload: verifies the current floor against the locally
     * configured snapshot era. A floor from another era is refused through
     * {@link VerifiedFloorBaseline} (fail closed).
     */
    public static FloorTerminator loadFloor(BlockStoreInterface store, Sha256Hash checkpoint,
            long slotsPerEpoch, long expectedEraId) {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return loadFloor(store, checkpoint, slotsPerEpoch, Long.valueOf(expectedEraId));
    }

    /**
     * Loader with an optional locally configured era. {@code null} means the
     * caller has no locally established era: an era-0 floor keeps the legacy
     * default verification, while a non-default-era floor is not trusted as a
     * shortcut and {@code null} is returned so the deterministic walk runs.
     */
    public static FloorTerminator loadFloor(BlockStoreInterface store, Sha256Hash checkpoint,
            long slotsPerEpoch, Long expectedEraId) {
        FloorBaseline loaded = loadFloorBaseline(store, checkpoint, slotsPerEpoch, expectedEraId);
        return loaded == null ? null : loaded.terminator();
    }

    /**
     * Loads the verified current floor terminator and its verified baseline, or
     * {@code null} under the same rules as {@link #loadFloor}. A corrupt or
     * mismatched current floor fails closed with {@link TransientCheckException}.
     */
    public static FloorBaseline loadFloorBaseline(BlockStoreInterface store,
            Sha256Hash checkpoint, long slotsPerEpoch, Long expectedEraId) {
        if (store == null || checkpoint == null) {
            return null;
        }
        byte[] raw;
        try {
            raw = store.getPosState(SERVICE, floorKey(checkpoint));
        } catch (UnsupportedOperationException ignored) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException("floor terminator is unreadable at " + checkpoint, e);
        }
        if (raw == null) {
            return null;
        }
        net.bigtai.state.SnapshotRecords.SnapshotFloor current;
        try {
            current = new net.bigtai.store.SnapfloorState(store).loadFloor();
        } catch (Exception e) {
            throw new TransientCheckException("snapfloor floor is unreadable at " + checkpoint, e);
        }
        if (current == null) {
            throw new TransientCheckException(
                    "floor terminator at " + checkpoint + " has no verified current floor");
        }
        if (!java.util.Arrays.equals(current.checkpointHash, checkpoint.getBytes())) {
            // Stale/orphan terminator that does not belong to the current
            // verified floor: never use it as a shortcut.
            return null;
        }
        if (slotsPerEpoch <= 0) {
            throw new TransientCheckException(
                    "snapshot floor terminator requires slotsPerEpoch at " + checkpoint);
        }
        net.bigtai.params.NetworkParameters params;
        try {
            params = store.getParams();
        } catch (RuntimeException e) {
            throw new TransientCheckException("chain parameters are unreadable at " + checkpoint,
                    e);
        }
        if (params == null || params.getSlotsPerEpoch() != slotsPerEpoch) {
            throw new TransientCheckException("floor terminator slotsPerEpoch " + slotsPerEpoch
                    + " disagrees with the local chain parameters at " + checkpoint);
        }
        Long resolvedEraId = resolveExpectedEraId(store, expectedEraId);
        long eraId;
        if (resolvedEraId == null) {
            if (current.eraId != 0L) {
                // No locally configured era can be established: never trust a
                // persisted non-default era as a shortcut. Fall back to the
                // deterministic walk instead of throwing into finality reads.
                return null;
            }
            eraId = 0L;
        } else {
            eraId = resolvedEraId;
        }
        net.bigtai.store.VerifiedFloorBaseline baseline;
        try {
            baseline = net.bigtai.store.VerifiedFloorBaseline.load(store, params, checkpoint,
                    current.checkpointChainlength,
                    net.bigtai.state.SnapshotSelector.confirmedWindowStart(
                            current.checkpointChainlength, slotsPerEpoch),
                    eraId);
        } catch (TransientCheckException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TransientCheckException("verified floor baseline is unavailable at "
                    + checkpoint, e);
        }
        if (baseline == null) {
            return null;
        }
        net.bigtai.state.SnapshotRecords.FloorTerminator parsed = baseline.terminator;
        if (!java.util.Arrays.equals(parsed.toBytes(), raw)) {
            throw new TransientCheckException("floor terminator at " + checkpoint
                    + " disagrees with the verified floor baseline");
        }
        return new FloorBaseline(toFloorTerminator(checkpoint, parsed), baseline);
    }

    /**
     * Loads and verifies the current persisted floor baseline at the floor's
     * own checkpoint. Unlike {@link #loadFloorBaseline}, the query is not a
     * caller checkpoint: this is used by cleanup coverage when the finalized
     * anchor lies below the verified floor (the floor's authenticated
     * {@code lookback:finality} boundary). A corrupt, stale or era-mismatched
     * current floor fails closed; a {@code null} expected era leaves a
     * non-default-era floor unused.
     */
    public static FloorBaseline loadCurrentFloorBaseline(BlockStoreInterface store,
            long slotsPerEpoch, Long expectedEraId) {
        if (store == null) {
            return null;
        }
        if (expectedEraId != null && expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        net.bigtai.state.SnapshotRecords.SnapshotFloor current;
        try {
            current = new net.bigtai.store.SnapfloorState(store).loadFloor();
        } catch (Exception e) {
            throw new TransientCheckException("snapfloor floor is unreadable", e);
        }
        if (current == null) {
            return null;
        }
        if (slotsPerEpoch <= 0) {
            throw new TransientCheckException(
                    "snapshot floor baseline requires positive slotsPerEpoch");
        }
        net.bigtai.params.NetworkParameters params;
        try {
            params = store.getParams();
        } catch (RuntimeException e) {
            throw new TransientCheckException("chain parameters are unreadable", e);
        }
        if (params == null || params.getSlotsPerEpoch() != slotsPerEpoch) {
            throw new TransientCheckException("current floor slotsPerEpoch " + slotsPerEpoch
                    + " disagrees with the local chain parameters");
        }
        Long resolvedEraId = resolveExpectedEraId(store, expectedEraId);
        long eraId;
        if (resolvedEraId == null) {
            if (current.eraId != 0L) {
                return null;
            }
            eraId = 0L;
        } else {
            eraId = resolvedEraId;
        }
        Sha256Hash currentCheckpoint = Sha256Hash.wrap(current.checkpointHash);
        net.bigtai.store.VerifiedFloorBaseline baseline;
        try {
            baseline = net.bigtai.store.VerifiedFloorBaseline.load(store, params,
                    currentCheckpoint, current.checkpointChainlength,
                    net.bigtai.state.SnapshotSelector.confirmedWindowStart(
                            current.checkpointChainlength, slotsPerEpoch),
                    eraId);
        } catch (TransientCheckException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TransientCheckException("current verified floor baseline is unavailable", e);
        }
        if (baseline == null) {
            return null;
        }
        byte[] raw;
        try {
            raw = store.getPosState(SERVICE, floorKey(currentCheckpoint));
        } catch (Exception e) {
            throw new TransientCheckException("current floor terminator is unreadable", e);
        }
        if (raw == null || !java.util.Arrays.equals(baseline.terminator.toBytes(), raw)) {
            throw new TransientCheckException("current floor terminator disagrees with the "
                    + "verified floor baseline");
        }
        return new FloorBaseline(toFloorTerminator(currentCheckpoint, baseline.terminator),
                baseline);
    }

    /** Slots-aware overload resolving the local chain slotsPerEpoch from params. */
    /**
     * Explicit era always wins (a mismatch against the floor fails closed).
     * When the caller passes none, the node's configured snapshot era on this
     * store connection is used; a store with no configured era keeps the
     * legacy null/era-0 deterministic fallback.
     */
    static Long resolveExpectedEraId(BlockStoreInterface store, Long expectedEraId) {
        if (expectedEraId != null) {
            if (expectedEraId < 0L) {
                throw new IllegalArgumentException("expectedEraId must be >= 0");
            }
            return expectedEraId;
        }
        if (store == null) {
            return null;
        }
        Long configured;
        try {
            configured = store.snapshotExpectedEraId();
        } catch (UnsupportedOperationException noEraCapability) {
            return null;
        } catch (RuntimeException e) {
            throw new TransientCheckException("configured snapshot era is unreadable", e);
        }
        if (configured != null && configured < 0L) {
            throw new TransientCheckException(
                    "configured snapshot era must be >= 0: " + configured);
        }
        return configured;
    }

    public static FloorTerminator loadFloor(BlockStoreInterface store, Sha256Hash checkpoint) {
        long slots = 0L;
        if (store != null) {
            try {
                net.bigtai.params.NetworkParameters params = store.getParams();
                if (params != null) {
                    slots = params.getSlotsPerEpoch();
                }
            } catch (RuntimeException ignore) {
                slots = 0L;
            }
        }
        return loadFloor(store, checkpoint, slots);
    }

    static FloorTerminator toFloorTerminator(Sha256Hash checkpoint,
            net.bigtai.state.SnapshotRecords.FloorTerminator parsed) {
        List<AncestryFold.Beacon> beacons = new ArrayList<>();
        for (net.bigtai.state.SnapshotRecords.FloorTerminator.BeaconRow row : parsed.beacons) {
            if (row == null || row.beaconHash == null || row.beaconHash.length != 32) {
                throw new TransientCheckException(
                        "corrupt floor terminator B| row at " + checkpoint);
            }
            beacons.add(new AncestryFold.Beacon(Sha256Hash.wrap(row.beaconHash), row.chainlength,
                    row.epoch, row.epochStart));
        }
        Map<Sha256Hash, Long> confirmed = new LinkedHashMap<>();
        Map<Sha256Hash, Sha256Hash> confirmingBeacons = new LinkedHashMap<>();
        for (net.bigtai.state.SnapshotRecords.FloorTerminator.ConfirmedRow row : parsed.confirmed) {
            if (row == null || row.blockHash == null || row.blockHash.length != 32
                    || row.confirmingBeacon == null || row.confirmingBeacon.length != 32) {
                throw new TransientCheckException(
                        "corrupt floor terminator C| row at " + checkpoint);
            }
            Sha256Hash block = Sha256Hash.wrap(row.blockHash);
            if (confirmed.put(block, row.confirmingChainlength) != null) {
                throw new TransientCheckException("duplicate floor terminator C| row " + block);
            }
            confirmingBeacons.put(block, Sha256Hash.wrap(row.confirmingBeacon));
        }
        List<FoldEvent> events = new ArrayList<>();
        for (net.bigtai.state.SnapshotRecords.FloorTerminator.EventRow row : parsed.events) {
            if (row == null || row.blockHash == null || row.blockHash.length != 32
                    || row.amount == null) {
                throw new TransientCheckException(
                        "corrupt floor terminator E| row at " + checkpoint);
            }
            events.add(new FoldEvent(row.position, Sha256Hash.wrap(row.blockHash), row.kind,
                    row.pubkey, row.amount, row.withdrawalCredentials,
                    row.txHash == null ? null : Sha256Hash.wrap(row.txHash), row.activation,
                    row.evaluationEpoch,
                    row.confirmingBeacon == null ? null : Sha256Hash.wrap(row.confirmingBeacon),
                    row.bondOutputIndex, row.applied));
        }
        // Canonical B| order (chainlength then unsigned beacon hash), never a
        // chainlength-only sort that would silently reorder equal positions.
        beacons.sort((a, b) -> {
            int cl = Long.compare(a.chainlength(), b.chainlength());
            if (cl != 0) {
                return cl;
            }
            return net.bigtai.state.StateCodec.compareUnsigned(a.hash().getBytes(),
                    b.hash().getBytes());
        });
        net.bigtai.state.SnapshotRecords.FloorTerminator.Header h = parsed.header;
        net.bigtai.state.SnapshotRecords.FloorTerminator.DigestRow d = parsed.digest;
        return new FloorTerminator(checkpoint, h.chainlength, h.epoch, h.slot,
                h.highestFinalizedEpoch, h.finalityComplete, d.stateRoot, d.snapshotId,
                d.snapshotCommitment, d.coverageDigest, beacons, confirmed, confirmingBeacons,
                events);
    }

    /** Load the checkpoint snapshot at exactly {@code beacon}, or null. */
    public static Fold load(BlockStoreInterface store, Sha256Hash beacon) {
        if (store == null || beacon == null) {
            return null;
        }
        byte[] raw;
        try {
            raw = store.getPosState(SERVICE, foldKey(beacon));
        } catch (UnsupportedOperationException ignored) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException("checkpoint snapshot is unreadable at " + beacon, e);
        }
        if (raw == null) {
            return null;
        }
        try {
            String[] lines = new String(raw, StandardCharsets.UTF_8).split("\n", -1);
            if (lines.length == 0 || (!"V|1".equals(lines[0]) && !"V|2".equals(lines[0]))) {
                throw new IllegalArgumentException("unsupported checkpoint snapshot version");
            }
            boolean version2 = "V|2".equals(lines[0]);
            String[] h = lines[1].split("\\|", -1);
            if (h.length < 6 || !"H".equals(h[0])) {
                throw new IllegalArgumentException("malformed checkpoint header");
            }
            Sha256Hash hb = parseHash(h[1]);
            long cl = Long.parseLong(h[2]);
            long finalizedEpoch = Long.parseLong(h[3]);
            long highestFinalized = Long.parseLong(h[4]);
            boolean finalityComplete = "1".equals(h[5]);
            List<AncestryFold.Beacon> beacons = new ArrayList<>();
            Map<Sha256Hash, Long> confirmed = new LinkedHashMap<>();
            Map<Sha256Hash, Sha256Hash> confirming = new HashMap<>();
            List<FoldEvent> events = new ArrayList<>();
            long historyStart = 0L;
            boolean completeHistory = false;
            for (int i = 2; i < lines.length; i++) {
                String line = lines[i];
                if (line.isEmpty()) {
                    continue;
                }
                String[] p = line.split("\\|", -1);
                if ("G".equals(p[0]) && p.length >= 2) {
                    // Completeness proof is only honoured in the V|2 format;
                    // a legacy V|1 row can never claim it.
                    completeHistory = version2 && "1".equals(p[1]);
                } else if ("W".equals(p[0]) && p.length >= 2) {
                    historyStart = Long.parseLong(p[1]);
                    // A legacy third flag field is ignored: every windowed fold
                    // is unusable for live consensus until an approved seeding
                    // design exists.
                } else if ("B".equals(p[0]) && p.length >= 5) {
                    beacons.add(new AncestryFold.Beacon(parseHash(p[1]), Long.parseLong(p[2]),
                            Long.parseLong(p[3]), "1".equals(p[4])));
                } else if ("C".equals(p[0]) && p.length >= 4) {
                    Sha256Hash block = parseHash(p[1]);
                    confirmed.put(block, Long.parseLong(p[2]));
                    Sha256Hash cb = parseHash(p[3]);
                    if (cb != null) {
                        confirming.put(block, cb);
                    }
                } else if ("E".equals(p[0]) && p.length >= 13) {
                    events.add(new FoldEvent(Long.parseLong(p[1]), parseHash(p[2]), p[3].charAt(0),
                            parseBytes(p[4]), new BigInteger(p[5]), parseBytes(p[6]), parseHash(p[7]),
                            Long.parseLong(p[8]), Long.parseLong(p[9]), parseHash(p[10]),
                            Long.parseLong(p[11]), "1".equals(p[12])));
                }
            }
            if (completeHistory && historyStart > 0L) {
                completeHistory = false;
            }
            return new Fold(hb != null ? hb : beacon, cl, finalizedEpoch, highestFinalized,
                    finalityComplete, List.copyOf(beacons), Map.copyOf(confirmed),
                    Map.copyOf(confirming), List.copyOf(events), historyStart, completeHistory);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("checkpoint snapshot is malformed at " + beacon, e);
        }
    }

    /** Load the index row for one confirmed beacon, or null. */
    public static Index loadIndex(BlockStoreInterface store, Sha256Hash beacon) {
        if (store == null || beacon == null) {
            return null;
        }
        byte[] raw;
        try {
            raw = store.getPosState(SERVICE, indexPathKey(beacon));
        } catch (UnsupportedOperationException ignored) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException("checkpoint index is unreadable at " + beacon, e);
        }
        if (raw == null) {
            return null;
        }
        try {
            String[] p = new String(raw, StandardCharsets.UTF_8).trim().split("\\|", -1);
            if (p.length < 6 || !"I".equals(p[0])) {
                throw new IllegalArgumentException("malformed checkpoint index row");
            }
            return new Index(Long.parseLong(p[2]), parseHash(p[3]), parseHash(p[4]),
                    Long.parseLong(p[5]));
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("checkpoint index is malformed at " + beacon, e);
        }
    }

    /** The latest durable checkpoint on the branch of a confirmed beacon, or null. */
    public static Sha256Hash checkpointFor(BlockStoreInterface store, Sha256Hash beacon) {
        if (store == null || beacon == null) {
            return null;
        }
        try {
            if (store.getPosState(SERVICE, foldKey(beacon)) != null) {
                return beacon;
            }
            Index index = loadIndex(store, beacon);
            return index == null ? null : index.checkpoint();
        } catch (UnsupportedOperationException ignored) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException("checkpoint index is unreadable at " + beacon, e);
        }
    }

    /** The cumulative reference outcome summary stored with a checkpoint, or null. */
    public static byte[] outcomeSummary(BlockStoreInterface store, Sha256Hash beacon) {
        if (store == null || beacon == null) {
            return null;
        }
        try {
            return store.getPosState(SERVICE, outcomeSummaryKey(beacon));
        } catch (UnsupportedOperationException ignored) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "checkpoint outcome summary is unreadable at " + beacon, e);
        }
    }

    /** Drop the checkpoint index/snapshot anchored at an unconfirmed beacon. */
    public static void clearForBeacon(BlockStoreInterface store, Sha256Hash beacon) {
        if (store == null || beacon == null) {
            return;
        }
        try {
            store.deletePosState(SERVICE, indexPathKey(beacon));
            store.deletePosState(SERVICE, foldKey(beacon));
            store.deletePosState(SERVICE, outcomeSummaryKey(beacon));
        } catch (UnsupportedOperationException ignored) {
            // minimal fixture store
        } catch (Exception e) {
            throw new TransientCheckException(
                    "checkpoint index could not be cleared for " + beacon, e);
        }
    }
}
