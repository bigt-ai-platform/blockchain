package net.bigtangle.p2p.wire;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

import net.bigtangle.core.Sha256Hash;

/**
 * Bitcoin-style framing: 24-byte header + payload.
 *
 * <pre>
 * magic      4  per-chain magic (ChainMagic)
 * command   12  ASCII, NUL padded
 * length     4  little-endian payload length
 * checksum   4  first 4 bytes of SHA256d(payload)
 * </pre>
 *
 * A reader is bound to one chain's magic; a mismatched magic is rejected before
 * the length or payload is trusted.
 */
public final class P2PCodec {

    public static final int MAGIC_SIZE = 4;
    public static final int COMMAND_SIZE = 12;
    public static final int HEADER_SIZE = MAGIC_SIZE + COMMAND_SIZE + 4 + 4;
    public static final int CHECKSUM_SIZE = 4;
    public static final int MAX_PAYLOAD_DEFAULT = 32 * 1024 * 1024;

    private final byte[] magic;
    private final int maxPayload;

    public P2PCodec(byte[] magic) {
        this(magic, MAX_PAYLOAD_DEFAULT);
    }

    public P2PCodec(byte[] magic, int maxPayload) {
        if (maxPayload <= 0) {
            throw new IllegalArgumentException("maxPayload must be positive");
        }
        this.magic = ChainMagic.copyOf(magic);
        this.maxPayload = maxPayload;
    }

    public byte[] magic() {
        return magic.clone();
    }

    public int maxPayload() {
        return maxPayload;
    }

    public byte[] encode(P2PMessage message) {
        P2PCommands.requireValid(message.command());
        byte[] payload = message.payload();
        if (payload.length > maxPayload) {
            throw new IllegalArgumentException(
                    "payload " + payload.length + " exceeds max " + maxPayload);
        }
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(HEADER_SIZE + payload.length);
            DataOutputStream out = new DataOutputStream(bytes);
            out.write(magic);
            byte[] command = new byte[COMMAND_SIZE];
            byte[] ascii = message.command().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            System.arraycopy(ascii, 0, command, 0, ascii.length);
            out.write(command);
            P2PWire.writeUint32LE(out, payload.length);
            out.write(checksum(payload));
            out.write(payload);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("in-memory encode failed", e);
        }
    }

    public void write(OutputStream out, P2PMessage message) throws IOException {
        out.write(encode(message));
        out.flush();
    }

    /**
     * Reads one message. A clean end-of-stream before the first header byte
     * raises {@link EOFException}; a truncated header/payload raises
     * {@link P2PProtocolException}.
     */
    public P2PMessage read(InputStream in) throws IOException {
        byte[] header = readHeader(in, true);
        if (header == null) {
            throw new EOFException("peer closed the connection");
        }
        return readBody(in, header);
    }

    /** Like {@link #read(InputStream)} but returns {@code null} on a clean EOF. */
    public P2PMessage readOrNull(InputStream in) throws IOException {
        byte[] header = readHeader(in, false);
        return header == null ? null : readBody(in, header);
    }

    private byte[] readHeader(InputStream in, boolean eofIsError) throws IOException {
        byte[] header = new byte[HEADER_SIZE];
        int off = 0;
        while (off < HEADER_SIZE) {
            int n = in.read(header, off, HEADER_SIZE - off);
            if (n < 0) {
                if (off == 0) {
                    if (!eofIsError) {
                        return null;
                    }
                    throw new EOFException("peer closed the connection");
                }
                throw new P2PProtocolException(
                        "truncated header: wanted " + HEADER_SIZE + ", got " + off);
            }
            off += n;
        }
        byte[] receivedMagic = Arrays.copyOfRange(header, 0, MAGIC_SIZE);
        if (!Arrays.equals(magic, receivedMagic)) {
            throw new P2PProtocolException("wrong chain magic");
        }
        return header;
    }

    private P2PMessage readBody(InputStream in, byte[] header) throws IOException {
        int commandEnd = MAGIC_SIZE;
        while (commandEnd < MAGIC_SIZE + COMMAND_SIZE && header[commandEnd] != 0) {
            commandEnd++;
        }
        for (int i = commandEnd; i < MAGIC_SIZE + COMMAND_SIZE; i++) {
            if (header[i] != 0) {
                throw new P2PProtocolException("command padding is not NUL");
            }
        }
        String command = new String(header, MAGIC_SIZE, commandEnd - MAGIC_SIZE,
                java.nio.charset.StandardCharsets.US_ASCII);
        if (!P2PCommands.isValid(command)) {
            throw new P2PProtocolException("invalid command '" + command + "'");
        }

        long length;
        try {
            length = P2PWire.readUint32LE(new DataInputStream(
                    new ByteArrayInputStream(header, MAGIC_SIZE + COMMAND_SIZE, 4)));
        } catch (IOException e) {
            throw new P2PProtocolException("bad length field", e);
        }
        if (length < 0 || length > maxPayload) {
            throw new P2PProtocolException(
                    "payload length " + length + " exceeds max " + maxPayload);
        }
        byte[] payload = new byte[(int) length];
        int off = 0;
        while (off < payload.length) {
            int n = in.read(payload, off, payload.length - off);
            if (n < 0) {
                throw new P2PProtocolException(
                        "truncated payload: wanted " + length + ", got " + off);
            }
            off += n;
        }
        byte[] expected = Arrays.copyOfRange(header,
                MAGIC_SIZE + COMMAND_SIZE + 4,
                MAGIC_SIZE + COMMAND_SIZE + 4 + CHECKSUM_SIZE);
        byte[] actual = checksum(payload);
        if (!java.security.MessageDigest.isEqual(expected, actual)) {
            throw new P2PProtocolException("checksum mismatch");
        }
        return new P2PMessage(command, payload);
    }

    public static byte[] checksum(byte[] payload) {
        byte[] hash = Sha256Hash.hashTwice(payload);
        return new byte[] {hash[0], hash[1], hash[2], hash[3]};
    }
}
