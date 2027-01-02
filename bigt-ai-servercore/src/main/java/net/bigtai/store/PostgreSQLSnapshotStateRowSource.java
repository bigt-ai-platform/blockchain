package net.bigtai.store;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.StateRows;

/**
 * PostgreSQL implementation of {@link SnapshotStateRowSource} over the core
 * store's JDBC connection (A.1/A.2/A.6).
 *
 * <p>Only the manifest's exact key and included columns are selected; mutable
 * local flags, surrogate ids and wall-clock columns are never read. Column
 * names are resolved case-insensitively against JDBC metadata (PostgreSQL
 * folds unquoted DDL identifiers to lower case, while the manifest keeps the
 * DDL spelling) and then quoted. An unknown table, an unknown filter column or
 * a manifest column absent from the physical table fails closed. A manifest
 * Include table that is physically absent returns {@code present=false} so the
 * collector can decide between a signed-module Drop and a core-table error.</p>
 */
public final class PostgreSQLSnapshotStateRowSource implements SnapshotStateRowSource {

    @FunctionalInterface
    private interface ConnectionSupplier {
        Connection get() throws SQLException;
    }

    /** SQL/__MONEY__ columns whose canonical kind is BigInteger bytes. */
    private static final Set<String> MONEY_COLUMNS = Set.of(
            "matching.price", "matching.executedquantity",
            "orders.offercoinvalue", "orders.targetcoinvalue", "orders.price");

    private static final Map<String, CoverageEntry> INCLUDE_TABLES = includeTables();

    private final ConnectionSupplier connectionSupplier;

    public PostgreSQLSnapshotStateRowSource(Connection connection) {
        if (connection == null) {
            throw new IllegalArgumentException("connection is required");
        }
        this.connectionSupplier = () -> connection;
    }

    public PostgreSQLSnapshotStateRowSource(PostgreSQLFullBlockStore store) {
        if (store == null) {
            throw new IllegalArgumentException("store is required");
        }
        this.connectionSupplier = store::getConnection;
    }

