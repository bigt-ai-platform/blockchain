package net.bigtai.server.service;

import java.util.Arrays;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.KafkaFloorOffsetTracker;
import net.bigtai.store.LocalFloorService;
import net.bigtai.store.SnapshotComputation;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.store.PostgreSQLSnapshotImportStore;
import net.bigtai.store.SnapfloorCoreJournal;
import net.bigtai.store.SnapshotImportStore;

/**
 * Opt-in hook that advances the local {@code floorSource=0} floor at a safe
 * finality/epoch boundary (Phase 3b, R24/A.10).
 *
 * <p>Snapshot computation is expensive, so this hook is disabled by default
 * ({@link SnapshotRuntimeSettings#isLocalFloorAdvanceEnabled()}) and is only
 * invoked once per completed chain epoch after finality evaluation, never per
 * block. It is idempotent for a given finalized checkpoint: a repeated call
 * for the same checkpoint is skipped rather than recomputing the snapshot.
 * Deferrals ({@link TransientCheckException}) are logged and left for a later
 * epoch tick.</p>
 *
 * <p>The production call point is
 * {@link net.bigtai.server.service.schedule.SlotTickService#epochTick()} after
 * {@code evaluateFinalityForTick}; callers may also invoke
 * {@link #onFinalizedCheckpoint} explicitly after their own finality update.</p>
 */
@Component
public class LocalFloorAdvanceHook {

    private static final Logger log = LoggerFactory.getLogger(LocalFloorAdvanceHook.class);

    public enum Outcome {
        DISABLED,
        NOT_APPLICABLE,
        ADVANCED,
        DEFERRED,
        ALREADY_ATTEMPTED,
        FAILED
    }

    public record Result(Outcome outcome, SnapshotFloor floor,
            boolean servingRegistered, String reason) {
        public Result(Outcome outcome, SnapshotFloor floor, String reason) {
            this(outcome, floor, false, reason);
        }

        public boolean advanced() {
            return outcome == Outcome.ADVANCED;
        }
    }

    /**
     * Single local-floor advance outcome: the committed floor plus the one
     * {@link SnapshotComputation.Result} that produced it (when available).
     * Keeping the result here lets the serving source be built without
     * recomputing the snapshot.
     */
    public record AdvanceResult(SnapshotFloor floor, SnapshotComputation.Result computation) {
        public AdvanceResult {
            if (floor == null) {
                throw new IllegalArgumentException("committed floor is required");
            }
        }

        public static AdvanceResult floorOnly(SnapshotFloor floor) {
            return new AdvanceResult(floor, null);
        }
    }

    /** Test/module seam: performs the actual local-floor advancement. */
    @FunctionalInterface
    public interface Advancer {
        AdvanceResult advance(BlockStoreInterface store, long finalizedEpoch,
                Sha256Hash checkpoint) throws Exception;
    }

    /** Era-aware advancement seam used to prove configured-era propagation. */
    @FunctionalInterface
    public interface EraAdvancer {
        AdvanceResult advance(BlockStoreInterface store, long finalizedEpoch,
                Sha256Hash checkpoint, long eraId) throws Exception;
    }

    /** Test/module seam: publishes a computed serving source to the runtime. */
    @FunctionalInterface
    public interface ServingRegistrar {
        boolean register(SnapshotServingSource source, SnapshotVoteCollector votes)
                throws Exception;
    }

    @Autowired(required = false)
    private SnapshotRuntimeSettings settings;

    @Autowired(required = false)
    private NetworkParameters networkParameters;

    @Autowired(required = false)
    private KafkaFloorOffsetTracker floorOffsetTracker;

    @Autowired(required = false)
    private SnapshotRuntimeService snapshotRuntimeService;

    @Autowired(required = false)
    private SnapshotVoteCollector voteCollector;

    @Autowired(required = false)
    private SnapshotServingCredentials servingCredentials;

