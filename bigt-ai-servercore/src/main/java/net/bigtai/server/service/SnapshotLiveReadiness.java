package net.bigtai.server.service;

import java.util.concurrent.atomic.AtomicInteger;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.store.SnapshotImportCoordinator;

/**
 * Live readiness gate for snapshot serving, snapshot reads and snapshot-vote
 * signing (Phase 3c, R24/A.10, §5.1 step 4).
 *
 * <p>A node refuses all of these while a durable {@code PREPARED} or
 * {@code COMMITTED} import journal exists, while the journal cannot be read
 * (fail closed), or while the verified floor is being rebuilt. The gate is
 * chain-agnostic: it only probes the
 * {@link SnapshotImportCoordinator#refusesReadsWhileJournalPreparedOrCommitted()}
 * seam and a local rebuild counter, so it can be wired into serving, read and
 * signing paths without touching consensus rules.</p>
 */
public final class SnapshotLiveReadiness {

    /** Snapshot operation guarded by the readiness rules. */
    public enum Operation {
        SERVING,
        READS,
        SIGNING
    }

    /** Import-journal probe seam (the coordinator in production). */
    @FunctionalInterface
    public interface JournalProbe {
        boolean journalPreparedOrCommitted() throws BlockStoreException;
    }

    /** Deterministic refusal when a guarded operation is not ready. */
    public static final class NotReadyException extends Exception {
        private static final long serialVersionUID = 1L;
        private final Operation operation;

        public NotReadyException(Operation operation, String reason) {
            super("snapshot " + operation.name().toLowerCase() + " refused: " + reason);
            this.operation = operation;
        }

        public Operation operation() {
            return operation;
        }
    }

    private final JournalProbe journalProbe;
    private final AtomicInteger rebuildDepth = new AtomicInteger();

    /** Builds a gate that only tracks floor rebuilds (no journal probe). */
    public SnapshotLiveReadiness() {
        this(null);
    }

    public SnapshotLiveReadiness(JournalProbe journalProbe) {
        this.journalProbe = journalProbe;
    }

    /** Gate backed by the coordinator's durable journal probe. */
    public static SnapshotLiveReadiness fromCoordinator(SnapshotImportCoordinator coordinator) {
        if (coordinator == null) {
            throw new IllegalArgumentException("coordinator is required");
        }
        return new SnapshotLiveReadiness(
                coordinator::refusesReadsWhileJournalPreparedOrCommitted);
    }

    /** Marks the floor as rebuilding; nested calls must be balanced. */
    public void beginRebuild() {
        rebuildDepth.incrementAndGet();
    }

    /** Marks one floor rebuild as complete. */
    public void endRebuild() {
        rebuildDepth.updateAndGet(depth -> depth > 0 ? depth - 1 : 0);
    }

    public boolean isRebuilding() {
        return rebuildDepth.get() > 0;
    }

    /**
     * Returns the deterministic refusal reason for {@code operation}, or
     * {@code null} when the operation is allowed.
     */
    public String notReadyReason(Operation operation) {
        if (operation == null) {
            throw new IllegalArgumentException("operation is required");
        }
        if (rebuildDepth.get() > 0) {
            return "snapshot floor is rebuilding";
        }
        if (journalProbe == null) {
            return null;
        }
        try {
            if (journalProbe.journalPreparedOrCommitted()) {
                return "snapshot import journal is PREPARED or COMMITTED";
            }
        } catch (BlockStoreException | RuntimeException e) {
            return "snapshot import journal unreadable: " + e.getMessage();
        }
        return null;
    }

    public boolean isReady(Operation operation) {
        return notReadyReason(operation) == null;
    }

    /** Throws a deterministic {@link NotReadyException} when not ready. */
    public void requireReady(Operation operation) throws NotReadyException {
        String reason = notReadyReason(operation);
        if (reason != null) {
            throw new NotReadyException(operation, reason);
        }
    }
}
