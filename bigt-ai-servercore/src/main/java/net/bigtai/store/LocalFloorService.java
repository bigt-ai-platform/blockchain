package net.bigtai.store;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.CanonicalConfirmation;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.PosTransitionService;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.state.StateCodec;

/**
 * Local (Phase 3b) floor advancement producer for {@code floorSource = 0}.
 *
 * <p>Given a finalized checkpoint {@code C} and a verified
 * {@link SnapshotComputation.Result} or {@link SnapshotFloorAssembler.Bundle}
 * (or a store/params/checkpoint request that computes one), this service:</p>
 * <ol>
 *   <li>verifies the local-floor bundle and requires {@code floorSource = 0}
 *       (ZERO snapshot identity, zero module chunk fields);</li>
 *   <li>refuses while a {@code PREPARED}/{@code COMMITTED} import journal is
 *       present, or when an {@code ACTIVE} journal does not match the current
 *       floor (A.10/B24);</li>
 *   <li>validates monotonicity against the existing {@code snapfloor/floor}
 *       and its terminator/anchor/membership index: only a strictly higher
 *       verified checkpoint advances, an identical checkpoint is idempotent,
 *       and a downgrade or same-height conflict is refused;</li>
 *   <li>reconciles any pre-existing {@code ancckpt/floor_<C>} terminator so a
 *       conflicting terminator is never overwritten;</li>
 *   <li>upserts every store's {@code snapshot_apply_state} marker to
 *       {@code (ZERO_HASH, C, C.cl)} before the core transaction;</li>
 *   <li>persists {@code floor}, {@code membership}, every compact
 *       {@code mtree_<module>} image, the durable
 *       {@code hdranchain_<anchorChainlength>} anchor (seeding the R20/B23
 *       anchor before any header deletion), the R17 {@code floor_<C>}
 *       terminator and removes the old {@code floor_<old>} terminator in one
 *       atomic core-store transaction through
 *       {@link SnapfloorCoreJournal#writeCompletion}.</li>
 * </ol>
 *
 * <p>Every missing, unreadable or inconsistent piece of required state fails
 * closed before any floor/anchor write; nothing is repaired or guessed. The
 * service never schedules itself and never changes a consensus verdict: the
 * finality/epoch-boundary caller invokes {@link #advance} explicitly.</p>
 */
public final class LocalFloorService {

    private static final Logger log = LoggerFactory.getLogger(LocalFloorService.class);

    private static final String ANCCKPT_SERVICE = SnapfloorCoreJournal.ANCCKPT_SERVICE;
    private static final String LEAK_PENDING_PREFIX = "pending_";

    private final BlockStoreInterface coreStore;
    private final SnapfloorCoreJournal journal;
    private final SnapfloorState snapfloor;
    private final List<SnapshotImportStore> importStores;

    public LocalFloorService(BlockStoreInterface coreStore, List<SnapshotImportStore> importStores) {
        this(coreStore, new SnapfloorCoreJournal(coreStore), importStores);
    }

    /**
     * @param coreStore the core store that owns {@code snapfloor} and
     *        {@code ancckpt}
     * @param journal core-store completion transaction writer
     * @param importStores every store implementing the {@code snapshot_apply_state}
     *        marker capability (core included); the local-floor advance writes
     *        each marker to {@code (ZERO_HASH, C, C.cl)} before the core commit
     */
    public LocalFloorService(BlockStoreInterface coreStore, SnapfloorCoreJournal journal,
            List<SnapshotImportStore> importStores) {
        if (coreStore == null) {
            throw new IllegalArgumentException("coreStore is required");
        }
        if (journal == null) {
            throw new IllegalArgumentException("journal is required");
        }
        if (importStores == null || importStores.isEmpty()) {
            throw new IllegalArgumentException(
                    "at least one import store is required for snapshot_apply_state markers");
        }
        List<SnapshotImportStore> copy = new ArrayList<>(importStores.size());
        for (SnapshotImportStore store : importStores) {
            if (store == null || store.storeName() == null || store.storeName().isEmpty()) {
                throw new IllegalArgumentException("import store with a name is required");
            }
            copy.add(store);
        }
        copy.sort((a, b) -> StateCodec.compareUnsigned(
                a.storeName().getBytes(StandardCharsets.UTF_8),
                b.storeName().getBytes(StandardCharsets.UTF_8)));
        for (int i = 1; i < copy.size(); i++) {
            if (copy.get(i - 1).storeName().equals(copy.get(i).storeName())) {
                throw new IllegalArgumentException(
                        "duplicate import store name " + copy.get(i).storeName());
            }
        }
        this.coreStore = coreStore;
        this.journal = journal;
        this.snapfloor = new SnapfloorState(coreStore);
        this.importStores = List.copyOf(copy);
    }

