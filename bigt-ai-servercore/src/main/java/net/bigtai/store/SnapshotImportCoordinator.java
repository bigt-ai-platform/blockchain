package net.bigtai.store;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.exception.BlockStoreException;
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
    }

    /** Resolves the verified completion bundle for a COMMITTED import on restart. */
    @FunctionalInterface
    public interface CompletionResolver {
        Completion resolve(ImportJournal committedJournal) throws BlockStoreException;
    }

    /** The atomic completion transaction's payload (A.10 step 5). */
    public record Completion(SnapshotFloor floor, FloorMembership membership,
            Map<String, FloorMembershipImage> membershipImages, HeaderChainAnchor headerChainAnchor,
            FloorTerminator floorTerminator, Long expectedHighestFinalizedEpoch,
            Boolean expectedFinalityComplete, ImportJournal activeJournal) {
        public Completion {
            membershipImages = membershipImages == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(membershipImages));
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
            Map<String, List<StagedRow>> stagedRowsByStore) {
        public ImportRequest {
            membershipImages = membershipImages == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(membershipImages));
            stagedRowsByStore = stagedRowsByStore == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(stagedRowsByStore));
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
        if (coreJournal == null) {
            throw new IllegalArgumentException("coreJournal is required");
        }
        if (stores == null || stores.isEmpty()) {
            throw new IllegalArgumentException("at least one import store is required");
        }
        if (slotsPerEpoch <= 0) {
            throw new IllegalArgumentException("slotsPerEpoch must be positive");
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
    }

    /** The chain slots-per-epoch this coordinator verifies floor bundles with. */
    public long slotsPerEpoch() {
        return slotsPerEpoch;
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
        importSnapshot(request, slotsPerEpoch);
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
        validateRequest(request);
        SnapshotFloor floor = request.floor();
        validateCompletionBundle(new Completion(floor, request.membership(),
                request.membershipImages(), request.headerChainAnchor(),
                request.floorTerminator(), request.expectedHighestFinalizedEpoch(),
                request.expectedFinalityComplete(), null), expectedSlotsPerEpoch);
        // Recovery on this coordinator (crash between PREPARED/COMMITTED and
        // completion) must validate the same chain parameters the import was
        // accepted under, even when the coordinator was built with defaults.
        this.slotsPerEpoch = expectedSlotsPerEpoch;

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
                    request.expectedFinalityComplete(), activeJournal);
            pendingCompletion = completion;

            coreJournal.saveJournal(prepared);
            coreJournal.saveJournal(committedJournal);
            committed = true;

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
        return recover(null);
    }

    /**
     * Recovery with an explicit completion bundle for the {@code COMMITTED}
     * branch (useful on restart, where the verified snapshot body is supplied
     * by the snapshot service).
     */
    public RecoveryResult recover(Completion explicitCompletion) throws BlockStoreException {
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
                reconcileMarkers();
                return new RecoveryResult(RecoveryAction.DISCARDED_PREPARED_IMPORT,
                        journal.snapshotId.clone());
            }
            case ImportJournal.PHASE_COMMITTED: {
                Completion completion = explicitCompletion != null
                        ? explicitCompletion
                        : resolveCompletion(journal);
                validateCompletionMatchesJournal(completion, journal);
                validateCompletionBundle(completion, slotsPerEpoch);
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
        for (SnapshotImportStore store : stores) {
            try {
                store.discardStaging(snapshotId);
            } catch (Exception e) {
                primary.addSuppressed(e);
            }
        }
        try {
            ImportJournal journal = coreJournal.loadJournal();
            if (journal != null && journal.phase == ImportJournal.PHASE_PREPARED) {
                coreJournal.clearJournal();
            }
        } catch (Exception e) {
            primary.addSuppressed(e);
        }
        pendingCompletion = null;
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

    private static void validateCompletionBundle(Completion completion, long slotsPerEpoch)
            throws BlockStoreException {
        if (completion == null || completion.floor() == null
                || completion.membership() == null || completion.membershipImages() == null
                || completion.headerChainAnchor() == null
                || completion.floorTerminator() == null) {
            throw new BlockStoreException("incomplete snapshot completion bundle");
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
        try {
            SnapshotFloorVerifier.verify(floor, completion.membership(),
                    completion.membershipImages(), completion.headerChainAnchor(),
                    completion.floorTerminator(),
                    new SnapshotFloorVerifier.ChainIdentity((int) floor.schemaVersion,
                            (int) floor.ruleVersion, floor.parametersDigest, floor.chainId,
                            floor.eraId, floor.genesisHash, slotsPerEpoch),
                    completion.expectedHighestFinalizedEpoch(),
                    completion.expectedFinalityComplete());
        } catch (RuntimeException e) {
            throw new BlockStoreException("invalid snapshot floor completion bundle: "
                    + e.getMessage(), e);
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
