package net.bigtai.store;

import java.sql.Connection;

import org.springframework.stereotype.Component;

import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.StoreFactory;
import net.bigtai.store.BlockStoreInterface.StoreDomain;

/** Runtime store for the contract chain (also inherited by the EVM node). */
@Component
public class ContractStoreFactory implements StoreFactory {

    @Override
    public BlockStoreInterface create(NetworkParameters networkParameters, Connection connection, StoreDomain domain) {
        return new ContractPostgreSQLFullBlockStore(networkParameters, connection);
    }
}