    /** The current authoritative floor record, or null when none exists. */
    public SnapshotFloor loadFloor() throws BlockStoreException {
        return snapfloor.loadFloor();
    }

    /**
     * One compute-and-advance outcome: the single {@link SnapshotComputation.Result}
     * computed for the checkpoint plus the committed {@link SnapshotFloor}. Callers
     * that need to publish a serving source build it from the same result instead
     * of recomputing the snapshot.
     */
    public record ComputedAdvance(SnapshotComputation.Result result, SnapshotFloor floor) {
        public ComputedAdvance {
            if (result == null) {
                throw new IllegalArgumentException("computed snapshot result is required");
            }
            if (floor == null) {
                throw new IllegalArgumentException("committed snapshot floor is required");
            }
        }
    }

    // ------------------------------------------------------------------
    // Explicit caller entry points
    // ------------------------------------------------------------------

    /**
     * Advances the local floor for the checkpoint carried by a verified
     * {@link SnapshotComputation.Result}.
     */
    public SnapshotFloor advance(SnapshotComputation.Result result) throws BlockStoreException {
        requireResult(result);
        return advanceBundle(result.floorBundle(), result.highestFinalizedEpoch(),
                result.finalityComplete(), null);
    }

    /** Advances the local floor, requiring the result's floor to be at {@code checkpoint}. */
    public SnapshotFloor advance(Sha256Hash checkpoint, SnapshotComputation.Result result)
            throws BlockStoreException {
        requireCheckpoint(checkpoint);
        requireResult(result);
        return advanceBundle(result.floorBundle(), result.highestFinalizedEpoch(),
                result.finalityComplete(), checkpoint.getBytes());
    }

    /** Advances the local floor to a verified local bundle. */
    public SnapshotFloor advance(SnapshotFloorAssembler.Bundle bundle)
            throws BlockStoreException {
        return advanceBundle(bundle, null, null, null);
    }

    /** Advances the local floor, requiring the bundle's floor to be at {@code checkpoint}. */
    public SnapshotFloor advance(Sha256Hash checkpoint, SnapshotFloorAssembler.Bundle bundle)
            throws BlockStoreException {
        requireCheckpoint(checkpoint);
        return advanceBundle(bundle, null, null, checkpoint.getBytes());
    }

    /**
     * Computes a local snapshot computation for {@code checkpoint} against
     * {@code rowSource} and advances the local floor to it. A missing/unreadable
     * state source defers through {@link SnapshotComputation} before any write.
     */
    public SnapshotFloor computeAndAdvance(NetworkParameters params,
            SnapshotStateRowSource rowSource, Sha256Hash checkpoint, long eraId,
            byte[] genesisHash) throws BlockStoreException {
        return computeAndAdvanceWithResult(params, rowSource, checkpoint, eraId, genesisHash)
                .floor();
    }

    /**
     * Advances the local floor using the canonical logical checkpoint epoch
     * (and the reward-ancestry {@code witness} that proves a missed-slot
     * boundary when {@code logicalCheckpointEpoch} is one above the derived
     * chainlength epoch). A witness that cannot prove the claim defers.
     */
    public SnapshotFloor computeAndAdvance(NetworkParameters params,
            SnapshotStateRowSource rowSource, Sha256Hash checkpoint, long eraId,
            byte[] genesisHash, long logicalCheckpointEpoch,
            SnapshotSelector.Witness witness) throws BlockStoreException {
        return computeAndAdvanceWithResult(params, rowSource, checkpoint, eraId, genesisHash,
                logicalCheckpointEpoch, witness).floor();
    }

    /**
     * Computes the local snapshot once and advances the local floor to it,
     * returning both the computed result and the committed floor.
     */
    public ComputedAdvance computeAndAdvanceWithResult(NetworkParameters params,
            SnapshotStateRowSource rowSource, Sha256Hash checkpoint, long eraId,
            byte[] genesisHash) throws BlockStoreException {
        return computeAndAdvanceWithResult(params, rowSource, checkpoint, eraId, genesisHash,
                -1L, null);
    }

