package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.nio.file.Files;
import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;

import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.SnapshotRuntimeCoordinator.RecoveryBinding;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.TrustAnchorCodec;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.KafkaFloorOffsetMarker;
import net.bigtai.store.KafkaFloorOffsetTracker;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.store.PostgreSQLSnapshotImportStore;
import net.bigtai.store.SnapfloorCoreJournal;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.SnapshotComputation;
import net.bigtai.store.SnapshotImportCoordinator;
import net.bigtai.store.SnapshotImportStore;
import net.bigtai.store.SnapshotRootCache;
import net.bigtai.store.SnapshotRootCachePersistence;
import net.bigtai.store.VerifiedFloorBaseline;

/**
 * Chain-agnostic startup/lifecycle wiring for the snapshot runtime
 * (plan §5.1, R24/A.10, R26/A.11).
 *
 * <p>The bootstrap is entirely optional: every dependency is injected with
 * {@code required = false}, and startup only acts when
 * {@link SnapshotRuntimeSettings#isEnabled()} is true and a store/service is
 * available. When no verified floor (and no import journal) exists it stays a
 * no-op instead of failing startup; when recovery is needed it constructs the
 * import coordinator using the shared {@link KafkaFloorOffsetTracker}
 * resolver, attaches it to {@link SnapshotRuntimeService}, then runs
 * {@code recoverAndBind()}, rebuilds a serving source from the persisted
 * verified floor through {@link SnapshotServingSourceRebuilder} and
 * registers it via {@code onFloorIndexed}, then runs
 * {@code refreshFromPersistedFloor()}. Rebuild/registration failures are
 * logged and leave serving cleared without touching the committed floor.</p>
 *
 * <p>The listener runs at {@link Ordered#HIGHEST_PRECEDENCE} on
 * {@link ApplicationReadyEvent}, i.e. after every bean's {@code @PostConstruct}
 * (including the Kafka tracker's shared-resolver installation) and before the
 * Kafka stream handlers' own ready listeners begin consuming, so the import
 * journal recovery has completed before pre-floor replay could happen.</p>
 *
 * <p>Explicit hooks are provided for the module/import caller to publish a
 * verified snapshot source after an import or local floor commit:
 * {@link #onVerifiedFloorCommitted}, {@link #onImportCompleted},
 * {@link #onImportStarted}, {@link #onImportFailed} and
 * {@link #refreshFromPersistedFloor}.</p>
 */
@Component
public class SnapshotRuntimeBootstrap {

    private static final Logger log = LoggerFactory.getLogger(SnapshotRuntimeBootstrap.class);

    public enum Status {
        /** Settings absent/disabled or wiring dependencies unavailable. */
        DISABLED,
        /** Store/service configured, but no floor or journal exists to recover. */
        NO_FLOOR,
        /** Coordinator attached and recovery/floor refresh completed. */
        RECOVERED,
        /** Wiring or recovery failed; serving stays cleared and startup continues. */
        FAILED
    }

    public record WiringResult(Status status, boolean attached, boolean recovered,
            boolean advertised, String reason) {
        public boolean active() {
            return status == Status.RECOVERED;
        }
    }

    @Autowired(required = false)
    SnapshotRuntimeService runtimeService;

    @Autowired(required = false)
    StoreService storeService;

    @Autowired(required = false)
    SnapshotRuntimeSettings settings;

    @Autowired(required = false)
    KafkaFloorOffsetTracker floorOffsetTracker;

    @Autowired(required = false)
    List<SnapshotRuntimeStoreProvider> storeProviders;

    /**
     * Rebuilds a serving source from a persisted verified floor. Optional so
     * minimal test contexts can skip rebuilding; production injects the real
     * component using the live store/row source.
     */
    @Autowired(required = false)
    SnapshotServingSourceRebuilder sourceRebuilder;

    private volatile SnapshotImportCoordinator importCoordinator;
    private volatile BlockStoreInterface ownedCoreStore;
    private volatile boolean wired;
    private volatile byte[] cachedFloorEncoding;
    private volatile SnapshotServingSource cachedServingSource;

