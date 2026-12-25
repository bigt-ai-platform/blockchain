package net.bigtai.server.service.base.handler;

import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.store.BlockStoreInterface;

/** Process-wide, idempotent registry for the pre-prune vote-retention hook. */
public final class BridgeVoteRetentionHookRegistry {

    private static final Logger logger =
            LoggerFactory.getLogger(BridgeVoteRetentionHookRegistry.class);
    private static final AtomicReference<BridgeVoteRetentionHook> HOOK =
            new AtomicReference<>();

    private BridgeVoteRetentionHookRegistry() {
    }

    public static void register(BridgeVoteRetentionHook hook) {
        if (hook != null) {
            HOOK.set(hook);
        }
    }

    public static void clear() {
        HOOK.set(null);
    }

    /**
     * Returns the effective slot floor at/after which attestations are
     * retained. Never higher than {@code defaultPruneBeforeSlot}. A hook
     * failure retains conservatively for this pass and logs an alert.
     */
    public static long retainFromSlot(BlockStoreInterface store, long currentSlot,
            long defaultPruneBeforeSlot) {
        BridgeVoteRetentionHook hook = HOOK.get();
        if (hook == null) {
            return Long.MAX_VALUE;
        }
        try {
            return hook.retainFromSlot(store, currentSlot, defaultPruneBeforeSlot);
        } catch (Exception e) {
            logger.warn("Bridge vote-retention hook failed before pruning; retaining "
                    + "attestations from slot 0 for this pass", e);
            return 0L;
        }
    }
}
