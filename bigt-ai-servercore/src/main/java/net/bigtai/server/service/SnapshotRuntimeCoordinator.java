package net.bigtai.server.service;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.state.SnapshotBody;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor.ModuleEntry;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.SnapshotImportCoordinator;
import net.bigtai.store.VerifiedFloorBaseline;

/**
 * Runtime owner that binds the verified snapshot serving lifecycle, live
 * readiness gate and post-import hooks to a real core store and the P2P relay
 * (Phase 3c, R24/A.10, R26/A.11, plan §5.1).
 *
 * <p>The coordinator is deliberately chain-agnostic and fail-closed. It never
 * invents a consensus verdict: every bind/refresh decision is derived from the
 * persisted {@code snapfloor/floor} and {@code snapfloor/journal} records. A
 * persisted floor must exist, be a verified snapshot floor and match the
 * supplied serving source byte-for-byte in identity (checkpoint, state root,
 * coverage, module roots/counts); any {@code PREPARED}, {@code COMMITTED} or
 * transient {@code ACTIVE} journal, unreadable record or absent floor refuses
 * serving/reads/signing and clears the installed source. Refusals only read
 * the store; they never write a floor, journal or guard.</p>
 *
 * <p>Production hooks:</p>
 * <ul>
 *   <li>{@link #recoverAndBind()} runs {@link SnapshotImportCoordinator#recover()}
 *       (the A.10 crash matrix), then re-validates and binds any previously
 *       indexed source that still matches the persisted floor;</li>
 *   <li>{@link #onImportStarted()}, {@link #onImportCompleted} and
 *       {@link #onImportFailed()} are called by the snapshot sync/import
 *       service around an import;</li>
 *   <li>{@link #onFloorIndexed} is called when a verified floor/source is
 *       committed locally;</li>
 *   <li>{@link #onFloorCleared()}, {@link #onFloorRebuildStarted()} and
 *       {@link #onFloorRebuildCompleted} track floor maintenance;</li>
 *   <li>{@link #refreshFromPersistedFloor()} re-derives readiness and
 *       advertisement from the durable records.</li>
 * </ul>
 */
public final class SnapshotRuntimeCoordinator {

    private static final Logger log = LoggerFactory.getLogger(SnapshotRuntimeCoordinator.class);

    /** P2P binding used when no relay/node is attached (serving state is still tracked). */
    private static final SnapshotServingLifecycle.Binding NOOP_BINDING =
            new SnapshotServingLifecycle.Binding() {
                @Override
                public void installSnapshotSource(SnapshotServingSource source,
                        SnapshotVoteCollector voteCollector) {
                }

                @Override
                public void setSnapshotServing(boolean serving) {
                }

                @Override
                public boolean snapshotServing() {
                    return false;
                }
            };

    /** Result of a startup recovery plus serving bind. */
    public record RecoveryBinding(SnapshotImportCoordinator.RecoveryResult recovery,
            boolean indexed, boolean advertised) {
    }

    /** Opens the core store for one persisted-state read (fresh store per call in production). */
    @FunctionalInterface
    public interface StoreSource {
        BlockStoreInterface open() throws BlockStoreException;
    }

    private final StoreSource storeSource;
    private final SnapshotImportCoordinator importCoordinator;
    private final SnapshotVoteCollector configuredVotes;
    private final SnapshotLiveReadiness readiness;
    private final SnapshotServingLifecycle lifecycle;
    private final long expectedEraId;
    private volatile boolean indexed;

    public SnapshotRuntimeCoordinator(BlockStoreInterface coreStore,
            SnapshotServingLifecycle.Binding binding) {
        this(coreStore, binding, null, null, null);
    }

    public SnapshotRuntimeCoordinator(BlockStoreInterface coreStore, P2PRelayService relay) {
        this(coreStore, relay, null, null);
    }

    public SnapshotRuntimeCoordinator(BlockStoreInterface coreStore, P2PRelayService relay,
            SnapshotPostImportHooks postImportHooks, SnapshotImportCoordinator importCoordinator) {
        this(coreStore, relay == null ? NOOP_BINDING : SnapshotServingLifecycle.relayBinding(relay),
                postImportHooks, importCoordinator, null);
        if (relay != null) {
            relay.setSnapshotReadiness(readiness);
        }
    }

    public SnapshotRuntimeCoordinator(BlockStoreInterface coreStore,
            SnapshotServingLifecycle.Binding binding,
            SnapshotPostImportHooks postImportHooks,
            SnapshotImportCoordinator importCoordinator,
            SnapshotVoteCollector configuredVotes) {
        this(fixedStore(coreStore), binding, postImportHooks, importCoordinator, configuredVotes);
    }

