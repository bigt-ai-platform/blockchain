package net.bigtai.bridge;

import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.core.Block;
import net.bigtai.server.service.base.handler.BridgeBeaconSnapshotHook;
import net.bigtai.store.BlockStoreInterface;

/** Persists per-beacon branch light-client snapshots (C4/H4). */
public final class BridgeBeaconSnapshotRecorder implements BridgeBeaconSnapshotHook {

    @Override
    public void onBeaconConfirmed(Block beacon, boolean confirmed, BlockStoreInterface store)
            throws Exception {
        BridgeLightClientStore.snapshotBeacon(beacon, confirmed, store);
    }
}
