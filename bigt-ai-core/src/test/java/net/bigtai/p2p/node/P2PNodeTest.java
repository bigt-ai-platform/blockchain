package net.bigtai.p2p.node;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import net.bigtai.core.Sha256Hash;
import net.bigtai.p2p.wire.AddrMessage;
import net.bigtai.p2p.wire.ChainMagic;
import net.bigtai.p2p.wire.HeadersMessage;
import net.bigtai.p2p.wire.InventoryItem;
import net.bigtai.p2p.wire.NetAddress;
import net.bigtai.p2p.wire.P2PServices;

class P2PNodeTest {

    private static final byte[] MAGIC = ChainMagic.forChainId("prediction");

    private static final class RecordingListener implements P2PListener {
        final Map<String, byte[]> servedBlocks = new ConcurrentHashMap<>();
        final Map<String, byte[]> servedTransactions = new ConcurrentHashMap<>();
        final Map<String, byte[]> servedAttestations = new ConcurrentHashMap<>();
        final Map<String, byte[]> receivedBlocks = new ConcurrentHashMap<>();
        final Map<String, byte[]> receivedTransactions = new ConcurrentHashMap<>();
        final Map<String, byte[]> receivedAttestations = new ConcurrentHashMap<>();
        final List<AddrMessage.AddrEntry> advertised = new ArrayList<>();
        final List<HeadersMessage.HeaderEntry> headersToServe = new ArrayList<>();
        final List<HeadersMessage.HeaderEntry> receivedHeaders = new ArrayList<>();
        final AtomicInteger connected = new AtomicInteger();

        @Override
        public byte[] blockByHash(byte[] hash) {
            return servedBlocks.get(hex(hash));
        }

        @Override
        public byte[] transactionByHash(byte[] hash) {
            return servedTransactions.get(hex(hash));
        }

        @Override
        public byte[] attestationByHash(byte[] hash) {
            return servedAttestations.get(hex(hash));
        }

        volatile boolean acceptBlocks = true;
        final AtomicInteger blockAttempts = new AtomicInteger();

        @Override
        public boolean onBlock(byte[] hash, byte[] bytes) {
            blockAttempts.incrementAndGet();
            if (!acceptBlocks) {
                return false;
            }
            String key = hex(Sha256Hash.hashTwice(bytes));
            receivedBlocks.put(key, bytes);
            servedBlocks.putIfAbsent(key, bytes);
            return true;
        }

        volatile boolean acceptTransactions = true;

        @Override
        public boolean onTransaction(byte[] hash, byte[] bytes) {
            if (!acceptTransactions) {
                return false;
            }
            receivedTransactions.put(hex(hash), bytes);
            return true;
        }

        @Override
        public boolean onAttestation(byte[] hash, byte[] bytes) {
            receivedAttestations.put(hex(hash), bytes);
            return true;
        }

        @Override
        public List<AddrMessage.AddrEntry> addresses() {
            return advertised;
        }

        @Override
        public List<HeadersMessage.HeaderEntry> beaconHeadersAfter(byte[] locator, byte[] stop,
                int max) {
            return headersToServe;
        }

        @Override
        public synchronized void onHeaders(List<HeadersMessage.HeaderEntry> headers) {
            receivedHeaders.addAll(headers);
        }

        @Override
        public void onPeerConnected(NetAddress address, boolean inbound) {
            connected.incrementAndGet();
        }
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    private static final byte[] DEFAULT_GENESIS = new byte[32];
    private static final byte[] CONSENSUS_DIGEST = new byte[32];

    static {
        DEFAULT_GENESIS[0] = 0x11;
        CONSENSUS_DIGEST[0] = 0x22;
    }

    private static P2PNodeConfig config(byte[] magic, long pingMs) {
        return config(magic, pingMs, DEFAULT_GENESIS);
    }

    private static P2PNodeConfig config(byte[] magic, long pingMs, byte[] genesis) {
        return new P2PNodeConfig(0, magic, List.of(), "bigtangle:test", 0, 8,
                1 << 20, pingMs, 60_000, genesis, CONSENSUS_DIGEST, Map.of());
    }

