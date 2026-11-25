package net.bigtai.l1.ordermatch;

import java.sql.Connection;

import org.springframework.stereotype.Component;

import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.StoreFactory;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreInterface.StoreDomain;
import net.bigtai.store.OrderPostgreSQLFullBlockStore;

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
