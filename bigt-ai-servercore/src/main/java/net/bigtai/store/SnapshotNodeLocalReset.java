package net.bigtai.store;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;

/**
 * Post-import Node-local reset (§5.1 step 4, §5.4 step 5): "reset all Node-local
 * caches to a clean state".
 *
 * <p>Driven by the A.8 coverage classes, so it is chain-agnostic and cannot
 * drift from the manifest: every <b>Node-local</b> ({@code classCode 3})
 * {@code pos_state} service and Node-local key prefix is deleted, and every
 * Node-local table is emptied. Include and Derived entries are untouched, so the
 * imported state and everything the import itself produced stay intact.</p>
 *
 * <p>Two exclusions are deliberate:</p>
 * <ul>
 * <li>{@link #PRESERVED_SERVICES}: {@code snapfloor} is Node-local but its
 * floor, membership, header-chain anchor and {@code floor_<C>} terminator are
 * written by the import transaction itself.</li>
 * <li>{@link #PRESERVED_TABLES}: {@code settings} (store schema version),
 * {@code access_grant}/{@code access_permission} (node authorisation config)
 * and {@code snapshot_staging}/{@code snapshot_apply_state} (import protocol
 * state) are node configuration or import markers, not caches.</li>
 * </ul>
 *
 * <p>For an L1 order node this clears {@code bridge_light_client} and
 * {@code bridge_certificate} (the node's mirror of the external L0 chain and its
 * proof-certificate cache) together with the gossip caches
 * ({@code casper}, {@code attestation}, {@code duty}, {@code slash},
 * {@code consensusinvalid}, {@code reject}) and the Node-local tables such as
 * {@code actionadmission}; the light client re-syncs and the caches repopulate
 * from peers. A missing table (a module this chain does not provision) is
 * skipped, not an error.</p>
 */
public final class SnapshotNodeLocalReset {

    private static final Logger log = LoggerFactory.getLogger(SnapshotNodeLocalReset.class);

    /** Node-local services whose rows are the import's own output and must survive. */
    public static final Set<String> PRESERVED_SERVICES = Set.of("snapfloor");

    /** Node-local tables that are node configuration or import protocol state. */
    public static final Set<String> PRESERVED_TABLES = Set.of(
            "settings", "access_grant", "access_permission",
            "snapshot_staging", "snapshot_apply_state");

    private static final int CLASS_NODE_LOCAL = CoverageEntry.CLASS_NODE_LOCAL;

    /** What the reset cleared: names plus deleted row counts. */
    public record Report(List<String> services, long serviceRows,
            List<String> prefixes, long prefixRows,
            List<String> tables, long tableRows) {

        public Report {
            services = List.copyOf(services);
            prefixes = List.copyOf(prefixes);
            tables = List.copyOf(tables);
        }

        public long totalRows() {
            return serviceRows + prefixRows + tableRows;
        }
    }

    private SnapshotNodeLocalReset() {
    }

    /**
     * Clears every Node-local pos_state service, Node-local key prefix and
     * Node-local table of this store. Fails closed when the store is not a JDBC
     * store, because the Node-local tables cannot be emptied without SQL.
     */
    public static Report reset(BlockStoreInterface store) throws BlockStoreException {
        if (store == null) {
            throw new IllegalArgumentException("store is required");
        }
        if (!(store instanceof DatabaseFullBlockStoreBase base)) {
            throw new BlockStoreException("snapshot node-local reset requires a JDBC store, got "
                    + store.getClass().getName());
        }
        List<String> services = new ArrayList<>();
        List<String> prefixes = new ArrayList<>();
        List<String> tables = new ArrayList<>();
        long serviceRows = 0;
        long prefixRows = 0;
        long tableRows = 0;

        // Node-local services whose whole row set is cleared (and whose per-prefix
        // entries are therefore redundant).
        Set<String> clearedServices = new java.util.TreeSet<>();
        for (CoverageEntry entry : CoverageEntries.allEntries()) {
            if (entry.classCode() == CLASS_NODE_LOCAL
                    && entry.kind() == CoverageEntry.KIND_SERVICE
                    && !PRESERVED_SERVICES.contains(entry.name())) {
                clearedServices.add(entry.name());
            }
        }

        for (CoverageEntry entry : CoverageEntries.allEntries()) {
            if (entry.classCode() != CLASS_NODE_LOCAL) {
                continue;
            }
            switch (entry.kind()) {
                case CoverageEntry.KIND_SERVICE -> {
                    if (PRESERVED_SERVICES.contains(entry.name())) {
                        continue;
                    }
                    int deleted = deleteService(store, entry.name());
                    services.add(entry.name());
                    serviceRows += deleted;
                }
                case CoverageEntry.KIND_PREFIX -> {
                    String name = entry.name();
                    int slash = name.lastIndexOf('/');
                    if (slash <= 0 || slash == name.length() - 1) {
                        throw new BlockStoreException("malformed prefix entry " + name);
                    }
                    String service = name.substring(0, slash);
                    if (PRESERVED_SERVICES.contains(service) || clearedServices.contains(service)) {
                        // Preserved import output, or already cleared with its service.
                        continue;
                    }
                    String prefix = name.substring(slash + 1);
                    int deleted = deletePrefix(store, service, prefix);
                    prefixes.add(name);
                    prefixRows += deleted;
                }
                case CoverageEntry.KIND_TABLE -> {
                    if (PRESERVED_TABLES.contains(entry.name())) {
                        continue;
                    }
                    long deleted = deleteTable(base, entry.name());
                    tables.add(entry.name());
                    tableRows += deleted;
                }
                default -> {
                    // synthetic (manifest/lookback) entries carry no local rows
                }
            }
        }
        Report report = new Report(services, serviceRows, prefixes, prefixRows, tables, tableRows);
        log.info("snapshot node-local reset: {} service(s) ({} rows), {} prefix(es) ({} rows),"
                        + " {} table(s) ({} rows)", report.services().size(), serviceRows,
                report.prefixes().size(), prefixRows, report.tables().size(), tableRows);
        return report;
    }

    private static int deleteService(BlockStoreInterface store, String service)
            throws BlockStoreException {
        return deleteKeys(store, service, "");
    }

    private static int deletePrefix(BlockStoreInterface store, String service, String prefix)
            throws BlockStoreException {
        return deleteKeys(store, service, prefix);
    }

    private static int deleteKeys(BlockStoreInterface store, String service, String prefix)
            throws BlockStoreException {
        Set<String> keys = store.getPosStateKeysByServicePrefix(service, prefix);
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        int deleted = 0;
        for (String key : keys) {
            store.deletePosState(service, key);
            deleted++;
        }
        return deleted;
    }

    private static long deleteTable(DatabaseFullBlockStoreBase store, String table)
            throws BlockStoreException {
        try {
            Connection connection = store.getConnection();
            try (Statement statement = connection.createStatement()) {
                return statement.executeUpdate("DELETE FROM " + quote(table));
            }
        } catch (SQLException e) {
            if (isUndefinedTable(e)) {
                // A module this chain does not provision: nothing to clear.
                return 0;
            }
            throw new BlockStoreException("snapshot node-local reset failed for table "
                    + table, e);
        }
    }

    private static String quote(String table) {
        // The name comes from the compiled manifest, never from user input.
        return "\"" + table.replace("\"", "\"\"") + "\"";
    }

    private static boolean isUndefinedTable(SQLException e) {
        String state = e.getSQLState();
        if ("42P01".equals(state)) {
            return true;
        }
        String message = e.getMessage();
        return message != null && message.contains("does not exist")
                && message.contains("relation");
    }
}
