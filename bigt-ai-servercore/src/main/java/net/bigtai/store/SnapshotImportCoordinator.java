package net.bigtai.store;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.ImportJournal.StoreEntry;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateTree;

/**
 * Cross-store snapshot import coordinator implementing the R24/A.10
 * two-phase staging protocol.
 *
 * <p>The coordinator stages rows in every {@link SnapshotImportStore} in
 * deterministic store-name order, writes the {@code PREPARED} journal with the
 * per-store staged counts/hashes, advances the journal to {@code COMMITTED}
 * (the single commit point), swaps each store in name order while verifying
 * its local applied marker, and finally runs the atomic core-store completion
 * transaction (floor, membership, compact mtree images, durable header-chain
 * anchor, floor terminator seed, journal clear or transient {@code ACTIVE}
 * marker). A failure before {@code COMMITTED} discards staging with the live
 * store untouched; a crash from {@code COMMITTED} onward rolls forward
 * idempotently through {@link #recover()}.</p>
 *
 * <p>{@link #recover()} implements the A.10 crash matrix: no journal clears a
 * matching transient {@code ACTIVE} marker, discards all orphan staging and
 * reconciles markers to the current floor; {@code PREPARED} discards staging
 * and clears the journal; {@code COMMITTED} discards other snapshot ids,
 * completes the swaps and the completion transaction; post-completion clears
 * the transient marker and staging. Reads/duty use
 * {@link #refusesReadsWhileJournalPreparedOrCommitted()} to stay refused while
 * an import is in flight.</p>
 */
public final class SnapshotImportCoordinator {

    private static final Logger log = LoggerFactory.getLogger(SnapshotImportCoordinator.class);

    /** Core-store journal/floor persistence seam (SnapfloorState in production). */
    public interface CoreJournal {
        ImportJournal loadJournal() throws BlockStoreException;

        void saveJournal(ImportJournal journal) throws BlockStoreException;

        void clearJournal() throws BlockStoreException;

        SnapshotFloor loadFloor() throws BlockStoreException;

        /** One atomic core-store transaction writing the completion bundle. */
        void writeCompletion(Completion completion) throws BlockStoreException;

        /**
         * Persists the verified completion bundle for {@code COMMITTED}
         * restart recovery. The default is a no-op for minimal test journals;
         * production uses {@link SnapfloorCoreJournal}.
         */
        default void savePendingCompletion(Completion completion) throws BlockStoreException {
        }

        /** Loads the persisted verified completion bundle, or null. */
        default Completion loadPendingCompletion() throws BlockStoreException {
            return null;
        }

        /** Clears any persisted verified completion bundle (idempotent). */
        default void clearPendingCompletion() throws BlockStoreException {
        }
    }

    /** Resolves the verified completion bundle for a COMMITTED import on restart. */
    @FunctionalInterface
    public interface CompletionResolver {
        Completion resolve(ImportJournal committedJournal) throws BlockStoreException;
    }

    /**
     * The atomic completion transaction's payload (A.10 step 5).
     *
     * <p>{@code lookbackEvidence} carries the decoded authenticated
     * {@code lookback:finality}, {@code lookback:floorterm} and checkpoint-epoch
     * {@code lookback:ckpt} entries the floor verifier binds to the membership
     * images. It is required for every completion that verifies a bundle; the
     * 8-argument constructor exists only for completion writes that are already
     * covered by verified evidence elsewhere (e.g. Kafka offset markers).</p>
     */
    public record Completion(SnapshotFloor floor, FloorMembership membership,
            Map<String, FloorMembershipImage> membershipImages, HeaderChainAnchor headerChainAnchor,
            FloorTerminator floorTerminator, Long expectedHighestFinalizedEpoch,
            Boolean expectedFinalityComplete, ImportJournal activeJournal,
            SnapshotFloorVerifier.LookbackEvidence lookbackEvidence,
            SnapshotFloorVerifier.BoundaryProof boundaryProof) {
        public Completion {
            membershipImages = membershipImages == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(membershipImages));
        }

        /** Completion without a boundary proof (pinned-anchor proof applies on import). */
        public Completion(SnapshotFloor floor, FloorMembership membership,
                Map<String, FloorMembershipImage> membershipImages,
                HeaderChainAnchor headerChainAnchor, FloorTerminator floorTerminator,
                Long expectedHighestFinalizedEpoch, Boolean expectedFinalityComplete,
                ImportJournal activeJournal, SnapshotFloorVerifier.LookbackEvidence lookbackEvidence) {
            this(floor, membership, membershipImages, headerChainAnchor, floorTerminator,
                    expectedHighestFinalizedEpoch, expectedFinalityComplete, activeJournal,
                    lookbackEvidence, null);
        }