    /**
     * Same computation with the canonical logical checkpoint epoch and the
     * reward-ancestry witness that proves a missed-slot epoch boundary.
     */
    public ComputedAdvance computeAndAdvanceWithResult(NetworkParameters params,
            SnapshotStateRowSource rowSource, Sha256Hash checkpoint, long eraId,
            byte[] genesisHash, long logicalCheckpointEpoch,
            SnapshotSelector.Witness witness) throws BlockStoreException {
        if (params == null || rowSource == null) {
            throw new IllegalArgumentException("params and rowSource are required");
        }
        requireCheckpoint(checkpoint);
        if (genesisHash == null) {
            throw new IllegalArgumentException("genesisHash is required");
        }
        requireNoQueuedFloorWorkAtCheckpoint(checkpoint, params.getSlotsPerEpoch());
        SnapshotComputation.Result result = SnapshotComputation.compute(coreStore, rowSource,
                params, checkpoint, eraId, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL,
                logicalCheckpointEpoch, witness,
                (collector, merged, coverage, chainId, eId, gen, pd, rv) -> collector.buildBody(
                        merged, coverage, chainId, eId, gen, pd, rv));
        SnapshotFloor floor = advance(checkpoint, result);
        return new ComputedAdvance(result, floor);
    }

    /**
     * Convenience for a PostgreSQL core store: computes the local snapshot at
     * {@code checkpoint} and advances the local floor to it.
     */
    public SnapshotFloor computeAndAdvance(PostgreSQLFullBlockStore store,
            NetworkParameters params, Sha256Hash checkpoint, long eraId, byte[] genesisHash)
            throws BlockStoreException {
        return computeAndAdvanceWithResult(store, params, checkpoint, eraId, genesisHash).floor();
    }

    /** PostgreSQL convenience with the canonical logical checkpoint epoch and witness. */
    public SnapshotFloor computeAndAdvance(PostgreSQLFullBlockStore store,
            NetworkParameters params, Sha256Hash checkpoint, long eraId, byte[] genesisHash,
            long logicalCheckpointEpoch, SnapshotSelector.Witness witness)
            throws BlockStoreException {
        return computeAndAdvanceWithResult(store, params, checkpoint, eraId, genesisHash,
                logicalCheckpointEpoch, witness).floor();
    }

    /**
     * PostgreSQL convenience returning the single computed result alongside the
     * committed local floor.
     */
    public ComputedAdvance computeAndAdvanceWithResult(PostgreSQLFullBlockStore store,
            NetworkParameters params, Sha256Hash checkpoint, long eraId, byte[] genesisHash)
            throws BlockStoreException {
        return computeAndAdvanceWithResult(store, params, checkpoint, eraId, genesisHash,
                -1L, null);
    }

    /**
     * PostgreSQL convenience returning the computed result alongside the
     * committed local floor, with the canonical logical checkpoint epoch and
     * the witness that proves a missed-slot epoch boundary.
     */
    public ComputedAdvance computeAndAdvanceWithResult(PostgreSQLFullBlockStore store,
            NetworkParameters params, Sha256Hash checkpoint, long eraId, byte[] genesisHash,
            long logicalCheckpointEpoch, SnapshotSelector.Witness witness)
            throws BlockStoreException {
        if (store == null) {
            throw new IllegalArgumentException("store is required");
        }
        if (store != coreStore) {
            throw new IllegalArgumentException(
                    "computeAndAdvance store must be the service's core store");
        }
        requireCheckpoint(checkpoint);
        if (params == null || genesisHash == null) {
            throw new IllegalArgumentException("params and genesisHash are required");
        }
        requireNoQueuedFloorWorkAtCheckpoint(checkpoint, params.getSlotsPerEpoch());
        SnapshotComputation.Result result = SnapshotComputation.compute(store, params, checkpoint,
                eraId, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL, logicalCheckpointEpoch,
                witness);
        SnapshotFloor floor = advance(checkpoint, result);
        return new ComputedAdvance(result, floor);
    }

    // ------------------------------------------------------------------
    // Core advance
    // ------------------------------------------------------------------

