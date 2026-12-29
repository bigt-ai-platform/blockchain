package net.bigtai.store;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.StateCodec;

/**
 * PostgreSQL implementation of {@link SnapshotImportStore} over the
 * Node-local {@code snapshot_staging} / {@code snapshot_apply_state} tables
 * created by {@link PostgreSQLFullBlockStore#ensureSnapshotTables()} (A.10).
 *
 * <p>The live swap deletes and inserts rows on the store's connection in one
 * transaction. {@code pos_state:<service>} domains are handled natively (they
 * map directly onto {@code pos_state}); any other live domain is delegated to
 * a registered {@link LiveDomainWriter}, and an unknown domain fails closed
 * rather than silently discarding staged rows.</p>
 */
public class PostgreSQLSnapshotImportStore implements SnapshotImportStore {

    private static final String POS_STATE_PREFIX = "pos_state:";

    private static final String INSERT_STAGING_SQL =
            "INSERT INTO snapshot_staging (snapshot_id, store_name, domain, row_ordinal,"
                    + " leaf_key, leaf_value, row_hash) VALUES (?, ?, ?, ?, ?, ?, ?)"
                    + " ON CONFLICT (snapshot_id, store_name, domain, leaf_key) DO UPDATE SET"
                    + " row_ordinal = EXCLUDED.row_ordinal,"
                    + " leaf_value = EXCLUDED.leaf_value,"
                    + " row_hash = EXCLUDED.row_hash";

    private static final String UPSERT_APPLY_STATE_SQL =
            "INSERT INTO snapshot_apply_state (store_name, applied_snapshot_id,"
                    + " applied_checkpoint_hash, applied_checkpoint_chainlength)"
                    + " VALUES (?, ?, ?, ?) ON CONFLICT (store_name) DO UPDATE SET"
                    + " applied_snapshot_id = EXCLUDED.applied_snapshot_id,"
                    + " applied_checkpoint_hash = EXCLUDED.applied_checkpoint_hash,"
                    + " applied_checkpoint_chainlength = EXCLUDED.applied_checkpoint_chainlength";

    @FunctionalInterface
    public interface LiveDomainWriter {
        /**
         * Replaces the live rows of {@code domain} with {@code rows} inside the
         * caller's transaction. The writer must be idempotent.
         */
        void replace(Connection connection, String domain, List<StagedRow> rows)
                throws SQLException, BlockStoreException;
    }

    @FunctionalInterface
    private interface SqlWork {
        void run(Connection connection) throws SQLException, BlockStoreException;
    }

    private final PostgreSQLFullBlockStore store;
    private final String storeName;
    private final Map<String, LiveDomainWriter> domainWriters = new HashMap<>();

    public PostgreSQLSnapshotImportStore(PostgreSQLFullBlockStore store) {
        this(store, SnapshotImportStore.CORE_STORE_NAME);
    }

    public PostgreSQLSnapshotImportStore(PostgreSQLFullBlockStore store, String storeName) {
        if (store == null) {
            throw new IllegalArgumentException("store is required");
        }
        if (storeName == null || storeName.isEmpty()
                || storeName.getBytes(StandardCharsets.UTF_8).length > 64) {
            throw new IllegalArgumentException("invalid storeName " + storeName);
        }
        this.store = store;
        this.storeName = storeName;
    }

    /** Registers (or replaces) the live-domain writer for an A.8 domain tag. */
    public PostgreSQLSnapshotImportStore registerDomainWriter(String domain,
            LiveDomainWriter writer) {
        if (domain == null || domain.isEmpty() || writer == null) {
            throw new IllegalArgumentException("domain and writer are required");
        }
        domainWriters.put(domain, writer);
        return this;
    }

    @Override
    public String storeName() {
        return storeName;
    }

