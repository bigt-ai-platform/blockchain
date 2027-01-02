package net.bigtai.store;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateRows;

/**
 * Strict A.1 decoder and transactional PostgreSQL writer for an A.8 table
 * domain staged by snapshot import.
 *
 * <p>The staged leaf key and value are decoded from the exact manifest columns
 * in {@link CoverageEntries}, using the same JDBC-derived column kinds and
 * nullability that {@link PostgreSQLSnapshotStateRowSource} uses when it
 * produces the leaves. The decoder rejects unknown domains, non-Import
 * table domains, missing manifest columns, trailing bytes, non-canonical
 * text/decimal/BigInteger encodings, malformed ROW_HASH keys and unaccounted
 * physical columns before any live row is touched.</p>
 *
 * <p>Columns excluded from the state root (mutable local flags, wall-clock
 * columns, serial ids and derived helpers) are never decoded from the leaf.
 * Each supported Include table has an explicit, justified rule for its
 * excluded physical columns; a NOT NULL excluded column without a justified
 * value fails closed rather than inventing consensus state.</p>
 */
final class SnapshotTableDomainWriter {

    /** SQL/__MONEY__ columns whose canonical kind is BigInteger bytes. */
    private static final Set<String> MONEY_COLUMNS = Set.of(
            "matching.price", "matching.executedquantity",
            "orders.offercoinvalue", "orders.targetcoinvalue", "orders.price");

    private static final Map<String, CoverageEntry> TABLE_ENTRIES = tableEntries();

    private SnapshotTableDomainWriter() {
    }