    public SnapshotRuntimeCoordinator(StoreSource storeSource,
            SnapshotServingLifecycle.Binding binding,
            SnapshotPostImportHooks postImportHooks,
            SnapshotImportCoordinator importCoordinator,
            SnapshotVoteCollector configuredVotes) {
        this(storeSource, binding, postImportHooks, importCoordinator, configuredVotes, 0L);
    }

    /** Coordinator with an explicit configured snapshot era for floor validation. */
    public SnapshotRuntimeCoordinator(StoreSource storeSource,
            SnapshotServingLifecycle.Binding binding,
            SnapshotPostImportHooks postImportHooks,
            SnapshotImportCoordinator importCoordinator,
            SnapshotVoteCollector configuredVotes, long expectedEraId) {
        if (storeSource == null) {
            throw new IllegalArgumentException("storeSource is required");
        }
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        this.storeSource = storeSource;
        this.importCoordinator = importCoordinator;
        this.configuredVotes = configuredVotes;
        this.expectedEraId = expectedEraId;
        this.readiness = new SnapshotLiveReadiness(this::snapshotStateBusy);
        this.lifecycle = new SnapshotServingLifecycle(binding == null ? NOOP_BINDING : binding,
                readiness, postImportHooks);
    }

    private static StoreSource fixedStore(BlockStoreInterface coreStore) {
        if (coreStore == null) {
            throw new IllegalArgumentException("coreStore is required");
        }
        return () -> coreStore;
    }

    private SnapfloorState snapfloor() throws BlockStoreException {
        BlockStoreInterface store = storeSource.open();
        if (store == null) {
            throw new BlockStoreException("snapshot core store is unavailable");
        }
        return new SnapfloorState(store);
    }

    // ------------------------------------------------------------------
    // Lifecycle hooks
    // ------------------------------------------------------------------

    /**
     * A verified snapshot floor/body source has been indexed locally. The
     * source is bound (and {@code NODE_SNAPSHOT} advertised) only when the
     * persisted floor matches it and no import journal is present.
     *
     * @return whether the {@code NODE_SNAPSHOT} bit is now advertised
     */
    public synchronized boolean onFloorIndexed(SnapshotServingSource source,
            SnapshotVoteCollector votes) {
        indexed = false;
        if (source == null) {
            lifecycle.clear();
            return false;
        }
        SnapshotServingSource valid = validatedSourceLocked(source);
        if (valid == null) {
            lifecycle.clear();
            return false;
        }
        SnapshotVoteCollector effective = votes != null ? votes : configuredVotes;
        if (effective != null) {
            effective.setReadiness(readiness);
        }
        indexed = true;
        return lifecycle.onVerifiedFloorCommitted(valid, effective);
    }

    /** Convenience overload using the configured vote collector. */
    public synchronized boolean onFloorIndexed(SnapshotServingSource source) {
        return onFloorIndexed(source, configuredVotes);
    }

    /** Clears the servable snapshot and withdraws the bit before an import. */
    public synchronized void onImportStarted() {
        indexed = false;
        lifecycle.onImportStarted();
    }

    /**
     * Completes an import: clears any old source, runs the registered
     * post-import hooks/cache resets, and binds the supplied verified source
     * only when the persisted journal is gone and the floor matches it.
     *
     * @return names of the executed post-import hooks
     */
    public synchronized List<String> onImportCompleted(
            SnapshotSyncService.ImportOutcome outcome, SnapshotServingSource source,
            SnapshotVoteCollector votes) throws Exception {
        indexed = false;
        SnapshotServingSource valid = validatedSourceLocked(source);
        SnapshotVoteCollector effective = votes != null ? votes : configuredVotes;
        if (valid != null && effective != null) {
            effective.setReadiness(readiness);
        }
        try {
            List<String> executed = lifecycle.onImportCompleted(outcome, valid,
                    valid == null ? null : effective);
            indexed = valid != null && lifecycle.source() != null;
            return executed;
        } catch (Exception e) {
            indexed = false;
            throw e;
        }
    }

    /** Completes an import without an outcome payload or source (hooks only). */
    public synchronized List<String> onImportCompleted() throws Exception {
        return onImportCompleted(null, null, null);
    }

    /** An import attempt failed/aborted: stay clear and fail closed. */
    public synchronized void onImportFailed() {
        indexed = false;
        lifecycle.onImportStarted();
    }

    /** The persisted floor was cleared: no snapshot is servable. */
    public synchronized void onFloorCleared() {
        indexed = false;
        lifecycle.clear();
    }