    private SnapshotFloor advanceBundle(SnapshotFloorAssembler.Bundle bundle,
            Long expectedHighestFinalizedEpoch, Boolean expectedFinalityComplete,
            byte[] expectedCheckpoint) throws BlockStoreException {
        if (bundle == null || bundle.floor() == null || bundle.membership() == null
                || bundle.membershipImages() == null || bundle.anchor() == null
                || bundle.terminator() == null || bundle.identity() == null) {
            throw new BlockStoreException("incomplete local floor bundle");
        }
        SnapshotFloor floor = bundle.floor();
        if (floor.floorSource != SnapshotFloor.FLOOR_SOURCE_LOCAL) {
            throw new BlockStoreException("local floor advance requires floorSource="
                    + SnapshotFloor.FLOOR_SOURCE_LOCAL + " (got " + floor.floorSource + ")");
        }
        if (expectedCheckpoint != null
                && !Arrays.equals(floor.checkpointHash, expectedCheckpoint)) {
            throw new BlockStoreException(
                    "floor bundle checkpoint disagrees with the requested checkpoint");
        }
        requireNoQueuedFloorWork(floor.checkpointChainlength,
                bundle.identity().slotsPerEpoch());
        Long effectiveHighestFinalizedEpoch = expectedHighestFinalizedEpoch != null
                ? expectedHighestFinalizedEpoch : bundle.expectedHighestFinalizedEpoch();
        Boolean effectiveFinalityComplete = expectedFinalityComplete != null
                ? expectedFinalityComplete : bundle.expectedFinalityComplete();
        verifyLocalBoundaryProof(bundle, floor);
        verifyBundle(bundle, effectiveHighestFinalizedEpoch, effectiveFinalityComplete);

        SnapshotFloor oldFloor = snapfloor.loadFloor();
        ImportJournal journalState = snapfloor.loadJournal();
        validateJournalForLocalAdvance(journalState, oldFloor);
        validateExistingFloorState(oldFloor);
        validateStoredFloorTerminator(bundle.terminator());
        validateMonotonic(oldFloor, floor);

        // A.10/B24: markers are written in each store's transaction before the
        // core floor transaction; a crash/failure before the core commit leaves
        // the old floor authoritative and recovery reconciles the markers back.
        writeTargetMarkers(floor, oldFloor);

        SnapshotImportCoordinator.Completion completion = new SnapshotImportCoordinator.Completion(
                floor, bundle.membership(), bundle.membershipImages(), bundle.anchor(),
                bundle.terminator(), effectiveHighestFinalizedEpoch,
                effectiveFinalityComplete, null, bundle.lookbackEvidence(),
                bundle.boundaryProof());
        journal.writeCompletion(completion);
        log.info("local floor advanced to checkpoint {} (cl {}) floorSource=0",
                hexShort(floor.checkpointHash), floor.checkpointChainlength);
        return floor;
    }

    private static void verifyBundle(SnapshotFloorAssembler.Bundle bundle,
            Long expectedHighestFinalizedEpoch, Boolean expectedFinalityComplete)
            throws BlockStoreException {
        try {
            SnapshotFloorVerifier.verify(bundle.floor(), bundle.membership(),
                    bundle.membershipImages(), bundle.anchor(), bundle.terminator(),
                    bundle.identity(), expectedHighestFinalizedEpoch, expectedFinalityComplete,
                    bundle.lookbackEvidence(), bundle.boundaryProof());
            // The terminator must also serialize canonically (R17 V|2 format).
            bundle.terminator().toBytes();
        } catch (RuntimeException e) {
            throw new BlockStoreException(
                    "local floor bundle failed verification: " + e.getMessage(), e);
        }
    }

    /**
     * Z-1 part 1: a local floor is not built or advanced while queued PoS
     * transitions or pending inactivity leaks name a block at or below its
     * checkpoint. Those rows can still write stake/bond state below a floor
     * image built first. This changes only when a floor is built; export,
     * import and block acceptance are unchanged.
     */
    private void requireNoQueuedFloorWorkAtCheckpoint(Sha256Hash checkpoint,
            long slotsPerEpoch)
            throws BlockStoreException {
        long checkpointChainlength;
        try {
            checkpointChainlength = coreStore.getRewardChainLength(checkpoint);
        } catch (Exception e) {
            throw new TransientCheckException(
                    "checkpoint chain position is unreadable while checking queued floor work", e);
        }
        if (checkpointChainlength >= 0L) {
            requireNoQueuedFloorWork(checkpointChainlength, slotsPerEpoch);
        }
    }