    /** Explicit advancer seam (tests/modules); null uses LocalFloorService. */
    volatile Advancer advancer;

    /** Explicit era-aware advancer seam (tests); null derives from advancer. */
    volatile EraAdvancer eraAdvancer;

    /** Explicit serving registrar seam (tests/modules); null uses runtime service. */
    volatile ServingRegistrar servingRegistrar;

    private byte[] lastAdvancedCheckpoint;

    /** AA-3: floor-hold observability (reason, start epoch and one WARN). */
    private long floorHoldWarnEpochs = Long.getLong("snapshot.floorHoldWarnEpochs", 8L);
    private String floorHoldReason;
    private long floorHoldSinceEpoch = Long.MIN_VALUE;
    private boolean floorHoldWarned;

    /** Explicit wiring seam for tests and non-Spring callers. */
    void configure(SnapshotRuntimeSettings settings, NetworkParameters networkParameters,
            KafkaFloorOffsetTracker floorOffsetTracker, Advancer advancer) {
        configure(settings, networkParameters, floorOffsetTracker, advancer, null, null);
    }

    /** Explicit wiring seam including a serving registrar for tests/modules. */
    void configure(SnapshotRuntimeSettings settings, NetworkParameters networkParameters,
            KafkaFloorOffsetTracker floorOffsetTracker, Advancer advancer,
            ServingRegistrar servingRegistrar) {
        configure(settings, networkParameters, floorOffsetTracker, advancer, servingRegistrar,
                null);
    }

    /** Explicit wiring seam including a serving credentials provider for tests/modules. */
    void configure(SnapshotRuntimeSettings settings, NetworkParameters networkParameters,
            KafkaFloorOffsetTracker floorOffsetTracker, Advancer advancer,
            ServingRegistrar servingRegistrar,
            SnapshotServingCredentials servingCredentials) {
        this.settings = settings;
        this.networkParameters = networkParameters;
        this.floorOffsetTracker = floorOffsetTracker;
        this.advancer = advancer;
        this.eraAdvancer = null;
        this.servingRegistrar = servingRegistrar;
        this.servingCredentials = servingCredentials;
        this.snapshotRuntimeService = null;
        this.voteCollector = null;
        this.lastAdvancedCheckpoint = null;
        clearFloorHold();
    }

    /** Test seam to wire the real runtime service and/or vote collector. */
    void configureServing(SnapshotRuntimeService snapshotRuntimeService,
            SnapshotVoteCollector voteCollector, ServingRegistrar servingRegistrar) {
        this.snapshotRuntimeService = snapshotRuntimeService;
        this.voteCollector = voteCollector;
        this.servingRegistrar = servingRegistrar;
    }

    public boolean isEnabled() {
        return settings != null && settings.isLocalFloorAdvanceEnabled();
    }

    /** Test seam: an era-aware advancer that receives the configured era. */
    void configureEraAdvancer(EraAdvancer advancer) {
        this.eraAdvancer = advancer;
        this.advancer = null;
    }

    long configuredEraId() {
        return settings != null ? settings.getEraId() : 0L;
    }

    /** True when the snapshot runtime serving/master flag is enabled. */
    public boolean isServingEnabled() {
        return settings != null && settings.isEnabled();
    }