    private static Map<String, CoverageEntry> tableEntries() {
        Map<String, CoverageEntry> out = new HashMap<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_TABLE) {
                out.put(e.name(), e);
            }
        }
        return Map.copyOf(out);
    }

    /** True when this domain is an A.8 Include table with a staged row writer. */
    static boolean supports(String domain) {
        CoverageEntry entry = TABLE_ENTRIES.get(domain);
        return entry != null && isImportableTable(entry);
    }

    /** True when the live table exists in the current schema. */
    static boolean tableExists(Connection connection, String table) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT 1 FROM information_schema.tables"
                        + " WHERE table_schema = current_schema()"
                        + " AND lower(table_name) = lower(?) LIMIT 1")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean isImportableTable(CoverageEntry entry) {
        // `pos_state` is the container entry; its leaves use pos_state:<service>.
        if ("pos_state".equals(entry.name())) {
            return false;
        }
        return entry.classCode() == CoverageEntry.CLASS_INCLUDE
                || entry.classCode() == CoverageEntry.CLASS_MIXED;
    }

    // ------------------------------------------------------------------
    // Planning (no live mutation)
    // ------------------------------------------------------------------

    static TablePlan plan(Connection connection, String domain, List<StagedRow> rows)
            throws BlockStoreException {
        CoverageEntry entry = TABLE_ENTRIES.get(domain);
        if (entry == null) {
            throw new BlockStoreException("unknown table domain " + domain);
        }
        if ("pos_state".equals(entry.name())) {
            throw new BlockStoreException(
                    "table domain pos_state is a container; use pos_state:<service>");
        }
        if (!isImportableTable(entry)) {
            throw new BlockStoreException("table domain " + domain
                    + " is not an Include/Mixed state table (classCode="
                    + entry.classCode() + ")");
        }
        if (!domain.equals(entry.domainTag())) {
            throw new BlockStoreException("table domain " + domain
                    + " does not match manifest domain tag " + entry.domainTag());
        }
        List<DbColumn> physical = readPhysicalColumns(connection, domain);
        Map<String, DbColumn> physicalByName = new LinkedHashMap<>();
        for (DbColumn db : physical) {
            if (physicalByName.put(db.nameLower(), db) != null) {
                throw new BlockStoreException("duplicate live column " + db.actualName()
                        + " in table " + domain);
            }
        }
        List<ResolvedColumn> keyColumns = resolveColumns(domain, entry.keyColumns(),
                physicalByName, true);
        List<ResolvedColumn> includedColumns = resolveColumns(domain, entry.includedColumns(),
                physicalByName, false);
        boolean rowHash = entry.keyEncoding().toUpperCase(Locale.ROOT).contains("ROW_HASH");
        Map<String, ExcludedRule> rules = excludedRules(domain);

        Set<String> manifestLower = new HashSet<>();
        if (rowHash) {
            // ROW_HASH entries repeat the included columns in keyColumns in the
            // A.8 manifest; the leaf key is the hash of the value encoding.
            if (!columnNames(keyColumns).equals(columnNames(includedColumns))) {
                throw new BlockStoreException("ROW_HASH manifest key/included columns"
                        + " disagree for " + domain);
            }
            addManifestNames(domain, manifestLower, includedColumns, "included");
        } else {
            addManifestNames(domain, manifestLower, keyColumns, "key");
            addManifestNames(domain, manifestLower, includedColumns, "included");
        }
        for (String ruleColumn : rules.keySet()) {
            if (manifestLower.contains(ruleColumn)) {
                throw new BlockStoreException("excluded-column rule for " + domain + "."
                        + ruleColumn + " overlaps a manifest column");
            }
        }
        for (DbColumn db : physical) {
            if (!manifestLower.contains(db.nameLower()) && !rules.containsKey(db.nameLower())) {
                throw new BlockStoreException("live column " + domain + "." + db.actualName()
                        + " is neither a manifest column nor has an explicit excluded-column rule");
            }
        }

        List<DbColumn> insertColumns = new ArrayList<>();
        List<ExcludedRule> insertRules = new ArrayList<>();
        for (DbColumn db : physical) {
            ExcludedRule rule = rules.get(db.nameLower());
            if (rule != null && rule.kind == RuleKind.OMIT) {
                if (!hasDefaultOrIdentity(connection, domain, db.actualName())) {
                    throw new BlockStoreException("excluded serial column " + domain + "."
                            + db.actualName() + " has no database default");
                }
                continue;
            }
            insertColumns.add(db);
            insertRules.add(manifestLower.contains(db.nameLower()) ? null : rule);
        }

        ResolvedTable table = new ResolvedTable(domain, entry, rowHash, keyColumns,
                includedColumns, physical, manifestLower, rules);
        List<List<Object>> insertRows = new ArrayList<>(rows.size());
        Set<String> seenKeys = new HashSet<>();
        for (StagedRow row : rows) {
            DecodedRow decoded = decodeRow(table, row);
            if (!rowHash) {
                String identity = canonicalIdentity(keyColumns, decoded.columns);
                if (!seenKeys.add(identity)) {
                    throw new BlockStoreException("duplicate decoded key for " + domain);
                }
            }
            List<Object> values = new ArrayList<>(insertColumns.size());
            for (int i = 0; i < insertColumns.size(); i++) {
                DbColumn db = insertColumns.get(i);
                Object value;
                ExcludedRule rule = insertRules.get(i);
                if (rule == null) {
                    value = decoded.columns.get(db.nameLower());
                } else {
                    value = rule.resolve(decoded.columns);
                    if (value == null && !db.nullable()) {
                        throw new BlockStoreException("NOT NULL excluded column " + domain + "."
                                + db.actualName() + " has no justified value");
                    }
                }
                values.add(value);
            }
            insertRows.add(values);
        }
        return new TablePlan(domain, insertColumns, insertRows);
    }

    private static void addManifestNames(String table, Set<String> target,
            List<ResolvedColumn> columns, String side) throws BlockStoreException {
        for (ResolvedColumn c : columns) {
            String lower = c.column().name().toLowerCase(Locale.ROOT);
            if (!target.add(lower)) {
                throw new BlockStoreException("duplicate manifest " + side + " column "
                        + table + "." + c.column().name());
            }
        }
    }

    private static List<String> columnNames(List<ResolvedColumn> columns) {
        List<String> names = new ArrayList<>(columns.size());
        for (ResolvedColumn c : columns) {
            names.add(c.column().name());
        }
        return names;
    }

    private static String canonicalIdentity(List<ResolvedColumn> keyColumns,
            Map<String, Object> columns) throws BlockStoreException {
        StateCodec.Writer w = new StateCodec.Writer();
        for (ResolvedColumn rc : keyColumns) {
            Object value = columns.get(rc.column().name().toLowerCase(Locale.ROOT));
            writeCanonicalIdentity(w, rc.column(), value);
        }
        return hex(w.toBytes());
    }

    private static void writeCanonicalIdentity(StateCodec.Writer w, StateRows.Column column,
            Object value) throws BlockStoreException {
        if (value == null) {
            throw new BlockStoreException("null key column " + column.name());
        }
        switch (column.kind()) {
            case I64 -> w.i64(((Number) value).longValue());
            case I32 -> w.u8((((Number) value).intValue() >>> 24) & 0xFF)
                    .u8((((Number) value).intValue() >>> 16) & 0xFF)
                    .u8((((Number) value).intValue() >>> 8) & 0xFF)
                    .u8(((Number) value).intValue() & 0xFF);
            case BOOL -> w.bool((Boolean) value);
            case BYTES -> w.bytes((byte[]) value);
            case TEXT -> w.str((String) value);
            case BIGINT -> w.bigInt((BigInteger) value);
            case DECIMAL -> w.str(((BigDecimal) value).toPlainString());
            default -> throw new BlockStoreException("unsupported key kind " + column.kind());
        }
    }

    // ------------------------------------------------------------------
    // Live apply
    // ------------------------------------------------------------------

    static final class TablePlan {
        private final String table;
        private final List<DbColumn> columns;
        private final List<List<Object>> rows;

        private TablePlan(String table, List<DbColumn> columns, List<List<Object>> rows) {
            this.table = table;
            this.columns = List.copyOf(columns);
            this.rows = List.copyOf(rows);
        }

        void apply(Connection connection) throws SQLException, BlockStoreException {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM " + quote(table))) {
                delete.executeUpdate();
            }
            if (columns.isEmpty() || rows.isEmpty()) {
                return;
            }
            StringBuilder sql = new StringBuilder("INSERT INTO ").append(quote(table))
                    .append(" (");
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append(quote(columns.get(i).actualName()));
            }
            sql.append(") VALUES (");
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append('?');
            }
            sql.append(')');
            try (PreparedStatement insert = connection.prepareStatement(sql.toString())) {
                for (List<Object> row : rows) {
                    for (int i = 0; i < columns.size(); i++) {
                        bind(insert, i + 1, columns.get(i), row.get(i));
                    }
                    insert.addBatch();
                }
                insert.executeBatch();
            }
        }
    }

    private static void bind(PreparedStatement ps, int index, DbColumn db, Object value)
            throws SQLException, BlockStoreException {
        if (value == null) {
            ps.setNull(index, db.jdbcType());
            return;
        }
        if (value instanceof byte[] bytes) {
            ps.setBytes(index, bytes);
            return;
        }
        if (value instanceof String text) {
            ps.setString(index, text);
            return;
        }
        if (value instanceof Boolean bool) {
            ps.setBoolean(index, bool);
            return;
        }
        if (value instanceof Integer integer) {
            ps.setInt(index, integer);
            return;
        }
        if (value instanceof Long lng) {
            ps.setLong(index, lng);
            return;
        }
        if (value instanceof BigInteger big) {
            if (db.jdbcType() == Types.NUMERIC || db.jdbcType() == Types.DECIMAL) {
                ps.setBigDecimal(index, new BigDecimal(big));
                return;
            }
            if (db.jdbcType() == Types.BIGINT) {
                try {
                    ps.setLong(index, big.longValueExact());
                } catch (ArithmeticException e) {
                    throw new BlockStoreException("value for " + db.actualName()
                            + " overflows bigint", e);
                }
                return;
            }
            throw new BlockStoreException("cannot bind BigInteger to column "
                    + db.actualName() + " of SQL type " + db.jdbcType());
        }
        if (value instanceof BigDecimal decimal) {
            ps.setBigDecimal(index, decimal);
            return;
        }
        if (value instanceof UUID uuid) {
            ps.setObject(index, uuid);
            return;
        }
        throw new BlockStoreException("unsupported bind value " + value.getClass().getName()
                + " for column " + db.actualName());
    }

    // ------------------------------------------------------------------
    // Schema resolution
    // ------------------------------------------------------------------

    private record DbColumn(String actualName, String nameLower, int jdbcType,
            boolean nullable) {
    }

    private record ResolvedColumn(StateRows.Column column, DbColumn db) {
    }

    private record DecodedRow(Map<String, Object> columns) {
    }

    private record ResolvedTable(String table, CoverageEntry entry, boolean rowHash,
            List<ResolvedColumn> keyColumns, List<ResolvedColumn> includedColumns,
            List<DbColumn> physicalColumns, Set<String> manifestLower,
            Map<String, ExcludedRule> excludedRules) {
    }

    private static List<DbColumn> readPhysicalColumns(Connection connection, String table)
            throws BlockStoreException {
        try (Statement st = connection.createStatement();
                ResultSet rs = st.executeQuery("SELECT * FROM " + quote(table) + " LIMIT 0")) {
            ResultSetMetaData md = rs.getMetaData();
            List<DbColumn> columns = new ArrayList<>(md.getColumnCount());
            for (int i = 1; i <= md.getColumnCount(); i++) {
                String actual = md.getColumnName(i);
                columns.add(new DbColumn(actual, actual.toLowerCase(Locale.ROOT),
                        md.getColumnType(i),
                        md.isNullable(i) != ResultSetMetaData.columnNoNulls));
            }
            return columns;
        } catch (SQLException e) {
            if (isUndefinedTable(e)) {
                throw new BlockStoreException("live table " + table
                        + " is absent for staged domain " + table, e);
            }
            throw new BlockStoreException("cannot inspect live table " + table, e);
        }
    }

    private static List<ResolvedColumn> resolveColumns(String table, List<String> names,
            Map<String, DbColumn> physical, boolean key) throws BlockStoreException {
        List<ResolvedColumn> out = new ArrayList<>(names.size());
        for (String name : names) {
            String lower = name.toLowerCase(Locale.ROOT);
            DbColumn db = physical.get(lower);
            if (db == null) {
                throw new BlockStoreException("manifest " + (key ? "key" : "included")
                        + " column " + table + "." + name
                        + " is absent from the live table");
            }
            StateRows.Kind kind = kindFor(table, name, db.jdbcType());
            out.add(new ResolvedColumn(new StateRows.Column(name, kind, db.nullable()), db));
        }
        return out;
    }

    private static StateRows.Kind kindFor(String table, String manifestName, int jdbcType)
            throws BlockStoreException {
        String money = table + "." + manifestName.toLowerCase(Locale.ROOT);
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
            default -> throw new BlockStoreException("unsupported SQL type " + jdbcType
                    + " for " + table + "." + manifestName);
        };
    }

    private static boolean hasDefaultOrIdentity(Connection connection, String table,
            String actualColumn) throws BlockStoreException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT column_default, is_identity FROM information_schema.columns"
                        + " WHERE table_schema = current_schema()"
                        + " AND lower(table_name) = lower(?) AND lower(column_name) = lower(?)")) {
            ps.setString(1, table);
            ps.setString(2, actualColumn);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
                String def = rs.getString(1);
                String identity = rs.getString(2);
                return (def != null && !def.isEmpty())
                        || "YES".equalsIgnoreCase(identity);
            }
        } catch (SQLException e) {
            throw new BlockStoreException("cannot inspect default of " + table + "."
                    + actualColumn, e);
        }
    }

    // ------------------------------------------------------------------
    // Strict decoding
    // ------------------------------------------------------------------

    private static DecodedRow decodeRow(ResolvedTable table, StagedRow row)
            throws BlockStoreException {
        try {
            Map<String, Object> columns = new LinkedHashMap<>();
            if (table.rowHash) {
                StateCodec.Reader valueReader = new StateCodec.Reader(row.leafValue);
                List<Object> included = decodeValueColumns(table.includedColumns, valueReader);
                valueReader.requireFinished();
                if (row.leafKey == null || row.leafKey.length != 32) {
                    throw new StateCodec.MalformedEncodingException(
                            "ROW_HASH key must be 32 bytes");
                }
                byte[] expected = StateCodec.domainHash("BIGT-ROW-V1", row.leafValue);
                if (!Arrays.equals(expected, row.leafKey)) {
                    throw new StateCodec.MalformedEncodingException(
                            "ROW_HASH key does not match canonical value");
                }
                for (int i = 0; i < table.includedColumns.size(); i++) {
                    columns.put(table.includedColumns.get(i).column().name()
                            .toLowerCase(Locale.ROOT), included.get(i));
                }
            } else {
                StateCodec.Reader keyReader = new StateCodec.Reader(row.leafKey);
                List<Object> keys = decodeKeyColumns(table.table, table.keyColumns, keyReader);
                keyReader.requireFinished();
                StateCodec.Reader valueReader = new StateCodec.Reader(row.leafValue);
                List<Object> included = decodeValueColumns(table.includedColumns, valueReader);
                valueReader.requireFinished();
                for (int i = 0; i < table.keyColumns.size(); i++) {
                    columns.put(table.keyColumns.get(i).column().name()
                            .toLowerCase(Locale.ROOT), keys.get(i));
                }
                for (int i = 0; i < table.includedColumns.size(); i++) {
                    columns.put(table.includedColumns.get(i).column().name()
                            .toLowerCase(Locale.ROOT), included.get(i));
                }
            }
            return new DecodedRow(columns);
        } catch (StateCodec.MalformedEncodingException e) {
            throw new BlockStoreException("malformed " + row.domain
                    + " staged row: " + e.getMessage(), e);
        }
    }

    private static List<Object> decodeKeyColumns(String table, List<ResolvedColumn> columns,
            StateCodec.Reader reader) {
        List<Object> out = new ArrayList<>(columns.size());
        for (int i = 0; i < columns.size(); i++) {
            ResolvedColumn rc = columns.get(i);
            StateRows.Column column = rc.column();
            boolean last = i == columns.size() - 1;
            switch (column.kind()) {
                case I64 -> out.add(reader.i64());
                case I32 -> out.add(readI32(reader));
                case BOOL -> out.add(reader.bool());
                case BYTES -> out.add(readKeyBytes(table, column, reader, last));
                case TEXT -> out.add(readStrictText(reader));
                case BIGINT -> {
                    if (!last) {
                        throw new StateCodec.MalformedEncodingException(
                                "variable-width BIGINT key column must be last: "
                                        + table + "." + column.name());
                    }
                    out.add(parseCanonicalBigInt(reader.raw(reader.remaining())));
                }
                case DECIMAL -> out.add(parseCanonicalDecimal(readStrictText(reader)));
                default -> throw new StateCodec.MalformedEncodingException(
                        "unsupported key kind " + column.kind());
            }
        }
        return out;
    }

    private static byte[] readKeyBytes(String table, StateRows.Column column,
            StateCodec.Reader reader, boolean last) {
        if (last) {
            byte[] all = reader.raw(reader.remaining());
            if ("stake_deposits".equals(table)
                    && "pubkey".equalsIgnoreCase(column.name())) {
                if (all.length == 0) {
                    throw new StateCodec.MalformedEncodingException(
                            "empty stake_deposits pubkey key");
                }
                return all;
            }
            if (all.length != 32) {
                throw new StateCodec.MalformedEncodingException("key column " + table
                        + "." + column.name() + " must be 32 bytes, got " + all.length);
            }
            return all;
        }
        return reader.raw(32);
    }

    private static List<Object> decodeValueColumns(List<ResolvedColumn> columns,
            StateCodec.Reader reader) {
        List<Object> out = new ArrayList<>(columns.size());
        for (ResolvedColumn rc : columns) {
            StateRows.Column column = rc.column();
            if (column.nullable()) {
                int tag = reader.u8();
                if (tag == 0) {
                    out.add(null);
                    continue;
                }
                if (tag != 1) {
                    throw new StateCodec.MalformedEncodingException(
                            "non-canonical null tag " + tag + " for " + column.name());
                }
            }
            switch (column.kind()) {
                case I64 -> out.add(reader.i64());
                case I32 -> out.add(readI32(reader));
                case BOOL -> out.add(reader.bool());
                case BYTES -> out.add(reader.bytes());
                case TEXT -> out.add(readStrictText(reader));
                case BIGINT -> out.add(parseCanonicalBigInt(reader.bytes()));
                case DECIMAL -> out.add(parseCanonicalDecimal(readStrictText(reader)));
                default -> throw new StateCodec.MalformedEncodingException(
                        "unsupported value kind " + column.kind());
            }
        }
        return out;
    }

    private static int readI32(StateCodec.Reader reader) {
        long b0 = reader.u8();
        long b1 = reader.u8();
        long b2 = reader.u8();
        long b3 = reader.u8();
        return (int) ((b0 << 24) | (b1 << 16) | (b2 << 8) | b3);
    }

    private static String readStrictText(StateCodec.Reader reader) {
        byte[] raw = reader.bytes();
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        String text;
        try {
            text = decoder.decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException e) {
            throw new StateCodec.MalformedEncodingException("invalid UTF-8 text");
        }
        if (!Arrays.equals(text.getBytes(StandardCharsets.UTF_8), raw)) {
            throw new StateCodec.MalformedEncodingException("non-canonical UTF-8 text");
        }
        if (text.indexOf('\0') >= 0) {
            throw new StateCodec.MalformedEncodingException("text contains NUL");
        }
        return text;
    }

    private static BigInteger parseCanonicalBigInt(byte[] raw) {
        if (raw == null || raw.length == 0) {
            throw new StateCodec.MalformedEncodingException("empty BigInteger encoding");
        }
        BigInteger value = new BigInteger(raw);
        if (!Arrays.equals(value.toByteArray(), raw)) {
            throw new StateCodec.MalformedEncodingException(
                    "non-canonical BigInteger encoding");
        }
        return value;
    }

    private static BigDecimal parseCanonicalDecimal(String text) {
        if (text.isEmpty()) {
            throw new StateCodec.MalformedEncodingException("empty decimal encoding");
        }
        BigDecimal value;
        try {
            value = new BigDecimal(text);
        } catch (NumberFormatException e) {
            throw new StateCodec.MalformedEncodingException("malformed decimal " + text);
        }
        String canonical = value.stripTrailingZeros().toPlainString();
        if ("-0".equals(canonical)) {
            canonical = "0";
        }
        if (!canonical.equals(text)) {
            throw new StateCodec.MalformedEncodingException(
                    "non-canonical decimal " + text + " (canonical " + canonical + ")");
        }
        return value;
    }

    // ------------------------------------------------------------------
    // Excluded-column rules (Appendix A.2/A.3/A.6)
    // ------------------------------------------------------------------

    private enum RuleKind {
        CONSTANT, NULL_VALUE, OMIT, DERIVED
    }

    @FunctionalInterface
    private interface ExcludedDeriver {
        Object derive(Map<String, Object> row) throws BlockStoreException;
    }

    private static final class ExcludedRule {
        private final RuleKind kind;
        private final Object constant;
        private final ExcludedDeriver deriver;

        private ExcludedRule(RuleKind kind, Object constant, ExcludedDeriver deriver) {
            this.kind = kind;
            this.constant = constant;
            this.deriver = deriver;
        }

        static ExcludedRule constant(Object value) {
            return new ExcludedRule(RuleKind.CONSTANT, value, null);
        }

        static ExcludedRule nullValue() {
            return new ExcludedRule(RuleKind.NULL_VALUE, null, null);
        }

        static ExcludedRule omit() {
            return new ExcludedRule(RuleKind.OMIT, null, null);
        }

        static ExcludedRule derived(ExcludedDeriver deriver) {
            return new ExcludedRule(RuleKind.DERIVED, null, deriver);
        }

        Object resolve(Map<String, Object> row) throws BlockStoreException {
            return switch (kind) {
                case CONSTANT -> constant;
                case NULL_VALUE -> null;
                case DERIVED -> deriver.derive(row);
                case OMIT -> throw new BlockStoreException("omitted column has no value");
            };
        }
    }

    private static Map<String, ExcludedRule> excludedRules(String table)
            throws BlockStoreException {
        Map<String, ExcludedRule> rules = new LinkedHashMap<>();
        switch (table) {
            case "anchor" -> rules.put("confirmed", ExcludedRule.constant(true));
            case "blocks" -> {
                // Snapshot leaves carry headers/metadata only; zero-length block
                // bytes are the store's pruned-body marker (isPrunedBytes).
                rules.put("block", ExcludedRule.constant(new byte[0]));
                rules.put("chainlengthlastupdate", ExcludedRule.constant(0L));
                // Imported rows pass the at-C ancestry predicate, so the local
                // validation flags can be materialised as confirmed/fully solid.
                rules.put("confirmed", ExcludedRule.constant(true));
                rules.put("solid", ExcludedRule.constant(2L));
                rules.put("inserttime", ExcludedRule.constant(0L));
            }
            case "contractevent" -> rules.put("confirmed", ExcludedRule.constant(true));
            case "contracteventcancel" -> rules.put("confirmed", ExcludedRule.constant(true));
            case "contractresult" -> rules.put("confirmed", ExcludedRule.constant(true));
            case "evm_receipt" -> rules.put("inserttime", ExcludedRule.constant(0L));
            case "matching" -> rules.put("id", ExcludedRule.omit());
            case "multisignaddress" -> rules.put("id", ExcludedRule.omit());
            case "paymultisignaddress" -> rules.put("id", ExcludedRule.omit());
            case "userdata" -> rules.put("id", ExcludedRule.omit());
            case "ordercancel" -> rules.put("confirmed", ExcludedRule.constant(true));
            case "orderresult" -> {
                rules.put("confirmed", ExcludedRule.constant(true));
                rules.put("inserttime", ExcludedRule.constant(0L));
            }
            case "orders" -> rules.put("confirmed", ExcludedRule.constant(true));
            case "outputs" -> {
                rules.put("confirmed", ExcludedRule.constant(true));
                rules.put("spendpending", ExcludedRule.constant(false));
                rules.put("spendpendingtime", ExcludedRule.nullValue());
                rules.put("spendpendingtxhash", ExcludedRule.nullValue());
            }
            case "security_snapshot" -> rules.put("createdtime", ExcludedRule.constant(0L));
            case "stake_deposits" -> {
                rules.put("id", ExcludedRule.omit());
                rules.put("pubkey_md5", ExcludedRule.derived(row -> {
                    Object pubkey = row.get("pubkey");
                    if (!(pubkey instanceof byte[] bytes) || bytes.length == 0) {
                        throw new BlockStoreException(
                                "stake_deposits pubkey is required for derived pubkey_md5");
                    }
                    return UUID.nameUUIDFromBytes(bytes);
                }));
            }
            case "tokens" -> rules.put("confirmed", ExcludedRule.constant(true));
            case "txreward" -> rules.put("confirmed", ExcludedRule.constant(true));
            // Tables with no excluded physical columns.
            case "multisign", "outputsmulti", "paymultisign", "security_entitlement",
                    "social_group_ops", "spend_index", "stake_bond_burns", "stake_bonds",
                    "vault" -> {
            }
            default -> throw new BlockStoreException(
                    "no excluded-column rules for table domain " + table);
        }
        return Map.copyOf(rules);
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private static boolean isUndefinedTable(SQLException e) {
        String state = e.getSQLState();
        if ("42P01".equals(state)) {
            return true;
        }
        String message = e.getMessage();
        return message != null && (message.contains("does not exist") || message.contains("not exist"))
                && (message.contains("relation") || message.contains("table"));
    }

    private static String quote(String identifier) {
        if (identifier == null || identifier.isEmpty()
                || !identifier.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("invalid SQL identifier " + identifier);
        }
        return "\"" + identifier + "\"";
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
