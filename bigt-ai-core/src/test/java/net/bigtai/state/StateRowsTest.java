package net.bigtai.state;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/** A.1 canonical row/leaf encoding tests. */
public class StateRowsTest {

    private static final StateRows.Column B32 =
            new StateRows.Column("blockhash", StateRows.Kind.BYTES, false);
    private static final StateRows.Column TEXT =
            new StateRows.Column("addr", StateRows.Kind.TEXT, false);
    private static final StateRows.Column NULLABLE_TEXT =
            new StateRows.Column("memo", StateRows.Kind.TEXT, true);
    private static final StateRows.Column I64 =
            new StateRows.Column("chainlength", StateRows.Kind.I64, false);
    private static final StateRows.Column I32 =
            new StateRows.Column("tokentype", StateRows.Kind.I32, false);
    private static final StateRows.Column BOOL =
            new StateRows.Column("spent", StateRows.Kind.BOOL, false);
    private static final StateRows.Column MONEY =
            new StateRows.Column("amount", StateRows.Kind.BIGINT, false);

    private static byte[] h(int fill) {
        byte[] b = new byte[32];
        Arrays.fill(b, (byte) fill);
        return b;
    }

    @Test
    void keyUsesRawBytesFixedWidthsAndLengthPrefixedText() {
        byte[] key = StateRows.encodeKey(List.of(B32, I64, TEXT),
                List.of(h(1), 258L, "ab"));
        // 32 raw bytes + 8-byte big-endian 258 + u32(2) + "ab"
        assertEquals(32 + 8 + 4 + 2, key.length);
        // 258 = 0x0102 in 8-byte big-endian: 00 00 00 00 00 00 01 02
        assertEquals(0x01, key[38]);
        assertEquals(0x02, key[39]);
        assertEquals(0x00, key[40]);
        assertEquals(0x00, key[41]);
        assertEquals(0x00, key[42]);
        assertEquals(0x02, key[43]);
        assertEquals('a', key[44]);
        assertEquals('b', key[45]);
    }

    @Test
    void valueUsesNullablePresenceTagAndLengthPrefixes() {
        List<StateRows.Column> cols = List.of(TEXT, NULLABLE_TEXT, I32, BOOL, MONEY);
        List<Object> present = Arrays.asList("x", "m", 7, true, BigInteger.valueOf(1000));
        byte[] a = StateRows.encodeValue(cols, present);
        // TEXT: u32(1)+'x'; nullable present: 0x01 + u32(1)+'m'; I32 4 bytes;
        // bool 1 byte; BigInteger u32(2)+0x03e8.
        assertEquals(4 + 1 + 1 + 4 + 1 + 4 + 1 + 4 + 2, a.length);
        assertEquals(0x01, a[5]);
        assertEquals(0x03, a[a.length - 2]);
        assertEquals((byte) 0xe8, a[a.length - 1]);

        List<Object> nullMemo = Arrays.asList("x", null, 7, false, BigInteger.ZERO);
        byte[] b = StateRows.encodeValue(cols, nullMemo);
        assertEquals(0x00, b[5]);
        // 5 (text) + 1 (null presence) + 4 (i32) + 1 (bool)
        // + 5 (bigint 0: u32(1) length prefix + one byte 0x00)
        assertEquals(16, b.length);
    }

    @Test
    void nullInNonNullValueOrKeyFailsClosed() {
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> StateRows.encodeValue(List.of(TEXT), Arrays.asList((Object) null)));
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> StateRows.encodeKey(List.of(B32), Arrays.asList((Object) null)));
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> StateRows.encodeValue(List.of(TEXT), List.of()));
    }

    @Test
    void rowHashLeafMatchesManualComposition() {
        List<StateRows.Column> cols = List.of(B32, I64);
        List<Object> values = List.of(h(2), 10L);
        byte[] value = StateRows.encodeValue(cols, values);
        byte[] key = StateCodec.domainHash("BIGT-ROW-V1", value);
        StateTree.Leaf manual = StateRows.leaf("matching", key, value);
        StateTree.Leaf viaHelper = StateRows.rowHashLeaf("matching", cols, values);
        assertArrayEquals(manual.keyMaterial(), viaHelper.keyMaterial());
        assertArrayEquals(manual.valueBytes(), viaHelper.valueBytes());
        assertArrayEquals(
                StateTree.keyMaterial("matching", key),
                viaHelper.keyMaterial());
    }

    @Test
    void differentDomainsNeverCollideOnSameKeyBytes() {
        StateTree.Leaf a = StateRows.leaf("blocks", new byte[] {1}, new byte[] {2});
        StateTree.Leaf b = StateRows.leaf("txreward", new byte[] {1}, new byte[] {2});
        assertNotEquals(Arrays.toString(a.keyHash("core")), Arrays.toString(b.keyHash("core")));
        assertEquals("blocks", new String(a.keyMaterial(), 2,
                a.keyMaterial().length - 3, java.nio.charset.StandardCharsets.UTF_8));
    }
}
