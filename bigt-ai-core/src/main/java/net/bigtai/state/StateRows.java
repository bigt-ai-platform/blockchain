package net.bigtai.state;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * A.1 canonical row/leaf encoding (R18/R19): key columns in manifest order
 * (fixed-width integers, raw bytes for BYTEA/hash columns, length-prefixed
 * UTF-8 text) and included value columns in DDL order with the §4.2 nullable
 * presence tag. {@code ROW_HASH} tables use {@link #rowHash} as key bytes and
 * the included-column encoding as value bytes.
 *
 * <p>Wall-clock, mutable local flag and surrogate columns are never passed
 * here: callers supply exactly the manifest's key and included columns.</p>
 */
public final class StateRows {

    private StateRows() {
    }

    /** Canonical column type class derived from the fixed chain schema. */
    public enum Kind {
        /** bigint:int signed 8-byte big-endian. */
        I64,
        /** int: signed 4-byte big-endian. */
        I32,
        /** boolean: one 0x00/0x01 byte. */
        BOOL,
        /** BYTEA/hash: raw in keys, u32 length-prefixed in values. */
        BYTES,
        /** varchar/TEXT/char: length-prefixed UTF-8. */
        TEXT,
        /** __MONEY__/numeric amount: BigInteger two's-complement bytes. */
        BIGINT,
        /** exact decimal text (deterministic plain form). */
        DECIMAL
    }

    /**
     * One column of the fixed schema. {@code nullable} is true only when the
     * DDL column admits NULL; non-null columns fail closed on a null value.
     */
    public record Column(String name, Kind kind, boolean nullable) {
        public Column {
            if (name == null || name.isEmpty() || kind == null) {
                throw new IllegalArgumentException("column name and kind are required");
            }
        }
    }

    /** Canonical key bytes for the listed key columns (must be non-null). */
    public static byte[] encodeKey(List<Column> keyColumns, List<Object> keyValues) {
        requireShape(keyColumns, keyValues);
        StateCodec.Writer w = new StateCodec.Writer();
        for (int i = 0; i < keyColumns.size(); i++) {
            Column column = keyColumns.get(i);
            Object value = keyValues.get(i);
            if (value == null) {
                throw new StateCodec.MalformedEncodingException(
                        "key column " + column.name() + " is null");
            }
            switch (column.kind()) {
                case I64 -> writeI64(w, ((Number) value).longValue());
                case I32 -> writeI32(w, ((Number) value).intValue());
                case BOOL -> w.bool((Boolean) value);
                case BYTES -> w.raw((byte[]) value);
                case TEXT -> w.str((String) value);
                case BIGINT -> w.raw(((BigInteger) value).toByteArray());
                case DECIMAL -> w.str(encodeDecimal(value));
            }
        }
        return w.toBytes();
    }

    /** Canonical value bytes for the listed included columns. */
    public static byte[] encodeValue(List<Column> columns, List<Object> values) {
        requireShape(columns, values);
        StateCodec.Writer w = new StateCodec.Writer();
        for (int i = 0; i < columns.size(); i++) {
            Column column = columns.get(i);
            Object value = values.get(i);
            if (column.nullable()) {
                w.u8(value == null ? 0 : 1);
                if (value == null) {
                    continue;
                }
            } else if (value == null) {
                throw new StateCodec.MalformedEncodingException(
                        "non-null column " + column.name() + " is null");
            }
            switch (column.kind()) {
                case I64 -> writeI64(w, ((Number) value).longValue());
                case I32 -> writeI32(w, ((Number) value).intValue());
                case BOOL -> w.bool((Boolean) value);
                case BYTES -> w.bytes((byte[]) value);
                case TEXT -> w.str((String) value);
                case BIGINT -> w.bigInt((BigInteger) value);
                case DECIMAL -> w.str(encodeDecimal(value));
            }
        }
        return w.toBytes();
    }

    /** A.1 {@code ROW_HASH} key: SHA256("BIGT-ROW-V1" || canonical(included columns)). */
    public static byte[] rowHash(List<Column> includedColumns, List<Object> values) {
        byte[] encoded = encodeValue(includedColumns, values);
        return StateCodec.domainHash("BIGT-ROW-V1", encoded);
    }

    /** Leaf for a table/service row using the R19 domain tag and A.1 key bytes. */
    public static StateTree.Leaf leaf(String domainTag, byte[] keyBytes, byte[] valueBytes) {
        if (domainTag == null || domainTag.isEmpty()) {
            throw new StateCodec.MalformedEncodingException("missing leaf domain tag");
        }
        return new StateTree.Leaf(StateTree.keyMaterial(domainTag, keyBytes), valueBytes);
    }

    /** Leaf for a keyed row: key columns encoded per A.1, value columns per §4.2. */
    public static StateTree.Leaf rowLeaf(String domainTag,
            List<Column> keyColumns, List<Object> keyValues,
            List<Column> includedColumns, List<Object> includedValues) {
        return leaf(domainTag, encodeKey(keyColumns, keyValues),
                encodeValue(includedColumns, includedValues));
    }

    /** Leaf for a ROW_HASH table (matching/multisignaddress/paymultisignaddress/userdata). */
    public static StateTree.Leaf rowHashLeaf(String domainTag, List<Column> includedColumns,
            List<Object> includedValues) {
        byte[] value = encodeValue(includedColumns, includedValues);
        byte[] key = StateCodec.domainHash("BIGT-ROW-V1", value);
        return leaf(domainTag, key, value);
    }

    private static void requireShape(List<Column> columns, List<Object> values) {
        if (columns == null || values == null || columns.size() != values.size()) {
            throw new StateCodec.MalformedEncodingException(
                    "column/value list shape mismatch");
        }
    }

    private static void writeI64(StateCodec.Writer w, long value) {
        w.i64(value);
    }

    private static void writeI32(StateCodec.Writer w, int value) {
        w.u8((value >>> 24) & 0xFF);
        w.u8((value >>> 16) & 0xFF);
        w.u8((value >>> 8) & 0xFF);
        w.u8(value & 0xFF);
    }

    private static String encodeDecimal(Object value) {
        if (value instanceof BigDecimal bd) {
            String s = bd.stripTrailingZeros().toPlainString();
            return s.equals("-0") ? "0" : s;
        }
        return value.toString();
    }

    /** Convenience: UTF-8 bytes of a text key fragment (used by pos_state keys). */
    public static byte[] utf8(String text) {
        return text == null ? null : text.getBytes(StandardCharsets.UTF_8);
    }
}