    private void requireNoQueuedFloorWork(long checkpointChainlength, long slotsPerEpoch) {
        if (checkpointChainlength < 0L) {
            return;
        }
        try {
            Map<String, byte[]> pending = coreStore.getPosStateByServicePrefix(
                    PosTransitionService.SERVICE, PosTransitionService.PENDING_PREFIX);
            for (Map.Entry<String, byte[]> entry : pending.entrySet()) {
                PosTransitionService.PendingTransition row =
                        PosTransitionService.decodePendingTransition(entry.getValue());
                if (row == null) {
                    continue;
                }
                long blockChainlength = row.chainlength();
                if (blockChainlength < 0L || blockChainlength <= checkpointChainlength) {
                    throw new TransientCheckException(
                            "local floor advance deferred: queued PoS transition "
                                    + entry.getKey() + " names block at "
                                    + blockChainlength + " at or below checkpoint "
                                    + checkpointChainlength);
                }
            }
            Map<String, byte[]> leaks = coreStore.getPosStateByServicePrefix(
                    CasperService.LEAK_SERVICE, LEAK_PENDING_PREFIX);
            for (Map.Entry<String, byte[]> entry : leaks.entrySet()) {
                long epoch;
                try {
                    epoch = Long.parseLong(entry.getKey()
                            .substring(LEAK_PENDING_PREFIX.length()));
                } catch (RuntimeException malformedKey) {
                    continue;
                }
                byte[] value = entry.getValue();
                if (value == null || value.length != 32) {
                    continue;
                }
                Sha256Hash boundary = Sha256Hash.wrap(value);
                long boundaryChainlength = coreStore.getRewardChainLength(boundary);
                if (boundaryChainlength < 0L) {
                    BlockEvaluation evaluation = coreStore.getBlockEvaluationsByhashs(boundary);
                    if (evaluation != null) {
                        boundaryChainlength = evaluation.getChainlength();
                    }
                }
                if (boundaryChainlength <= 0L) {
                    // AA-2: use the same fallback position as drainPendingLeaks.
                    if (slotsPerEpoch <= 0L) {
                        throw new TransientCheckException(
                                "local floor advance deferred: pending inactivity leak "
                                        + entry.getKey() + " has no resolvable position");
                    }
                    try {
                        boundaryChainlength = Math.multiplyExact(epoch + 1L, slotsPerEpoch);
                    } catch (ArithmeticException overflow) {
                        throw new TransientCheckException(
                                "local floor advance deferred: pending inactivity leak "
                                        + entry.getKey() + " position overflowed", overflow);
                    }
                }
                if (boundaryChainlength <= checkpointChainlength) {
                    throw new TransientCheckException(
                            "local floor advance deferred: pending inactivity leak "
                                    + entry.getKey() + " names block at "
                                    + boundaryChainlength + " at or below checkpoint "
                                    + checkpointChainlength);
                }
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "queued PoS/leak state is unreadable before local floor advance", e);
        }
    }

    /**
     * A local (floorSource=0) floor claiming {@code derivedEpoch + 1} must
     * prove the missed-slot logical epoch boundary against the store: no
     * operator-pinned anchor exists on this path, and a witness is only
     * accepted when its actual chain-state chainlength makes the canonical
     * {@link CasperService#witnessedEpochBoundaryHash} walk land on the floor
     * checkpoint. Refused before any marker, journal or floor write.
     */
    private void verifyLocalBoundaryProof(SnapshotFloorAssembler.Bundle bundle,
            SnapshotFloor floor) throws BlockStoreException {
        long slots = bundle.identity().slotsPerEpoch();
        if (slots <= 0) {
            throw new BlockStoreException(
                    "local floor bundle lacks a positive slotsPerEpoch");
        }
        long derivedEpoch = floor.checkpointChainlength / slots;
        if (floor.checkpointEpoch != derivedEpoch + 1L) {
            return;
        }
        SnapshotFloorVerifier.BoundaryProof proof = bundle.boundaryProof();
        if (proof == null) {
            throw new BlockStoreException("local floor missed-slot boundary proof is missing");
        }
        if (proof.pinnedToAnchor()) {
            throw new BlockStoreException("local floor missed-slot boundary proof cannot be a"
                    + " pinned-anchor proof");
        }
        SnapshotSelector.Witness witness = proof.witness();
        if (witness == null || witness.hash() == null
                || witness.hash().length != 32) {
            throw new BlockStoreException(
                    "local floor missed-slot boundary witness is malformed");
        }
        Sha256Hash witnessHash = Sha256Hash.wrap(witness.hash());
        if (Arrays.equals(witnessHash.getBytes(), floor.checkpointHash)) {
            throw new BlockStoreException("local floor missed-slot boundary witness cannot be"
                    + " the floor checkpoint itself");
        }
        long actualChainlength;
        try {
            actualChainlength = CanonicalConfirmation.rewardChainlengthOf(witnessHash, coreStore);
        } catch (TransientCheckException e) {
            throw new BlockStoreException(
                    "local floor boundary witness position is unreadable: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            throw new BlockStoreException(
                    "local floor boundary witness position is unreadable: " + e.getMessage(), e);
        }
        if (actualChainlength < 0) {
            throw new BlockStoreException("local floor boundary witness " + witnessHash
                    + " is not a reward-chain block");
        }
        SnapshotSelector.Witness canonicalWitness = new SnapshotSelector.Witness(
                witnessHash.getBytes(), actualChainlength);
        Sha256Hash canonical;
        try {
            canonical = CasperService.witnessedEpochBoundaryHash(floor.checkpointEpoch,
                    canonicalWitness, slots, coreStore);
        } catch (TransientCheckException e) {
            throw new BlockStoreException("local floor missed-slot boundary cannot be proven: "
                    + e.getMessage(), e);
        } catch (RuntimeException e) {
            throw new BlockStoreException("local floor missed-slot boundary cannot be proven: "
                    + e.getMessage(), e);
        }
        if (canonical == null || !Arrays.equals(canonical.getBytes(), floor.checkpointHash)) {
            throw new BlockStoreException("local floor checkpoint is not the canonical missed-slot"
                    + " boundary of logical epoch " + floor.checkpointEpoch
                    + " on the witness ancestry");
        }
    }