    /**
     * Startup entry point. Runs before stream consumers are started so an
     * interrupted/committed import journal is recovered first.
     */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (settings == null || !settings.isEnabled()) {
            log.debug("snapshot runtime bootstrap disabled (snapshot.enabled=false)");
            return;
        }
        wireAndRecover();
    }

    /**
     * Constructs the import coordinator when a snapshot floor or import
     * journal exists, attaches it to the runtime service and performs startup
     * recovery. Never throws: failures leave the snapshot runtime disabled and
     * serving cleared so node startup is not wedged.
     */
    public synchronized WiringResult wireAndRecover() {
        if (settings == null || !settings.isEnabled()) {
            return new WiringResult(Status.DISABLED, false, false, false,
                    "snapshot runtime settings are disabled or absent");
        }
        return wireAndRecoverInternal();
    }

    /** Explicit wiring that does not require {@code snapshot.enabled=true}. */
    public synchronized WiringResult wireAndRecoverExplicit() {
        return wireAndRecoverInternal();
    }

    private WiringResult wireAndRecoverInternal() {
        if (runtimeService == null || storeService == null) {
            log.debug("snapshot runtime bootstrap disabled: runtime service or store service absent");
            return new WiringResult(Status.DISABLED, false, false, false,
                    "snapshot runtime service or StoreService is unavailable");
        }
        BlockStoreInterface coreStore = null;
        boolean keepStore = false;
        try {
            coreStore = storeService.getStore();
            if (coreStore == null) {
                return new WiringResult(Status.DISABLED, false, false, false,
                        "StoreService returned no store");
            }
            if (settings != null) {
                settings.validateSupportedProtocolVersions(coreStore.getParams());
            }
            SnapfloorState snapfloor = new SnapfloorState(coreStore);
            SnapshotFloor floor = snapfloor.loadFloor();
            ImportJournal journal = snapfloor.loadJournal();
            if (floor == null && journal == null) {
                // Nothing verified to recover: stay disabled/no-op rather than
                // requiring snapshot staging tables or writing on boot.
                log.debug("snapshot runtime bootstrap: no persisted floor or import journal; staying disabled");
                return new WiringResult(Status.NO_FLOOR, false, false, false,
                        "no persisted snapshot floor or import journal");
            }

            List<SnapshotImportStore> stores = openImportStores(coreStore);
            if (stores.isEmpty()) {
                log.warn("snapshot runtime bootstrap: no snapshot import store available for {}",
                        coreStore.getClass().getName());
                return new WiringResult(Status.FAILED, false, false, false,
                        "no SnapshotImportStore available");
            }

            KafkaFloorOffsetMarker.OffsetResolver resolver = activeOffsetResolver();
            SnapfloorCoreJournal journalWriter = new SnapfloorCoreJournal(coreStore, resolver);
            long slotsPerEpoch = snapshotSlotsPerEpoch(coreStore);
            SnapshotImportCoordinator.ChainExpectation expectation =
                    resolveChainExpectation(coreStore, slotsPerEpoch);
            SnapshotImportCoordinator coordinator =
                    new SnapshotImportCoordinator(journalWriter, stores, false,
                            ignored -> journalWriter.loadPendingCompletion(), slotsPerEpoch,
                            expectation);
            // Attach before recovery so the runtime service constructs its
            // coordinator with this import coordinator and shared readiness.
            runtimeService.setRuntimeSettings(settings);
            runtimeService.attach(coordinator, null, null, null);
            this.importCoordinator = coordinator;
            this.wired = true;
            keepStore = true;
            retainOwnedStore(coreStore);
            warmPersistentRootCache(coreStore);

            boolean recovered = false;
            boolean advertised = false;
            if (settings == null || settings.isRecoverOnStartup()) {
                RecoveryBinding binding = runtimeService.recoverAndBind();
                recovered = true;
                advertised = binding != null && binding.advertised();
                // Recovery may have completed/cleared the journal or changed
                // the persisted floor; rebuild serving from the current record.
                SnapshotFloor effectiveFloor = reloadFloor(coreStore);
                if (rebuildServingFromFloor(coreStore, effectiveFloor)) {
                    advertised = true;
                }
                if (runtimeService.refreshFromPersistedFloor()) {
                    advertised = true;
                }
            }
            log.info("snapshot runtime bootstrap attached: floorPresent={} journalPresent={} "
                            + "resolver={} recovered={} advertised={}",
                    floor != null, journal != null,
                    floorOffsetTracker != null ? "tracker" : "shared",
                    recovered, advertised);
            return new WiringResult(Status.RECOVERED, true, recovered, advertised, null);
        } catch (BlockStoreException | RuntimeException e) {
            log.warn("snapshot runtime bootstrap failed; snapshot serving stays disabled: {}",
                    e.toString());
            return new WiringResult(Status.FAILED, wired, false, false, e.toString());
        } finally {
            if (coreStore != null && !keepStore) {
                try {
                    coreStore.close();
                } catch (Exception ignore) {
                    // best effort
                }
            }
        }
    }

    private List<SnapshotImportStore> openImportStores(BlockStoreInterface coreStore)
            throws BlockStoreException {
        Map<String, SnapshotImportStore> byName = new LinkedHashMap<>();
        if (storeProviders != null && !storeProviders.isEmpty()) {
            for (SnapshotRuntimeStoreProvider provider : storeProviders) {
                if (provider == null) {
                    continue;
                }
                List<SnapshotImportStore> opened = provider.openStores(coreStore);
                if (opened == null) {
                    continue;
                }
                for (SnapshotImportStore store : opened) {
                    if (store != null) {
                        byName.putIfAbsent(store.storeName(), store);
                    }
                }
            }
            return new ArrayList<>(byName.values());
        }
        if (coreStore instanceof PostgreSQLFullBlockStore pg) {
            PostgreSQLSnapshotImportStore store =
                    new PostgreSQLSnapshotImportStore(pg, SnapshotImportStore.CORE_STORE_NAME);
            return List.of(store);
        }
        return List.of();
    }

    /** Chain slots-per-epoch from the store parameters, defaulting only when absent. */
    private static long snapshotSlotsPerEpoch(BlockStoreInterface coreStore) {
        NetworkParameters params = coreStore.getParams();
        if (params != null && params.getSlotsPerEpoch() > 0) {
            return params.getSlotsPerEpoch();
        }
        return net.bigtai.state.SnapshotConstants.SLOTS_PER_EPOCH;
    }

    /**
     * Builds the trusted local chain expectation for import-journal recovery
     * from the store's own chain parameters/genesis and the operator-pinned
     * trust anchor, when both are available. Absent or incomplete local
     * identity means no expectation; COMMITTED recovery then fails closed
     * instead of verifying a floor against its own identity.
     */
    private SnapshotImportCoordinator.ChainExpectation resolveChainExpectation(
            BlockStoreInterface coreStore, long slotsPerEpoch) {
        NetworkParameters params;
        try {
            params = coreStore.getParams();
        } catch (RuntimeException e) {
            log.warn("snapshot runtime bootstrap: chain parameters are unreadable: {}",
                    e.toString());
            return null;
        }
        if (params == null || params.getChainId() == null) {
            return null;
        }
        byte[] genesisHash = resolveGenesisHash(coreStore, params);
        if (genesisHash == null || genesisHash.length != 32) {
            return null;
        }
        TrustAnchorCodec.TrustAnchor anchor = loadConfiguredTrustAnchor();
        if (anchor == null) {
            return null;
        }
        try {
            int schemaVersion = settings != null && settings.getSchemaVersion() >= 0
                    ? settings.getSchemaVersion()
                    : SnapshotComputation.defaultCoverage().schemaVersion();
            int ruleVersion = settings != null && settings.getRuleVersion() >= 0
                    ? settings.getRuleVersion()
                    : params.getSnapshotRuleVersion();
            long eraId = settings != null ? settings.getEraId() : 0L;
            byte[] parametersDigest = params.consensusDigest();
            if (anchor.schemaVersion() != schemaVersion
                    || anchor.ruleVersion() != ruleVersion
                    || !params.getChainId().equals(anchor.chainId())
                    || anchor.eraId() != eraId
                    || !Arrays.equals(anchor.genesisHash(), genesisHash)
                    || !Arrays.equals(anchor.parametersDigest(), parametersDigest)) {
                log.warn("snapshot runtime bootstrap: trust anchor identity disagrees with the "
                        + "configured chain metadata");
                return null;
            }
            TrustAnchorCodec.validate(anchor, ruleVersion, params.getChainId(), eraId,
                    genesisHash, parametersDigest, anchor.checkpointSlot());
            return new SnapshotImportCoordinator.ChainExpectation(
                    schemaVersion, ruleVersion, parametersDigest,
                    params.getChainId(), eraId, genesisHash, slotsPerEpoch,
                    anchor.checkpointHash(), anchor.checkpointChainlength(),
                    anchor.checkpointSlot(), anchor.checkpointEpoch());
        } catch (RuntimeException e) {
            log.warn("snapshot runtime bootstrap: chain expectation is unavailable: {}",
                    e.toString());
            return null;
        }
    }

    private static byte[] resolveGenesisHash(BlockStoreInterface store, NetworkParameters params) {
        try {
            TXReward genesisReward = store.getRewardConfirmedAtHeight(0);
            if (genesisReward != null && genesisReward.getBlockHash() != null) {
                return genesisReward.getBlockHash().getBytes();
            }
        } catch (Exception e) {
            return null;
        }
        if (params == null) {
            return null;
        }
        try {
            return UtilGeneseBlock.createGenesis(params).getHash().getBytes();
        } catch (Exception e) {
            return null;
        }
    }

    private TrustAnchorCodec.TrustAnchor loadConfiguredTrustAnchor() {
        if (settings == null || settings.getServing() == null) {
            return null;
        }
        SnapshotRuntimeSettings.Serving serving = settings.getServing();
        String inline = serving.getTrustAnchorBase64();
        String path = serving.getTrustAnchorPath();
        boolean hasInline = inline != null && !inline.isBlank();
        boolean hasPath = path != null && !path.isBlank();
        if (!hasInline && !hasPath) {
            return null;
        }
        if (hasInline && hasPath) {
            log.warn("snapshot runtime bootstrap: ambiguous trust anchor configuration");
            return null;
        }
        try {
            byte[] bytes = hasInline
                    ? Base64.getDecoder().decode(inline)
                    : Files.readAllBytes(Path.of(path));
            if (bytes.length == 0 || bytes.length > SnapshotServingCredentials.MAX_TRUST_ANCHOR_BYTES) {
                log.warn("snapshot runtime bootstrap: trust anchor size out of range");
                return null;
            }
            TrustAnchorCodec.TrustAnchor anchor = TrustAnchorCodec.TrustAnchor.decode(bytes);
            if (!Arrays.equals(anchor.encode(), bytes)) {
                log.warn("snapshot runtime bootstrap: trust anchor bytes are not canonical");
                return null;
            }
            return anchor;
        } catch (Exception e) {
            log.warn("snapshot runtime bootstrap: trust anchor is unreadable: {}", e.toString());
            return null;
        }
    }

    private KafkaFloorOffsetMarker.OffsetResolver activeOffsetResolver() {
        if (floorOffsetTracker != null) {
            return floorOffsetTracker;
        }
        return KafkaFloorOffsetTracker.sharedResolver();
    }

    private void retainOwnedStore(BlockStoreInterface store) {
        BlockStoreInterface previous = this.ownedCoreStore;
        this.ownedCoreStore = store;
        if (previous != null && previous != store) {
            try {
                previous.close();
            } catch (Exception ignore) {
                // best effort
            }
        }
    }

    /**
     * Warms the shared {@link SnapshotRootCache} from its node-local
     * persistent {@code settings} row when the snapshot runtime is actually
     * enabled/wired. Failures are logged and never block startup; when
     * {@code snapshot.enabled=false} this method is never reached.
     */
    private void warmPersistentRootCache(BlockStoreInterface coreStore) {
        try {
            NetworkParameters params = coreStore.getParams();
            if (params == null) {
                log.debug("snapshot root cache restore skipped: store has no network parameters");
                return;
            }
            SnapshotRootCachePersistence persistence =
                    new SnapshotRootCachePersistence(coreStore, params);
            SnapshotRootCachePersistence.RestoreResult restored =
                    SnapshotRootCache.shared().attachPersistence(persistence);
            if (restored == null) {
                return;
            }
            if (restored.cleared()) {
                log.warn("snapshot root cache persisted bundle was cleared (corrupt={} wrongParams={})",
                        !restored.wrongParams(), restored.wrongParams());
            }
            log.info("snapshot root cache warmed: bodies={} modules={} dropped={}",
                    restored.bodyCount(), restored.modules().size(), restored.dropped());
        } catch (RuntimeException e) {
            log.warn("snapshot root cache restore failed; continuing memory-only: {}", e.toString());
        }
    }

    private static SnapshotFloor reloadFloor(BlockStoreInterface coreStore) {
        try {
            return new SnapfloorState(coreStore).loadFloor();
        } catch (BlockStoreException | RuntimeException e) {
            log.warn("snapshot runtime bootstrap could not reload persisted floor: {}",
                    e.toString());
            return null;
        }
    }

    /**
     * Rebuilds and registers a serving source from a persisted verified floor.
     * Failures (missing state, missing wiring, mismatch, readiness refusal)
     * are logged and leave serving cleared; no store write is performed and
     * the committed floor is untouched.
     */
    private synchronized boolean rebuildServingFromFloor(BlockStoreInterface coreStore,
            SnapshotFloor floor) {
        SnapshotRuntimeService service = runtimeService;
        SnapshotServingSourceRebuilder rebuilder = sourceRebuilder;
        if (floor == null) {
            clearServingOnRefusal(service);
            return false;
        }
        if ((floor.flags & SnapshotFloor.FLAG_VERIFIED) == 0) {
            log.debug("snapshot runtime bootstrap: persisted floor is not verified; not serving");
            clearServingOnRefusal(service);
            return false;
        }
        if (service == null || rebuilder == null) {
            log.debug("snapshot runtime bootstrap: serving source rebuild unavailable"
                    + " (service={}, rebuilder={})", service != null, rebuilder != null);
            clearServingOnRefusal(service);
            return false;
        }
        // R21: the persisted floor is only trusted through the centralized
        // fail-closed baseline verified against local params/genesis/era,
        // schema/rule and the checkpoint. Refusal clears serving and writes
        // nothing.
        NetworkParameters params;
        try {
            params = coreStore.getParams();
        } catch (RuntimeException e) {
            log.warn("snapshot runtime bootstrap: chain parameters are unreadable: {}",
                    e.toString());
            clearServingOnRefusal(service);
            return false;
        }
        if (params == null || params.getSlotsPerEpoch() <= 0) {
            log.warn("snapshot runtime bootstrap: chain parameters unavailable; not serving");
            clearServingOnRefusal(service);
            return false;
        }
        long eraId = settings != null ? settings.getEraId() : 0L;
        VerifiedFloorBaseline baseline;
        try {
            baseline = VerifiedFloorBaseline.load(coreStore, params,
                    net.bigtai.core.Sha256Hash.wrap(floor.checkpointHash),
                    floor.checkpointChainlength,
                    net.bigtai.state.SnapshotSelector.confirmedWindowStart(
                            floor.checkpointChainlength, params.getSlotsPerEpoch()),
                    eraId);
        } catch (RuntimeException e) {
            log.warn("snapshot runtime bootstrap: persisted floor baseline refused (serving"
                    + " stays cleared): {}", e.toString());
            clearServingOnRefusal(service);
            return false;
        }
        if (baseline == null) {
            log.debug("snapshot runtime bootstrap: persisted floor baseline is missing");
            clearServingOnRefusal(service);
            return false;
        }
        SnapshotFloor verifiedFloor = baseline.floor;
        byte[] floorEncoding;
        try {
            floorEncoding = verifiedFloor.encode();
        } catch (RuntimeException e) {
            log.warn("snapshot runtime bootstrap: persisted floor not encodable: {}", e.toString());
            clearServingOnRefusal(service);
            return false;
        }
        SnapshotServingSource source = cachedServingSource;
        byte[] cached = cachedFloorEncoding;
        if (source == null || cached == null || !Arrays.equals(cached, floorEncoding)) {
            try {
                source = rebuilder.rebuild(coreStore, verifiedFloor, eraId);
            } catch (Exception e) {
                log.warn("snapshot runtime bootstrap: serving source rebuild failed (serving"
                        + " stays cleared): {}", e.toString());
                clearServingOnRefusal(service);
                return false;
            }
            if (source == null) {
                clearServingOnRefusal(service);
                return false;
            }
            cachedFloorEncoding = floorEncoding;
            cachedServingSource = source;
        }
        try {
            boolean accepted = service.onFloorIndexed(source, null);
            if (!accepted) {
                log.warn("snapshot runtime bootstrap: rebuilt serving source was refused by"
                        + " the runtime (serving stays cleared)");
                clearServingOnRefusal(service);
            }
            return accepted;
        } catch (BlockStoreException | RuntimeException e) {
            log.warn("snapshot runtime bootstrap: serving source registration failed (serving"
                    + " stays cleared): {}", e.toString());
            clearServingOnRefusal(service);
            return false;
        }
    }

    /**
     * A rebuild refusal must never leave a previously installed serving source
     * or advertisement in place. Drops the cached rebuild artifacts and asks
     * the runtime lifecycle to clear; no store write is performed.
     */
    private void clearServingOnRefusal(SnapshotRuntimeService service) {
        cachedServingSource = null;
        cachedFloorEncoding = null;
        if (service == null) {
            return;
        }
        try {
            service.onFloorCleared();
        } catch (Exception e) {
            log.warn("snapshot runtime bootstrap: serving clear after refusal failed: {}",
                    e.toString());
        }
    }

    // ------------------------------------------------------------------
    // Explicit hooks for post-import / post-floor-commit callers
    // ------------------------------------------------------------------

    /** A verified snapshot source was installed after a floor commit. */
    public boolean onVerifiedFloorCommitted(SnapshotServingSource source,
            SnapshotVoteCollector votes) {
        SnapshotRuntimeService service = runtimeService;
        if (service == null) {
            return false;
        }
        try {
            return service.onFloorIndexed(source, votes);
        } catch (BlockStoreException | RuntimeException e) {
            log.warn("snapshot runtime floor-commit hook failed: {}", e.toString());
            return false;
        }
    }

    /** Callers starting a verified import mark serving cleared refusals. */
    public void onImportStarted() {
        SnapshotRuntimeService service = runtimeService;
        if (service == null) {
            return;
        }
        try {
            service.onImportStarted();
        } catch (BlockStoreException | RuntimeException e) {
            log.warn("snapshot runtime import-start hook failed: {}", e.toString());
        }
    }

    /** An import failed/aborted; stay cleared. */
    public void onImportFailed() {
        SnapshotRuntimeService service = runtimeService;
        if (service == null) {
            return;
        }
        try {
            service.onImportFailed();
        } catch (BlockStoreException | RuntimeException e) {
            log.warn("snapshot runtime import-failed hook failed: {}", e.toString());
        }
    }

    /**
     * Completes an import: runs the post-import hooks and binds the verified
     * source when it matches the persisted floor.
     */
    public List<String> onImportCompleted(SnapshotSyncService.ImportOutcome outcome,
            SnapshotServingSource source, SnapshotVoteCollector votes) {
        SnapshotRuntimeService service = runtimeService;
        if (service == null) {
            return List.of();
        }
        try {
            return service.onImportCompleted(outcome, source, votes);
        } catch (Exception e) {
            log.warn("snapshot runtime import-completed hook failed: {}", e.toString());
            return List.of();
        }
    }

    /** Re-derive readiness/advertisement from the persisted floor. */
    public boolean refreshFromPersistedFloor() {
        SnapshotRuntimeService service = runtimeService;
        if (service == null) {
            return false;
        }
        try {
            return service.refreshFromPersistedFloor();
        } catch (BlockStoreException | RuntimeException e) {
            log.warn("snapshot runtime floor refresh failed: {}", e.toString());
            return false;
        }
    }

    /**
     * Explicit production/test hook: rebuild and register a serving source
     * from the currently persisted verified floor. Returns false when disabled
     * wiring is absent, no floor exists, or the state cannot be reproduced.
     */
    public synchronized boolean rebuildServingFromPersistedFloor() {
        SnapshotRuntimeService service = runtimeService;
        if (service == null) {
            return false;
        }
        BlockStoreInterface store = ownedCoreStore;
        boolean closeStore = false;
        try {
            if (store == null) {
                if (storeService == null) {
                    clearServingOnRefusal(service);
                    return false;
                }
                store = storeService.getStore();
                closeStore = true;
            }
            if (store == null) {
                clearServingOnRefusal(service);
                return false;
            }
            return rebuildServingFromFloor(store, new SnapfloorState(store).loadFloor());
        } catch (BlockStoreException | RuntimeException e) {
            log.warn("snapshot runtime persisted-floor serving rebuild failed: {}", e.toString());
            clearServingOnRefusal(service);
            return false;
        } finally {
            if (closeStore && store != null) {
                try {
                    store.close();
                } catch (Exception ignore) {
                    // best effort
                }
            }
        }
    }

    /** Explicit test seam for the serving source rebuild collaborator. */
    void setSourceRebuilder(SnapshotServingSourceRebuilder rebuilder) {
        this.sourceRebuilder = rebuilder;
    }

    /** Whether this bootstrap attached a live coordinator. */
    public boolean isWired() {
        return wired;
    }

    /** The coordinator built by this bootstrap (null before wiring). */
    public SnapshotImportCoordinator importCoordinator() {
        return importCoordinator;
    }

    /** The resolver ordering test seam: injected tracker first, shared fallback. */
    KafkaFloorOffsetMarker.OffsetResolver activeOffsetResolverForTest() {
        return activeOffsetResolver();
    }

    @PreDestroy
    public void shutdown() {
        BlockStoreInterface store = ownedCoreStore;
        ownedCoreStore = null;
        if (store != null) {
            SnapshotRootCache.shared().detachPersistence(store);
        }
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignore) {
                // best effort
            }
        }
    }
}
