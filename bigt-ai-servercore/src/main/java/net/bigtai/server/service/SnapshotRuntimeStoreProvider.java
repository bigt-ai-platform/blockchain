package net.bigtai.server.service;

import java.util.List;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapshotImportStore;

/**
 * Optional module seam that enumerates every store participating in the
 * A.10/R24 snapshot import protocol (core plus any module databases).
 *
 * <p>{@code bigt-ai-servercore} is chain-agnostic and cannot discover L1
 * module stores by itself. Runtime modules that own additional databases
 * register one or more providers as Spring beans; when none are registered
 * the startup wiring falls back to the core
 * {@link net.bigtai.store.PostgreSQLSnapshotImportStore} over the generic
 * PostgreSQL store.</p>
 */
@FunctionalInterface
public interface SnapshotRuntimeStoreProvider {

    /** Opens/returns the import-capable stores for this node. */
    List<SnapshotImportStore> openStores(BlockStoreInterface coreStore)
            throws BlockStoreException;
}
