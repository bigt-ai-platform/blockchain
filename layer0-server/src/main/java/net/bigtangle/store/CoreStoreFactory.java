package net.bigtangle.store;

import java.sql.Connection;

import org.springframework.stereotype.Component;

import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.service.StoreFactory;
import net.bigtangle.store.BlockStoreInterface.StoreDomain;

/** Runtime store for the L0 node: core tables only, with L0's own domain. */
@Component
public class CoreStoreFactory implements StoreFactory {

    @Override
    public BlockStoreInterface create(NetworkParameters networkParameters, Connection connection, StoreDomain domain) {
        return new CorePostgreSQLFullBlockStore(networkParameters, connection);
    }
}
