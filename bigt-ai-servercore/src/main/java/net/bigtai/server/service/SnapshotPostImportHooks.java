package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Ordered post-import hooks run after a verified snapshot import completes
 * (Phase 3c, §5.1 step 4 "reset all Node-local caches to a clean state").
 *
 * <p>The import transaction itself is chain-agnostic; the node-local caches
 * and derived indexes that must not survive an import are cleared through this
 * seam. Hooks run in registration order and a failure propagates to the
 * caller, which keeps the snapshot source cleared / serving refused until the
 * node-local reset succeeds.</p>
 */
public final class SnapshotPostImportHooks {

    /** One post-import action; receives the verified import outcome. */
    @FunctionalInterface
    public interface Hook {
        void onImportCompleted(SnapshotSyncService.ImportOutcome outcome) throws Exception;
    }

    public record RegisteredHook(String name, Hook hook) {
        public RegisteredHook {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("hook name is required");
            }
            if (hook == null) {
                throw new IllegalArgumentException("hook is required");
            }
        }
    }

    private final List<RegisteredHook> hooks = new CopyOnWriteArrayList<>();

    public SnapshotPostImportHooks add(String name, Hook hook) {
        hooks.add(new RegisteredHook(name, hook));
        return this;
    }

    /** Registered hooks in registration order (immutable). */
    public List<RegisteredHook> hooks() {
        return List.copyOf(hooks);
    }

    /**
     * Runs every registered hook in order and returns the executed hook names.
     * The first failing hook aborts the sequence and throws.
     */
    public List<String> run(SnapshotSyncService.ImportOutcome outcome) throws Exception {
        List<String> executed = new ArrayList<>(hooks.size());
        for (RegisteredHook registered : hooks) {
            registered.hook().onImportCompleted(outcome);
            executed.add(registered.name());
        }
        return List.copyOf(executed);
    }

    /**
     * The stable, chain-agnostic local caches known to the core service layer:
     * the tx-validated block bookkeeping and the justified-on-ancestry cache.
     * Store-aware rebuilds (lookback/casper derived indexes) are supplied by
     * the caller as additional hooks.
     */
    public static SnapshotPostImportHooks standard(CacheBlockService cacheBlockService) {
        SnapshotPostImportHooks hooks = new SnapshotPostImportHooks();
        hooks.add("clear-tx-validated-cache", outcome -> {
            if (cacheBlockService != null) {
                cacheBlockService.clearTxValidated();
            }
        });
        hooks.add("clear-justified-on-ancestry-cache",
                outcome -> CasperService.clearJustifiedOnAncestryCache());
        return hooks;
    }
}
