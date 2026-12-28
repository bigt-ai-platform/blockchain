package net.bigtai.server.service;

import java.util.List;

/**
 * Lifecycle holder that binds a verified {@link SnapshotServingSource} (and
 * its vote collector) into the P2P serving path and the
 * {@code NODE_SNAPSHOT} service bit, and withdraws it whenever serving must
 * stop (Phase 3c, R26/A.11, §5.1).
 *
 * <p>The owner calls the explicit hooks:</p>
 * <ul>
 *   <li>{@link #onVerifiedFloorCommitted} when a verified snapshot/floor is
 *       indexed locally: bind the source, re-advertise the bit when ready;</li>
 *   <li>{@link #onImportStarted} on the start of a snapshot import: clear the
 *       source and withdraw the bit;</li>
 *   <li>{@link #onImportCompleted} after the import (and its node-local
 *       post-import hooks) completes: reset node-local caches, then bind a new
 *       verified source if supplied and re-advertise only when ready;</li>
 *   <li>{@link #onFloorRebuildStarted} / {@link #onFloorRebuildCompleted}
 *       around a floor rebuild;</li>
 *   <li>{@link #onNoSnapshot} / {@link #clear} when no snapshot is
 *       servable.</li>
 * </ul>
 *
 * <p>All state changes are synchronized and delegated through the
 * {@link Binding} interface, so the lifecycle is testable with fakes and no
 * live {@code P2PNode}.</p>
 */
public final class SnapshotServingLifecycle {

    /** P2P serving binding (the P2P relay in production, a fake in tests). */
    public interface Binding {
        void installSnapshotSource(SnapshotServingSource source,
                SnapshotVoteCollector voteCollector);

        void setSnapshotServing(boolean serving);

        boolean snapshotServing();
    }

    private final Binding binding;
    private final SnapshotLiveReadiness readiness;
    private final SnapshotPostImportHooks postImportHooks;
    private SnapshotServingSource source;
    private SnapshotVoteCollector voteCollector;
    private boolean advertised;

    public SnapshotServingLifecycle(Binding binding) {
        this(binding, null, null);
    }

    public SnapshotServingLifecycle(Binding binding, SnapshotLiveReadiness readiness,
            SnapshotPostImportHooks postImportHooks) {
        if (binding == null) {
            throw new IllegalArgumentException("binding is required");
        }
        this.binding = binding;
        this.readiness = readiness;
        this.postImportHooks = postImportHooks;
    }

    /** Binding backed by the production P2P relay (install + NODE_SNAPSHOT bit). */
    public static Binding relayBinding(P2PRelayService relay) {
        if (relay == null) {
            throw new IllegalArgumentException("relay is required");
        }
        return new Binding() {
            @Override
            public void installSnapshotSource(SnapshotServingSource source,
                    SnapshotVoteCollector voteCollector) {
                relay.installSnapshotSource(source, voteCollector);
            }

            @Override
            public void setSnapshotServing(boolean serving) {
                relay.setSnapshotServing(serving);
            }

            @Override
            public boolean snapshotServing() {
                return relay.isSnapshotServing();
            }
        };
    }

    /**
     * Binds a verified snapshot/floor that has just been indexed locally.
     * The source is installed and the bit is advertised only while
     * {@link SnapshotLiveReadiness} allows serving.
     *
     * @return whether the {@code NODE_SNAPSHOT} bit is now advertised
     */
    public synchronized boolean onVerifiedFloorCommitted(SnapshotServingSource source,
            SnapshotVoteCollector votes) {
        if (source == null) {
            clear();
            return false;
        }
        installLocked(source, votes);
        return refreshAdvertisementLocked();
    }

    /** Alias for {@link #onVerifiedFloorCommitted} used on a floor commit. */
    public synchronized boolean onFloorCommitted(SnapshotServingSource source,
            SnapshotVoteCollector votes) {
        return onVerifiedFloorCommitted(source, votes);
    }

    /** Clears the servable snapshot and withdraws the bit before an import. */
    public synchronized void onImportStarted() {
        clearLocked();
    }

    /** Clears the servable snapshot and withdraws the bit (rebuild entry). */
    public synchronized void onFloorRebuildStarted() {
        if (readiness != null) {
            readiness.beginRebuild();
        }
        clearLocked();
    }

    /**
     * Completes a floor rebuild and optionally binds a freshly verified
     * source. The bit is re-advertised only when readiness allows it.
     */
    public synchronized boolean onFloorRebuildCompleted(SnapshotServingSource source,
            SnapshotVoteCollector votes) {
        if (readiness != null) {
            readiness.endRebuild();
        }
        if (source != null) {
            installLocked(source, votes);
        } else {
            clearLocked();
            return false;
        }
        return refreshAdvertisementLocked();
    }

    /**
     * Completes a snapshot import: any previous source is cleared first, the
     * registered node-local post-import hooks run, then a verified source (if
     * supplied) is bound and the bit re-advertised when ready.
     *
     * @return names of the post-import hooks that ran
     */
    public synchronized List<String> onImportCompleted(
            SnapshotSyncService.ImportOutcome outcome, SnapshotServingSource source,
            SnapshotVoteCollector votes) throws Exception {
        clearLocked();
        List<String> executed = postImportHooks == null ? List.of()
                : postImportHooks.run(outcome);
        if (source != null) {
            installLocked(source, votes);
        }
        refreshAdvertisementLocked();
        return executed;
    }

    /** Convenience overload for callers without the import outcome payload. */
    public synchronized List<String> onImportCompleted(SnapshotServingSource source,
            SnapshotVoteCollector votes) throws Exception {
        return onImportCompleted(null, source, votes);
    }

    /** No verified snapshot is available: clear the source and withdraw the bit. */
    public synchronized void onNoSnapshot() {
        clear();
    }

    /** Clears the servable snapshot and withdraws the {@code NODE_SNAPSHOT} bit. */
    public synchronized void clear() {
        clearLocked();
    }

    /**
     * Re-evaluates readiness and (re-)advertises the {@code NODE_SNAPSHOT} bit.
     * Useful after the readiness gate changes asynchronously (for example the
     * import journal was cleared by recovery).
     */
    public synchronized boolean reAdvertise() {
        return refreshAdvertisementLocked();
    }

    public synchronized SnapshotServingSource source() {
        return source;
    }

    public synchronized SnapshotVoteCollector voteCollector() {
        return voteCollector;
    }

    public synchronized boolean isAdvertised() {
        return advertised;
    }

    /** The live P2P bit reported by the binding. */
    public boolean snapshotServing() {
        return binding.snapshotServing();
    }

    private void installLocked(SnapshotServingSource source, SnapshotVoteCollector votes) {
        this.source = source;
        this.voteCollector = votes;
        binding.installSnapshotSource(source, votes);
    }

    private void clearLockedFields() {
        this.source = null;
        this.voteCollector = null;
    }

    private void clearLocked() {
        clearLockedFields();
        binding.installSnapshotSource(null, null);
        advertised = false;
        binding.setSnapshotServing(false);
    }

    private boolean refreshAdvertisementLocked() {
        boolean desired = source != null && (readiness == null
                || readiness.isReady(SnapshotLiveReadiness.Operation.SERVING));
        advertised = desired;
        binding.setSnapshotServing(desired);
        return desired;
    }
}