    // ------------------------------------------------------------------
    // Journal, current-floor and terminator consistency
    // ------------------------------------------------------------------

    private static void validateJournalForLocalAdvance(ImportJournal journalState,
            SnapshotFloor oldFloor) throws BlockStoreException {
        if (journalState == null) {
            return;
        }
        if (journalState.phase == ImportJournal.PHASE_PREPARED
                || journalState.phase == ImportJournal.PHASE_COMMITTED) {
            throw new BlockStoreException(
                    "local floor advance refused: snapshot import in flight (journal phase "
                            + journalState.phase + ")");
        }
        if (journalState.phase != ImportJournal.PHASE_ACTIVE) {
            throw new BlockStoreException(
                    "local floor advance refused: unknown snapfloor/journal phase "
                            + journalState.phase);
        }
        if (oldFloor == null) {
            throw new BlockStoreException(
                    "local floor advance refused: ACTIVE journal without a current floor");
        }
        if (!journalMatchesFloor(journalState, oldFloor)) {
            throw new BlockStoreException(
                    "local floor advance refused: ACTIVE journal does not match the current floor");
        }
        // A matching transient ACTIVE journal is deleted by the core
        // completion transaction (activeJournal == null clears it).
    }

    private static boolean journalMatchesFloor(ImportJournal j, SnapshotFloor f) {
        return Arrays.equals(j.snapshotId, f.snapshotId)
                && Arrays.equals(j.snapshotCommitment, f.snapshotCommitment)
                && j.checkpointChainlength == f.checkpointChainlength
                && j.checkpointSlot == f.checkpointSlot
                && j.checkpointEpoch == f.checkpointEpoch
                && Arrays.equals(j.stateRoot, f.stateRoot)
                && Arrays.equals(j.stateCoverageDigest, f.stateCoverageDigest);
    }

