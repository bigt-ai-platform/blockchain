package net.bigtangle.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;

import java.sql.Connection;

import org.junit.jupiter.api.Test;

import net.bigtangle.params.TestParams;
import net.bigtangle.store.BlockStoreInterface.StoreDomain;

class CoreStoreFactoryTest {

    @Test
    void createsTheL0StoreSubclass() {
        BlockStoreInterface store = new CoreStoreFactory().create(TestParams.get(), mock(Connection.class),
                StoreDomain.CORE);

        assertInstanceOf(CorePostgreSQLFullBlockStore.class, store);
        assertEquals(StoreDomain.CORE, store.getStoreDomain());
    }
}