        /** Completion without lookback evidence (cannot pass bundle verification). */
        public Completion(SnapshotFloor floor, FloorMembership membership,
                Map<String, FloorMembershipImage> membershipImages,
                HeaderChainAnchor headerChainAnchor, FloorTerminator floorTerminator,
                Long expectedHighestFinalizedEpoch, Boolean expectedFinalityComplete,
                ImportJournal activeJournal) {
            this(floor, membership, membershipImages, headerChainAnchor, floorTerminator,
                    expectedHighestFinalizedEpoch, expectedFinalityComplete, activeJournal, null,
                    null);
        }
    }

    /**
     * Trusted local chain expectation for a snapshot import or recovery: the
     * chain identity/schema/rule/parameters the node expects plus the
     * operator-pinned anchor checkpoint the snapshot must equal. A floor
     * verified only against an identity copied from itself proves nothing;
     * callers must supply this expectation explicitly and snapshot
     * import/recovery fail closed without one.
     */
    public record ChainExpectation(int schemaVersion, int ruleVersion,
            byte[] parametersDigest, String chainId, long eraId, byte[] genesisHash,
            long slotsPerEpoch, byte[] pinnedCheckpointHash, long pinnedCheckpointChainlength,
            long pinnedCheckpointSlot, long pinnedCheckpointEpoch) {
        public ChainExpectation {
            if (parametersDigest == null || parametersDigest.length != 32) {
                throw new IllegalArgumentException("parametersDigest must be 32 bytes");
            }
            if (genesisHash == null || genesisHash.length != 32) {
                throw new IllegalArgumentException("genesisHash must be 32 bytes");
            }
            if (chainId == null || chainId.isEmpty()) {
                throw new IllegalArgumentException("chainId is required");
            }
            if (eraId < 0) {
                throw new IllegalArgumentException("eraId must be >= 0");
            }
            if (slotsPerEpoch <= 0) {
                throw new IllegalArgumentException("slotsPerEpoch must be positive");
            }
            if (pinnedCheckpointHash == null || pinnedCheckpointHash.length != 32) {
                throw new IllegalArgumentException("pinnedCheckpointHash must be 32 bytes");
            }
            if (pinnedCheckpointChainlength < 0 || pinnedCheckpointSlot < 0
                    || pinnedCheckpointEpoch < 0) {
                throw new IllegalArgumentException(
                        "pinned checkpoint chainlength/slot/epoch must be >= 0");
            }
            parametersDigest = parametersDigest.clone();
            genesisHash = genesisHash.clone();
            pinnedCheckpointHash = pinnedCheckpointHash.clone();
        }

        /** Verifier identity view (identity only, no pinned anchor). */
        public SnapshotFloorVerifier.ChainIdentity identity() {
            return new SnapshotFloorVerifier.ChainIdentity(schemaVersion, ruleVersion,
                    parametersDigest, chainId, eraId, genesisHash, slotsPerEpoch);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ChainExpectation that)) {
                return false;
            }
            return schemaVersion == that.schemaVersion
                    && ruleVersion == that.ruleVersion
                    && eraId == that.eraId
                    && slotsPerEpoch == that.slotsPerEpoch
                    && pinnedCheckpointChainlength == that.pinnedCheckpointChainlength
                    && pinnedCheckpointSlot == that.pinnedCheckpointSlot
                    && pinnedCheckpointEpoch == that.pinnedCheckpointEpoch
                    && chainId.equals(that.chainId)
                    && Arrays.equals(parametersDigest, that.parametersDigest)
                    && Arrays.equals(genesisHash, that.genesisHash)
                    && Arrays.equals(pinnedCheckpointHash, that.pinnedCheckpointHash);
        }

        @Override
        public int hashCode() {
            int result = java.util.Objects.hash(schemaVersion, ruleVersion, chainId, eraId,
                    slotsPerEpoch, pinnedCheckpointChainlength, pinnedCheckpointSlot,
                    pinnedCheckpointEpoch);
            result = 31 * result + Arrays.hashCode(parametersDigest);
            result = 31 * result + Arrays.hashCode(genesisHash);
            result = 31 * result + Arrays.hashCode(pinnedCheckpointHash);
            return result;
        }
    }

    /**
     * One complete verified import attempt: the snapshot identity, the floor
     * completion bundle and the staged rows per store name.
     */
    public record ImportRequest(byte[] snapshotId, byte[] snapshotCommitment,
            long checkpointChainlength, long checkpointSlot, long checkpointEpoch,
            byte[] stateRoot, byte[] stateCoverageDigest, SnapshotFloor floor,
            FloorMembership membership, Map<String, FloorMembershipImage> membershipImages,
            HeaderChainAnchor headerChainAnchor, FloorTerminator floorTerminator,
            long expectedHighestFinalizedEpoch, boolean expectedFinalityComplete,
            Map<String, List<StagedRow>> stagedRowsByStore,
            SnapshotFloorVerifier.LookbackEvidence lookbackEvidence,
            ChainExpectation expectation,
            SnapshotFloorVerifier.BoundaryProof boundaryProof) {
        public ImportRequest {
            membershipImages = membershipImages == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(membershipImages));
            stagedRowsByStore = stagedRowsByStore == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(stagedRowsByStore));
        }

        /** Request without an explicit missed-slot boundary proof. */
        public ImportRequest(byte[] snapshotId, byte[] snapshotCommitment,
                long checkpointChainlength, long checkpointSlot, long checkpointEpoch,
                byte[] stateRoot, byte[] stateCoverageDigest, SnapshotFloor floor,
                FloorMembership membership, Map<String, FloorMembershipImage> membershipImages,
                HeaderChainAnchor headerChainAnchor, FloorTerminator floorTerminator,
                long expectedHighestFinalizedEpoch, boolean expectedFinalityComplete,
                Map<String, List<StagedRow>> stagedRowsByStore,
                SnapshotFloorVerifier.LookbackEvidence lookbackEvidence,
                ChainExpectation expectation) {
            this(snapshotId, snapshotCommitment, checkpointChainlength, checkpointSlot,
                    checkpointEpoch, stateRoot, stateCoverageDigest, floor, membership,
                    membershipImages, headerChainAnchor, floorTerminator,
                    expectedHighestFinalizedEpoch, expectedFinalityComplete, stagedRowsByStore,
                    lookbackEvidence, expectation, null);
        }

        /** Request without an explicit chain expectation (must come from coordinator). */
        public ImportRequest(byte[] snapshotId, byte[] snapshotCommitment,
                long checkpointChainlength, long checkpointSlot, long checkpointEpoch,
                byte[] stateRoot, byte[] stateCoverageDigest, SnapshotFloor floor,
                FloorMembership membership, Map<String, FloorMembershipImage> membershipImages,
                HeaderChainAnchor headerChainAnchor, FloorTerminator floorTerminator,
                long expectedHighestFinalizedEpoch, boolean expectedFinalityComplete,
                Map<String, List<StagedRow>> stagedRowsByStore,
                SnapshotFloorVerifier.LookbackEvidence lookbackEvidence) {
            this(snapshotId, snapshotCommitment, checkpointChainlength, checkpointSlot,
                    checkpointEpoch, stateRoot, stateCoverageDigest, floor, membership,
                    membershipImages, headerChainAnchor, floorTerminator,
                    expectedHighestFinalizedEpoch, expectedFinalityComplete, stagedRowsByStore,
                    lookbackEvidence, null, null);
        }

        /** Request without lookback evidence (fails bundle verification). */
        public ImportRequest(byte[] snapshotId, byte[] snapshotCommitment,
                long checkpointChainlength, long checkpointSlot, long checkpointEpoch,
                byte[] stateRoot, byte[] stateCoverageDigest, SnapshotFloor floor,
                FloorMembership membership, Map<String, FloorMembershipImage> membershipImages,
                HeaderChainAnchor headerChainAnchor, FloorTerminator floorTerminator,
                long expectedHighestFinalizedEpoch, boolean expectedFinalityComplete,
                Map<String, List<StagedRow>> stagedRowsByStore) {
            this(snapshotId, snapshotCommitment, checkpointChainlength, checkpointSlot,
                    checkpointEpoch, stateRoot, stateCoverageDigest, floor, membership,
                    membershipImages, headerChainAnchor, floorTerminator,
                    expectedHighestFinalizedEpoch, expectedFinalityComplete, stagedRowsByStore,
                    null, null, null);
        }
    }

    /** Crash-matrix recovery outcomes. */
    public enum RecoveryAction {
        NO_JOURNAL_CLEANUP,
        CLEARED_ACTIVE_JOURNAL,
        DISCARDED_PREPARED_IMPORT,
        ROLLED_FORWARD_COMMITTED_IMPORT
    }

    public record RecoveryResult(RecoveryAction action, byte[] snapshotId) {
    }

    private final CoreJournal coreJournal;
    private final List<SnapshotImportStore> stores;
    private final boolean writeActiveCompletionMarker;
    private final CompletionResolver completionResolver;
    private volatile long slotsPerEpoch;
    private volatile ChainExpectation expectation;
    private volatile Completion pendingCompletion;

    public SnapshotImportCoordinator(BlockStoreInterface coreStore,
            List<SnapshotImportStore> stores) {
        this(coreStore, stores, false, SnapshotConstants.SLOTS_PER_EPOCH);
    }

    public SnapshotImportCoordinator(BlockStoreInterface coreStore,
            List<SnapshotImportStore> stores, boolean writeActiveCompletionMarker) {
        this(coreStore, stores, writeActiveCompletionMarker, SnapshotConstants.SLOTS_PER_EPOCH);
    }

    public SnapshotImportCoordinator(BlockStoreInterface coreStore,
            List<SnapshotImportStore> stores, boolean writeActiveCompletionMarker,
            long slotsPerEpoch) {
        this(new SnapfloorCoreJournal(coreStore), stores, writeActiveCompletionMarker, null,
                slotsPerEpoch);
    }

    public SnapshotImportCoordinator(CoreJournal coreJournal, List<SnapshotImportStore> stores) {
        this(coreJournal, stores, false, null, SnapshotConstants.SLOTS_PER_EPOCH);
    }

    public SnapshotImportCoordinator(CoreJournal coreJournal, List<SnapshotImportStore> stores,
            boolean writeActiveCompletionMarker) {
        this(coreJournal, stores, writeActiveCompletionMarker, null,
                SnapshotConstants.SLOTS_PER_EPOCH);
    }

    public SnapshotImportCoordinator(CoreJournal coreJournal, List<SnapshotImportStore> stores,
            boolean writeActiveCompletionMarker, long slotsPerEpoch) {
        this(coreJournal, stores, writeActiveCompletionMarker, null, slotsPerEpoch);
    }

    public SnapshotImportCoordinator(CoreJournal coreJournal, List<SnapshotImportStore> stores,
            boolean writeActiveCompletionMarker, CompletionResolver completionResolver) {
        this(coreJournal, stores, writeActiveCompletionMarker, completionResolver,
                SnapshotConstants.SLOTS_PER_EPOCH);
    }

    public SnapshotImportCoordinator(CoreJournal coreJournal, List<SnapshotImportStore> stores,
            boolean writeActiveCompletionMarker, CompletionResolver completionResolver,
            long slotsPerEpoch) {
        this(coreJournal, stores, writeActiveCompletionMarker, completionResolver, slotsPerEpoch,
                null);
    }

    public SnapshotImportCoordinator(CoreJournal coreJournal, List<SnapshotImportStore> stores,
            boolean writeActiveCompletionMarker, CompletionResolver completionResolver,
            long slotsPerEpoch, ChainExpectation expectation) {
        if (coreJournal == null) {
            throw new IllegalArgumentException("coreJournal is required");
        }
        if (stores == null || stores.isEmpty()) {
            throw new IllegalArgumentException("at least one import store is required");
        }
        if (slotsPerEpoch <= 0) {
            throw new IllegalArgumentException("slotsPerEpoch must be positive");
        }
        if (expectation != null && expectation.slotsPerEpoch() != slotsPerEpoch) {
            throw new IllegalArgumentException(
                    "chain expectation slotsPerEpoch disagrees with the coordinator");
        }
        List<SnapshotImportStore> copy = new ArrayList<>(stores);
        copy.sort((a, b) -> compareUtf8(requireStore(a).storeName(), requireStore(b).storeName()));
        for (int i = 1; i < copy.size(); i++) {
            if (copy.get(i - 1).storeName().equals(copy.get(i).storeName())) {
                throw new IllegalArgumentException("duplicate import store name "
                        + copy.get(i).storeName());
            }
        }
        this.coreJournal = coreJournal;
        this.stores = List.copyOf(copy);
        this.writeActiveCompletionMarker = writeActiveCompletionMarker;
        this.completionResolver = completionResolver;
        this.slotsPerEpoch = slotsPerEpoch;
        this.expectation = expectation;
    }

    /** The chain slots-per-epoch this coordinator verifies floor bundles with. */
    public long slotsPerEpoch() {
        return slotsPerEpoch;
    }

    /** The configured trusted chain expectation, or null when none is configured. */
    public ChainExpectation chainExpectation() {
        return expectation;
    }

    /** Stores in deterministic name order (immutable). */
    public List<SnapshotImportStore> stores() {
        return stores;
    }

    /**
     * True when duty/reads must be refused: a {@code PREPARED} or
     * {@code COMMITTED} journal is durable, or a corrupt/unreadable journal is
     * present. A matching transient {@code ACTIVE} journal is a completion
     * marker and is cleared by recovery before serving (a mismatch defers).
     */
    public boolean refusesReadsWhileJournalPreparedOrCommitted() throws BlockStoreException {
        ImportJournal journal = coreJournal.loadJournal();
        if (journal == null) {
            return false;
        }
        if (journal.phase == ImportJournal.PHASE_PREPARED
                || journal.phase == ImportJournal.PHASE_COMMITTED) {
            return true;
        }
        if (journal.phase == ImportJournal.PHASE_ACTIVE) {
            validateActiveMatchesFloor(journal, coreJournal.loadFloor());
            return false;
        }
        throw new BlockStoreException("unknown snapfloor/journal phase " + journal.phase);
    }

    // ------------------------------------------------------------------
    // Forward import
    // ------------------------------------------------------------------

    /**
     * Executes the two-phase import. On an exception before the
     * {@code COMMITTED} journal is durable, discards this attempt's staging and
     * leaves live stores untouched. After {@code COMMITTED} a failure leaves
     * the journal in place for {@link #recover()} (reads stay refused).
     */
    public void importSnapshot(ImportRequest request) throws BlockStoreException {
        ChainExpectation resolved = resolveImportExpectation(request, null);
        importSnapshotInternal(request, resolved);
    }

    /**
     * Two-phase import verified with an explicit expected chain
     * {@code slotsPerEpoch}. Callers that own the chain parameters pass them
     * here so a sync configured for a 32-slot chain is never checked against
     * the protocol baseline.
     */
    public void importSnapshot(ImportRequest request, long expectedSlotsPerEpoch)
            throws BlockStoreException {
        if (expectedSlotsPerEpoch <= 0) {
            throw new BlockStoreException("expected slotsPerEpoch must be positive");
        }
        ChainExpectation resolved = resolveImportExpectation(request, expectedSlotsPerEpoch);
        importSnapshotInternal(request, resolved);
    }

    private ChainExpectation resolveImportExpectation(ImportRequest request, Long expectedSlots)
            throws BlockStoreException {
        if (request == null) {
            throw new BlockStoreException("import request is required");
        }
        ChainExpectation configured = expectation;
        ChainExpectation requested = request.expectation();
        if (configured != null && requested != null && !configured.equals(requested)) {
            throw new BlockStoreException(
                    "import chain expectation disagrees with the coordinator expectation");
        }
        ChainExpectation resolved = requested != null ? requested : configured;
        if (resolved == null) {
            throw new BlockStoreException(
                    "trusted chain expectation is required for snapshot import");
        }
        if (expectedSlots != null && resolved.slotsPerEpoch() != expectedSlots.longValue()) {
            throw new BlockStoreException("import chain expectation slotsPerEpoch "
                    + resolved.slotsPerEpoch() + " disagrees with requested slotsPerEpoch "
                    + expectedSlots);
        }
        return resolved;
    }

    private void importSnapshotInternal(ImportRequest request, ChainExpectation chainExpectation)
            throws BlockStoreException {
        validateRequest(request);
        SnapshotFloor floor = request.floor();
        validateCompletionBundle(new Completion(floor, request.membership(),
                request.membershipImages(), request.headerChainAnchor(),
                request.floorTerminator(), request.expectedHighestFinalizedEpoch(),
                request.expectedFinalityComplete(), null, request.lookbackEvidence(),
                request.boundaryProof()),
                chainExpectation);
        // R24/A.10: the staged rows must be exactly the state the authenticated
        // floor membership images commit to (no missing, extra, unknown-domain
        // or value-tampered row), and no unowned store key may be supplied.
        validateStagedStoreNames(request);
        validateStagedRowsMatchMembership(request);

        // R17/R24: the authoritative floor may only be replaced by a strictly
        // higher verified floor (or an identical idempotent floor). Enforce
        // this before staging or journal mutation so a refused import leaves
        // the existing floor, terminator, anchor and staging untouched.
        SnapfloorCoreJournal.validateFloorMonotonic(coreJournal.loadFloor(), floor);

        ImportJournal existing = coreJournal.loadJournal();
        if (existing != null) {
            if (existing.phase == ImportJournal.PHASE_PREPARED
                    || existing.phase == ImportJournal.PHASE_COMMITTED) {
                throw new BlockStoreException("snapshot import already in progress (journal phase "
                        + existing.phase + ")");
            }
            if (existing.phase == ImportJournal.PHASE_ACTIVE) {
                validateActiveMatchesFloor(existing, coreJournal.loadFloor());
                coreJournal.clearJournal();
            } else {
                throw new BlockStoreException("unknown snapfloor/journal phase " + existing.phase);
            }
        }

        byte[] snapshotId = request.snapshotId().clone();
        boolean committed = false;
        try {
            for (SnapshotImportStore store : stores) {
                List<StagedRow> rows = request.stagedRowsByStore()
                        .getOrDefault(store.storeName(), List.of());
                validateRows(snapshotId, rows);
                store.stage(snapshotId, rows);
            }

            List<StoreEntry> entries = new ArrayList<>(stores.size());
            for (SnapshotImportStore store : stores) {
                List<StagedRow> staged = store.readStaged(snapshotId);
                List<StagedRow> requested = request.stagedRowsByStore()
                        .getOrDefault(store.storeName(), List.of());
                // The durable staging must be exactly what this request asked to
                // stage: a store that dropped, reordered or rewrote rows would
                // otherwise commit a journal entry describing different data
                // than the membership images.
                if (staged.size() != requested.size()
                        || !Arrays.equals(SnapshotRecords.stagedHash(staged),
                                SnapshotRecords.stagedHash(requested))) {
                    throw new BlockStoreException("store " + store.storeName()
                            + " staged rows do not match the import request");
                }
                entries.add(new StoreEntry(store.storeName(), staged.size(),
                        SnapshotRecords.stagedHash(staged)));
            }
            ImportJournal prepared = journal(ImportJournal.PHASE_PREPARED, request, entries);
            ImportJournal committedJournal = journal(ImportJournal.PHASE_COMMITTED, request,
                    entries);
            ImportJournal activeJournal = writeActiveCompletionMarker
                    ? journal(ImportJournal.PHASE_ACTIVE, request, entries)
                    : null;
            Completion completion = new Completion(floor, request.membership(),
                    request.membershipImages(), request.headerChainAnchor(),
                    request.floorTerminator(), request.expectedHighestFinalizedEpoch(),
                    request.expectedFinalityComplete(), activeJournal,
                    request.lookbackEvidence(), request.boundaryProof());
            pendingCompletion = completion;

            // Persist the verified bundle before the COMMITTED journal so a
            // process restart can roll the import forward. A failure before
            // COMMITTED discards this record in cleanupPreCommitted.
            coreJournal.savePendingCompletion(completion);
            coreJournal.saveJournal(prepared);
            coreJournal.saveJournal(committedJournal);
            committed = true;
            // Recovery on this coordinator (crash between PREPARED/COMMITTED and
            // completion) must validate the same chain parameters and pinned
            // anchor the import was accepted under, even when the coordinator was
            // built with defaults. Only adopt the expectation once every
            // precondition and the COMMITTED journal are durable, so a refused
            // import never poisons the coordinator's trust expectation.
            this.slotsPerEpoch = chainExpectation.slotsPerEpoch();
            this.expectation = chainExpectation;

            rollForwardSwaps(committedJournal, floor.checkpointHash);
            verifyAllMarkers(committedJournal, floor.checkpointHash);
            coreJournal.writeCompletion(completion);
            pendingCompletion = null;

            if (!writeActiveCompletionMarker) {
                bestEffortPostCompletionCleanup();
            }
        } catch (BlockStoreException e) {
            if (!committed) {
                cleanupPreCommitted(snapshotId, e);
            }
            throw e;
        } catch (RuntimeException e) {
            if (!committed) {
                cleanupPreCommitted(snapshotId, e);
            }
            throw e;
        }
    }

    // ------------------------------------------------------------------
    // Recovery (A.10 crash matrix)
    // ------------------------------------------------------------------

    /** Recovery entry point using the configured resolver/pending completion. */
    public RecoveryResult recover() throws BlockStoreException {
        return recoverInternal(null, expectation);
    }

    /**
     * Recovery with an explicit completion bundle for the {@code COMMITTED}
     * branch (useful on restart, where the verified snapshot body is supplied
     * by the snapshot service).
     */
    public RecoveryResult recover(Completion explicitCompletion) throws BlockStoreException {
        return recoverInternal(explicitCompletion, expectation);
    }

    /** Recovery with an explicit trusted chain expectation. */
    public RecoveryResult recoverWithExpectation(ChainExpectation expectation)
            throws BlockStoreException {
        return recoverInternal(null, expectation);
    }

    /**
     * Recovery with an explicit completion bundle and explicit trusted chain
     * expectation for the {@code COMMITTED} branch.
     */
    public RecoveryResult recover(Completion explicitCompletion, ChainExpectation expectation)
            throws BlockStoreException {
        return recoverInternal(explicitCompletion, expectation);
    }

    private RecoveryResult recoverInternal(Completion explicitCompletion,
            ChainExpectation chainExpectation) throws BlockStoreException {
        ImportJournal journal = coreJournal.loadJournal();
        if (journal == null) {
            cleanupNoJournal();
            return new RecoveryResult(RecoveryAction.NO_JOURNAL_CLEANUP, null);
        }
        switch (journal.phase) {
            case ImportJournal.PHASE_ACTIVE: {
                validateActiveMatchesFloor(journal, coreJournal.loadFloor());
                coreJournal.clearJournal();
                cleanupNoJournal();
                return new RecoveryResult(RecoveryAction.CLEARED_ACTIVE_JOURNAL,
                        journal.snapshotId.clone());
            }
            case ImportJournal.PHASE_PREPARED: {
                discardAllStaging();
                coreJournal.clearJournal();
                coreJournal.clearPendingCompletion();
                reconcileMarkers();
                return new RecoveryResult(RecoveryAction.DISCARDED_PREPARED_IMPORT,
                        journal.snapshotId.clone());
            }
            case ImportJournal.PHASE_COMMITTED: {
                if (chainExpectation == null) {
                    throw new BlockStoreException("trusted chain expectation is required to "
                            + "recover a COMMITTED snapshot import");
                }
                Completion completion = explicitCompletion != null
                        ? explicitCompletion
                        : resolveCompletion(journal);
                validateCompletionMatchesJournal(completion, journal);
                validateCompletionBundle(completion, chainExpectation);
                // R17/R24: floor monotonicity is validated BEFORE any staging
                // discard, store swap or marker write. A refused roll-forward
                // must leave every live store, marker, journal and the existing
                // floor exactly as they were.
                SnapfloorCoreJournal.validateFloorMonotonic(coreJournal.loadFloor(),
                        completion.floor());
                Map<String, List<StagedRow>> stagedByStore =
                        verifyStagedRowsMatchJournal(journal);
                // R24/A.10: the COMMITTED journal and durable staging are both
                // untrusted until they are bound to the authenticated floor
                // membership images. Jointly stale/tampered staging that only
                // agrees with the journal must not be applied.
                validateStagedRowsMatchMembership(stagedByStore,
                        completion.membershipImages());
                for (SnapshotImportStore store : stores) {
                    store.discardOrphanStaging(journal.snapshotId);
                }
                byte[] checkpointHash = completion.floor().checkpointHash;
                rollForwardSwaps(journal, checkpointHash);
                verifyAllMarkers(journal, checkpointHash);
                coreJournal.writeCompletion(completion);
                pendingCompletion = null;
                finishAfterCompletion();
                return new RecoveryResult(RecoveryAction.ROLLED_FORWARD_COMMITTED_IMPORT,
                        journal.snapshotId.clone());
            }
            default:
                throw new BlockStoreException("unknown snapfloor/journal phase " + journal.phase);
        }
    }

    private Completion resolveCompletion(ImportJournal journal) throws BlockStoreException {
        Completion resolved = null;
        if (completionResolver != null) {
            resolved = completionResolver.resolve(journal);
        }
        if (resolved == null && pendingCompletion != null
                && completionMatchesJournal(pendingCompletion, journal)) {
            resolved = pendingCompletion;
        }
        if (resolved == null) {
            throw new BlockStoreException("cannot roll forward COMMITTED snapshot import "
                    + hex(journal.snapshotId) + ": verified completion bundle unavailable");
        }
        return resolved;
    }

    private void finishAfterCompletion() throws BlockStoreException {
        ImportJournal journal = coreJournal.loadJournal();
        if (journal != null) {
            if (journal.phase == ImportJournal.PHASE_ACTIVE) {
                validateActiveMatchesFloor(journal, coreJournal.loadFloor());
                coreJournal.clearJournal();
            } else {
                throw new BlockStoreException("completion transaction left journal phase "
                        + journal.phase);
            }
        }
        cleanupNoJournal();
    }

    private void cleanupNoJournal() throws BlockStoreException {
        SnapshotFloor floor = coreJournal.loadFloor();
        coreJournal.clearPendingCompletion();
        discardAllStaging();
        reconcileMarkers(floor);
    }

    private void discardAllStaging() throws BlockStoreException {
        for (SnapshotImportStore store : stores) {
            store.discardOrphanStaging(null);
        }
    }

    private void reconcileMarkers() throws BlockStoreException {
        reconcileMarkers(coreJournal.loadFloor());
    }

    private void reconcileMarkers(SnapshotFloor floor) throws BlockStoreException {
        for (SnapshotImportStore store : stores) {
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

    private void bestEffortPostCompletionCleanup() {
        try {
            discardAllStaging();
            reconcileMarkers();
        } catch (Exception e) {
            // The completion transaction is durable; leftover staging rows are
            // orphan and the next no-journal recovery deletes them.
            log.warn("post-completion snapshot staging cleanup deferred: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Shared protocol steps
    // ------------------------------------------------------------------

    private void rollForwardSwaps(ImportJournal journal, byte[] checkpointHash)
            throws BlockStoreException {
        for (SnapshotImportStore store : stores) {
            SnapshotImportStore.AppliedMarker marker = store.readAppliedMarker();
            if (marker != null && marker.matches(journal.snapshotId, checkpointHash,
                    journal.checkpointChainlength)) {
                continue;
            }
            store.swapStaged(journal.snapshotId, checkpointHash, journal.checkpointChainlength);
            marker = store.readAppliedMarker();
            if (marker == null || !marker.matches(journal.snapshotId, checkpointHash,
                    journal.checkpointChainlength)) {
                throw new BlockStoreException("store " + store.storeName()
                        + " did not record the applied snapshot marker for "
                        + hex(journal.snapshotId));
            }
        }
    }

    private void verifyAllMarkers(ImportJournal journal, byte[] checkpointHash)
            throws BlockStoreException {
        for (SnapshotImportStore store : stores) {
            SnapshotImportStore.AppliedMarker marker = store.readAppliedMarker();
            if (marker == null || !marker.matches(journal.snapshotId, checkpointHash,
                    journal.checkpointChainlength)) {
                throw new BlockStoreException("store " + store.storeName()
                        + " applied marker does not match the COMMITTED import "
                        + hex(journal.snapshotId));
            }
        }
    }

    private void cleanupPreCommitted(byte[] snapshotId, Throwable primary) {
        boolean committedJournal = false;
        boolean journalUnknown = false;
        try {
            ImportJournal journal = coreJournal.loadJournal();
            if (journal == null) {
                // No journal: staging is orphan and the live store is untouched.
            } else if (journal.phase == ImportJournal.PHASE_PREPARED) {
                coreJournal.clearJournal();
            } else if (journal.phase == ImportJournal.PHASE_COMMITTED) {
                // The failed journal write actually became COMMITTED (an
                // ambiguous failure). Recovery must still be able to roll the
                // import forward, so neither the staging nor this coordinator's
                // verified completion may be discarded.
                committedJournal = true;
            } else {
                journalUnknown = true;
            }
        } catch (Exception e) {
            primary.addSuppressed(e);
            journalUnknown = true;
        }
        if (!committedJournal && !journalUnknown) {
            try {
                coreJournal.clearPendingCompletion();
            } catch (Exception e) {
                primary.addSuppressed(e);
            }
            for (SnapshotImportStore store : stores) {
                try {
                    store.discardStaging(snapshotId);
                } catch (Exception e) {
                    primary.addSuppressed(e);
                }
            }
            pendingCompletion = null;
        }
    }

    private ImportJournal journal(int phase, ImportRequest request, List<StoreEntry> entries) {
        return new ImportJournal(phase, request.snapshotId(), request.snapshotCommitment(),
                request.checkpointChainlength(), request.checkpointSlot(),
                request.checkpointEpoch(), request.stateRoot(), request.stateCoverageDigest(),
                entries);
    }

    // ------------------------------------------------------------------
    // Validation
    // ------------------------------------------------------------------

    private static void validateRequest(ImportRequest request) throws BlockStoreException {
        if (request == null) {
            throw new BlockStoreException("import request is required");
        }
        requireHash32(request.snapshotId(), "snapshotId");
        requireHash32(request.snapshotCommitment(), "snapshotCommitment");
        requireHash32(request.stateRoot(), "stateRoot");
        requireHash32(request.stateCoverageDigest(), "stateCoverageDigest");
        if (request.floor() == null || request.membership() == null
                || request.headerChainAnchor() == null || request.floorTerminator() == null) {
            throw new BlockStoreException("incomplete snapshot floor completion bundle");
        }
        SnapshotFloor floor = request.floor();
        if (!Arrays.equals(floor.snapshotId, request.snapshotId())
                || !Arrays.equals(floor.snapshotCommitment, request.snapshotCommitment())
                || floor.checkpointChainlength != request.checkpointChainlength()
                || floor.checkpointSlot != request.checkpointSlot()
                || floor.checkpointEpoch != request.checkpointEpoch()
                || !Arrays.equals(floor.stateRoot, request.stateRoot())
                || !Arrays.equals(floor.stateCoverageDigest, request.stateCoverageDigest())) {
            throw new BlockStoreException("import request identity disagrees with SnapshotFloor");
        }
        if (floor.floorSource != SnapshotFloor.FLOOR_SOURCE_SNAPSHOT) {
            throw new BlockStoreException("snapshot import requires floorSource=1");
        }
    }

    private static void validateCompletionBundle(Completion completion,
            ChainExpectation expectation) throws BlockStoreException {
        if (completion == null || completion.floor() == null
                || completion.membership() == null || completion.membershipImages() == null
                || completion.headerChainAnchor() == null
                || completion.floorTerminator() == null) {
            throw new BlockStoreException("incomplete snapshot completion bundle");
        }
        if (expectation == null) {
            throw new BlockStoreException(
                    "trusted chain expectation is required for snapshot floor verification");
        }
        if (completion.expectedHighestFinalizedEpoch() == null
                || completion.expectedFinalityComplete() == null) {
            throw new BlockStoreException(
                    "completion bundle lacks verified lookback:finality expectations");
        }
        SnapshotFloor floor = completion.floor();
        if (floor.floorSource != SnapshotFloor.FLOOR_SOURCE_SNAPSHOT) {
            throw new BlockStoreException("snapshot import completion requires floorSource=1");
        }
        validateFloorMatchesExpectation(floor, expectation);
        try {
            SnapshotFloorVerifier.verify(floor, completion.membership(),
                    completion.membershipImages(), completion.headerChainAnchor(),
                    completion.floorTerminator(),
                    expectation.identity(),
                    completion.expectedHighestFinalizedEpoch(),
                    completion.expectedFinalityComplete(), completion.lookbackEvidence(),
                    completion.boundaryProof() != null
                            ? completion.boundaryProof()
                            : SnapshotFloorVerifier.BoundaryProof.pinnedAnchor());
        } catch (RuntimeException e) {
            throw new BlockStoreException("invalid snapshot floor completion bundle: "
                    + e.getMessage(), e);
        }
    }

    /**
     * Binds the floor identity and its checkpoint to the trusted local
     * expectation/pinned anchor before the verifier runs, so a floor can never
     * be verified against an identity copied from itself.
     */
    private static void validateFloorMatchesExpectation(SnapshotFloor floor,
            ChainExpectation expectation) throws BlockStoreException {
        if (floor.schemaVersion != expectation.schemaVersion()
                || floor.ruleVersion != expectation.ruleVersion()
                || !Arrays.equals(floor.parametersDigest, expectation.parametersDigest())
                || !expectation.chainId().equals(floor.chainId)
                || floor.eraId != expectation.eraId()
                || !Arrays.equals(floor.genesisHash, expectation.genesisHash())) {
            throw new BlockStoreException(
                    "snapshot floor chain identity/schema/rule/parameters disagrees with the "
                            + "trusted local expectation");
        }
        if (!Arrays.equals(floor.checkpointHash, expectation.pinnedCheckpointHash())
                || floor.checkpointChainlength != expectation.pinnedCheckpointChainlength()
                || floor.checkpointSlot != expectation.pinnedCheckpointSlot()
                || floor.checkpointEpoch != expectation.pinnedCheckpointEpoch()) {
            throw new BlockStoreException(
                    "snapshot floor checkpoint disagrees with the pinned trust anchor");
        }
    }

    private static void validateCompletionMatchesJournal(Completion completion,
            ImportJournal journal) throws BlockStoreException {
        if (completion == null || completion.floor() == null) {
            throw new BlockStoreException("completion bundle is required");
        }
        if (!completionMatchesJournal(completion, journal)) {
            throw new BlockStoreException("completion floor does not match COMMITTED journal "
                    + hex(journal.snapshotId));
        }
    }

    private static boolean completionMatchesJournal(Completion completion, ImportJournal journal) {
        if (completion == null || completion.floor() == null) {
            return false;
        }
        SnapshotFloor floor = completion.floor();
        return Arrays.equals(floor.snapshotId, journal.snapshotId)
                && Arrays.equals(floor.snapshotCommitment, journal.snapshotCommitment)
                && floor.checkpointChainlength == journal.checkpointChainlength
                && floor.checkpointSlot == journal.checkpointSlot
                && floor.checkpointEpoch == journal.checkpointEpoch
                && Arrays.equals(floor.stateRoot, journal.stateRoot)
                && Arrays.equals(floor.stateCoverageDigest, journal.stateCoverageDigest);
    }

    private static void validateActiveMatchesFloor(ImportJournal active, SnapshotFloor floor)
            throws BlockStoreException {
        if (active == null || active.phase != ImportJournal.PHASE_ACTIVE) {
            throw new BlockStoreException("not an ACTIVE journal");
        }
        if (floor == null) {
            throw new BlockStoreException("snapfloor/journal ACTIVE marker has no floor");
        }
        if (!Arrays.equals(active.snapshotId, floor.snapshotId)
                || !Arrays.equals(active.snapshotCommitment, floor.snapshotCommitment)
                || active.checkpointChainlength != floor.checkpointChainlength
                || active.checkpointSlot != floor.checkpointSlot
                || active.checkpointEpoch != floor.checkpointEpoch
                || !Arrays.equals(active.stateRoot, floor.stateRoot)
                || !Arrays.equals(active.stateCoverageDigest, floor.stateCoverageDigest)) {
            throw new BlockStoreException("snapfloor/journal ACTIVE marker does not match floor");
        }
    }

    private static void validateRows(byte[] snapshotId, List<StagedRow> rows)
            throws BlockStoreException {
        if (rows == null) {
            throw new BlockStoreException("staged rows are required");
        }
        Map<String, byte[]> seen = new HashMap<>();
        for (StagedRow row : rows) {
            if (row == null) {
                throw new BlockStoreException("null staged row");
            }
            if (row.domain == null || row.domain.isEmpty()
                    || row.domain.getBytes(StandardCharsets.UTF_8).length > 64) {
                throw new BlockStoreException("invalid staged domain " + row.domain);
            }
            if (row.leafKey == null || row.leafValue == null) {
                throw new BlockStoreException("missing staged key/value for " + row.domain);
            }
            byte[] computed = SnapshotRecords.stageRowHash(row.domain, row.leafKey,
                    row.leafValue);
            if (row.rowHash == null || !Arrays.equals(computed, row.rowHash)) {
                throw new BlockStoreException("staged row_hash mismatch for " + row.domain);
            }
            String identity = row.domain + "\0" + hex(row.leafKey);
            byte[] previous = seen.put(identity, row.leafValue);
            if (previous != null && !Arrays.equals(previous, row.leafValue)) {
                throw new BlockStoreException("conflicting staged row for " + row.domain
                        + "/" + hex(row.leafKey));
            }
        }
        if (snapshotId == null || snapshotId.length != 32) {
            throw new BlockStoreException("snapshotId must be 32 bytes");
        }
    }

    /** Coverage domain -> owning module, for one staged-row-to-image check. */
    private static final Map<String, String> DOMAIN_MODULE = domainModuleMap();

    private static Map<String, String> domainModuleMap() {
        Map<String, String> out = new HashMap<>();
        for (CoverageEntry entry : CoverageEntries.allEntries()) {
            String previous = out.put(entry.domainTag(), entry.module());
            if (previous != null && !previous.equals(entry.module())) {
                throw new IllegalStateException("ambiguous snapshot coverage domain "
                        + entry.domainTag() + ": " + previous + " and " + entry.module());
            }
        }
        return Map.copyOf(out);
    }

    /** Rejects staged rows for a store key this coordinator does not own. */
    private void validateStagedStoreNames(ImportRequest request) throws BlockStoreException {
        Set<String> names = new HashSet<>();
        for (SnapshotImportStore store : stores) {
            names.add(store.storeName());
        }
        for (String key : request.stagedRowsByStore().keySet()) {
            if (!names.contains(key)) {
                throw new BlockStoreException("import request supplies staged rows for an "
                        + "unknown store " + key);
            }
        }
    }

    /**
     * R24/A.10: the union of the staged rows must be exactly the membership
     * images the floor's {@code stateRoot} commits to. Every row is mapped from
     * its coverage domain to the owning module, and its
     * {@code (keyMaterial, valueHash)} must match one image leaf exactly; every
     * image leaf must be staged once. Anything else (unknown domain, tampered
     * value, missing row, extra row, duplicate row) is refused before staging.
     */
    private static void validateStagedRowsMatchMembership(ImportRequest request)
            throws BlockStoreException {
        validateStagedRowsMatchMembership(request.stagedRowsByStore(),
                request.membershipImages());
    }

    private static void validateStagedRowsMatchMembership(
            Map<String, List<StagedRow>> stagedRowsByStore,
            Map<String, FloorMembershipImage> membershipImages) throws BlockStoreException {
        Map<String, Map<String, byte[]>> imageLeaves = new HashMap<>();
        long totalImageLeaves = 0L;
        for (Map.Entry<String, FloorMembershipImage> e : membershipImages.entrySet()) {
            FloorMembershipImage image = e.getValue();
            if (image == null || image.leaves == null) {
                throw new BlockStoreException("missing floor membership image for module "
                        + e.getKey());
            }
            Map<String, byte[]> leaves = new HashMap<>();
            for (FloorMembershipImage.ImageLeaf leaf : image.leaves) {
                if (leaf == null || leaf.keyMaterial == null || leaf.valueHash == null) {
                    throw new BlockStoreException("malformed floor membership leaf for module "
                            + e.getKey());
                }
                if (leaves.put(hex(leaf.keyMaterial), leaf.valueHash) != null) {
                    throw new BlockStoreException("duplicate floor membership leaf in module "
                            + e.getKey());
                }
            }
            imageLeaves.put(e.getKey(), leaves);
            totalImageLeaves += leaves.size();
        }
        Set<String> matched = new HashSet<>();
        for (Map.Entry<String, List<StagedRow>> e : stagedRowsByStore.entrySet()) {
            if (e.getValue() == null) {
                throw new BlockStoreException("missing staged row list for store " + e.getKey());
            }
            for (StagedRow row : e.getValue()) {
                if (row == null) {
                    throw new BlockStoreException("null staged row in store " + e.getKey());
                }
                String module = DOMAIN_MODULE.get(row.domain);
                if (module == null) {
                    throw new BlockStoreException("staged row domain " + row.domain
                            + " is not a snapshot coverage domain");
                }
                Map<String, byte[]> leaves = imageLeaves.get(module);
                if (leaves == null) {
                    throw new BlockStoreException("staged row domain " + row.domain
                            + " belongs to module " + module
                            + " which has no floor membership image");
                }
                byte[] keyMaterial = StateTree.keyMaterial(row.domain, row.leafKey);
                String keyHex = hex(keyMaterial);
                byte[] expectedValueHash = leaves.get(keyHex);
                if (expectedValueHash == null) {
                    throw new BlockStoreException("staged row " + row.domain + "/"
                            + hex(row.leafKey) + " is not in the floor membership image for "
                            + "module " + module);
                }
                if (!Arrays.equals(expectedValueHash, StateTree.valueHash(row.leafValue))) {
                    throw new BlockStoreException("staged row " + row.domain + "/"
                            + hex(row.leafKey) + " value does not match the floor membership "
                            + "image for module " + module);
                }
                if (!matched.add(module + "\u0000" + keyHex)) {
                    throw new BlockStoreException("duplicate staged row " + row.domain + "/"
                            + hex(row.leafKey) + " for module " + module);
                }
            }
        }
        if (matched.size() != totalImageLeaves) {
            throw new BlockStoreException("staged rows cover " + matched.size()
                    + " floor membership leaves but the images require " + totalImageLeaves);
        }
    }

    /**
     * R24/A.10 crash matrix: before any store swap in a {@code COMMITTED}
     * roll-forward, every store's durable staging rows must re-hash to the
     * {@code stagedRowCount}/{@code stagedHash} recorded in the committed
     * journal, and the journal may only name this coordinator's stores.
     *
     * @return the verified durable staged rows by store name
     */
    private Map<String, List<StagedRow>> verifyStagedRowsMatchJournal(ImportJournal journal)
            throws BlockStoreException {
        Map<String, StoreEntry> entries = new HashMap<>();
        for (StoreEntry entry : journal.stores) {
            if (entry == null) {
                throw new BlockStoreException("COMMITTED journal has a null store entry");
            }
            if (entries.put(entry.storeName, entry) != null) {
                throw new BlockStoreException("COMMITTED journal has duplicate store entry "
                        + entry.storeName);
            }
        }
        Set<String> names = new HashSet<>();
        Map<String, List<StagedRow>> stagedByStore = new LinkedHashMap<>();
        for (SnapshotImportStore store : stores) {
            names.add(store.storeName());
            StoreEntry entry = entries.get(store.storeName());
            if (entry == null) {
                throw new BlockStoreException("COMMITTED journal has no staged entry for store "
                        + store.storeName());
            }
            List<StagedRow> staged = store.readStaged(journal.snapshotId);
            if (staged == null || staged.size() != entry.stagedRowCount
                    || !Arrays.equals(SnapshotRecords.stagedHash(staged), entry.stagedHash)) {
                throw new BlockStoreException("staged rows for store " + store.storeName()
                        + " do not match the COMMITTED journal entry");
            }
            validateRows(journal.snapshotId, staged);
            stagedByStore.put(store.storeName(), staged);
        }
        for (String name : entries.keySet()) {
            if (!names.contains(name)) {
                throw new BlockStoreException("COMMITTED journal names an unknown store "
                        + name);
            }
        }
        return stagedByStore;
    }

    private static byte[] requireHash32(byte[] value, String field) throws BlockStoreException {
        if (value == null || value.length != 32) {
            throw new BlockStoreException(field + " must be 32 bytes");
        }
        return value;
    }

    private static SnapshotImportStore requireStore(SnapshotImportStore store) {
        if (store == null) {
            throw new IllegalArgumentException("null import store");
        }
        if (store.storeName() == null || store.storeName().isEmpty()) {
            throw new IllegalArgumentException("import store name is required");
        }
        return store;
    }

    private static int compareUtf8(String a, String b) {
        return StateCodec.compareUnsigned(a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private static String hex(byte[] bytes) {
        if (bytes == null) {
            return "-";
        }
        char[] out = new char[bytes.length * 2];
        char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }
}
