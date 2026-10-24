package net.bigtangle.p2p.wire;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Shared payload for {@code ping}/{@code pong}: an opaque 64-bit nonce. */
public final class NonceMessage {

    private NonceMessage() {
    }

    public static byte[] serialize(long nonce) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(8);
            DataOutputStream out = new DataOutputStream(bytes);
            P2PWire.writeInt64LE(out, nonce);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("in-memory serialization failed", e);
        }
    }

    public static long parse(byte[] payload) throws P2PProtocolException {
        if (payload == null || payload.length != 8) {
            throw new P2PProtocolException("nonce payload must be 8 bytes");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            return P2PWire.readInt64LE(in);
        } catch (IOException e) {
            throw new P2PProtocolException("malformed nonce payload", e);
        }
    }
}