    /** A floor rebuild started: refuse serving/reads/signing and clear. */
    public synchronized void onFloorRebuildStarted() {
        indexed = false;
        lifecycle.onFloorRebuildStarted();
    }

    /**
     * A floor rebuild finished. Binds the freshly verified source only when
     * the persisted floor matches it and the journal is clear.
     */
    public synchronized boolean onFloorRebuildCompleted(SnapshotServingSource source,
            SnapshotVoteCollector votes) {
        indexed = false;
        SnapshotServingSource valid = validatedSourceLocked(source);
        SnapshotVoteCollector effective = votes != null ? votes : configuredVotes;
        if (valid != null && effective != null) {
            effective.setReadiness(readiness);
        }
        boolean advertised = lifecycle.onFloorRebuildCompleted(valid,
                valid == null ? null : effective);
        indexed = valid != null && lifecycle.source() != null;
        return advertised;
    }

    /** Completes a rebuild without a new source (remains cleared). */
    public synchronized boolean onFloorRebuildCompleted() {
        return onFloorRebuildCompleted(null, null);
    }

    // ------------------------------------------------------------------
    // Production entry points
    // ------------------------------------------------------------------

    /**
     * Startup/recovery entry point: runs the A.10 import-journal recovery
     * through {@link SnapshotImportCoordinator#recover()}, then re-validates
     * and binds any source that still matches the persisted floor. Recovery
     * failures leave serving cleared and propagate (fail closed).
     */
    public synchronized RecoveryBinding recoverAndBind() throws BlockStoreException {
        return recoverAndBind(lifecycle.source(), lifecycle.voteCollector());
    }

    /**
     * Recovery with an explicit candidate source/vote collector (for startup
     * paths that restored the snapshot artifact from disk).
     */
    public synchronized RecoveryBinding recoverAndBind(SnapshotServingSource candidate,
            SnapshotVoteCollector votes) throws BlockStoreException {
        SnapshotServingSource previous = candidate != null ? candidate : lifecycle.source();
        SnapshotVoteCollector previousVotes = votes != null ? votes : lifecycle.voteCollector();
        indexed = false;
        lifecycle.clear();
        if (importCoordinator == null) {
            throw new BlockStoreException("snapshot import coordinator is not configured");
        }
        SnapshotImportCoordinator.RecoveryResult recovery;
        try {
            recovery = importCoordinator.recover();
        } catch (BlockStoreException | RuntimeException e) {
            lifecycle.clear();
            indexed = false;
            throw e;
        }
        boolean advertised = false;
        if (previous != null) {
            SnapshotServingSource valid = validatedSourceLocked(previous);
            if (valid != null) {
                SnapshotVoteCollector effective = previousVotes != null
                        ? previousVotes : configuredVotes;
                if (effective != null) {
                    effective.setReadiness(readiness);
                }
                indexed = true;
                advertised = lifecycle.onVerifiedFloorCommitted(valid, effective);
            }
        }
        return new RecoveryBinding(recovery, indexed, advertised);
    }

    /**
     * Re-derives readiness and advertisement from the persisted journal/floor
     * using the currently installed source. A source that no longer matches
     * the persisted floor (or a busy/unreadable journal) is cleared.
     */
    public synchronized boolean refreshFromPersistedFloor() {
        SnapshotServingSource current = lifecycle.source();
        if (current == null) {
            indexed = false;
            lifecycle.clear();
            return false;
        }
        SnapshotServingSource valid = validatedSourceLocked(current);
        if (valid == null) {
            indexed = false;
            lifecycle.clear();
            return false;
        }
        SnapshotVoteCollector votes = lifecycle.voteCollector();
        if (votes != null) {
            votes.setReadiness(readiness);
        }
        indexed = true;
        return lifecycle.reAdvertise();
    }

    /**
     * Re-derives readiness and binds an explicit source against the persisted
     * floor (startup/floor-refresh path with a restored artifact).
     */
    public synchronized boolean refreshFromPersistedFloor(SnapshotServingSource source,
            SnapshotVoteCollector votes) {
        indexed = false;
        SnapshotServingSource valid = validatedSourceLocked(source);
        if (valid == null) {
            lifecycle.clear();
            return false;
        }
        SnapshotVoteCollector effective = votes != null ? votes : configuredVotes;
        if (effective != null) {
            effective.setReadiness(readiness);
        }
        indexed = true;
        return lifecycle.onVerifiedFloorCommitted(valid, effective);
    }

    // ------------------------------------------------------------------
    // Observation
    // ------------------------------------------------------------------

    /** True when a validated source matching the persisted floor is bound. */
    public boolean isIndexed() {
        return indexed && lifecycle.source() != null;
    }

