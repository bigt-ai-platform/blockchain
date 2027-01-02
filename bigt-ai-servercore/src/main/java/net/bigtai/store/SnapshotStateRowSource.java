package net.bigtai.store;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.StateRows;

/**
 * Read-only capability seam for the live state-at-C collector (A.1/A.2/A.6).
 *
 * <p>This is deliberately <em>not</em> on {@link BlockStoreInterface}: only a
 * store that can enumerate the manifest's Include tables through one JDBC
 * connection implements it. The collector asks for the exact manifest columns
 * of one Include table at a time and receives typed values plus JDBC-derived
 * column kinds; no mutable local flag ({@code confirmed}, {@code solid},
 * {@code spendpending*}, surrogate ids or wall-clock columns) is ever
 * requested.</p>
 *
 * <p>Pushdown filters are optional optimizations. A source may return the
 * unfiltered table; the collector always applies the canonical A.6/A.7
 * predicate itself. A source must never silently drop a row outside the
 * caller's pushdown filter: matching rows are returned and non-matching rows
 * may be skipped.</p>
 */
public interface SnapshotStateRowSource extends AutoCloseable {

    /** Thrown when the source cannot serve a manifest table/column (fail closed). */
    final class RowSourceException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public RowSourceException(String message) {
            super(message);
        }

        public RowSourceException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Optional pushdown filter for one table read. Both constraints (when
     * present) are ANDed. Identifiers are manifest column names and are
     * validated by the source; an unknown filter column fails closed.
     */
    final class RowFilter {
        private static final RowFilter NONE = new RowFilter(null, null, null, null);

        public final String ownerColumn;
        public final Set<Sha256Hash> ownerHashes;
        public final String chainlengthColumn;
        public final Long chainlengthAtLeast;

        private RowFilter(String ownerColumn, Set<Sha256Hash> ownerHashes,
                String chainlengthColumn, Long chainlengthAtLeast) {
            this.ownerColumn = ownerColumn;
            this.ownerHashes = ownerHashes == null
                    ? null
                    : Collections.unmodifiableSet(Set.copyOf(ownerHashes));
            this.chainlengthColumn = chainlengthColumn;
            this.chainlengthAtLeast = chainlengthAtLeast;
        }

        public static RowFilter none() {
            return NONE;
        }

        public static RowFilter ownerIn(String column, Set<Sha256Hash> hashes) {
            if (column == null || column.isEmpty()) {
                throw new IllegalArgumentException("owner column is required");
            }
            if (hashes == null || hashes.isEmpty()) {
                return NONE;
            }
            return new RowFilter(column, hashes, null, null);
        }

        public static RowFilter chainlengthAtLeast(String column, long bound) {
            if (column == null || column.isEmpty()) {
                throw new IllegalArgumentException("chainlength column is required");
            }
            return new RowFilter(null, null, column, bound);
        }

        public RowFilter and(RowFilter other) {
            if (other == null) {
                return this;
            }
            return new RowFilter(
                    other.ownerColumn != null ? other.ownerColumn : this.ownerColumn,
                    other.ownerHashes != null ? other.ownerHashes : this.ownerHashes,
                    other.chainlengthColumn != null ? other.chainlengthColumn : this.chainlengthColumn,
                    other.chainlengthAtLeast != null ? other.chainlengthAtLeast : this.chainlengthAtLeast);
        }

        public boolean isEmpty() {
            return ownerColumn == null && chainlengthColumn == null;
        }
    }

    /** One row's typed values in manifest column order (key values, included values). */
    final class Row {
        public final List<Object> keyValues;
        public final List<Object> includedValues;

        public Row(List<Object> keyValues, List<Object> includedValues) {
            // Column values may legitimately be null for nullable manifest columns;
            // List.copyOf forbids nulls, so keep an unmodifiable array-backed copy.
            this.keyValues = keyValues == null ? List.of()
                    : Collections.unmodifiableList(new ArrayList<>(keyValues));
            this.includedValues = includedValues == null ? List.of()
                    : Collections.unmodifiableList(new ArrayList<>(includedValues));
        }
    }

    /** The resolved manifest columns and rows of one table. */
    final class TableSnapshot {
        public final String table;
        public final boolean present;
        public final List<StateRows.Column> keyColumns;
        public final List<StateRows.Column> includedColumns;
        public final List<Row> rows;

        public TableSnapshot(String table, boolean present, List<StateRows.Column> keyColumns,
                List<StateRows.Column> includedColumns, List<Row> rows) {
            if (table == null || table.isEmpty()) {
                throw new IllegalArgumentException("table is required");
            }
            this.table = table;
            this.present = present;
            this.keyColumns = keyColumns == null ? List.of() : List.copyOf(keyColumns);
            this.includedColumns = includedColumns == null ? List.of() : List.copyOf(includedColumns);
            this.rows = rows == null ? List.of() : List.copyOf(rows);
            for (Row row : this.rows) {
                if (row.keyValues.size() != this.keyColumns.size()
                        || row.includedValues.size() != this.includedColumns.size()) {
                    throw new RowSourceException("row shape mismatch for table " + table);
                }
            }
        }

        public static TableSnapshot absent(String table) {
            return new TableSnapshot(table, false, List.of(), List.of(), List.of());
        }
    }

    /**
     * Reads the exact manifest columns of one Include table (key columns first,
     * then included columns in manifest order). Returns {@code present=false}
     * when the physical table is absent so the collector can decide between a
     * signed-module Drop and a fail-closed core-table error.
     */
    TableSnapshot readTable(String tableName, RowFilter filter) throws BlockStoreException;

    default TableSnapshot readTable(String tableName) throws BlockStoreException {
        return readTable(tableName, RowFilter.none());
    }

    /**
     * Schema-only presence probe: {@code true} when the physical manifest table
     * exists in this store. Used to decide which A.8 modules a chain provisions
     * (see {@link SnapshotStateCollector#provisionedModules}).
     *
     * <p>The default delegates to {@link #readTable(String, RowFilter)} and reads
     * no rows; sources that can answer from the catalogue should override it so
     * the probe stays cheap.</p>
     */
    default boolean tablePresent(String tableName) throws BlockStoreException {
        TableSnapshot snapshot = readTable(tableName, RowFilter.none());
        return snapshot != null && snapshot.present;
    }

    @Override
    default void close() throws Exception {
    }
}
