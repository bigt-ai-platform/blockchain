package net.bigtangle.p2p.wire;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Bitcoin-style {@code getheaders}: protocol version, locator hashes and a stop
 * hash. The locator walks back from the caller's best block so a peer can find
 * the fork point without sending the whole chain.
 */
public record GetHeadersMessage(int version, List<byte[]> locatorHashes, byte[] stopHash) {

    public static final int MAX_LOCATOR = 101;
    public static final byte[] ZERO_HASH = new byte[32];

    public GetHeadersMessage {
        if (locatorHashes == null || locatorHashes.isEmpty()) {
            throw new IllegalArgumentException("at least one locator hash is required");
        }
        if (locatorHashes.size() > MAX_LOCATOR) {
            throw new IllegalArgumentException(
                    "locator hashes " + locatorHashes.size() + " exceed " + MAX_LOCATOR);
        }
        List<byte[]> copy = new ArrayList<>(locatorHashes.size());
        for (byte[] hash : locatorHashes) {
            if (hash == null || hash.length != 32) {
                throw new IllegalArgumentException("locator hashes must be 32 bytes");
            }
            copy.add(hash.clone());
        }
        locatorHashes = List.copyOf(copy);
        if (stopHash == null || stopHash.length != 32) {
            throw new IllegalArgumentException("stop hash must be 32 bytes");
        }
        stopHash = stopHash.clone();
    }

    @Override
    public List<byte[]> locatorHashes() {
        List<byte[]> copy = new ArrayList<>(locatorHashes.size());
        for (byte[] hash : locatorHashes) {
            copy.add(hash.clone());
        }
        return List.copyOf(copy);
    }

    @Override
    public byte[] stopHash() {
        return stopHash.clone();
    }

    public byte[] serialize() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            P2PWire.writeUint32LE(out, version);
            P2PWire.writeVarInt(out, locatorHashes.size());
            for (byte[] hash : locatorHashes) {
                out.write(hash);
            }
            out.write(stopHash);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("in-memory serialization failed", e);
        }
    }

    public static GetHeadersMessage parse(byte[] payload) throws P2PProtocolException {
        if (payload == null || payload.length < 4 + 1 + 32) {
            throw new P2PProtocolException("getheaders payload too short");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int version = (int) P2PWire.readUint32LE(in);
            byte[] raw = P2PWire.readFully(in, payload.length - 4);
            DataInputStream body = new DataInputStream(new ByteArrayInputStream(raw));
            int count = P2PWire.readCount(body, MAX_LOCATOR, "locator");
            if (count == 0) {
                throw new P2PProtocolException("empty locator");
            }
            List<byte[]> locator = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                locator.add(P2PWire.readFully(body, 32));
            }
            byte[] stop = P2PWire.readFully(body, 32);
            if (body.available() != 0) {
                throw new P2PProtocolException("trailing bytes in getheaders payload");
            }
            return new GetHeadersMessage(version, locator, stop);
        } catch (P2PProtocolException e) {
            throw e;
        } catch (IOException | IllegalArgumentException e) {
            throw new P2PProtocolException("malformed getheaders payload", e);
        }
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof GetHeadersMessage m)) {
            return false;
        }
        if (version != m.version || !Arrays.equals(stopHash, m.stopHash)
                || locatorHashes.size() != m.locatorHashes.size()) {
            return false;
        }
        for (int i = 0; i < locatorHashes.size(); i++) {
            if (!Arrays.equals(locatorHashes.get(i), m.locatorHashes.get(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        return 31 * version + Arrays.hashCode(stopHash) + locatorHashes.size();
    }
}