    /**
     * Optional epoch-boundary call. Without opt-in this is a cheap no-op.
     */
    public synchronized Result onFinalizedCheckpoint(long finalizedEpoch,
            Sha256Hash checkpoint, BlockStoreInterface store) {
        if (!isEnabled()) {
            return new Result(Outcome.DISABLED, null, "local floor advancement disabled");
        }
        try {
            if (settings != null) {
                settings.validateSupportedProtocolVersions(networkParameters);
            }
        } catch (IllegalArgumentException e) {
            log.warn("local floor advance refused: {}", e.getMessage());
            return new Result(Outcome.FAILED, null, e.getMessage());
        }
        if (store == null || checkpoint == null || finalizedEpoch <= 0L) {
            return new Result(Outcome.NOT_APPLICABLE, null,
                    "missing store/checkpoint or non-positive finalized epoch");
        }
        byte[] checkpointBytes = checkpoint.getBytes();
        if (lastAdvancedCheckpoint != null
                && Arrays.equals(lastAdvancedCheckpoint, checkpointBytes)) {
            return new Result(Outcome.ALREADY_ATTEMPTED, null,
                    "local floor already advanced for checkpoint " + checkpoint);
        }
        try {
            AdvanceResult advanced = effectiveEraAdvancer().advance(store, finalizedEpoch,
                    checkpoint, configuredEraId());
            if (advanced == null || advanced.floor() == null) {
                return new Result(Outcome.NOT_APPLICABLE, null,
                        "local floor advancer unavailable for this store");
            }
            SnapshotFloor floor = advanced.floor();
            lastAdvancedCheckpoint = checkpointBytes.clone();
            boolean servingRegistered = false;
            String registrationNote = null;
            if (advanced.computation() == null) {
                registrationNote = "computed snapshot result unavailable for serving registration";
            } else if (!isServingEnabled()) {
                registrationNote = "snapshot runtime serving disabled (snapshot.enabled=false)";
            } else {
                ServingRegistration registration =
                        registerServingSourceDetailed(advanced.computation(), null);
                servingRegistered = registration.registered();
                if (!servingRegistered) {
                    registrationNote = registration.reason() != null
                            ? registration.reason()
                            : "snapshot serving registration not active or refused";
                }
            }
            log.info("local floor advanced at finalized epoch {} checkpoint {} (cl {})",
                    finalizedEpoch, checkpoint, floor.checkpointChainlength);
            clearFloorHold();
            return new Result(Outcome.ADVANCED, floor, servingRegistered, registrationNote);
        } catch (TransientCheckException e) {
            recordFloorHold(finalizedEpoch, e.getMessage());
            log.info("local floor advance deferred at epoch {} checkpoint {}: {}",
                    finalizedEpoch, checkpoint, e.getMessage());
            return new Result(Outcome.DEFERRED, null, e.getMessage());
        } catch (BlockStoreException e) {
            recordFloorHold(finalizedEpoch, e.toString());
            log.warn("local floor advance refused at epoch {} checkpoint {}: {}",
                    finalizedEpoch, checkpoint, e.toString());
            return new Result(Outcome.DEFERRED, null, e.toString());
        } catch (Exception e) {
            log.warn("local floor advance failed at epoch {} checkpoint {}: {}",
                    finalizedEpoch, checkpoint, e.toString());
            return new Result(Outcome.FAILED, null, e.toString());
        }
    }

    /** AA-3: remember why/when the floor was first held and warn once. */
    private void recordFloorHold(long finalizedEpoch, String reason) {
        if (floorHoldSinceEpoch == Long.MIN_VALUE) {
            floorHoldSinceEpoch = finalizedEpoch;
            floorHoldReason = reason;
            floorHoldWarned = false;
        } else if (reason != null && !reason.equals(floorHoldReason)) {
            floorHoldReason = reason;
        }
        long elapsed = finalizedEpoch - floorHoldSinceEpoch;
        if (!floorHoldWarned && floorHoldWarnEpochs > 0L && elapsed >= floorHoldWarnEpochs) {
            floorHoldWarned = true;
            log.warn("local floor advance has been held since finalized epoch {} ({} epochs): {}",
                    floorHoldSinceEpoch, elapsed, floorHoldReason);
        }
    }

    private void clearFloorHold() {
        floorHoldReason = null;
        floorHoldSinceEpoch = Long.MIN_VALUE;
        floorHoldWarned = false;
    }

    /** AA-3 test/operator observability. */
    String floorHoldReason() {
        return floorHoldReason;
    }

