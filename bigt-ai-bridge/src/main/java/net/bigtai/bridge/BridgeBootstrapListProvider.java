package net.bigtai.bridge;

import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.BridgeRetainedBootstrapProvider;
import net.bigtai.store.BlockStoreInterface;

/**
 * Exposes the complete retained bootstrap chain of a source chain to the
 * operator-facing {@code getBridgeBootstrapState} endpoint. The bridge module
 * owns the persistent light-client store, so it implements the servercore seam
 * instead of having servercore import bridge classes.
 */
public final class BridgeBootstrapListProvider implements BridgeRetainedBootstrapProvider {

    @Override
    public String retainedSpecs(NetworkParameters params, BlockStoreInterface store,
            String sourceChainId) throws Exception {
        return BridgeLightClientStore.bootstrapSpecList(sourceChainId, params, store);
    }
}
