package net.bigtai.server.service;

import java.sql.Connection;

import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreInterface.StoreDomain;

/**
 * Module hook for creating the store implementation used by a node. Runtimes
 * with domain-specific storage (currently l1-order and l1-contract) register a
 * factory; chains without one get the generic PostgreSQL store configured with
 * their store domain.
 */
public interface StoreFactory {

    BlockStoreInterface create(NetworkParameters networkParameters, Connection connection, StoreDomain domain);
}
