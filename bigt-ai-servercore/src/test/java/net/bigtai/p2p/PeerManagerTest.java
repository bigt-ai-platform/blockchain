package net.bigtai.p2p;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.List;

import net.bigtai.params.MainNetParams;

public class PeerManagerTest {

    private PeerConfiguration createConfig() {
        PeerConfiguration config = new PeerConfiguration();
        config.setUdpPort(0);
        config.setTcpPort(0);
        config.setBucketSize(16);
        config.setMaxPeers(100);
        config.setActivePeers(8);
        config.setMinValidators(0);
        config.setScoreFloor(0.0);
        return config;
    }

    @Test
    public void testPeerManagerCreation() {
        PeerConfiguration config = createConfig();
        PeerManager manager = new PeerManager(config);
        assertNotNull(manager.getSelfRecord());
        assertNotNull(manager.getRoutingTable());
        assertNotNull(manager.getActivePool());
    }

    @Test
    public void testUpdatePeer() {
        PeerConfiguration config = createConfig();
        PeerManager manager = new PeerManager(config);

        NodeRecord.KeyPair kp = NodeRecord.generateKeyPair();
        NodeRecord peer = NodeRecord.createSelf(kp, "192.168.1.1", 30303, 30304, 1);
        assertTrue(manager.updatePeer(peer));

        List<NodeRecord> closest = manager.findClosest(peer.getNodeId(), 10);
        assertFalse(closest.isEmpty());
    }

    @Test
    public void testRemovePeer() {
        PeerConfiguration config = createConfig();
        PeerManager manager = new PeerManager(config);

        NodeRecord.KeyPair kp = NodeRecord.generateKeyPair();
        NodeRecord peer = NodeRecord.createSelf(kp, "192.168.1.1", 30303, 30304, 1);
        manager.updatePeer(peer);
        assertTrue(manager.removePeer(peer.getNodeId()));

        List<NodeRecord> closest = manager.findClosest(peer.getNodeId(), 10);
        assertTrue(closest.isEmpty());
    }

    @Test
    public void testGetActivePeersEmpty() {
        PeerConfiguration config = createConfig();
        PeerManager manager = new PeerManager(config);
        assertTrue(manager.getActivePeers().isEmpty());
    }

    @Test
    public void testScoreIsCreatedOnUpdate() {
        PeerConfiguration config = createConfig();
        PeerManager manager = new PeerManager(config);

        NodeRecord.KeyPair kp = NodeRecord.generateKeyPair();
        NodeRecord peer = NodeRecord.createSelf(kp, "192.168.1.1", 30303, 30304, 1);
        manager.updatePeer(peer);

        assertNotNull(manager.getScore(peer.getNodeId()));
    }

    @Test
    public void testDoesNotAddSelf() {
        PeerConfiguration config = createConfig();
        PeerManager manager = new PeerManager(config);
        assertFalse(manager.updatePeer(manager.getSelfRecord()));
    }

    @Test
    public void testDnsSeedsFallBackToNetworkParams() {
        PeerConfiguration config = createConfig();
        PeerManager manager = new PeerManager(config);

        // No peer.dnsSeeds and no network params -> nothing to bootstrap from.
        assertTrue(manager.dnsSeedsForBootstrap().isEmpty());

        // Shipped parameters carry no placeholder DNS seed; an operator that
        // configures a seed on the chain parameters gets it wired through.
        manager.networkParameters = new MainNetParams();
        assertTrue(manager.dnsSeedsForBootstrap().isEmpty());
        MainNetParams configured = new MainNetParams() {
            {
                dnsSeeds = new String[] { "enrtree://test-seed@example.org" };
            }
        };
        manager.networkParameters = configured;
        assertEquals(List.of("enrtree://test-seed@example.org"), manager.dnsSeedsForBootstrap());

        // An explicit peer.dnsSeeds override wins.
        config.setDnsSeeds(List.of("srv://_bigtangle._tcp.example.org"));
        assertEquals(List.of("srv://_bigtangle._tcp.example.org"), manager.dnsSeedsForBootstrap());
    }

    @Test
    public void testRecordObservationUpdatesMatchingPeer() {
        PeerConfiguration config = createConfig();
        PeerManager manager = new PeerManager(config);

        NodeRecord.KeyPair kp = NodeRecord.generateKeyPair();
        NodeRecord peer = NodeRecord.createSelf(kp, "192.168.1.1", 30303, 30304, 1);
        manager.updatePeer(peer);

        manager.recordObservation("192.168.1.1", 30304, 500, 50, true);

        PeerScore score = manager.getScore(peer.getNodeId());
        assertNotNull(score);
        assertEquals(500, score.getChainLength());
        assertEquals(50, score.getResponseTime());
        assertEquals(1, score.getTotalRequests());
        assertEquals(1, score.getSuccessfulRequests());
    }

    @Test
    public void testRecordObservationIgnoresUnknownHostPort() {
        PeerConfiguration config = createConfig();
        PeerManager manager = new PeerManager(config);

        NodeRecord.KeyPair kp = NodeRecord.generateKeyPair();
        NodeRecord peer = NodeRecord.createSelf(kp, "192.168.1.1", 30303, 30304, 1);
        manager.updatePeer(peer);

        // Wrong port then wrong host: neither must touch the peer's score.
        manager.recordObservation("192.168.1.1", 9999, 500, 50, true);
        manager.recordObservation("10.0.0.9", 30304, 500, 50, true);

        PeerScore score = manager.getScore(peer.getNodeId());
        assertEquals(0, score.getChainLength());
        assertEquals(0, score.getTotalRequests());
    }
}