    public boolean isAdvertised() {
        return lifecycle.isAdvertised();
    }

    /** The live P2P bit reported by the binding (false without a relay). */
    public boolean snapshotServing() {
        return lifecycle.snapshotServing();
    }

    public SnapshotServingSource source() {
        return lifecycle.source();
    }

    public SnapshotVoteCollector voteCollector() {
        return lifecycle.voteCollector();
    }

    public SnapshotLiveReadiness readiness() {
        return readiness;
    }

    public SnapshotServingLifecycle lifecycle() {
        return lifecycle;
    }

    public boolean isReady(SnapshotLiveReadiness.Operation operation) {
        return readiness.isReady(operation);
    }

    /**
     * Builds the serving source from a verified import outcome and the
     * caller-supplied authenticated module-selection manifest/QC bytes. The
     * chunks are recomputed deterministically from the verified leaves and
     * must reproduce the body's module/chunk-manifest roots.
     */
    public static SnapshotServingSource sourceFromOutcome(
            SnapshotSyncService.ImportOutcome outcome, byte[] moduleSelectionManifest,
            byte[] qcBytes) {
        if (outcome == null || outcome.body() == null) {
            throw new IllegalArgumentException("verified snapshot import outcome is required");
        }
        SnapshotBody.Body body = outcome.body();
        Map<String, List<StateTree.Leaf>> outcomeLeaves = outcome.moduleLeaves();
        if (!body.modules().keySet().equals(outcomeLeaves.keySet())) {
            throw new IllegalArgumentException(
                    "verified snapshot outcome module set differs from the body");
        }
        Map<String, List<StateTree.Leaf>> leavesByModule = new LinkedHashMap<>();
        Map<String, List<StateTree.Chunk>> chunksByModule = new LinkedHashMap<>();
        for (String moduleName : body.modules().keySet()) {
            List<StateTree.Leaf> leaves = List.copyOf(outcomeLeaves.get(moduleName));
            leavesByModule.put(moduleName, leaves);
            chunksByModule.put(moduleName, StateTree.chunk(
                    StateSnapshotBuilder.namespaceForModule(moduleName), leaves));
        }
        return SnapshotServingSource.fromExplicit(body, chunksByModule, leavesByModule,
                moduleSelectionManifest, qcBytes);
    }

    // ------------------------------------------------------------------
    // Internal state derivation
    // ------------------------------------------------------------------

    /**
     * Readiness probe: refuse while no verified floor exists, while the import
     * journal is {@code PREPARED}, {@code COMMITTED} or an uncleared
     * {@code ACTIVE} completion marker, or when any store record is unreadable.
     */
    private boolean snapshotStateBusy() throws BlockStoreException {
        SnapfloorState state = snapfloor();
        SnapshotFloor floor = state.loadFloor();
        if (floor == null) {
            return true;
        }
        ImportJournal journal = state.loadJournal();
        if (journal == null) {
            return false;
        }
        if (journal.phase == ImportJournal.PHASE_PREPARED
                || journal.phase == ImportJournal.PHASE_COMMITTED) {
            return true;
        }
        if (journal.phase == ImportJournal.PHASE_ACTIVE) {
            if (!activeMatchesFloor(journal, floor)) {
                throw new BlockStoreException(
                        "snapfloor/journal ACTIVE marker does not match the persisted floor");
            }
            // A.10: the transient completion marker is cleared by recovery
            // before serving; treat it as busy until recovery removes it.
            return true;
        }
        throw new BlockStoreException("unknown snapfloor/journal phase " + journal.phase);
    }

    private SnapshotServingSource validatedSourceLocked(SnapshotServingSource source) {
        if (source == null) {
            return null;
        }
        BlockStoreInterface store;
        SnapshotFloor floor;
        ImportJournal journal;
        VerifiedFloorBaseline baseline;
        try {
            store = storeSource.open();
            if (store == null) {
                return null;
            }
            SnapfloorState state = new SnapfloorState(store);
            floor = state.loadFloor();
            journal = state.loadJournal();
            if (floor == null || journal != null) {
                return null;
            }
            // R21: a persisted floor is never trusted by its FLAG_VERIFIED bit
            // alone. Every serving bind re-verifies the full baseline
            // (chain identity, genesis, parameters, schema/rule, era, bundle,
            // terminator and authenticated lookback evidence) fail-closed.
            NetworkParameters params = store.getParams();
            if (params == null || params.getSlotsPerEpoch() <= 0) {
                log.debug("refusing snapshot source: chain parameters unavailable");
                return null;
            }
            baseline = VerifiedFloorBaseline.load(store, params,
                    net.bigtai.core.Sha256Hash.wrap(floor.checkpointHash),
                    floor.checkpointChainlength,
                    SnapshotSelector.confirmedWindowStart(floor.checkpointChainlength,
                            params.getSlotsPerEpoch()),
                    expectedEraId);
        } catch (BlockStoreException | RuntimeException e) {
            log.debug("refusing snapshot source: persisted snapfloor state unreadable: {}",
                    e.toString());
            return null;
        }
        if (baseline == null) {
            log.debug("refusing snapshot source: persisted floor baseline is missing");
            return null;
        }
        return sourceMatchesFloor(source, baseline.floor) ? source : null;
    }