    @Override
    public void stage(byte[] snapshotId, List<StagedRow> rows) throws BlockStoreException {
        byte[] sid = requireHash32(snapshotId, "snapshotId");
        final List<StagedRow> input = rows == null ? List.of() : new ArrayList<>(rows);
        for (StagedRow row : input) {
            validateStagedRow(row);
        }
        inTransaction(connection -> {
            Map<String, Map<String, StagedRow>> merged = new TreeMap<>(
                    PostgreSQLSnapshotImportStore::compareUtf8);
            // Existing rows keep their identity; the new input wins on the same key.
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT domain, leaf_key, leaf_value, row_hash FROM snapshot_staging"
                            + " WHERE snapshot_id = ? AND store_name = ?")) {
                select.setBytes(1, sid);
                select.setString(2, storeName);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        String domain = rs.getString(1);
                        byte[] leafKey = rs.getBytes(2);
                        byte[] leafValue = rs.getBytes(3);
                        byte[] rowHash = rs.getBytes(4);
                        StagedRow existing = new StagedRow(domain, leafKey, leafValue, rowHash);
                        validateStagedRow(existing);
                        merged.computeIfAbsent(domain, k -> new TreeMap<>(
                                PostgreSQLSnapshotImportStore::compareUtf8))
                                .put(hex(leafKey), existing);
                    }
                }
            }
            for (StagedRow row : input) {
                merged.computeIfAbsent(row.domain, k -> new TreeMap<>(
                        PostgreSQLSnapshotImportStore::compareUtf8))
                        .put(hex(row.leafKey), row);
            }
            try (PreparedStatement upsert = connection.prepareStatement(INSERT_STAGING_SQL)) {
                for (Map.Entry<String, Map<String, StagedRow>> domainEntry : merged.entrySet()) {
                    long ordinal = 0;
                    for (StagedRow row : domainEntry.getValue().values()) {
                        upsert.setBytes(1, sid);
                        upsert.setString(2, storeName);
                        upsert.setString(3, row.domain);
                        upsert.setLong(4, ordinal++);
                        upsert.setBytes(5, row.leafKey);
                        upsert.setBytes(6, row.leafValue);
                        upsert.setBytes(7, row.rowHash);
                        upsert.addBatch();
                    }
                }
                upsert.executeBatch();
            }
        });
    }

    @Override
    public void swapStaged(byte[] snapshotId, byte[] checkpointHash,
            long checkpointChainlength) throws BlockStoreException {
        byte[] sid = requireHash32(snapshotId, "snapshotId");
        byte[] checkpoint = requireHash32(checkpointHash, "checkpointHash");
        inTransaction(connection -> {
            List<StagedRow> staged = readStagedInTransaction(connection, sid);
            Map<String, List<StagedRow>> byDomain = new TreeMap<>(
                    PostgreSQLSnapshotImportStore::compareUtf8);
            for (StagedRow row : staged) {
                byDomain.computeIfAbsent(row.domain, k -> new ArrayList<>()).add(row);
            }
            // Phase 1: validate/decode every domain before touching a live table.
            // Unknown domains, malformed rows and unsupported schemas fail closed
            // here, so a refused swap performs no partial live mutation.
            List<SqlWork> applications = new ArrayList<>();
            Set<String> handledDomains = new HashSet<>(byDomain.keySet());
            for (Map.Entry<String, List<StagedRow>> e : byDomain.entrySet()) {
                String domain = e.getKey();
                List<StagedRow> rows = List.copyOf(e.getValue());
                LiveDomainWriter writer = domainWriters.get(domain);
                if (writer != null) {
                    applications.add(connection1 -> writer.replace(connection1, domain, rows));
                    continue;
                }
                if (domain.startsWith(POS_STATE_PREFIX)) {
                    Map<String, byte[]> decoded = decodePosStateRows(domain, rows);
                    applications.add(connection1 -> applyPosStateService(
                            connection1, domain, decoded));
                    continue;
                }
                if (SnapshotTableDomainWriter.supports(domain)) {
                    SnapshotTableDomainWriter.TablePlan plan =
                            SnapshotTableDomainWriter.plan(connection, domain, rows);
                    applications.add(plan::apply);
                    continue;
                }
                if (domain.equals("pos_state")) {
                    throw new BlockStoreException("table domain pos_state is a container;"
                            + " staged service rows use pos_state:<service>");
                }
                throw new BlockStoreException("no live-domain writer for staged domain "
                        + domain + " in store " + storeName);
            }
            // A source-empty table/service still replaces the live domain:
            // otherwise stale local rows survive an import whose snapshot has
            // zero leaves for that Include domain. Enumerate every A.8
            // Include/Mixed table and pos_state service deterministically.
            TreeMap<String, String> emptyDomains = new TreeMap<>(
                    PostgreSQLSnapshotImportStore::compareUtf8);
            for (String domain : domainWriters.keySet()) {
                if (!handledDomains.contains(domain)) {
                    emptyDomains.put(domain, "writer");
                }
            }
            for (CoverageEntry entry : CoverageEntries.allEntries()) {
                if (entry.kind() == CoverageEntry.KIND_TABLE
                        && !"pos_state".equals(entry.name())
                        && (entry.classCode() == CoverageEntry.CLASS_INCLUDE
                                || entry.classCode() == CoverageEntry.CLASS_MIXED)
                        && !handledDomains.contains(entry.domainTag())
                        && !emptyDomains.containsKey(entry.domainTag())) {
                    emptyDomains.put(entry.domainTag(), "table");
                } else if (entry.kind() == CoverageEntry.KIND_SERVICE
                        && entry.domainTag().startsWith(POS_STATE_PREFIX)
                        && (entry.classCode() == CoverageEntry.CLASS_INCLUDE
                                || entry.classCode() == CoverageEntry.CLASS_MIXED)
                        && !handledDomains.contains(entry.domainTag())
                        && !emptyDomains.containsKey(entry.domainTag())) {
                    emptyDomains.put(entry.domainTag(), "pos_state");
                }
            }
            for (Map.Entry<String, String> e : emptyDomains.entrySet()) {
                String domain = e.getKey();
                switch (e.getValue()) {
                    case "table" -> {
                        if (!SnapshotTableDomainWriter.tableExists(connection, domain)) {
                            continue;
                        }
                        SnapshotTableDomainWriter.TablePlan plan =
                                SnapshotTableDomainWriter.plan(connection, domain, List.of());
                        applications.add(plan::apply);
                    }
                    case "pos_state" -> {
                        Map<String, byte[]> empty = Map.of();
                        applications.add(connection1 -> applyPosStateService(
                                connection1, domain, empty));
                    }
                    case "writer" -> {
                        LiveDomainWriter writer = domainWriters.get(domain);
                        if (writer != null) {
                            applications.add(connection1 -> writer.replace(connection1, domain,
                                    List.of()));
                        }
                    }
                    default -> throw new BlockStoreException("unknown empty domain kind "
                            + e.getValue() + " for " + domain);
                }
            }
            // Phase 2: replace the live domains deterministically in one transaction.
            for (SqlWork application : applications) {
                application.run(connection);
            }
            writeMarkerInTransaction(connection, sid, checkpoint, checkpointChainlength);
        });
    }

    @Override
    public void discardStaging(byte[] snapshotId) throws BlockStoreException {
        byte[] sid = requireHash32(snapshotId, "snapshotId");
        inTransaction(connection -> {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM snapshot_staging WHERE snapshot_id = ? AND store_name = ?")) {
                delete.setBytes(1, sid);
                delete.setString(2, storeName);
                delete.executeUpdate();
            }
        });
    }

    @Override
    public void discardOrphanStaging(byte[] snapshotIdOrNull) throws BlockStoreException {
        inTransaction(connection -> {
            if (snapshotIdOrNull == null) {
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM snapshot_staging WHERE store_name = ?")) {
                    delete.setString(1, storeName);
                    delete.executeUpdate();
                }
            } else {
                byte[] keep = requireHash32(snapshotIdOrNull, "snapshotId");
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM snapshot_staging WHERE store_name = ? AND snapshot_id <> ?")) {
                    delete.setString(1, storeName);
                    delete.setBytes(2, keep);
                    delete.executeUpdate();
                }
            }
        });
    }

    @Override
    public List<byte[]> listStagedSnapshotIds() throws BlockStoreException {
        List<byte[]> out = new ArrayList<>();
        try (PreparedStatement select = connection().prepareStatement(
                "SELECT DISTINCT snapshot_id FROM snapshot_staging WHERE store_name = ?"
                        + " ORDER BY snapshot_id ASC")) {
            select.setString(1, storeName);
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getBytes(1));
                }
            }
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
        return out;
    }

    @Override
    public List<StagedRow> readStaged(byte[] snapshotId) throws BlockStoreException {
        byte[] sid = requireHash32(snapshotId, "snapshotId");
        try {
            return readStagedInTransaction(connection(), sid);
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    private List<StagedRow> readStagedInTransaction(Connection connection, byte[] sid)
            throws SQLException, BlockStoreException {
        List<StagedRow> out = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT domain, leaf_key, leaf_value, row_hash FROM snapshot_staging"
                        + " WHERE snapshot_id = ? AND store_name = ?"
                        + " ORDER BY domain COLLATE \"C\" ASC, leaf_key ASC")) {
            select.setBytes(1, sid);
            select.setString(2, storeName);
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    String domain = rs.getString(1);
                    byte[] leafKey = rs.getBytes(2);
                    byte[] leafValue = rs.getBytes(3);
                    byte[] rowHash = rs.getBytes(4);
                    StagedRow row = new StagedRow(domain, leafKey, leafValue, rowHash);
                    validateStagedRow(row);
                    out.add(row);
                }
            }
        }
        out.sort((a, b) -> {
            int d = compareUtf8(a.domain, b.domain);
            if (d != 0) {
                return d;
            }
            return compareUnsigned(a.leafKey, b.leafKey);
        });
        return out;
    }

    @Override
    public AppliedMarker readAppliedMarker() throws BlockStoreException {
        try (PreparedStatement select = connection().prepareStatement(
                "SELECT applied_snapshot_id, applied_checkpoint_hash,"
                        + " applied_checkpoint_chainlength FROM snapshot_apply_state"
                        + " WHERE store_name = ?")) {
            select.setString(1, storeName);
            try (ResultSet rs = select.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new AppliedMarker(rs.getBytes(1), rs.getBytes(2), rs.getLong(3));
            }
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public void writeAppliedMarker(byte[] snapshotId, byte[] checkpointHash,
            long checkpointChainlength) throws BlockStoreException {
        byte[] sid = requireHash32(snapshotId, "snapshotId");
        byte[] checkpoint = requireHash32(checkpointHash, "checkpointHash");
        inTransaction(connection -> writeMarkerInTransaction(
                connection, sid, checkpoint, checkpointChainlength));
    }

    @Override
    public void clearAppliedMarker() throws BlockStoreException {
        inTransaction(connection -> {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM snapshot_apply_state WHERE store_name = ?")) {
                delete.setString(1, storeName);
                delete.executeUpdate();
            }
        });
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private Connection connection() throws SQLException {
        return store.getConnection();
    }

    private void inTransaction(SqlWork work) throws BlockStoreException {
        try {
            Connection connection = connection();
            boolean autoCommit = connection.getAutoCommit();
            if (!autoCommit) {
                // Caller owns the transaction; participate without committing.
                work.run(connection);
                return;
            }
            connection.setAutoCommit(false);
            try {
                work.run(connection);
                connection.commit();
            } catch (SQLException | BlockStoreException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            } finally {
                try {
                    connection.setAutoCommit(true);
                } catch (SQLException ignored) {
                    // Connection is already failing; the primary error wins.
                }
            }
        } catch (SQLException e) {
            throw new BlockStoreException(e);
        }
    }

    private void writeMarkerInTransaction(Connection connection, byte[] snapshotId,
            byte[] checkpointHash, long checkpointChainlength)
            throws SQLException, BlockStoreException {
        try (PreparedStatement upsert = connection.prepareStatement(UPSERT_APPLY_STATE_SQL)) {
            upsert.setString(1, storeName);
            upsert.setBytes(2, snapshotId);
            upsert.setBytes(3, checkpointHash);
            upsert.setLong(4, checkpointChainlength);
            upsert.executeUpdate();
        }
    }

    private static Map<String, byte[]> decodePosStateRows(String domain, List<StagedRow> rows)
            throws BlockStoreException {
        String service = domain.substring(POS_STATE_PREFIX.length());
        if (service.isEmpty()) {
            throw new BlockStoreException("empty pos_state service in domain " + domain);
        }
        Map<String, byte[]> values = new LinkedHashMap<>();
        for (StagedRow row : rows) {
            String key;
            byte[] value;
            try {
                StateCodec.Reader reader = new StateCodec.Reader(row.leafKey);
                key = reader.str();
                reader.requireFinished();
                // A.3/A.1 pos_state service leaves encode the nullable BYTEA
                // value column: one presence tag followed by the length-prefixed
                // bytes when present. The live pos_state.value column stores the
                // raw bytes (or SQL NULL), never the canonical framing.
                StateCodec.Reader valueReader = new StateCodec.Reader(row.leafValue);
                int present = valueReader.u8();
                if (present == 0) {
                    value = null;
                } else if (present == 1) {
                    value = valueReader.bytes();
                } else {
                    throw new BlockStoreException("malformed pos_state value tag "
                            + present + " for " + domain);
                }
                valueReader.requireFinished();
            } catch (BlockStoreException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new BlockStoreException("malformed pos_state row for " + domain
                        + ": " + e.getMessage(), e);
            }
            values.put(key, value);
        }
        return values;
    }

    private static void applyPosStateService(Connection connection, String domain,
            Map<String, byte[]> values) throws SQLException, BlockStoreException {
        String service = domain.substring(POS_STATE_PREFIX.length());
        if (service.isEmpty()) {
            throw new BlockStoreException("empty pos_state service in domain " + domain);
        }
        try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM pos_state WHERE service = ?")) {
            delete.setString(1, service);
            delete.executeUpdate();
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO pos_state (service, key, value, service_key_md5)"
                        + " VALUES (?, ?, ?, ?) ON CONFLICT (service_key_md5)"
                        + " DO UPDATE SET value = EXCLUDED.value")) {
            for (Map.Entry<String, byte[]> e : values.entrySet()) {
                insert.setString(1, service);
                insert.setString(2, e.getKey());
                insert.setBytes(3, e.getValue());
                insert.setObject(4, UUID.nameUUIDFromBytes(
                        (service + "\0" + e.getKey()).getBytes(StandardCharsets.UTF_8)));
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static void validateStagedRow(StagedRow row) throws BlockStoreException {
        if (row == null) {
            throw new BlockStoreException("null staged row");
        }
        if (row.domain == null || row.domain.isEmpty()
                || row.domain.getBytes(StandardCharsets.UTF_8).length > 64) {
            throw new BlockStoreException("invalid staged domain " + row.domain);
        }
        if (row.leafKey == null || row.leafValue == null) {
            throw new BlockStoreException("missing staged key/value");
        }
        byte[] computed = SnapshotRecords.stageRowHash(row.domain, row.leafKey, row.leafValue);
        if (row.rowHash == null || !Arrays.equals(computed, row.rowHash)) {
            throw new BlockStoreException("staged row_hash mismatch for " + row.domain);
        }
    }

    private static byte[] requireHash32(byte[] value, String field) throws BlockStoreException {
        if (value == null || value.length != 32) {
            throw new BlockStoreException(field + " must be 32 bytes");
        }
        return value.clone();
    }

    private static int compareUtf8(String a, String b) {
        return compareUnsigned(a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private static int compareUnsigned(byte[] a, byte[] b) {
        return StateCodec.compareUnsigned(a, b);
    }

    private static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }
}
