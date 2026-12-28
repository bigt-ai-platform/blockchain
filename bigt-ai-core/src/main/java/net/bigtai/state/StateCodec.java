package net.bigtai.state;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * Canonical state-snapshot encoding primitives (plan
 * {@code plan/consensus-state-snapshot-history-compaction.md} §4.2).
 *
 * <p>All integers are big-endian fixed width, strings are UTF-8 with a u32
 * byte length, byte strings are u32 length-prefixed, and NULL is a one-byte
 * presence tag {@code 0x00} followed by nothing; a present value is
 * {@code 0x01} followed by its canonical encoding. Booleans are
 * {@code 0x00}/{@code 0x01}. Nothing here depends on a module, a store or the
 * JDK serializer; two implementations that follow §4.2 produce identical
 * bytes.</p>
 */
public final class StateCodec {

    private StateCodec() {
    }

    /** Thrown when canonical bytes are malformed (never retried as defer). */
    public static final class MalformedEncodingException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public MalformedEncodingException(String message) {
            super(message);
        }
    }

    /** Writes canonical big-endian bytes. */
    public static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        public Writer u8(int value) {
            if (value < 0 || value > 0xFF) {
                throw new MalformedEncodingException("u8 out of range: " + value);
            }
            out.write(value);
            return this;
        }

        public Writer u16(int value) {
            if (value < 0 || value > 0xFFFF) {
                throw new MalformedEncodingException("u16 out of range: " + value);
            }
            out.write((value >>> 8) & 0xFF);
            out.write(value & 0xFF);
            return this;
        }

        public Writer u32(long value) {
            if (value < 0 || value > 0xFFFFFFFFL) {
                throw new MalformedEncodingException("u32 out of range: " + value);
            }
            writeFixed(value, 4);
            return this;
        }

        public Writer u64(long value) {
            writeFixed(value, 8);
            return this;
        }

        public Writer i64(long value) {
            writeFixed(value, 8);
            return this;
        }

        public Writer bool(boolean value) {
            out.write(value ? 1 : 0);
            return this;
        }

        /** u32 length-prefixed raw bytes. */
        public Writer bytes(byte[] value) {
            if (value == null) {
                throw new MalformedEncodingException("non-null bytes required");
            }
            u32(value.length);
            out.write(value, 0, value.length);
            return this;
        }

        /** NULL = 0x00, else 0x01 || u32 len || bytes. */
        public Writer nullableBytes(byte[] value) {
            if (value == null) {
                out.write(0);
                return this;
            }
            out.write(1);
            return bytes(value);
        }

        /** u32 UTF-8 byte length plus bytes. */
        public Writer str(String value) {
            if (value == null) {
                throw new MalformedEncodingException("non-null string required");
            }
            return bytes(value.getBytes(StandardCharsets.UTF_8));
        }

        public Writer nullableStr(String value) {
            if (value == null) {
                out.write(0);
                return this;
            }
            out.write(1);
            return str(value);
        }

        /** Length-prefixed two's-complement big-endian; zero is one 0x00 byte. */
        public Writer bigInt(BigInteger value) {
            if (value == null) {
                throw new MalformedEncodingException("non-null BigInteger required");
            }
            byte[] raw = value.toByteArray();
            return bytes(raw);
        }

        public Writer nullableBigInt(BigInteger value) {
            if (value == null) {
                out.write(0);
                return this;
            }
            out.write(1);
            return bigInt(value);
        }

        public Writer nullableLong(Long value) {
            if (value == null) {
                out.write(0);
                return this;
            }
            out.write(1);
            i64(value);
            return this;
        }

        public Writer nullableBool(Boolean value) {
            if (value == null) {
                out.write(0);
                return this;
            }
            out.write(1);
            out.write(value ? 1 : 0);
            return this;
        }

        public Writer nullableU32(Long value) {
            if (value == null) {
                out.write(0);
                return this;
            }
            out.write(1);
            u64(value);
            return this;
        }

        /** u32 count plus each element's canonical bytes. */
        public Writer strList(List<String> values) {
            u32(values.size());
            for (String v : values) {
                str(v);
            }
            return this;
        }

        public Writer raw(byte[] value) {
            out.write(value, 0, value.length);
            return this;
        }

        public byte[] toBytes() {
            return out.toByteArray();
        }

        private void writeFixed(long value, int width) {
            for (int i = width - 1; i >= 0; i--) {
                out.write((int) ((value >>> (8 * i)) & 0xFF));
            }
        }
    }

    /** Strict reader: every accessor bounds-checks and rejects malformed input. */
    public static final class Reader {
        private final byte[] data;
        private int pos;

        public Reader(byte[] data) {
            if (data == null) {
                throw new MalformedEncodingException("missing bytes");
            }
            this.data = data;
        }

        public int remaining() {
            return data.length - pos;
        }

        public int u8() {
            need(1);
            return data[pos++] & 0xFF;
        }

        public int u16() {
            need(2);
            int v = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            pos += 2;
            return v;
        }

        public long u32() {
            need(4);
            long v = 0;
            for (int i = 0; i < 4; i++) {
                v = (v << 8) | (data[pos + i] & 0xFF);
            }
            pos += 4;
            if (v < 0 || v > 0xFFFFFFFFL) {
                throw new MalformedEncodingException("u32 overflow");
            }
            return v;
        }

        public long u64() {
            long v = 0;
            need(8);
            for (int i = 0; i < 8; i++) {
                v = (v << 8) | (data[pos + i] & 0xFF);
            }
            pos += 8;
            return v;
        }

        public long i64() {
            return u64();
        }

        public boolean bool() {
            int b = u8();
            if (b != 0 && b != 1) {
                throw new MalformedEncodingException("non-canonical boolean " + b);
            }
            return b == 1;
        }

        public byte[] bytes() {
            long len = u32();
            if (len > remaining()) {
                throw new MalformedEncodingException("byte string length " + len
                        + " exceeds remaining " + remaining());
            }
            byte[] out = new byte[(int) len];
            System.arraycopy(data, pos, out, 0, out.length);
            pos += out.length;
            return out;
        }

        public byte[] nullableBytes() {
            int tag = u8();
            if (tag == 0) {
                return null;
            }
            if (tag != 1) {
                throw new MalformedEncodingException("non-canonical null tag " + tag);
            }
            return bytes();
        }

        public String str() {
            return new String(bytes(), StandardCharsets.UTF_8);
        }

        public String nullableStr() {
            byte[] b = nullableBytes();
            return b == null ? null : new String(b, StandardCharsets.UTF_8);
        }

        public BigInteger bigInt() {
            return new BigInteger(bytes());
        }

        public BigInteger nullableBigInt() {
            byte[] b = nullableBytes();
            return b == null ? null : new BigInteger(b);
        }

        public Long nullableLong() {
            int tag = u8();
            if (tag == 0) {
                return null;
            }
            if (tag != 1) {
                throw new MalformedEncodingException("non-canonical null tag " + tag);
            }
            return i64();
        }

        public Boolean nullableBool() {
            int tag = u8();
            if (tag == 0) {
                return null;
            }
            if (tag != 1) {
                throw new MalformedEncodingException("non-canonical null tag " + tag);
            }
            return bool();
        }

        public Long nullableU32() {
            int tag = u8();
            if (tag == 0) {
                return null;
            }
            if (tag != 1) {
                throw new MalformedEncodingException("non-canonical null tag " + tag);
            }
            return u64();
        }

        public List<String> strList() {
            long count = u32();
            if (count > remaining()) {
                throw new MalformedEncodingException("string list count " + count
                        + " exceeds remaining " + remaining());
            }
            List<String> out = new ArrayList<>((int) count);
            for (long i = 0; i < count; i++) {
                out.add(str());
            }
            return out;
        }

        public byte[] raw(int len) {
            need(len);
            byte[] out = new byte[len];
            System.arraycopy(data, pos, out, 0, len);
            pos += len;
            return out;
        }

        /** Rejects trailing bytes after the last expected field. */
        public void requireFinished() {
            if (pos != data.length) {
                throw new MalformedEncodingException((data.length - pos) + " trailing byte(s)");
            }
        }

        private void need(int n) {
            if (pos + n > data.length) {
                throw new MalformedEncodingException("truncated canonical encoding");
            }
        }
    }

    /** SHA-256 of the concatenation of the given byte arrays. */
    public static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) {
                md.update(p);
            }
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** SHA-256 over the ASCII/UTF-8 domain string followed by the parts. */
    public static byte[] domainHash(String domain, byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(domain.getBytes(StandardCharsets.UTF_8));
            for (byte[] p : parts) {
                md.update(p);
            }
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Unsigned byte lexicographic order (never a signed Java comparison). */
    public static int compareUnsigned(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int d = (a[i] & 0xFF) - (b[i] & 0xFF);
            if (d != 0) {
                return d;
            }
        }
        return a.length - b.length;
    }
}
