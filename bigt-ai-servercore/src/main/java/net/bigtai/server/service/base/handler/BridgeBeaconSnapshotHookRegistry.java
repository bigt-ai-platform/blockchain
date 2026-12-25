package net.bigtai.server.service.base.handler;

import java.util.concurrent.atomic.AtomicReference;

import net.bigtai.core.Block;
import net.bigtai.store.BlockStoreInterface;

/** Process-wide, idempotent registry for the beacon snapshot hook. */
public final class BridgeBeaconSnapshotHookRegistry {

    private static final AtomicReference<BridgeBeaconSnapshotHook> HOOK = new AtomicReference<>();

    private BridgeBeaconSnapshotHookRegistry() {
    }

    public static void register(BridgeBeaconSnapshotHook hook) {
        if (hook != null) {
            HOOK.set(hook);
        }
    }

    public static void clear() {
        HOOK.set(null);
    }

    public static void onBeaconConfirmed(Block beacon, boolean confirmed,
            BlockStoreInterface store) {
        BridgeBeaconSnapshotHook hook = HOOK.get();
        if (hook != null) {
            try {
                hook.onBeaconConfirmed(beacon, confirmed, store);
            } catch (Exception ignored) {
                // Snapshot persistence is a cache of deterministic state; the
                // lazy path recomputes it if this write fails.
            }
        }
    }
}