    long floorHoldSinceEpoch() {
        return floorHoldSinceEpoch;
    }

    boolean floorHoldWarned() {
        return floorHoldWarned;
    }

    private EraAdvancer effectiveEraAdvancer() {
        EraAdvancer explicitEra = eraAdvancer;
        if (explicitEra != null) {
            return explicitEra;
        }
        Advancer configured = advancer;
        if (configured != null) {
            return (store, epoch, checkpoint, eraId) -> configured.advance(store, epoch,
                    checkpoint);
        }
        return this::advanceWithLocalFloorService;
    }

    /**
     * Builds a {@link SnapshotServingSource} from an already computed result
     * and registers it with the snapshot runtime (or an explicit registrar).
     * Failures are logged and returned as false; the committed floor is never
     * rolled back or lost by a registration failure.
     */
    public boolean registerServingSource(SnapshotComputation.Result result,
            SnapshotVoteCollector votes) {
        return registerServingSourceDetailed(result, votes).registered();
    }

    private record ServingRegistration(boolean registered, String reason) {
    }

    private ServingRegistration registerServingSourceDetailed(SnapshotComputation.Result result,
            SnapshotVoteCollector votes) {
        if (result == null) {
            return new ServingRegistration(false, "computed snapshot result unavailable");
        }
        byte[] manifestBytes = null;
        byte[] qcBytes = null;
        SnapshotServingCredentials credentials = this.servingCredentials;
        if (credentials != null) {
            SnapshotServingCredentials.Resolution resolution = credentials.resolve(result);
            switch (resolution.status()) {
                case ABSENT -> log.info("snapshot serving credentials not configured;"
                        + " publishing source without manifest/QC: {}", resolution.reason());
                case VALID -> {
                    manifestBytes = resolution.manifestBytes();
                    qcBytes = resolution.qcBytes();
                }
                case REFUSED -> {
                    log.warn("snapshot serving registration refused: serving credentials"
                            + " rejected ({})", resolution.reason());
                    return new ServingRegistration(false,
                            "snapshot serving credentials refused: " + resolution.reason());
                }
                default -> throw new IllegalStateException("unexpected credential status");
            }
        }
        SnapshotServingSource source;
        try {
            source = SnapshotServingSource.fromComputation(result, manifestBytes, qcBytes);
        } catch (RuntimeException e) {
            log.warn("snapshot serving source build failed after local floor advance: {}",
                    e.toString());
            return new ServingRegistration(false,
                    "snapshot serving source build failed: " + e.toString());
        }
        ServingRegistrar registrar = effectiveServingRegistrar();
        if (registrar == null) {
            log.debug("snapshot serving registrar unavailable; local floor remains committed");
            return new ServingRegistration(false, "snapshot serving registrar unavailable");
        }
        try {
            SnapshotVoteCollector effectiveVotes = votes != null ? votes : voteCollector;
            boolean registered = registrar.register(source, effectiveVotes);
            if (!registered) {
                log.warn("snapshot serving registration refused (readiness/store mismatch);"
                        + " local floor remains committed");
                return new ServingRegistration(false,
                        "snapshot serving registration refused (readiness/store mismatch)");
            } else {
                log.info("snapshot serving source registered for checkpoint {} (cl {})",
                        Sha256Hash.wrap(source.body().checkpointHash()),
                        source.body().checkpointChainlength());
            }
            return new ServingRegistration(true, null);
        } catch (Exception e) {
            log.warn("snapshot serving registration failed (local floor remains committed): {}",
                    e.toString());
            return new ServingRegistration(false,
                    "snapshot serving registration failed: " + e.toString());
        }
    }

    private ServingRegistrar effectiveServingRegistrar() {
        ServingRegistrar explicit = servingRegistrar;
        if (explicit != null) {
            return explicit;
        }
        SnapshotRuntimeService runtime = snapshotRuntimeService;
        if (runtime == null) {
            return null;
        }
        return runtime::onFloorIndexed;
    }