    /**
     * Validates that an existing floor's required companion state (durable
     * anchor, membership header + module images, and {@code floor_<C>}
     * terminator) is present, readable and consistent. Missing/corrupt state
     * refuses the advance instead of silently replacing a broken floor.
     */
    private void validateExistingFloorState(SnapshotFloor oldFloor) throws BlockStoreException {
        if (oldFloor == null) {
            return;
        }
        HeaderChainAnchor oldAnchor = snapfloor.loadHeaderChainAnchor(
                oldFloor.headerAnchorChainlength);
        if (oldAnchor == null) {
            throw new BlockStoreException("existing floor durable header-chain anchor is missing"
                    + " at chainlength " + oldFloor.headerAnchorChainlength);
        }
        if (oldAnchor.checkpointChainlength != oldFloor.checkpointChainlength
                || oldAnchor.anchorChainlength != oldFloor.headerAnchorChainlength
                || !Arrays.equals(oldAnchor.checkpointHash, oldFloor.checkpointHash)
                || !Arrays.equals(oldAnchor.headerChainDigest, oldFloor.headerChainDigest)) {
            throw new BlockStoreException(
                    "existing floor durable header-chain anchor disagrees with snapfloor/floor");
        }

        FloorMembership oldMembership = snapfloor.loadMembership();
        if (oldMembership == null) {
            throw new BlockStoreException("existing floor membership index is missing");
        }
        if (!Arrays.equals(oldMembership.floorStateRoot, oldFloor.stateRoot)
                || !Arrays.equals(oldMembership.floorCoverageDigest,
                        oldFloor.stateCoverageDigest)
                || oldMembership.floorChainlength != oldFloor.checkpointChainlength) {
            throw new BlockStoreException(
                    "existing floor membership index disagrees with snapfloor/floor");
        }
        Map<String, FloorMembershipImage> oldImages = snapfloor.loadMembershipImages();
        Set<String> expectedModules = new HashSet<>();
        for (SnapshotFloor.ModuleEntry module : oldFloor.modules) {
            expectedModules.add(module.name);
        }
        if (!oldImages.keySet().equals(expectedModules)) {
            throw new BlockStoreException(
                    "existing floor membership images disagree with the floor module set");
        }

        byte[] raw = coreStore.getPosState(ANCCKPT_SERVICE,
                FloorTerminator.floorKey(oldFloor.checkpointHash));
        if (raw == null) {
            throw new BlockStoreException("existing floor terminator is missing at "
                    + hexShort(oldFloor.checkpointHash));
        }
        FloorTerminator oldTerminator = parseTerminator(raw, "existing floor terminator");
        validateTerminatorAgreesWithFloor(oldTerminator, oldFloor);
    }

    /** If a terminator already exists at the new checkpoint, it must equal the bundle's. */
    private void validateStoredFloorTerminator(FloorTerminator expected)
            throws BlockStoreException {
        String key = expected.floorKey();
        byte[] raw = coreStore.getPosState(ANCCKPT_SERVICE, key);
        if (raw == null) {
            return;
        }
        FloorTerminator existing = parseTerminator(raw, "existing terminator " + key);
        byte[] existingBytes;
        byte[] expectedBytes;
        try {
            existingBytes = existing.toBytes();
            expectedBytes = expected.toBytes();
        } catch (RuntimeException e) {
            throw new BlockStoreException("floor terminator is not canonical: "
                    + e.getMessage(), e);
        }
        if (!Arrays.equals(existingBytes, expectedBytes)) {
            throw new BlockStoreException(
                    "existing floor terminator " + key + " disagrees with the local floor bundle");
        }
    }

    private static void validateTerminatorAgreesWithFloor(FloorTerminator terminator,
            SnapshotFloor floor) throws BlockStoreException {
        if (terminator.header == null || terminator.digest == null) {
            throw new BlockStoreException("floor terminator is missing header or digest");
        }
        FloorTerminator.Header h = terminator.header;
        if (!Arrays.equals(h.checkpointHash, floor.checkpointHash)
                || h.chainlength != floor.checkpointChainlength
                || h.slot != floor.checkpointSlot
                || h.epoch != floor.checkpointEpoch) {
            throw new BlockStoreException(
                    "existing floor terminator H| line disagrees with snapfloor/floor");
        }
        if (h.finalityComplete != ((floor.flags & SnapshotFloor.FLAG_VERIFIED) != 0)) {
            throw new BlockStoreException(
                    "existing floor terminator finality flag disagrees with snapfloor/floor");
        }
        FloorTerminator.DigestRow d = terminator.digest;
        if (!Arrays.equals(d.stateRoot, floor.stateRoot)
                || !Arrays.equals(d.snapshotId, floor.snapshotId)
                || !Arrays.equals(d.snapshotCommitment, floor.snapshotCommitment)
                || !Arrays.equals(d.coverageDigest, floor.stateCoverageDigest)) {
            throw new BlockStoreException(
                    "existing floor terminator D| line disagrees with snapfloor/floor");
        }
    }

    private static FloorTerminator parseTerminator(byte[] raw, String what)
            throws BlockStoreException {
        try {
            return FloorTerminator.fromBytes(raw);
        } catch (RuntimeException e) {
            throw new BlockStoreException("unreadable " + what + ": " + e.getMessage(), e);
        }
    }

