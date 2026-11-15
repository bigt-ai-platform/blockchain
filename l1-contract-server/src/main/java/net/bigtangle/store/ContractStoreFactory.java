package net.bigtangle.store;

import java.sql.Connection;

import org.springframework.stereotype.Component;

import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.service.StoreFactory;
import net.bigtangle.store.BlockStoreInterface.StoreDomain;

/** Runtime store for the contract chain (also inherited by the EVM node). */
@Component
public class ContractStoreFactory implements StoreFactory {

    @Override
    public BlockStoreInterface create(NetworkParameters networkParameters, Connection connection, StoreDomain domain) {
        return new ContractPostgreSQLFullBlockStore(networkParameters, connection);
    }
}
