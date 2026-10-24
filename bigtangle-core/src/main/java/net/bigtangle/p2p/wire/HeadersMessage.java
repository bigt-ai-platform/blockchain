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
 * Beacon-index response for DAG sync: the beacon chain is walked first, then
 * every block referenced by those beacons is fetched with {@code getdata}.
 * Entries carry (hash, prevHash, height, blockType), not Bitcoin's 80-byte
 * header, because BigTangle beacons reference a DAG rather than a linear chain.
 */
public record HeadersMessage(List<HeaderEntry> headers) {

    public static final int MAX_HEADERS = 2000;

    public HeadersMessage {
        if (headers == null) {
            throw new IllegalArgumentException("headers are required");
        }
        if (headers.size() > MAX_HEADERS) {
            throw new IllegalArgumentException(
                    "header entries " + headers.size() + " exceed " + MAX_HEADERS);
        }
        headers = List.copyOf(headers);
    }

    public static HeadersMessage empty() {
        return new HeadersMessage(List.of());
    }

    public byte[] serialize() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            P2PWire.writeVarInt(out, headers.size());
            for (HeaderEntry header : headers) {
                header.write(out);
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("in-memory serialization failed", e);
        }
    }

    public static HeadersMessage parse(byte[] payload) throws P2PProtocolException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int count = P2PWire.readCount(in, MAX_HEADERS, "headers");
            List<HeaderEntry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                entries.add(HeaderEntry.read(in));
            }
            if (in.available() != 0) {
                throw new P2PProtocolException("trailing bytes in headers payload");
            }
            return new HeadersMessage(entries);
        } catch (P2PProtocolException e) {
            throw e;
        } catch (IOException e) {
            throw new P2PProtocolException("malformed headers payload", e);
        }
    }

    public record HeaderEntry(byte[] hash, byte[] prevHash, long height, int blockType) {

        public HeaderEntry {
            if (hash == null || hash.length != 32) {
                throw new IllegalArgumentException("header hash must be 32 bytes");
            }
            if (prevHash == null || prevHash.length != 32) {
                throw new IllegalArgumentException("prevHash must be 32 bytes");
            }
            hash = hash.clone();
            prevHash = prevHash.clone();
        }

        @Override
        public byte[] hash() {
            return hash.clone();
        }

        @Override
        public byte[] prevHash() {
            return prevHash.clone();
        }

        void write(DataOutputStream out) throws IOException {
            out.write(hash);
            out.write(prevHash);
            P2PWire.writeInt64LE(out, height);
            P2PWire.writeUint32LE(out, Integer.toUnsignedLong(blockType));
        }

        static HeaderEntry read(DataInputStream in) throws IOException {
            byte[] hash = P2PWire.readFully(in, 32);
            byte[] prev = P2PWire.readFully(in, 32);
            long height = P2PWire.readInt64LE(in);
            int type = (int) P2PWire.readUint32LE(in);
            return new HeaderEntry(hash, prev, height, type);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof HeaderEntry h
                    && height == h.height
                    && blockType == h.blockType
                    && Arrays.equals(hash, h.hash)
                    && Arrays.equals(prevHash, h.prevHash);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(hash) + Arrays.hashCode(prevHash)
                    + Long.hashCode(height) + blockType;
        }
    }
}
