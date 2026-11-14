package net.bigtangle.server.service.base.handler;

import net.bigtangle.core.TokenInfo;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.store.BlockStoreInterface;

/**
 * Chain-module policy hook for token creation. The core validates the generic
 * token fields and amounts; a module registers additional policy checks (for
 * example stablecoin or security-token rules).
 */
public interface TokenCreationPolicy {

    SolidityState validate(TokenInfo token, NetworkParameters networkParameters, BlockStoreInterface store,
            boolean throwExceptions) throws BlockStoreException;
}
