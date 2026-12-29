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
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.KafkaFloorOffsetTracker;
import net.bigtai.store.LocalFloorService;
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

    public record Result(Outcome outcome, SnapshotFloor floor, String reason) {
        public boolean advanced() {
            return outcome == Outcome.ADVANCED;
        }
    }

    /** Test/module seam: performs the actual local-floor advancement. */
    @FunctionalInterface
    public interface Advancer {
        SnapshotFloor advance(BlockStoreInterface store, long finalizedEpoch,
                Sha256Hash checkpoint) throws Exception;
    }

    @Autowired(required = false)
    private SnapshotRuntimeSettings settings;

    @Autowired(required = false)
    private NetworkParameters networkParameters;

    @Autowired(required = false)
    private KafkaFloorOffsetTracker floorOffsetTracker;

    /** Explicit advancer seam (tests/modules); null uses LocalFloorService. */
    volatile Advancer advancer;

    private byte[] lastAdvancedCheckpoint;

    /** Explicit wiring seam for tests and non-Spring callers. */
    void configure(SnapshotRuntimeSettings settings, NetworkParameters networkParameters,
            KafkaFloorOffsetTracker floorOffsetTracker, Advancer advancer) {
        this.settings = settings;
        this.networkParameters = networkParameters;
        this.floorOffsetTracker = floorOffsetTracker;
        this.advancer = advancer;
        this.lastAdvancedCheckpoint = null;
    }

    public boolean isEnabled() {
        return settings != null && settings.isLocalFloorAdvanceEnabled();
    }

    /**
     * Optional epoch-boundary call. Without opt-in this is a cheap no-op.
     */
    public synchronized Result onFinalizedCheckpoint(long finalizedEpoch,
            Sha256Hash checkpoint, BlockStoreInterface store) {
        if (!isEnabled()) {
            return new Result(Outcome.DISABLED, null, "local floor advancement disabled");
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
            SnapshotFloor floor = effectiveAdvancer().advance(store, finalizedEpoch, checkpoint);
            if (floor == null) {
                return new Result(Outcome.NOT_APPLICABLE, null,
                        "local floor advancer unavailable for this store");
            }
            lastAdvancedCheckpoint = checkpointBytes.clone();
            log.info("local floor advanced at finalized epoch {} checkpoint {} (cl {})",
                    finalizedEpoch, checkpoint, floor.checkpointChainlength);
            return new Result(Outcome.ADVANCED, floor, null);
        } catch (TransientCheckException e) {
            log.info("local floor advance deferred at epoch {} checkpoint {}: {}",
                    finalizedEpoch, checkpoint, e.getMessage());
            return new Result(Outcome.DEFERRED, null, e.getMessage());
        } catch (BlockStoreException e) {
            log.warn("local floor advance refused at epoch {} checkpoint {}: {}",
                    finalizedEpoch, checkpoint, e.toString());
            return new Result(Outcome.DEFERRED, null, e.toString());
        } catch (Exception e) {
            log.warn("local floor advance failed at epoch {} checkpoint {}: {}",
                    finalizedEpoch, checkpoint, e.toString());
            return new Result(Outcome.FAILED, null, e.toString());
        }
    }

    private Advancer effectiveAdvancer() {
        Advancer configured = advancer;
        if (configured != null) {
            return configured;
        }
        return this::advanceWithLocalFloorService;
    }

    /**
     * Production advancer: computes the local floor bundle at the finalized
     * checkpoint and commits it through {@link LocalFloorService}.
     */
    private SnapshotFloor advanceWithLocalFloorService(BlockStoreInterface store,
            long finalizedEpoch, Sha256Hash checkpoint) throws Exception {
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
        return service.computeAndAdvance(pg, params, checkpoint, 0L, genesisHash);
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
