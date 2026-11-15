package net.bigtangle.server.service;

import java.sql.Connection;

import net.bigtangle.params.NetworkParameters;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.store.BlockStoreInterface.StoreDomain;

/**
 * Module hook for creating the store implementation used by a node. Runtimes
 * with domain-specific storage (currently l1-order and l1-contract) register a
 * factory; chains without one get the generic PostgreSQL store configured with
 * their store domain.
 */
public interface StoreFactory {

    BlockStoreInterface create(NetworkParameters networkParameters, Connection connection, StoreDomain domain);
}