    /**
     * A local floor only advances to a strictly higher verified checkpoint; an
     * identical floor at the same checkpoint is idempotent; a downgrade or a
     * conflicting floor at the same height is refused.
     */
    private static void validateMonotonic(SnapshotFloor oldFloor, SnapshotFloor newFloor)
            throws BlockStoreException {
        if (oldFloor == null) {
            return;
        }
        if (Arrays.equals(oldFloor.checkpointHash, newFloor.checkpointHash)) {
            if (oldFloor.checkpointChainlength != newFloor.checkpointChainlength) {
                throw new BlockStoreException(
                        "local floor advance refused: same checkpoint hash with different chainlength");
            }
            byte[] oldBytes;
            byte[] newBytes;
            try {
                oldBytes = oldFloor.encode();
                newBytes = newFloor.encode();
            } catch (RuntimeException e) {
                throw new BlockStoreException("floor record is not encodable: "
                        + e.getMessage(), e);
            }
            if (!Arrays.equals(oldBytes, newBytes)) {
                throw new BlockStoreException(
                        "local floor advance refused: conflicting floor record at checkpoint "
                                + hexShort(newFloor.checkpointHash));
            }
            return;
        }
        if (newFloor.checkpointChainlength <= oldFloor.checkpointChainlength) {
            throw new BlockStoreException("local floor advance refused: target chainlength "
                    + newFloor.checkpointChainlength + " is not strictly above current floor "
                    + oldFloor.checkpointChainlength);
        }
    }

    // ------------------------------------------------------------------
    // snapshot_apply_state markers (A.10/B24)
    // ------------------------------------------------------------------

    /**
     * Reconciles every store's {@code snapshot_apply_state} marker idempotently
     * to the current authoritative floor identity (or clears it when no floor
     * exists). Callers use this after a crash before a core floor commit to
     * reset markers that had already been written ahead of the old floor.
     */
    public void synchronizeApplyMarkers() throws BlockStoreException {
        SnapshotFloor floor = snapfloor.loadFloor();
        for (SnapshotImportStore store : importStores) {
            SnapshotImportStore.AppliedMarker marker = store.readAppliedMarker();
            if (floor == null) {
                if (marker != null) {
                    store.clearAppliedMarker();
                }
                continue;
            }
            if (marker == null || !marker.matches(floor.snapshotId, floor.checkpointHash,
                    floor.checkpointChainlength)) {
                store.writeAppliedMarker(floor.snapshotId, floor.checkpointHash,
                        floor.checkpointChainlength);
            }
        }
    }

    private void writeTargetMarkers(SnapshotFloor target, SnapshotFloor oldFloor)
            throws BlockStoreException {
        List<SnapshotImportStore> written = new ArrayList<>();
        try {
            for (SnapshotImportStore store : importStores) {
                store.writeAppliedMarker(SnapshotRecords.ZERO_HASH, target.checkpointHash,
                        target.checkpointChainlength);
                written.add(store);
            }
        } catch (BlockStoreException e) {
            restoreMarkers(written, oldFloor, e);
            throw e;
        } catch (RuntimeException e) {
            BlockStoreException failure = new BlockStoreException(
                    "local floor apply marker update failed: " + e.getMessage(), e);
            restoreMarkers(written, oldFloor, failure);
            throw failure;
        }
    }

    private static void restoreMarkers(List<SnapshotImportStore> written, SnapshotFloor oldFloor,
            Throwable primary) {
        for (SnapshotImportStore store : written) {
            try {
                if (oldFloor == null) {
                    store.clearAppliedMarker();
                } else {
                    store.writeAppliedMarker(oldFloor.snapshotId, oldFloor.checkpointHash,
                            oldFloor.checkpointChainlength);
                }
            } catch (Exception restoreFailure) {
                primary.addSuppressed(restoreFailure);
            }
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static void requireResult(SnapshotComputation.Result result)
            throws BlockStoreException {
        if (result == null) {
            throw new IllegalArgumentException("computed snapshot result is required");
        }
        if (result.floorBundle() == null) {
            throw new BlockStoreException("computed snapshot result has no floor bundle");
        }
    }

    private static void requireCheckpoint(Sha256Hash checkpoint) {
        if (checkpoint == null) {
            throw new IllegalArgumentException("checkpoint is required");
        }
    }

    private static String hexShort(byte[] bytes) {
        if (bytes == null || bytes.length < 8) {
            return "?";
        }
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < 8; i++) {
            sb.append(String.format("%02x", bytes[i] & 0xFF));
        }
        return sb.toString();
    }
}
