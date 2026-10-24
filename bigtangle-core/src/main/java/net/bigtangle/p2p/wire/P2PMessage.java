package net.bigtangle.p2p.wire;

import java.util.Arrays;

/** One logical P2P message: command + raw payload (no header). */
public record P2PMessage(String command, byte[] payload) {

    public P2PMessage {
        P2PCommands.requireValid(command);
        if (payload == null) {
            throw new IllegalArgumentException("payload is required (use an empty array)");
        }
        payload = payload.clone();
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof P2PMessage m
                && command.equals(m.command)
                && Arrays.equals(payload, m.payload);
    }

    @Override
    public int hashCode() {
        return 31 * command.hashCode() + Arrays.hashCode(payload);
    }

    @Override
    public String toString() {
        return command + "(" + payload.length + " bytes)";
    }

    public static P2PMessage of(String command, byte[] payload) {
        return new P2PMessage(command, payload);
    }

    public static P2PMessage verack() {
        return new P2PMessage(P2PCommands.VERACK, new byte[0]);
    }

    public static P2PMessage getaddr() {
        return new P2PMessage(P2PCommands.GETADDR, new byte[0]);
    }

    public static P2PMessage version(VersionMessage version) {
        return new P2PMessage(P2PCommands.VERSION, version.serialize());
    }

    public static P2PMessage addr(AddrMessage addr) {
        return new P2PMessage(P2PCommands.ADDR, addr.serialize());
    }

    public static P2PMessage inv(java.util.List<InventoryItem> items) {
        return new P2PMessage(P2PCommands.INV, InventoryMessage.serialize(items));
    }

    public static P2PMessage getData(java.util.List<InventoryItem> items) {
        return new P2PMessage(P2PCommands.GETDATA, InventoryMessage.serialize(items));
    }

    public static P2PMessage getHeaders(GetHeadersMessage headers) {
        return new P2PMessage(P2PCommands.GETHEADERS, headers.serialize());
    }

    public static P2PMessage headers(HeadersMessage headers) {
        return new P2PMessage(P2PCommands.HEADERS, headers.serialize());
    }

    public static P2PMessage block(byte[] blockBytes) {
        return new P2PMessage(P2PCommands.BLOCK, blockBytes);
    }

    public static P2PMessage tx(byte[] txBytes) {
        return new P2PMessage(P2PCommands.TX, txBytes);
    }

    public static P2PMessage attestation(byte[] attestationJson) {
        return new P2PMessage(P2PCommands.ATTESTATION, attestationJson);
    }

    public static P2PMessage ping(long nonce) {
        return new P2PMessage(P2PCommands.PING, NonceMessage.serialize(nonce));
    }

    public static P2PMessage pong(long nonce) {
        return new P2PMessage(P2PCommands.PONG, NonceMessage.serialize(nonce));
    }
}
