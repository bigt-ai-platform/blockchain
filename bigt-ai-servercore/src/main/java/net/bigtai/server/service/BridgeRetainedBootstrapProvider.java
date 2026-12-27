package net.bigtai.server.service;

import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;

/**
 * Seam so the bridge module (which owns the persistent light-client store) can
 * answer the operator-facing retained-bootstrap query of
 * {@code getBridgeBootstrapState} without servercore importing bridge code.
 *
 * <p>A node retains the active bootstrap marker, every configured bootstrap
 * segment and the superseded checkpoints written by a recovery advance. The
 * provider returns all of them as a pipe-separated {@code epoch:checkpointHash:
 * validatorSetHex} list, oldest first, so a fresh node can be configured with
 * exactly the same trusted-start list.</p>
 */
public interface BridgeRetainedBootstrapProvider {

    String retainedSpecs(NetworkParameters params, BlockStoreInterface store,
            String sourceChainId) throws Exception;
}
