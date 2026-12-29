package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.exception.BlockStoreException;

class L1SharedSnapshotRuntimeStoreProviderTest {

    @Test
    void enumeratesSingleCoreImportStoreOverSharedPostgresStore() throws Exception {
        PostgreSQLFullBlockStore pg = org.mockito.Mockito.mock(PostgreSQLFullBlockStore.class);
        L1SharedSnapshotRuntimeStoreProvider provider = new L1SharedSnapshotRuntimeStoreProvider();

        List<SnapshotImportStore> stores = provider.openStores(pg);
        assertEquals(1, stores.size(), "shared L1 database must map to exactly one import store");
        SnapshotImportStore store = stores.get(0);
        assertEquals(SnapshotImportStore.CORE_STORE_NAME, store.storeName());
        assertInstanceOf(PostgreSQLSnapshotImportStore.class, store);
        assertTrue(stores.stream().map(SnapshotImportStore::storeName).distinct().count() == 1L,
                "no duplicate store names may be enumerated");
    }

    @Test
    void repeatedEnumerationIsIdempotentAndNeverDuplicatesCore() throws Exception {
        PostgreSQLFullBlockStore pg = org.mockito.Mockito.mock(PostgreSQLFullBlockStore.class);
        L1SharedSnapshotRuntimeStoreProvider provider = new L1SharedSnapshotRuntimeStoreProvider();

        List<String> first = stores(provider.openStores(pg));
        List<String> second = stores(provider.openStores(pg));
        assertEquals(List.of(SnapshotImportStore.CORE_STORE_NAME), first);
        assertEquals(first, second);
        assertEquals(1L, first.stream().filter(SnapshotImportStore.CORE_STORE_NAME::equals).count());
    }

    @Test
    void failsClosedWhenCoreStoreIsNull() {
        L1SharedSnapshotRuntimeStoreProvider provider = new L1SharedSnapshotRuntimeStoreProvider();
        BlockStoreException e = assertThrows(BlockStoreException.class,
                () -> provider.openStores(null));
        assertTrue(e.getMessage().contains("null"), e.getMessage());
    }

    @Test
    void failsClosedWhenCoreStoreIsNotPostgreSqlModuleStore() {
        BlockStoreInterface notPg = org.mockito.Mockito.mock(BlockStoreInterface.class);
        L1SharedSnapshotRuntimeStoreProvider provider = new L1SharedSnapshotRuntimeStoreProvider();
        BlockStoreException e = assertThrows(BlockStoreException.class,
                () -> provider.openStores(notPg));
        assertTrue(e.getMessage().contains("PostgreSQL module store"), e.getMessage());
    }

    @Test
    void failsClosedWhenImportStoreCannotBeOpened() {
        PostgreSQLFullBlockStore pg = org.mockito.Mockito.mock(PostgreSQLFullBlockStore.class);
        L1SharedSnapshotRuntimeStoreProvider provider = new L1SharedSnapshotRuntimeStoreProvider(
                store -> {
                    throw new IllegalStateException("connection refused");
                });
        BlockStoreException e = assertThrows(BlockStoreException.class,
                () -> provider.openStores(pg));
        assertTrue(e.getMessage().contains("cannot open shared L1 snapshot import store"),
                e.getMessage());
        assertInstanceOf(IllegalStateException.class, e.getCause());
    }

    @Test
    void failsClosedWhenOpenerReturnsNull() {
        PostgreSQLFullBlockStore pg = org.mockito.Mockito.mock(PostgreSQLFullBlockStore.class);
        L1SharedSnapshotRuntimeStoreProvider provider = new L1SharedSnapshotRuntimeStoreProvider(
                store -> null);
        assertThrows(BlockStoreException.class, () -> provider.openStores(pg));
    }

    @Test
    void failsClosedWhenOpenerUsesNonCoreStoreName() {
        PostgreSQLFullBlockStore pg = org.mockito.Mockito.mock(PostgreSQLFullBlockStore.class);
        L1SharedSnapshotRuntimeStoreProvider provider = new L1SharedSnapshotRuntimeStoreProvider(
                store -> new PostgreSQLSnapshotImportStore(store, "order"));
        BlockStoreException e = assertThrows(BlockStoreException.class,
                () -> provider.openStores(pg));
        assertTrue(e.getMessage().contains(SnapshotImportStore.CORE_STORE_NAME), e.getMessage());
    }

    private static List<String> stores(List<SnapshotImportStore> stores) {
        return stores.stream().map(SnapshotImportStore::storeName).toList();
    }
}
