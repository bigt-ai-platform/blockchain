package net.bigtai.bridge;

import net.bigtai.bridge.lightclient.BridgeProofService;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.base.handler.BridgeVoteRetentionHook;
import net.bigtai.store.BlockStoreInterface;

/** F3a: capture link certificates and retain uncaptured-link votes before pruning. */
public final class BridgeVoteRetentionRecorder implements BridgeVoteRetentionHook {

    @Override
    public long retainFromSlot(BlockStoreInterface store, long currentSlot,
            long defaultPruneBeforeSlot) throws Exception {
        if (store == null) {
            return Long.MAX_VALUE;
        }
        NetworkParameters params = store.getParams();
        if (params == null || !params.isBridgeLightClientEnabled()
                || params.getChainId() == null) {
            return Long.MAX_VALUE;
        }
        return BridgeProofService.captureLinkCertificatesBeforePrune(params.getChainId(),
                params, store, currentSlot, defaultPruneBeforeSlot);
    }
}
