package net.bigtangle.p2p.wire;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Bitcoin-style wire primitives: little-endian integers, Bitcoin var-ints,
 * length-prefixed strings/bytes and 16-byte network addresses.
 *
 * <p>Kept package-private: callers use {@link P2PCodec} and the message
 * payload classes, never the raw encoding helpers.</p>
 */
final class P2PWire {

    private P2PWire() {
    }

    static void writeUint16LE(DataOutputStream out, int value) throws IOException {
        out.writeByte(value & 0xff);
        out.writeByte((value >>> 8) & 0xff);
    }

    static int readUint16LE(DataInputStream in) throws IOException {
        int b0 = in.readUnsignedByte();
        int b1 = in.readUnsignedByte();
        return b0 | (b1 << 8);
    }

    static void writeUint16BE(DataOutputStream out, int value) throws IOException {
        out.writeShort(value & 0xffff);
    }

    static int readUint16BE(DataInputStream in) throws IOException {
        return in.readUnsignedShort();
    }

    static void writeUint32LE(DataOutputStream out, long value) throws IOException {
        out.writeByte((int) (value & 0xff));
        out.writeByte((int) ((value >>> 8) & 0xff));
        out.writeByte((int) ((value >>> 16) & 0xff));
        out.writeByte((int) ((value >>> 24) & 0xff));
    }

    static long readUint32LE(DataInputStream in) throws IOException {
        long b0 = in.readUnsignedByte();
        long b1 = in.readUnsignedByte();
        long b2 = in.readUnsignedByte();
        long b3 = in.readUnsignedByte();
        return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
    }

    static void writeInt64LE(DataOutputStream out, long value) throws IOException {
        for (int i = 0; i < 8; i++) {
            out.writeByte((int) ((value >>> (8 * i)) & 0xff));
        }
    }

    static long readInt64LE(DataInputStream in) throws IOException {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value |= ((long) in.readUnsignedByte()) << (8 * i);
        }
        return value;
    }

    /** Bitcoin CompactSize unsigned integer. */
    static void writeVarInt(DataOutputStream out, long value) throws IOException {
        if (value < 0) {
            throw new IllegalArgumentException("negative var-int: " + value);
        }
        if (value < 0xfd) {
            out.writeByte((int) value);
        } else if (value <= 0xffffL) {
            out.writeByte(0xfd);
            writeUint16LE(out, (int) value);
        } else if (value <= 0xffffffffL) {
            out.writeByte(0xfe);
            writeUint32LE(out, value);
        } else {
            out.writeByte(0xff);
            writeInt64LE(out, value);
        }
    }

    static long readVarInt(DataInputStream in) throws IOException {
        int first = in.readUnsignedByte();
        if (first < 0xfd) {
            return first;
        }
        if (first == 0xfd) {
            return readUint16LE(in);
        }
        if (first == 0xfe) {
            return readUint32LE(in);
        }
        long value = readInt64LE(in);
        if (value < 0) {
            throw new P2PProtocolException("var-int exceeds 2^63-1");
        }
        return value;
    }

    /** Bounds-checked count: rejects values that would allocate huge arrays. */
    static int readCount(DataInputStream in, int max, String what) throws IOException {
        long count = readVarInt(in);
        if (count < 0 || count > max) {
            throw new P2PProtocolException(what + " count " + count + " exceeds " + max);
        }
        return (int) count;
    }

    static void writeVarBytes(DataOutputStream out, byte[] bytes) throws IOException {
        writeVarInt(out, bytes.length);
        out.write(bytes);
    }

    static byte[] readVarBytes(DataInputStream in, int max) throws IOException {
        int length = readCount(in, max, "byte array");
        return readFully(in, length);
    }

    static void writeVarStr(DataOutputStream out, String value, int maxBytes) throws IOException {
        byte[] utf8 = value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > maxBytes) {
            throw new IllegalArgumentException("string length " + utf8.length + " exceeds " + maxBytes);
        }
        writeVarInt(out, utf8.length);
        out.write(utf8);
    }

    static String readVarStr(DataInputStream in, int maxBytes) throws IOException {
        byte[] utf8 = readVarBytes(in, maxBytes);
        return new String(utf8, StandardCharsets.UTF_8);
    }

    static byte[] readFully(DataInputStream in, int length) throws IOException {
        byte[] bytes = new byte[length];
        int off = 0;
        while (off < length) {
            int n = in.read(bytes, off, length - off);
            if (n < 0) {
                throw new EOFException("truncated payload: wanted " + length + ", got " + off);
            }
            off += n;
        }
        return bytes;
    }

    static void writeFully(OutputStream out, byte[] bytes) throws IOException {
        out.write(bytes);
    }

    static void requireLength(byte[] payload, int min, String what, int... allowedExact)
            throws P2PProtocolException {
        for (int exact : allowedExact) {
            if (payload.length == exact) {
                return;
            }
        }
        if (payload.length < min) {
            throw new P2PProtocolException(what + " payload too short: " + payload.length + " < " + min);
        }
    }

    static byte[] copy(byte[] value) {
        return value == null ? null : Arrays.copyOf(value, value.length);
    }
}