    private static Map<String, CoverageEntry> includeTables() {
        Map<String, CoverageEntry> out = new TreeMap<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_TABLE
                    && (e.classCode() == CoverageEntry.CLASS_INCLUDE
                            || e.classCode() == CoverageEntry.CLASS_MIXED)) {
                out.put(e.name(), e);
            }
        }
        return Map.copyOf(out);
    }

    private record DbColumn(String actualName, int jdbcType, boolean nullable) {
    }

    /** Resolved manifest column: manifest spelling plus metadata-derived kind. */
    private record ResolvedColumn(StateRows.Column column, DbColumn db) {
    }

    @Override
    public TableSnapshot readTable(String tableName, RowFilter filter) throws BlockStoreException {
        if (tableName == null || tableName.isEmpty()) {
            throw new RowSourceException("table name is required");
        }
        CoverageEntry entry = INCLUDE_TABLES.get(tableName);
        if (entry == null) {
            throw new RowSourceException("table " + tableName
                    + " is not an A.8 Include/Mixed table");
        }
        RowFilter effective = filter == null ? RowFilter.none() : filter;
        Connection connection;
        try {
            connection = connectionSupplier.get();
        } catch (SQLException e) {
            throw new BlockStoreException("cannot obtain store connection for " + tableName, e);
        }
        if (connection == null) {
            throw new BlockStoreException("store connection is null for " + tableName);
        }
        try {
            Map<String, DbColumn> physical = physicalColumns(connection, tableName);
            if (physical == null) {
                return TableSnapshot.absent(tableName);
            }
            List<ResolvedColumn> keyColumns = resolveColumns(tableName, entry.keyColumns(),
                    physical, true);
            List<ResolvedColumn> includedColumns = resolveColumns(tableName,
                    entry.includedColumns(), physical, false);
            // pos_state has no included value columns in the service entries, but the
            // container table's manifest row carries `value`; normal tables always have
            // at least one key column.
            List<ResolvedColumn> all = new ArrayList<>(keyColumns.size() + includedColumns.size());
            all.addAll(keyColumns);
            all.addAll(includedColumns);
            List<ResolvedColumn> select = selectColumns(all);
            if (select.isEmpty()) {
                throw new RowSourceException("table " + tableName + " has no manifest columns");
            }
            StringBuilder sql = new StringBuilder("SELECT ");
            for (int i = 0; i < select.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append(quote(select.get(i).db().actualName()));
            }
            sql.append(" FROM ").append(quote(tableName));
            List<String> predicates = new ArrayList<>();
            List<BoundValue> binds = new ArrayList<>();
            appendFilter(tableName, all, effective, predicates, binds);
            if (!predicates.isEmpty()) {
                sql.append(" WHERE ").append(String.join(" AND ", predicates));
            }
            List<StateRows.Column> keyManifest = new ArrayList<>(keyColumns.size());
            for (ResolvedColumn c : keyColumns) {
                keyManifest.add(c.column());
            }
            List<StateRows.Column> includedManifest = new ArrayList<>(includedColumns.size());
            for (ResolvedColumn c : includedColumns) {
                includedManifest.add(c.column());
            }
            List<Row> rows = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement(sql.toString())) {
                int idx = 1;
                for (BoundValue bind : binds) {
                    bind.apply(ps, idx++);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        List<Object> keyValues = new ArrayList<>(keyColumns.size());
                        for (int i = 0; i < keyColumns.size(); i++) {
                            ResolvedColumn c = keyColumns.get(i);
                            keyValues.add(readValue(tableName, rs, i + 1, c));
                        }
                        List<Object> includedValues = new ArrayList<>(includedColumns.size());
                        for (int i = 0; i < includedColumns.size(); i++) {
                            ResolvedColumn c = includedColumns.get(i);
                            includedValues.add(readValue(tableName, rs,
                                    keyColumns.size() + i + 1, c));
                        }
                        rows.add(new Row(keyValues, includedValues));
                    }
                }
            }
            return new TableSnapshot(tableName, true, keyManifest, includedManifest, rows);
        } catch (SQLException e) {
            if (isUndefinedTable(e)) {
                return TableSnapshot.absent(tableName);
            }
            throw new BlockStoreException("failed to read Include table " + tableName, e);
        } catch (RowSourceException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new RowSourceException("failed to read Include table " + tableName, e);
        }
    }

    /**
     * Catalogue-only presence probe: {@code SELECT * ... LIMIT 0} resolves the
     * relation without returning rows, so module selection never materialises
     * table contents.
     */
    @Override
    public boolean tablePresent(String tableName) throws BlockStoreException {
        if (tableName == null || tableName.isEmpty()) {
            throw new RowSourceException("table name is required");
        }
        if (!INCLUDE_TABLES.containsKey(tableName)) {
            throw new RowSourceException("table " + tableName
                    + " is not an A.8 Include/Mixed table");
        }
        Connection connection;
        try {
            connection = connectionSupplier.get();
        } catch (SQLException e) {
            throw new BlockStoreException("cannot obtain store connection for " + tableName, e);
        }
        if (connection == null) {
            throw new BlockStoreException("store connection is null for " + tableName);
        }
        try {
            return physicalColumns(connection, tableName) != null;
        } catch (SQLException e) {
            throw new BlockStoreException("failed to probe Include table " + tableName, e);
        }
    }

    /**
     * StateRows.Column uses the manifest spelling. The SQL query already selected
     * columns in manifest order; this helper exists to keep that intent explicit.
     */
    private static List<ResolvedColumn> selectColumns(List<ResolvedColumn> all) {
        return all;
    }

    private static List<ResolvedColumn> resolveColumns(String tableName, List<String> names,
            Map<String, DbColumn> physical, boolean key) {
        List<ResolvedColumn> out = new ArrayList<>(names.size());
        for (String name : names) {
            DbColumn db = physical.get(name.toLowerCase(Locale.ROOT));
            if (db == null) {
                throw new RowSourceException("manifest " + (key ? "key" : "included")
                        + " column " + tableName + "." + name
                        + " is absent from the physical table");
            }
            StateRows.Kind kind = kindFor(tableName, name, db.jdbcType());
            out.add(new ResolvedColumn(new StateRows.Column(name, kind, db.nullable()), db));
        }
        return out;
    }

    private static Map<String, DbColumn> physicalColumns(Connection connection, String tableName)
            throws SQLException {
        String sql = "SELECT * FROM " + quote(tableName) + " LIMIT 0";
        try (Statement st = connection.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            Map<String, DbColumn> out = new LinkedHashMap<>();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                String actual = md.getColumnName(i);
                out.put(actual.toLowerCase(Locale.ROOT),
                        new DbColumn(actual, md.getColumnType(i),
                                md.isNullable(i) != ResultSetMetaData.columnNoNulls));
            }
            return out;
        } catch (SQLException e) {
            if (isUndefinedTable(e)) {
                return null;
            }
            throw e;
        }
    }

    private static boolean isUndefinedTable(SQLException e) {
        String state = e.getSQLState();
        if ("42P01".equals(state)) {
            return true;
        }
        String msg = e.getMessage();
        return msg != null && (msg.contains("does not exist") || msg.contains("not exist"))
                && (msg.contains("relation") || msg.contains("table"));
    }

    private static StateRows.Kind kindFor(String tableName, String manifestName, int jdbcType) {
        String money = tableName + "." + manifestName.toLowerCase(Locale.ROOT);
        if (MONEY_COLUMNS.contains(money)) {
            if (jdbcType == Types.BINARY || jdbcType == Types.VARBINARY
                    || jdbcType == Types.LONGVARBINARY || jdbcType == Types.BLOB) {
                return StateRows.Kind.BYTES;
            }
            return StateRows.Kind.BIGINT;
        }
        return switch (jdbcType) {
            case Types.BIGINT -> StateRows.Kind.I64;
            case Types.INTEGER, Types.SMALLINT, Types.TINYINT -> StateRows.Kind.I32;
            case Types.BOOLEAN, Types.BIT -> StateRows.Kind.BOOL;
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB ->
                    StateRows.Kind.BYTES;
            case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR,
                    Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB -> StateRows.Kind.TEXT;
            case Types.NUMERIC, Types.DECIMAL -> StateRows.Kind.DECIMAL;
            default -> throw new RowSourceException("unsupported SQL type " + jdbcType
                    + " for " + tableName + "." + manifestName);
        };
    }

    private static Object readValue(String tableName, ResultSet rs, int index, ResolvedColumn c)
            throws SQLException {
        StateRows.Column column = c.column();
        Object value;
        switch (column.kind()) {
            case I64 -> {
                long v = rs.getLong(index);
                value = rs.wasNull() ? null : v;
            }
            case I32 -> {
                int v = rs.getInt(index);
                value = rs.wasNull() ? null : v;
            }
            case BOOL -> {
                boolean v = rs.getBoolean(index);
                value = rs.wasNull() ? null : v;
            }
            case BYTES -> value = rs.getBytes(index);
            case TEXT -> value = rs.getString(index);
            case BIGINT -> {
                BigDecimal decimal = rs.getBigDecimal(index);
                if (decimal == null) {
                    value = null;
                } else {
                    try {
                        value = decimal.toBigIntegerExact();
                    } catch (ArithmeticException e) {
                        throw new RowSourceException("non-integer __MONEY__ value for "
                                + tableName + "." + column.name(), e);
                    }
                }
            }
            case DECIMAL -> value = rs.getBigDecimal(index);
            default -> throw new RowSourceException("unknown column kind for " + tableName + "."
                    + column.name());
        }
        if (value == null && !column.nullable()) {
            throw new RowSourceException("non-null column " + tableName + "."
                    + column.name() + " is null");
        }
        return value;
    }

    private interface BoundValue {
        void apply(PreparedStatement ps, int index) throws SQLException;
    }

    private static void appendFilter(String tableName, List<ResolvedColumn> all, RowFilter filter,
            List<String> predicates, List<BoundValue> binds) {
        if (filter == null || filter.isEmpty()) {
            return;
        }
        if (filter.ownerColumn != null && filter.ownerHashes != null
                && !filter.ownerHashes.isEmpty()) {
            ResolvedColumn owner = findColumn(all, filter.ownerColumn);
            if (owner != null) {
                StateRows.Kind kind = owner.column().kind();
                if (kind == StateRows.Kind.BYTES) {
                    StringBuilder in = new StringBuilder();
                    in.append(quote(owner.db().actualName())).append(" IN (");
                    List<Sha256Hash> hashes = new ArrayList<>(filter.ownerHashes);
                    hashes.sort((a, b) -> a.toString().compareTo(b.toString()));
                    for (int i = 0; i < hashes.size(); i++) {
                        if (i > 0) {
                            in.append(", ");
                        }
                        in.append('?');
                        byte[] bytes = hashes.get(i).getBytes();
                        binds.add((ps, idx) -> ps.setBytes(idx, bytes));
                    }
                    in.append(')');
                    predicates.add(in.toString());
                } else if (kind == StateRows.Kind.TEXT) {
                    StringBuilder in = new StringBuilder();
                    in.append("LOWER(").append(quote(owner.db().actualName())).append(") IN (");
                    List<Sha256Hash> hashes = new ArrayList<>(filter.ownerHashes);
                    hashes.sort((a, b) -> a.toString().compareTo(b.toString()));
                    for (int i = 0; i < hashes.size(); i++) {
                        if (i > 0) {
                            in.append(", ");
                        }
                        in.append('?');
                        String hex = hashes.get(i).toString().toLowerCase(Locale.ROOT);
                        binds.add((ps, idx) -> ps.setString(idx, hex));
                    }
                    in.append(')');
                    predicates.add(in.toString());
                } else {
                    throw new RowSourceException("owner pushdown column " + tableName + "."
                            + filter.ownerColumn + " is not BYTEA/TEXT");
                }
            }
            // A filter column outside the manifest is a caller error and fails closed.
            if (owner == null) {
                throw new RowSourceException("owner pushdown column " + filter.ownerColumn
                        + " is not a manifest column of " + tableName);
            }
        }
        if (filter.chainlengthColumn != null && filter.chainlengthAtLeast != null) {
            ResolvedColumn cl = findColumn(all, filter.chainlengthColumn);
            if (cl == null) {
                throw new RowSourceException("chainlength pushdown column "
                        + filter.chainlengthColumn + " is not a manifest column of " + tableName);
            }
            StateRows.Kind kind = cl.column().kind();
            if (kind != StateRows.Kind.I64 && kind != StateRows.Kind.I32
                    && kind != StateRows.Kind.BIGINT) {
                throw new RowSourceException("chainlength pushdown column " + tableName + "."
                        + filter.chainlengthColumn + " is not numeric");
            }
            predicates.add(quote(cl.db().actualName()) + " >= ?");
            long bound = filter.chainlengthAtLeast;
            if (kind == StateRows.Kind.BIGINT) {
                BigInteger big = BigInteger.valueOf(bound);
                binds.add((ps, idx) -> ps.setBigDecimal(idx, new BigDecimal(big)));
            } else {
                binds.add((ps, idx) -> ps.setLong(idx, bound));
            }
        }
    }

    private static ResolvedColumn findColumn(List<ResolvedColumn> all, String manifestName) {
        for (ResolvedColumn c : all) {
            if (c.column().name().equalsIgnoreCase(manifestName)) {
                return c;
            }
        }
        return null;
    }

    private static String quote(String identifier) {
        if (identifier == null || identifier.isEmpty()
                || !identifier.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new RowSourceException("invalid SQL identifier " + identifier);
        }
        return "\"" + identifier + "\"";
    }
}
