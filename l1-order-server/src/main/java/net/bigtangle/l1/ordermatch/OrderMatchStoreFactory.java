package net.bigtangle.l1.ordermatch;

import java.sql.Connection;

import org.springframework.stereotype.Component;

import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.service.StoreFactory;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.store.BlockStoreInterface.StoreDomain;
import net.bigtangle.store.OrderPostgreSQLFullBlockStore;

/**
 * Runtime store for the L1-order base. The order store owns the order,
 * contract and security tables.
 */
@Component
public class OrderMatchStoreFactory implements StoreFactory {

    @Override
    public BlockStoreInterface create(NetworkParameters networkParameters, Connection connection, StoreDomain domain) {
        return new OrderPostgreSQLFullBlockStore(networkParameters, connection);
    }
}
