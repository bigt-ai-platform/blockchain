package net.bigtangle.p2p.wire;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Bitcoin-style {@code addr}: timestamped peers used for addrman gossip. */
public record AddrMessage(List<AddrEntry> entries) {

    public static final int MAX_ENTRIES = 1000;

    public AddrMessage {
        if (entries == null) {
            throw new IllegalArgumentException("entries are required");
        }
        if (entries.size() > MAX_ENTRIES) {
            throw new IllegalArgumentException(
                    "addr entries " + entries.size() + " exceed " + MAX_ENTRIES);
        }
        entries = List.copyOf(entries);
    }

    public static AddrMessage empty() {
        return new AddrMessage(Collections.emptyList());
    }

    public byte[] serialize() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            P2PWire.writeVarInt(out, entries.size());
            for (AddrEntry entry : entries) {
                entry.write(out);
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("in-memory serialization failed", e);
        }
    }

    public static AddrMessage parse(byte[] payload) throws P2PProtocolException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int count = P2PWire.readCount(in, MAX_ENTRIES, "addr");
            List<AddrEntry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                entries.add(AddrEntry.read(in));
            }
            return new AddrMessage(entries);
        } catch (P2PProtocolException e) {
            throw e;
        } catch (IOException e) {
            throw new P2PProtocolException("malformed addr payload", e);
        }
    }

    public record AddrEntry(int time, NetAddress address, int prunedBelow) {

        public AddrEntry {
            if (address == null) {
                throw new IllegalArgumentException("address is required");
            }
            if (prunedBelow < 0) {
                throw new IllegalArgumentException("prunedBelow must be >= 0");
            }
        }

        public AddrEntry(int time, NetAddress address) {
            this(time, address, 0);
        }

        public void write(DataOutputStream out) throws IOException {
            P2PWire.writeUint32LE(out, Integer.toUnsignedLong(time));
            address.write(out);
            P2PWire.writeUint32LE(out, prunedBelow);
        }

        public static AddrEntry read(DataInputStream in) throws IOException {
            int time = (int) P2PWire.readUint32LE(in);
            NetAddress address = NetAddress.read(in);
            int prunedBelow = (int) P2PWire.readUint32LE(in);
            return new AddrEntry(time, address, prunedBelow);
        }
    }
}
