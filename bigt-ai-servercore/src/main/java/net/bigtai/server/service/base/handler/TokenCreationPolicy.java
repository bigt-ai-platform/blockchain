package net.bigtai.server.service.base.handler;

import net.bigtai.core.TokenInfo;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.SolidityState;
import net.bigtai.store.BlockStoreInterface;

/**
 * Chain-module policy hook for token creation. The core validates the generic
 * token fields and amounts; a module registers additional policy checks (for
 * example stablecoin or security-token rules).
 */
public interface TokenCreationPolicy {

    SolidityState validate(TokenInfo token, NetworkParameters networkParameters, BlockStoreInterface store,
            boolean throwExceptions) throws BlockStoreException;
}
