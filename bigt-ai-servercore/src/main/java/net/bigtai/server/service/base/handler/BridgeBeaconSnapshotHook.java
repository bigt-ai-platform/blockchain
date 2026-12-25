package net.bigtai.server.service.base.handler;

import net.bigtai.core.Block;
import net.bigtai.store.BlockStoreInterface;

/**
 * Seam called when a reward beacon is confirmed/unconfirmed so the bridge
 * module can persist the branch-derived light-client snapshot for that beacon.
 * A missing snapshot only costs a lazy recomputation; consensus never reads
 * node-local bridge state here.
 */
public interface BridgeBeaconSnapshotHook {

    void onBeaconConfirmed(Block beacon, boolean confirmed, BlockStoreInterface store)
            throws Exception;
}
