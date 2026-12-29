package net.bigtai.store;

import java.util.List;

import org.springframework.stereotype.Component;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.service.SnapshotRuntimeStoreProvider;

/**
 * Production A.10 snapshot import store provider for the L1 order/contract
 * runtimes.
 *
 * <p><b>Store topology.</b> An L1 node runs one shared PostgreSQL database
 * ({@code db.hostname}/{@code db.port}/{@code db.dbName}):
 * {@link net.bigtai.server.service.StoreService}
 * borrows a connection from the single {@code dataSource}/{@code posDataSource}
 * pool and wraps it in the module
 * {@link net.bigtai.server.service.StoreFactory} product. The order node
 * uses {@link OrderPostgreSQLFullBlockStore} and the contract/EVM node uses
 * {@link ContractPostgreSQLFullBlockStore}; both extend
 * {@link ContractStoreBase} which extends {@link PostgreSQLFullBlockStore}. The
 * order, contract, security, stake and core tables therefore all live in the
 * same database and on the same connection; there is no separate module
 * connection or database to enumerate.</p>
 *
 * <p>Because every table shares one PostgreSQL database, the snapshot import
 * protocol must be applied exactly once over that store with the canonical
 * {@link SnapshotImportStore#CORE_STORE_NAME} store name. Returning additional
 * per-module stores (for example {@code "order"} or {@code "contract"}) would
 * make {@link SnapshotImportCoordinator} stage and swap the same database
 * twice, corrupting the per-store applied markers and staging rows. This
 * provider consequently yields a single shared import store and never
 * duplicates the core store.</p>
 *
 * <p>Fail-closed: if the supplied core store is not a PostgreSQL module store,
 * or the import store cannot be opened (or does not use the shared core store
 * name), {@link #openStores} throws {@link BlockStoreException}. The snapshot
 * bootstrap then reports {@code FAILED} and leaves snapshot serving disabled
 * instead of silently importing a partial subset of the state. Repeated calls
 * are idempotent and enumerate the same single store name.</p>
 */
@Component
public class L1SharedSnapshotRuntimeStoreProvider implements SnapshotRuntimeStoreProvider {

    /** Opens the import store for the shared L1 PostgreSQL module store. */
    @FunctionalInterface
    public interface ImportStoreOpener {
        SnapshotImportStore open(PostgreSQLFullBlockStore store) throws BlockStoreException;
    }

    private final ImportStoreOpener opener;

    public L1SharedSnapshotRuntimeStoreProvider() {
        this(pg -> new PostgreSQLSnapshotImportStore(pg, SnapshotImportStore.CORE_STORE_NAME));
    }

    /** Test seam: inject a failing/alternative import-store opener. */
    L1SharedSnapshotRuntimeStoreProvider(ImportStoreOpener opener) {
        if (opener == null) {
            throw new IllegalArgumentException("opener is required");
        }
        this.opener = opener;
    }

    @Override
    public List<SnapshotImportStore> openStores(BlockStoreInterface coreStore)
            throws BlockStoreException {
        if (coreStore == null) {
            throw new BlockStoreException(
                    "L1 snapshot import requires the shared PostgreSQL module store, got null");
        }
        if (!(coreStore instanceof PostgreSQLFullBlockStore pg)) {
            throw new BlockStoreException(
                    "L1 snapshot import requires the shared PostgreSQL module store, got "
                            + coreStore.getClass().getName());
        }
        SnapshotImportStore store;
        try {
            store = opener.open(pg);
        } catch (BlockStoreException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BlockStoreException(
                    "cannot open shared L1 snapshot import store for "
                            + coreStore.getClass().getName(), e);
        }
        if (store == null) {
            throw new BlockStoreException(
                    "shared L1 snapshot import store opener returned null for "
                            + coreStore.getClass().getName());
        }
        if (!SnapshotImportStore.CORE_STORE_NAME.equals(store.storeName())) {
            throw new BlockStoreException(
                    "shared L1 snapshot import store must be named "
                            + SnapshotImportStore.CORE_STORE_NAME + " but was "
                            + store.storeName());
        }
        return List.of(store);
    }
}
