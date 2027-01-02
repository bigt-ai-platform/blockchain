package net.bigtai.server.service;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.store.SnapshotImportCoordinator;

/**
 * Optional Spring entry point for the snapshot runtime coordinator.
 *
 * <p>The servercore module cannot discover module-specific
 * {@link net.bigtai.store.SnapshotImportStore} implementations or build the
 * pinned trust anchor by itself, so this service has no destructive startup
 * side effect. A module/startup service injects it, optionally calls
 * {@link #attach} with its real import coordinator, P2P binding, post-import
 * hooks and vote collector, then calls {@link #recoverAndBind()} after its
 * normal recovery path or {@link #onImportCompleted} after a verified import.
 * Every dependency is optional injectable so existing Spring contexts still
 * create the bean without a configured snapshot node; calls fail closed while
 * the store is unavailable.</p>
 */
@Service
public class SnapshotRuntimeService {

    @Autowired(required = false)
    private StoreService storeService;

    @Autowired(required = false)
    private P2PRelayService p2pRelayService;

    @Autowired(required = false)
    private CacheBlockService cacheBlockService;

    @Autowired(required = false)
    private SnapshotRuntimeSettings runtimeSettings;

    private volatile SnapshotImportCoordinator importCoordinator;
    private volatile SnapshotServingLifecycle.Binding binding;
    private volatile SnapshotPostImportHooks postImportHooks;
    private volatile SnapshotVoteCollector voteCollector;
    private volatile SnapshotRuntimeCoordinator coordinator;

    /** Explicit runtime settings injection for tests/bootstrap wiring. */
    public void setRuntimeSettings(SnapshotRuntimeSettings runtimeSettings) {
        this.runtimeSettings = runtimeSettings;
        this.coordinator = null;
    }

    /** Explicit wiring for module/startup services (all arguments optional except none). */
    public synchronized void attach(SnapshotImportCoordinator importCoordinator,
            SnapshotServingLifecycle.Binding binding, SnapshotPostImportHooks postImportHooks,
            SnapshotVoteCollector voteCollector) {
        this.importCoordinator = importCoordinator;
        this.binding = binding;
        this.postImportHooks = postImportHooks;
        this.voteCollector = voteCollector;
        this.coordinator = null;
    }

    /** The active runtime coordinator, created lazily from the injected store/relay. */
    public synchronized SnapshotRuntimeCoordinator coordinator() throws BlockStoreException {
        SnapshotRuntimeCoordinator current = coordinator;
        if (current != null) {
            return current;
        }
        if (storeService == null) {
            throw new BlockStoreException("snapshot runtime service has no StoreService");
        }
        SnapshotServingLifecycle.Binding effectiveBinding = binding;
        if (effectiveBinding == null && p2pRelayService != null) {
            effectiveBinding = SnapshotServingLifecycle.relayBinding(p2pRelayService);
        }
        SnapshotPostImportHooks hooks = postImportHooks != null
                ? postImportHooks
                : SnapshotPostImportHooks.standard(cacheBlockService, storeService::getStore);
        SnapshotRuntimeSettings settings = runtimeSettings;
        long eraId = settings != null ? settings.getEraId() : 0L;
        SnapshotRuntimeCoordinator created = new SnapshotRuntimeCoordinator(
                (SnapshotRuntimeCoordinator.StoreSource) storeService::getStore,
                effectiveBinding, hooks, importCoordinator, voteCollector, eraId);
        if (p2pRelayService != null) {
            p2pRelayService.setSnapshotReadiness(created.readiness());
        }
        coordinator = created;
        return created;
    }

    /** Production startup hook after normal recovery. */
    public SnapshotRuntimeCoordinator.RecoveryBinding recoverAndBind()
            throws BlockStoreException {
        return coordinator().recoverAndBind();
    }

    /** Re-derive readiness and serving bit from the persisted floor/journal. */
    public boolean refreshFromPersistedFloor() throws BlockStoreException {
        return coordinator().refreshFromPersistedFloor();
    }

    public boolean onFloorIndexed(SnapshotServingSource source, SnapshotVoteCollector votes)
            throws BlockStoreException {
        return coordinator().onFloorIndexed(source, votes);
    }

    public void onImportStarted() throws BlockStoreException {
        coordinator().onImportStarted();
    }

    public List<String> onImportCompleted(SnapshotSyncService.ImportOutcome outcome,
            SnapshotServingSource source, SnapshotVoteCollector votes) throws Exception {
        return coordinator().onImportCompleted(outcome, source, votes);
    }

    public void onImportFailed() throws BlockStoreException {
        coordinator().onImportFailed();
    }

    public void onFloorCleared() throws BlockStoreException {
        coordinator().onFloorCleared();
    }

    public void onFloorRebuildStarted() throws BlockStoreException {
        coordinator().onFloorRebuildStarted();
    }

    public boolean onFloorRebuildCompleted(SnapshotServingSource source,
            SnapshotVoteCollector votes) throws BlockStoreException {
        return coordinator().onFloorRebuildCompleted(source, votes);
    }
}
