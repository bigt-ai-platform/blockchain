package net.bigtangle.l1.ordermatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;

import java.sql.Connection;

import org.junit.jupiter.api.Test;

import net.bigtangle.l1.order.store.OrderBlockStore;
import net.bigtangle.params.TestParams;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.store.BlockStoreInterface.StoreDomain;
import net.bigtangle.store.OrderPostgreSQLFullBlockStore;

/** Verifies the order node provisions the order-capable store at runtime. */
class OrderMatchStoreFactoryTest {

    @Test
    void createsOrderStoreWithOrderDomain() {
        BlockStoreInterface store = new OrderMatchStoreFactory().create(TestParams.get(),
                mock(Connection.class), StoreDomain.ORDER);

        OrderPostgreSQLFullBlockStore orderStore = assertInstanceOf(OrderPostgreSQLFullBlockStore.class, store);
        assertInstanceOf(OrderBlockStore.class, orderStore);
        assertEquals(StoreDomain.ORDER, orderStore.getStoreDomain());
    }
}