    private static boolean activeMatchesFloor(ImportJournal active, SnapshotFloor floor) {
        if (active == null || floor == null) {
            return false;
        }
        return Arrays.equals(active.snapshotId, floor.snapshotId)
                && Arrays.equals(active.snapshotCommitment, floor.snapshotCommitment)
                && active.checkpointChainlength == floor.checkpointChainlength
                && active.checkpointSlot == floor.checkpointSlot
                && active.checkpointEpoch == floor.checkpointEpoch
                && Arrays.equals(active.stateRoot, floor.stateRoot)
                && Arrays.equals(active.stateCoverageDigest, floor.stateCoverageDigest);
    }

    /**
     * Exact identity check between the serving source body and the persisted
     * verified floor record. Any missing/differing field fails closed.
     *
     * <p>A snapshot floor ({@code floorSource=1}) must match the body's
     * snapshot id/commitment and every module's chunk-manifest root/count as
     * recorded in the floor. A local floor ({@code floorSource=0}) carries ZERO
     * snapshot identity and ZERO chunk fields by construction, so only the
     * common checkpoint/state/module-root fields (the fields a local floor
     * actually records) are compared; the computed source body may still carry
     * its own non-zero snapshot identity and chunk metadata for serving.</p>
     */
    private static boolean sourceMatchesFloor(SnapshotServingSource source,
            SnapshotFloor floor) {
        if (source == null || floor == null
                || (floor.flags & SnapshotFloor.FLAG_VERIFIED) == 0) {
            return false;
        }
        boolean snapshotFloor = floor.floorSource == SnapshotFloor.FLOOR_SOURCE_SNAPSHOT;
        if (!snapshotFloor && floor.floorSource != SnapshotFloor.FLOOR_SOURCE_LOCAL) {
            return false;
        }
        SnapshotBody.Body body = source.body();
        if (!Arrays.equals(body.checkpointHash(), floor.checkpointHash)
                || body.checkpointChainlength() != floor.checkpointChainlength
                || body.checkpointSlot() != floor.checkpointSlot
                || body.checkpointEpoch() != floor.checkpointEpoch
                || !Arrays.equals(body.stateRoot(), floor.stateRoot)
                || !Arrays.equals(body.stateCoverageDigest(), floor.stateCoverageDigest)
                || !body.chainId().equals(floor.chainId)
                || body.eraId() != floor.eraId
                || !Arrays.equals(body.genesisHash(), floor.genesisHash)
                || !Arrays.equals(body.parametersDigest(), floor.parametersDigest)
                || body.schemaVersion() != floor.schemaVersion
                || body.ruleVersion() != floor.ruleVersion) {
            return false;
        }
        if (snapshotFloor
                && (!Arrays.equals(body.snapshotId(), floor.snapshotId)
                        || !Arrays.equals(body.snapshotCommitment(), floor.snapshotCommitment))) {
            return false;
        }
        if (body.modules().size() != floor.modules.size()) {
            return false;
        }
        Map<String, ModuleEntry> floorModules = new LinkedHashMap<>();
        for (ModuleEntry entry : floor.modules) {
            if (entry == null || entry.name == null || floorModules.put(entry.name, entry) != null) {
                return false;
            }
        }
        if (!floorModules.keySet().equals(body.modules().keySet())) {
            return false;
        }
        for (Map.Entry<String, SnapshotBody.Module> e : body.modules().entrySet()) {
            ModuleEntry stored = floorModules.get(e.getKey());
            SnapshotBody.Module module = e.getValue();
            if (stored == null
                    || stored.version != module.version()
                    || !Arrays.equals(stored.root, module.root())
                    || stored.leafCount != module.leafCount()) {
                return false;
            }
            if (snapshotFloor
                    && (!Arrays.equals(stored.chunkManifestRoot, module.chunkManifestRoot())
                            || stored.chunkCount != module.chunkCount())) {
                return false;
            }
        }
        return true;
    }
}
