package net.bigtangle.p2p.wire;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.util.List;

import org.junit.jupiter.api.Test;

class P2PCodecTest {

    private static final byte[] MAGIC = ChainMagic.forChainId("prediction");

    private static byte[] roundTrip(P2PCodec codec, P2PMessage message) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        codec.write(out, message);
        P2PMessage decoded = codec.read(new ByteArrayInputStream(out.toByteArray()));
        assertEquals(message.command(), decoded.command());
        assertArrayEquals(message.payload(), decoded.payload());
        return out.toByteArray();
    }

    private static byte[] frame(byte[] magic, String command, byte[] payload) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.write(magic);
        byte[] cmd = new byte[P2PCodec.COMMAND_SIZE];
        byte[] ascii = command.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(ascii, 0, cmd, 0, Math.min(ascii.length, cmd.length));
        out.write(cmd);
        P2PWire.writeUint32LE(out, payload.length);
        out.write(P2PCodec.checksum(payload));
        out.write(payload);
        out.flush();
        return bytes.toByteArray();
    }

    @Test
    void headerIs24Bytes() {
        assertEquals(24, P2PCodec.HEADER_SIZE);
    }

    @Test
    void roundTripsAllMessageFactories() throws Exception {
        P2PCodec codec = new P2PCodec(MAGIC);
        VersionMessage version = VersionMessage.defaults(42, 99L, "bigtangle:test");
        byte[] hash = new byte[32];
        hash[0] = 7;
        List<InventoryItem> items = List.of(new InventoryItem(InventoryItem.TYPE_BLOCK, hash));
        byte[] locator = new byte[32];
        locator[0] = 1;
        byte[] stop = new byte[32];

        List<P2PMessage> messages = List.of(
                P2PMessage.version(version),
                P2PMessage.verack(),
                P2PMessage.getaddr(),
                P2PMessage.addr(new AddrMessage(List.of(
                        new AddrMessage.AddrEntry(123, NetAddress.fromHost("127.0.0.1", 30318))))),
                P2PMessage.inv(items),
                P2PMessage.getData(items),
                P2PMessage.getHeaders(new GetHeadersMessage(70016, List.of(locator), stop)),
                P2PMessage.block(new byte[] {1, 2, 3}),
                P2PMessage.tx(new byte[] {4, 5}),
                P2PMessage.attestation("{\"slot\":7}".getBytes()),
                P2PMessage.ping(11L),
                P2PMessage.pong(11L));

        for (P2PMessage message : messages) {
            roundTrip(codec, message);
        }
    }

    @Test
    void rejectsWrongChainMagic() throws Exception {
        P2PCodec encoder = new P2PCodec(ChainMagic.forChainId("L0"));
        P2PCodec decoder = new P2PCodec(MAGIC);
        byte[] encoded = encoder.encode(P2PMessage.ping(1L));
        P2PProtocolException error = assertThrows(P2PProtocolException.class,
                () -> decoder.read(new ByteArrayInputStream(encoded)));
        assertTrue(error.getMessage().contains("magic"), error.getMessage());
    }

    @Test
    void rejectsBadChecksum() throws Exception {
        P2PCodec codec = new P2PCodec(MAGIC);
        byte[] encoded = codec.encode(P2PMessage.ping(7L));
        encoded[encoded.length - 1] ^= 0x01;
        P2PProtocolException error = assertThrows(P2PProtocolException.class,
                () -> codec.read(new ByteArrayInputStream(encoded)));
        assertTrue(error.getMessage().contains("checksum"), error.getMessage());
    }

    @Test
    void rejectsOversizedPayloadBeforeAllocating() throws Exception {
        P2PCodec codec = new P2PCodec(MAGIC, 1024);
        byte[] encoded = frame(MAGIC, "block", new byte[0]);
        // rewrite the length field to maxPayload + 1
        byte[] length = new byte[4];
        java.nio.ByteBuffer.wrap(length).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(1025);
        System.arraycopy(length, 0, encoded, 4 + 12, 4);
        P2PProtocolException error = assertThrows(P2PProtocolException.class,
                () -> codec.read(new ByteArrayInputStream(encoded)));
        assertTrue(error.getMessage().contains("exceeds max"), error.getMessage());
    }

    @Test
    void rejectsTruncatedHeader() {
        P2PCodec codec = new P2PCodec(MAGIC);
        byte[] partial = new byte[10];
        System.arraycopy(MAGIC, 0, partial, 0, 4);
        assertThrows(P2PProtocolException.class,
                () -> codec.read(new ByteArrayInputStream(partial)));
    }

    @Test
    void rejectsInvalidCommandName() throws Exception {
        P2PCodec codec = new P2PCodec(MAGIC);
        byte[] encoded = frame(MAGIC, "BAD CMD", new byte[0]);
        P2PProtocolException error = assertThrows(P2PProtocolException.class,
                () -> codec.read(new ByteArrayInputStream(encoded)));
        assertTrue(error.getMessage().contains("command"), error.getMessage());

        assertThrows(IllegalArgumentException.class,
                () -> new P2PMessage("TOO_LONG_COMMAND", new byte[0]));
    }

    @Test
    void cleanEofIsDistinguishable() throws Exception {
        P2PCodec codec = new P2PCodec(MAGIC);
        assertThrows(EOFException.class, () -> codec.read(new ByteArrayInputStream(new byte[0])));
        assertNull(codec.readOrNull(new ByteArrayInputStream(new byte[0])));
    }

    @Test
    void acceptsCommandPaddedWithNuls() throws Exception {
        P2PCodec codec = new P2PCodec(MAGIC);
        P2PMessage decoded = codec.read(new ByteArrayInputStream(frame(MAGIC, "verack", new byte[0])));
        assertEquals(P2PCommands.VERACK, decoded.command());
        assertEquals(0, decoded.payload().length);
    }
}