    private static void await(BooleanSupplier condition, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted", e);
            }
        }
        fail("condition not met within " + timeoutMs + " ms");
    }

    @Test
    @Timeout(30)
    void inboundConnectionRegistersThePeersListeningPortNotTheEphemeralPort() throws Exception {
        P2PNode nodeA = new P2PNode(config(MAGIC, 60_000), new RecordingListener());
        P2PNode nodeB = new P2PNode(config(MAGIC, 60_000), new RecordingListener());
        nodeA.start();
        nodeB.start();
        try {
            nodeB.connect(nodeA.localAddress());
            await(() -> nodeA.peerCount() == 1 && nodeB.peerCount() == 1, 5_000);
            NetAddress listen = NetAddress.fromHost("127.0.0.1", nodeB.port());
            await(() -> !nodeA.addrMan().contains(listen), 5_000);
            // Loopback is non-routable and must never enter the peer table,
            // especially not with the ephemeral source port.
            for (NetAddress entry : nodeA.knownAddresses(100)) {
                assertNotEquals("127.0.0.1", entry.hostString(),
                        "addrman kept a loopback/ephemeral entry: " + AddrMan.key(entry));
            }
        } finally {
            nodeA.stop();
            nodeB.stop();
        }
    }

    @Test
    @Timeout(30)
    void selfAddressIsForgottenInsteadOfRedialed() throws Exception {
        P2PNode node = new P2PNode(config(MAGIC, 60_000), new RecordingListener());
        node.start();
        try {
            NetAddress self = NetAddress.fromHost("127.0.0.1", node.port());
            node.addrMan().add(self);
            node.connect(self);
            await(() -> !node.addrMan().contains(self), 5_000);
            assertEquals(0, node.peerCount());
        } finally {
            node.stop();
        }
    }

    @Test
    @Timeout(30)
    void onlyHandshakeProvenAddressesAreGossiped() throws Exception {
        NetAddress bogus = NetAddress.fromHost("10.9.9.9", 40404);
        P2PNode nodeA = new P2PNode(config(MAGIC, 60_000), new RecordingListener());
        P2PNode nodeB = new P2PNode(config(MAGIC, 60_000), new RecordingListener());
        nodeA.start();
        nodeB.start();
        try {
            // A never-connected entry must not be relayed to other peers.
            nodeB.addrMan().add(bogus);
            nodeB.connect(nodeA.localAddress());
            await(() -> nodeA.peerCount() == 1 && nodeB.peerCount() == 1, 5_000);
            Thread.sleep(500);
            assertFalse(nodeA.addrMan().contains(bogus),
                    "new-table address was gossiped before a successful handshake");
        } finally {
            nodeA.stop();
            nodeB.stop();
        }
    }

    @Test
    @Timeout(30)
    void relaysBlocksTransactionsAndAttestations() throws Exception {
        RecordingListener server = new RecordingListener();
        RecordingListener client = new RecordingListener();
        P2PNode nodeA = new P2PNode(config(MAGIC, 60_000), server);
        P2PNode nodeB = new P2PNode(config(MAGIC, 60_000), client);
        nodeA.start();
        nodeB.start();
        try {
            nodeB.connect(nodeA.localAddress());
            await(() -> nodeA.peerCount() == 1 && nodeB.peerCount() == 1, 5_000);

            byte[] block = "block-payload".getBytes();
            byte[] tx = "transaction-payload".getBytes();
            byte[] attestation = "{\"slot\":42}".getBytes();

            server.servedBlocks.put(hex(Sha256Hash.hashTwice(block)), block);
            server.servedTransactions.put(hex(Sha256Hash.hashTwice(tx)), tx);
            server.servedAttestations.put(hex(Sha256Hash.hashTwice(attestation)), attestation);

            nodeA.broadcastBlock(block);
            nodeA.broadcastTransaction(tx);
            nodeA.broadcastAttestation(attestation);

            await(() -> client.receivedBlocks.containsKey(hex(Sha256Hash.hashTwice(block))), 5_000);
            await(() -> client.receivedTransactions.containsKey(hex(Sha256Hash.hashTwice(tx))), 5_000);
            await(() -> client.receivedAttestations
                    .containsKey(hex(Sha256Hash.hashTwice(attestation))), 5_000);

            assertArrayEquals(block, client.receivedBlocks.get(hex(Sha256Hash.hashTwice(block))));
            assertArrayEquals(tx, client.receivedTransactions.get(hex(Sha256Hash.hashTwice(tx))));
            assertArrayEquals(attestation,
                    client.receivedAttestations.get(hex(Sha256Hash.hashTwice(attestation))));
        } finally {
            nodeA.stop();
            nodeB.stop();
        }
    }

    @Test
    @Timeout(30)
    void exchangesAddressesOnGetAddr() throws Exception {
        RecordingListener server = new RecordingListener();
        RecordingListener client = new RecordingListener();
        NetAddress advertised = NetAddress.fromHost("10.9.9.9", 30318);
        server.advertised.add(new AddrMessage.AddrEntry(1234, advertised));

        P2PNode nodeA = new P2PNode(config(MAGIC, 60_000), server);
        P2PNode nodeB = new P2PNode(config(MAGIC, 60_000), client);
        nodeA.start();
        nodeB.start();
        try {
            nodeB.connect(nodeA.localAddress());
            await(() -> nodeB.addrMan().contains(advertised), 5_000);
            assertEquals(1, client.connected.get());
        } finally {
            nodeA.stop();
            nodeB.stop();
        }
    }

    /**
     * Item 6 (2026-12-19 review): an object the middle node REJECTED must not
     * be relayed onward. Relaying it made every peer re-validate bytes the
     * middle node had already refused, so one sender could fan out arbitrary
     * payloads.
     */
    @Test
    @Timeout(30)
    void aRejectedObjectIsNotRelayed() throws Exception {
        RecordingListener listenerA = new RecordingListener();
        RecordingListener listenerB = new RecordingListener();
        RecordingListener listenerC = new RecordingListener();
        listenerB.acceptTransactions = false;
        P2PNode nodeA = new P2PNode(config(MAGIC, 60_000), listenerA);
        P2PNode nodeB = new P2PNode(config(MAGIC, 60_000), listenerB);
        P2PNode nodeC = new P2PNode(config(MAGIC, 60_000), listenerC);
        nodeA.start();
        nodeB.start();
        nodeC.start();
        try {
            nodeB.connect(nodeA.localAddress());
            nodeC.connect(nodeB.localAddress());
            await(() -> nodeA.peerCount() == 1 && nodeB.peerCount() == 2
                    && nodeC.peerCount() == 1, 5_000);

            byte[] tx = "rejected-transaction".getBytes();
            listenerA.servedTransactions.put(hex(Sha256Hash.hashTwice(tx)), tx);
            nodeA.broadcastTransaction(tx);

            await(() -> Boolean.TRUE.equals(nodeB.peerCount() > 0), 2_000);
            Thread.sleep(500);
            assertTrue(listenerC.receivedTransactions.isEmpty(),
                    "a transaction the middle node refused was relayed to the next peer");
        } finally {
            nodeA.stop();
            nodeB.stop();
            nodeC.stop();
        }
    }

    @Test
    void payloadCapsArePerType() {
        assertTrue(P2PNode.payloadWithinCap(InventoryItem.TYPE_ATTESTATION, 64 << 10));
        assertFalse(P2PNode.payloadWithinCap(InventoryItem.TYPE_ATTESTATION, (64 << 10) + 1));
        assertTrue(P2PNode.payloadWithinCap(InventoryItem.TYPE_TX, 4 << 20));
        assertFalse(P2PNode.payloadWithinCap(InventoryItem.TYPE_TX, (4 << 20) + 1));
        int blockCap = P2PNode.maxPayloadBytes(InventoryItem.TYPE_BLOCK);
        assertTrue(blockCap >= net.bigtai.params.NetworkParameters.MAX_REWARD_BLOCK_SIZE,
                "the block payload cap must cover the consensus maximum");
        assertTrue(P2PNode.payloadWithinCap(InventoryItem.TYPE_BLOCK, 20 << 20),
                "a consensus-valid 20 MiB block must pass the P2P payload cap");
        assertTrue(P2PNode.payloadWithinCap(InventoryItem.TYPE_BLOCK,
                net.bigtai.params.NetworkParameters.MAX_DEFAULT_BLOCK_SIZE));
        assertTrue(P2PNode.payloadWithinCap(InventoryItem.TYPE_BLOCK, blockCap));
        assertFalse(P2PNode.payloadWithinCap(InventoryItem.TYPE_BLOCK, blockCap + 1),
                "a block above the consensus maximum envelope must be rejected");
    }

    @Test
    @Timeout(30)
    void relaysBlocksAcrossAMultiHopChain() throws Exception {
        RecordingListener listenerA = new RecordingListener();
        RecordingListener listenerB = new RecordingListener();
        RecordingListener listenerC = new RecordingListener();
        P2PNode nodeA = new P2PNode(config(MAGIC, 60_000), listenerA);
        P2PNode nodeB = new P2PNode(config(MAGIC, 60_000), listenerB);
        P2PNode nodeC = new P2PNode(config(MAGIC, 60_000), listenerC);
        nodeA.start();
        nodeB.start();
        nodeC.start();
        try {
            nodeB.connect(nodeA.localAddress());
            nodeC.connect(nodeB.localAddress());
            await(() -> nodeA.peerCount() == 1 && nodeB.peerCount() == 2
                    && nodeC.peerCount() == 1, 5_000);

            byte[] block = "multi-hop-block".getBytes();
            listenerA.servedBlocks.put(hex(Sha256Hash.hashTwice(block)), block);
            nodeA.broadcastBlock(block);

            await(() -> listenerC.receivedBlocks
                    .containsKey(hex(Sha256Hash.hashTwice(block))), 5_000);
            assertArrayEquals(block, listenerC.receivedBlocks
                    .get(hex(Sha256Hash.hashTwice(block))));
        } finally {
            nodeA.stop();
            nodeB.stop();
            nodeC.stop();
        }
    }

    @Test
    @Timeout(30)
    void selfAndWrongChainConnectionsNeverRegisterPeers() throws Exception {
        RecordingListener listener = new RecordingListener();
        P2PNode node = new P2PNode(config(MAGIC, 60_000), listener);
        P2PNode otherChain = new P2PNode(
                config(ChainMagic.forChainId("SOCIAL"), 60_000), new RecordingListener());
        node.start();
        otherChain.start();
        try {
            node.connect(node.localAddress());
            otherChain.connect(node.localAddress());
            Thread.sleep(500);
            assertEquals(0, node.peerCount());
            assertEquals(0, otherChain.peerCount());
        } finally {
            node.stop();
            otherChain.stop();
        }
    }

    @Test
    @Timeout(30)
    void rejectedBlocksStayInTheOrphanPoolAndAreRetried() throws Exception {
        RecordingListener server = new RecordingListener();
        RecordingListener client = new RecordingListener();
        client.acceptBlocks = false;
        P2PNode nodeA = new P2PNode(config(MAGIC, 60_000), server);
        P2PNode nodeB = new P2PNode(config(MAGIC, 60_000), client);
        nodeA.start();
        nodeB.start();
        try {
            nodeB.connect(nodeA.localAddress());
            await(() -> nodeA.peerCount() == 1 && nodeB.peerCount() == 1, 5_000);

            byte[] first = "block-one".getBytes();
            byte[] second = "block-two".getBytes();
            server.servedBlocks.put(hex(Sha256Hash.hashTwice(first)), first);
            server.servedBlocks.put(hex(Sha256Hash.hashTwice(second)), second);

            nodeA.broadcastBlock(first);
            await(() -> nodeB.peerCount() == 1 && client.receivedBlocks.isEmpty(), 500);
            assertTrue(client.receivedBlocks.isEmpty(), "block should be orphaned");

            client.acceptBlocks = true;
            nodeA.broadcastBlock(second);
            await(() -> client.receivedBlocks.containsKey(hex(Sha256Hash.hashTwice(first))), 5_000);
            await(() -> client.receivedBlocks.containsKey(hex(Sha256Hash.hashTwice(second))), 5_000);
        } finally {
            nodeA.stop();
            nodeB.stop();
        }
    }

    @Test
    @Timeout(30)
    void rejectsPeersFromAnotherGenesisEvenWithTheSameChainMagic() throws Exception {
        byte[] genesisA = new byte[32];
        genesisA[0] = 1;
        byte[] genesisB = new byte[32];
        genesisB[0] = 2;
        P2PNode nodeA = new P2PNode(config(MAGIC, 60_000, genesisA), new RecordingListener());
        P2PNode nodeB = new P2PNode(config(MAGIC, 60_000, genesisB), new RecordingListener());
        nodeA.start();
        nodeB.start();
        try {
            nodeB.connect(nodeA.localAddress());
            Thread.sleep(500);
            assertEquals(0, nodeA.peerCount());
            assertEquals(0, nodeB.peerCount());
        } finally {
            nodeA.stop();
            nodeB.stop();
        }
    }

    @Test
    @Timeout(30)
    void selectsSyncPeersByServiceBitsPruningAndCheckpoint() throws Exception {
        byte[] localFinalized = filled(32, (byte) 0x0a);
        byte[] conflictingFinalized = filled(32, (byte) 0x0b);

        RecordingListener listener = new RecordingListener();
        P2PNode local = new P2PNode(config(MAGIC, 60_000), listener);
        local.setFinalizedCheckpoint(5, localFinalized);

        P2PNode full = new P2PNode(config(MAGIC, 60_000), new RecordingListener());
        P2PNode limited = new P2PNode(config(MAGIC, 60_000), new RecordingListener(),
                P2PHashCodec.sha256d(), P2PServices.NODE_NETWORK_LIMITED, 100);
        P2PNode conflicting = new P2PNode(config(MAGIC, 60_000), new RecordingListener());
        conflicting.setFinalizedCheckpoint(5, conflictingFinalized);

        local.start();
        full.start();
        limited.start();
        conflicting.start();
        try {
            local.connect(full.localAddress());
            local.connect(limited.localAddress());
            local.connect(conflicting.localAddress());
            await(() -> local.peerCount() == 3, 5_000);

            List<P2PNode.PeerStatus> genesisRange = local.syncCandidates(0, 5, localFinalized);
            assertEquals(1, genesisRange.size());
            assertEquals(full.localAddress(), genesisRange.get(0).address());

            List<P2PNode.PeerStatus> recentRange = local.syncCandidates(200, 5, localFinalized);
            assertEquals(2, recentRange.size());
            assertTrue(recentRange.stream()
                    .anyMatch(p -> p.address().equals(full.localAddress())));
            assertTrue(recentRange.stream()
                    .anyMatch(p -> p.address().equals(limited.localAddress())));
        } finally {
            local.stop();
            full.stop();
            limited.stop();
            conflicting.stop();
        }
    }

    private static byte[] filled(int length, byte value) {
        byte[] bytes = new byte[length];
        java.util.Arrays.fill(bytes, value);
        return bytes;
    }

    @Test
    @Timeout(30)
    void servesAndConsumesBeaconHeaders() throws Exception {
        RecordingListener server = new RecordingListener();
        RecordingListener client = new RecordingListener();
        HeadersMessage.HeaderEntry entry = new HeadersMessage.HeaderEntry(
                filled(32, (byte) 1), filled(32, (byte) 2), 42, 2);
        server.headersToServe.add(entry);

        P2PNode nodeA = new P2PNode(config(MAGIC, 60_000), server);
        P2PNode nodeB = new P2PNode(config(MAGIC, 60_000), client);
        nodeA.start();
        nodeB.start();
        try {
            nodeB.connect(nodeA.localAddress());
            await(() -> nodeB.peerCount() == 1, 5_000);
            nodeB.requestHeaders(nodeA.localAddress(), List.of(new byte[32]), new byte[32], 10);
            await(() -> client.receivedHeaders.size() == 1, 5_000);
            assertEquals(entry, client.receivedHeaders.get(0));
        } finally {
            nodeA.stop();
            nodeB.stop();
        }
    }

    @Test
    @Timeout(30)
    void pingKeepsTheConnectionHealthy() throws Exception {
        RecordingListener server = new RecordingListener();
        RecordingListener client = new RecordingListener();
        P2PNode nodeA = new P2PNode(config(MAGIC, 100), server);
        P2PNode nodeB = new P2PNode(config(MAGIC, 100), client);
        nodeA.start();
        nodeB.start();
        try {
            nodeB.connect(nodeA.localAddress());
            await(() -> nodeA.peerCount() == 1 && nodeB.peerCount() == 1, 5_000);
            Thread.sleep(400);
            assertEquals(1, nodeA.peerCount());
            assertEquals(1, nodeB.peerCount());
        } finally {
            nodeA.stop();
            nodeB.stop();
        }
    }

    @Test
    @Timeout(30)
    void rejectedInventoryIsNotRememberedAsAccepted() throws Exception {
        RecordingListener server = new RecordingListener();
        RecordingListener client = new RecordingListener();
        client.acceptBlocks = false;
        P2PNode nodeA = new P2PNode(config(MAGIC, 60_000), server);
        P2PNode nodeB = new P2PNode(config(MAGIC, 60_000), client);
        nodeA.start();
        nodeB.start();
        try {
            nodeB.connect(nodeA.localAddress());
            await(() -> nodeA.peerCount() == 1 && nodeB.peerCount() == 1, 5_000);

            byte[] block = "rejected-then-valid-block".getBytes();
            byte[] hash = Sha256Hash.hashTwice(block);
            server.servedBlocks.put(hex(hash), block);

            nodeA.broadcastBlock(block);
            await(() -> client.blockAttempts.get() >= 1, 5_000);
            assertTrue(client.receivedBlocks.isEmpty());

            // 2026-12-23 review item 28: the rejected delivery must not have
            // poisoned knownInventory, so a later valid delivery is processed.
            client.acceptBlocks = true;
            nodeA.broadcastBlock(block);
            await(() -> client.receivedBlocks.containsKey(hex(hash)), 5_000);
            assertArrayEquals(block, client.receivedBlocks.get(hex(hash)));
        } finally {
            nodeA.stop();
            nodeB.stop();
        }
    }

    @Test
    @Timeout(30)
    void advancingThePrunedFloorIsReadvertisedToConnectedPeers() throws Exception {
        P2PNode nodeA = new P2PNode(config(MAGIC, 60_000), new RecordingListener());
        P2PNode nodeB = new P2PNode(config(MAGIC, 60_000), new RecordingListener());
        nodeA.start();
        nodeB.start();
        try {
            nodeB.connect(nodeA.localAddress());
            await(() -> nodeA.peerCount() == 1 && nodeB.peerCount() == 1, 5_000);

            nodeA.updateChainState(P2PServices.NODE_NETWORK_LIMITED, 100);

            assertEquals(P2PServices.NODE_NETWORK_LIMITED, nodeA.services());
            assertEquals(100, nodeA.prunedBelow());
            await(() -> nodeB.peerStatuses().stream().anyMatch(peer ->
                    peer.prunedBelow() == 100 && P2PServices.isLimited(peer.services())), 5_000);
            assertTrue(nodeB.syncCandidates(50, 0, new byte[32]).isEmpty(),
                    "a peer whose floor is above the requested height must not be a candidate");
            assertEquals(1, nodeB.syncCandidates(100, 0, new byte[32]).size());
        } finally {
            nodeA.stop();
            nodeB.stop();
        }
    }
}
