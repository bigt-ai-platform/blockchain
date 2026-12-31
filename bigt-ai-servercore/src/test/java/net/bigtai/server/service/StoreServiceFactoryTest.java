package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Connection;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreInterface.StoreDomain;
import net.bigtai.store.DatabaseFullBlockStoreBase;

/** Ensures StoreService delegates store construction to the active module factory. */
class StoreServiceFactoryTest {

    @Test
    void usesModuleFactoryInsteadOfGenericPostgresStore() throws Exception {
        StoreService service = new StoreService();
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        BlockStoreInterface moduleStore = mock(BlockStoreInterface.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);

        service.dataSource = dataSource;
        service.networkParameters = TestParams.get();
        setField(service, "storeDomain", "order");
        setField(service, "storeFactory",
                (StoreFactory) (params, conn, domain) -> {
                    assertSame(TestParams.get(), params);
                    assertSame(connection, conn);
                    assertSame(StoreDomain.ORDER, domain);
                    return moduleStore;
                });

        assertSame(moduleStore, service.getStore());
    }

    @Test
    void copiesConfiguredSnapshotEraOntoCreatedStore() throws Exception {
        StoreService service = new StoreService();
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseFullBlockStoreBase store = mock(DatabaseFullBlockStoreBase.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        service.dataSource = dataSource;
        service.networkParameters = TestParams.get();
        setField(service, "storeDomain", "all");
        setField(service, "storeFactory",
                (StoreFactory) (params, conn, domain) -> store);
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEraId(7L);
        setField(service, "snapshotRuntimeSettings", settings);

        assertSame(store, service.getStore());
        verify(store).setSnapshotExpectedEraId(7L);
    }

    @Test
    void leavesStoreEraUnsetWhenRuntimeSettingsAreAbsent() throws Exception {
        StoreService service = new StoreService();
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseFullBlockStoreBase store = mock(DatabaseFullBlockStoreBase.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        service.dataSource = dataSource;
        service.networkParameters = TestParams.get();
        setField(service, "storeDomain", "all");
        setField(service, "storeFactory",
                (StoreFactory) (params, conn, domain) -> store);

        assertSame(store, service.getStore());
        verify(store).setSnapshotExpectedEraId(null);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
