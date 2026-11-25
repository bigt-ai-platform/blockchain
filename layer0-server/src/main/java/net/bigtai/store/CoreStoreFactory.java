package net.bigtai.store;

import java.sql.Connection;

import org.springframework.stereotype.Component;

import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.StoreFactory;
import net.bigtai.store.BlockStoreInterface.StoreDomain;

/** Runtime store for the L0 node: core tables only, with L0's own domain. */
@Component
public class CoreStoreFactory implements StoreFactory {

    @Override
    public BlockStoreInterface create(NetworkParameters networkParameters, Connection connection, StoreDomain domain) {
        return new CorePostgreSQLFullBlockStore(networkParameters, connection);
    }
}