    /**
     * Production advancer: computes the local floor bundle at the finalized
     * checkpoint and commits it through {@link LocalFloorService}.
     */
    private AdvanceResult advanceWithLocalFloorService(BlockStoreInterface store,
            long finalizedEpoch, Sha256Hash checkpoint, long eraId) throws Exception {
        NetworkParameters params = networkParameters;
        if (!(store instanceof PostgreSQLFullBlockStore pg) || params == null) {
            log.debug("local floor advance skipped: requires PostgreSQLFullBlockStore and NetworkParameters");
            return null;
        }
        byte[] genesisHash = resolveGenesisHash(pg, params);
        if (genesisHash == null || genesisHash.length != 32) {
            throw new BlockStoreException("genesis hash unavailable for local floor advance");
        }
        PostgreSQLSnapshotImportStore importStore =
                new PostgreSQLSnapshotImportStore(pg, SnapshotImportStore.CORE_STORE_NAME);
        SnapfloorCoreJournal journal = new SnapfloorCoreJournal(pg, floorOffsetTracker != null
                ? floorOffsetTracker : KafkaFloorOffsetTracker.sharedResolver());
        LocalFloorService service =
                new LocalFloorService(pg, journal, List.of(importStore));
        // The finalized epoch is the canonical logical epoch of the finalized
        // checkpoint. A missed-slot boundary checkpoint sits below its logical
        // epoch's chainlength threshold, so it must be proven by a reward tip
        // that actually crosses the boundary; without one the computation
        // defers instead of writing a chainlength-derived epoch.
        SnapshotSelector.Witness witness =
                resolveMissedSlotWitness(pg, params, checkpoint, finalizedEpoch);
        LocalFloorService.ComputedAdvance advanced =
                service.computeAndAdvanceWithResult(pg, params, checkpoint, eraId, genesisHash,
                        finalizedEpoch, witness);
        return new AdvanceResult(advanced.floor(), advanced.result());
    }

    /**
     * Branch-independent witness for a missed-slot finalized checkpoint: the
     * current canonical confirmed reward tip when the checkpoint sits below
     * its logical epoch's chainlength threshold and the tip crosses it.
     * Returns {@code null} when no witness is needed (exact boundary or
     * ordinary mid-epoch checkpoint) or when the tip has not crossed the
     * boundary yet (the computation then defers).
     */
    private static SnapshotSelector.Witness resolveMissedSlotWitness(
            BlockStoreInterface store, NetworkParameters params, Sha256Hash checkpoint,
            long logicalEpoch) throws BlockStoreException {
        long slots = params.getSlotsPerEpoch();
        if (slots <= 0 || logicalEpoch < 0 || store == null || checkpoint == null) {
            return null;
        }
        long boundary;
        try {
            boundary = Math.multiplyExact(logicalEpoch, slots);
        } catch (ArithmeticException overflow) {
            return null;
        }
        long checkpointChainlength = store.getRewardChainLength(checkpoint);
        if (checkpointChainlength < 0 || checkpointChainlength >= boundary) {
            return null;
        }
        TXReward tip = store.getMaxConfirmedReward();
        if (tip == null || tip.getBlockHash() == null || tip.getChainLength() <= boundary) {
            return null;
        }
        return new SnapshotSelector.Witness(tip.getBlockHash().getBytes(),
                tip.getChainLength());
    }

    private static byte[] resolveGenesisHash(BlockStoreInterface store,
            NetworkParameters params) throws BlockStoreException {
        TXReward genesisReward = store.getRewardConfirmedAtHeight(0);
        if (genesisReward != null && genesisReward.getBlockHash() != null) {
            return genesisReward.getBlockHash().getBytes();
        }
        if (params == null) {
            return null;
        }
        return UtilGeneseBlock.createGenesis(params).getHash().getBytes();
    }
}
