package net.bigtangle.p2p.node;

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

import net.bigtangle.core.Sha256Hash;
import net.bigtangle.p2p.wire.AddrMessage;
import net.bigtangle.p2p.wire.ChainMagic;
import net.bigtangle.p2p.wire.NetAddress;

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

        @Override
        public boolean onBlock(byte[] hash, byte[] bytes) {
            if (!acceptBlocks) {
                return false;
            }
            String key = hex(Sha256Hash.hashTwice(bytes));
            receivedBlocks.put(key, bytes);
            servedBlocks.putIfAbsent(key, bytes);
            return true;
        }

        @Override
        public void onTransaction(byte[] hash, byte[] bytes) {
            receivedTransactions.put(hex(hash), bytes);
        }

        @Override
        public void onAttestation(byte[] hash, byte[] bytes) {
            receivedAttestations.put(hex(hash), bytes);
        }

        @Override
        public List<AddrMessage.AddrEntry> addresses() {
            return advertised;
        }

        @Override
        public void onPeerConnected(NetAddress address, boolean inbound) {
            connected.incrementAndGet();
        }
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    private static P2PNodeConfig config(byte[] magic, long pingMs) {
        return config(magic, pingMs, new byte[32]);
    }

    private static P2PNodeConfig config(byte[] magic, long pingMs, byte[] genesis) {
        return new P2PNodeConfig(0, magic, List.of(), "bigtangle:test", 0, 8,
                1 << 20, pingMs, 60_000, genesis);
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
}
