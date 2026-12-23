package net.bigtai.p2p.wire;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class P2PMessageTest {

    private static final byte[] HASH = filled(32, (byte) 0x11);

    private static byte[] filled(int length, byte value) {
        byte[] bytes = new byte[length];
        java.util.Arrays.fill(bytes, value);
        return bytes;
    }

    @Test
    void versionRoundTripsAllFields() throws Exception {
        byte[] genesis = filled(32, (byte) 0x5a);
        byte[] finalized = filled(32, (byte) 0x6b);
        VersionMessage original = new VersionMessage(70016, 1L, 1_700_000_000L,
                NetAddress.fromHost("127.0.0.1", 30318),
                NetAddress.fromHost("::1", 31118),
                0x1122334455667788L, "bigtangle:0.6.87", 12345, false, genesis,
                900, 42L, finalized);
        VersionMessage decoded = VersionMessage.parse(original.serialize());

        assertEquals(original.version(), decoded.version());
        assertEquals(original.services(), decoded.services());
        assertEquals(original.timestamp(), decoded.timestamp());
        assertEquals(original.addrRecv(), decoded.addrRecv());
        assertEquals(original.addrFrom(), decoded.addrFrom());
        assertEquals(original.nonce(), decoded.nonce());
        assertEquals(original.userAgent(), decoded.userAgent());
        assertEquals(original.startHeight(), decoded.startHeight());
        assertEquals(original.relay(), decoded.relay());
        assertFalse(decoded.relay());
        assertArrayEquals(genesis, decoded.genesisHash());
        assertEquals(900, decoded.prunedBelow());
        assertEquals(42L, decoded.finalizedEpoch());
        assertArrayEquals(finalized, decoded.finalizedHash());
    }

    @Test
    void ipv4IsStoredMappedAndPrintedAsDottedQuad() {
        NetAddress address = NetAddress.fromHost("127.0.0.1", 8333);
        assertEquals(16, address.ip().length);
        assertEquals((byte) 0xff, address.ip()[10]);
        assertEquals((byte) 0xff, address.ip()[11]);
        assertEquals(127, address.ip()[12]);
        assertEquals(1, address.ip()[15]);
        assertEquals("127.0.0.1", address.hostString());
        assertEquals(8333, address.port());
    }

    @Test
    void addrRoundTripsAndEnforcesLimit() throws Exception {
        List<AddrMessage.AddrEntry> entries = new ArrayList<>();
        for (int i = 0; i < AddrMessage.MAX_ENTRIES; i++) {
            entries.add(new AddrMessage.AddrEntry(i, NetAddress.fromHost("10.0.0.1", 30318 + i)));
        }
        AddrMessage message = new AddrMessage(entries);
        AddrMessage decoded = AddrMessage.parse(message.serialize());
        assertEquals(AddrMessage.MAX_ENTRIES, decoded.entries().size());
        assertEquals(entries.get(999).address(), decoded.entries().get(999).address());

        entries.add(new AddrMessage.AddrEntry(0, NetAddress.fromHost("10.0.0.2", 1)));
        assertThrows(IllegalArgumentException.class, () -> new AddrMessage(entries));
    }

    @Test
    void inventoryRoundTripsAndEnforcesLimit() throws Exception {
        List<InventoryItem> items = List.of(
                new InventoryItem(InventoryItem.TYPE_BLOCK, HASH),
                new InventoryItem(InventoryItem.TYPE_TX, HASH),
                new InventoryItem(InventoryItem.TYPE_ATTESTATION, HASH));
        List<InventoryItem> decoded = InventoryMessage.parse(InventoryMessage.serialize(items));
        assertEquals(items, decoded);

        assertThrows(IllegalArgumentException.class,
                () -> new InventoryItem(InventoryItem.TYPE_BLOCK, new byte[31]));

        List<InventoryItem> tooMany = new ArrayList<>();
        for (int i = 0; i <= InventoryMessage.MAX_ITEMS; i++) {
            tooMany.add(new InventoryItem(InventoryItem.TYPE_BLOCK, HASH));
        }
        assertThrows(IllegalArgumentException.class, () -> InventoryMessage.serialize(tooMany));
    }

    @Test
    void inventoryParseRejectsTruncatedAndCountBombPayloads() {
        assertThrows(P2PProtocolException.class,
                () -> InventoryMessage.parse(new byte[] {(byte) 0xfd, 0x01, 0x00}));
        byte[] bomb = new byte[] {(byte) 0xfe, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0x7f};
        assertThrows(P2PProtocolException.class, () -> InventoryMessage.parse(bomb));
    }

    @Test
    void getHeadersRoundTripsAndEnforcesLimits() throws Exception {
        List<byte[]> locator = new ArrayList<>();
        for (int i = 0; i < GetHeadersMessage.MAX_LOCATOR; i++) {
            locator.add(filled(32, (byte) i));
        }
        GetHeadersMessage message = new GetHeadersMessage(70016, locator, new byte[32]);
        GetHeadersMessage decoded = GetHeadersMessage.parse(message.serialize());
        assertEquals(message, decoded);

        locator.add(new byte[32]);
        assertThrows(IllegalArgumentException.class,
                () -> new GetHeadersMessage(70016, locator, new byte[32]));
        assertThrows(IllegalArgumentException.class,
                () -> new GetHeadersMessage(70016, List.of(), new byte[32]));
    }

    @Test
    void headersRoundTripBeaconIndexEntries() throws Exception {
        HeadersMessage message = new HeadersMessage(List.of(
                new HeadersMessage.HeaderEntry(filled(32, (byte) 1), filled(32, (byte) 2), 7, 2),
                new HeadersMessage.HeaderEntry(filled(32, (byte) 3), filled(32, (byte) 4), 8, 2)));
        HeadersMessage decoded = HeadersMessage.parse(message.serialize());
        assertEquals(2, decoded.headers().size());
        assertEquals(message.headers().get(0), decoded.headers().get(0));
        assertEquals(message.headers().get(1), decoded.headers().get(1));
    }

    @Test
    void pingNonceRoundTrips() throws Exception {
        long nonce = 0x0102030405060708L;
        assertEquals(nonce, NonceMessage.parse(P2PMessage.ping(nonce).payload()));
        assertThrows(P2PProtocolException.class, () -> NonceMessage.parse(new byte[7]));
    }

    @Test
    void versionRejectsOversizedUserAgent() {
        assertThrows(IllegalArgumentException.class,
                () -> new VersionMessage(70016, 0, 0, NetAddress.unspecified(),
                        NetAddress.unspecified(), 1, "x".repeat(VersionMessage.MAX_USER_AGENT + 1),
                        0, true));
    }

    @Test
    void versionParseRejectsTruncatedOptionalFieldsAndTrailingBytes() throws Exception {
        byte[] genesis = filled(32, (byte) 0x5a);
        byte[] finalized = filled(32, (byte) 0x6b);
        byte[] digest = filled(32, (byte) 0x7c);
        VersionMessage original = VersionMessage.defaults(123, 9L, "x", genesis)
                .withConsensusParameters(digest, java.util.Map.of("g", filled(32, (byte) 0x8d)));
        byte[] raw = original.serialize();
        // Exact legacy field ends must still parse.
        assertThrows(P2PProtocolException.class, () -> VersionMessage.parse(java.util.Arrays.copyOf(raw, 86)));
        VersionMessage legacy = VersionMessage.parse(java.util.Arrays.copyOf(raw, 87));
        assertEquals("x", legacy.userAgent());
        // Every cut inside a later field is malformed, never a shorter legacy message.
        for (int cut : new int[] { 88, 100, 118, 120, 122, 124, 130, 132, 162, 164, 194,
                196, 198, 208, raw.length - 1 }) {
            assertThrows(P2PProtocolException.class,
                    () -> VersionMessage.parse(java.util.Arrays.copyOf(raw, cut)),
                    "truncated version payload at " + cut + " must be rejected");
        }
        byte[] trailing = java.util.Arrays.copyOf(raw, raw.length + 1);
        trailing[raw.length] = 1;
        assertThrows(P2PProtocolException.class, () -> VersionMessage.parse(trailing),
                "trailing bytes after the last consensus group must be rejected");
    }
}
