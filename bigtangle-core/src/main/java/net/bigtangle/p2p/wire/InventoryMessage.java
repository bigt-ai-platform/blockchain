package net.bigtangle.p2p.wire;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Shared payload codec for {@code inv} and {@code getdata}. */
public final class InventoryMessage {

    public static final int MAX_ITEMS = 50_000;

    private InventoryMessage() {
    }

    public static byte[] serialize(List<InventoryItem> items) {
        if (items == null) {
            throw new IllegalArgumentException("items are required");
        }
        if (items.size() > MAX_ITEMS) {
            throw new IllegalArgumentException(
                    "inventory items " + items.size() + " exceed " + MAX_ITEMS);
        }
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            P2PWire.writeVarInt(out, items.size());
            for (InventoryItem item : items) {
                P2PWire.writeUint32LE(out, Integer.toUnsignedLong(item.type()));
                out.write(item.hash());
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("in-memory serialization failed", e);
        }
    }

    public static List<InventoryItem> parse(byte[] payload) throws P2PProtocolException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int count = P2PWire.readCount(in, MAX_ITEMS, "inventory");
            List<InventoryItem> items = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int type = (int) P2PWire.readUint32LE(in);
                byte[] hash = P2PWire.readFully(in, 32);
                items.add(new InventoryItem(type, hash));
            }
            if (in.available() != 0) {
                throw new P2PProtocolException(
                        "trailing bytes in inventory payload: " + in.available());
            }
            return items;
        } catch (P2PProtocolException e) {
            throw e;
        } catch (IOException e) {
            throw new P2PProtocolException("malformed inventory payload", e);
        }
    }
}
