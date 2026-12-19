package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;

/**
 * Requester endpoint resolution: the static {@code server.requester} config is
 * the operator override used alone; when it is blank the node falls back to
 * the network seeds ({@code serverSeeds()}, DNS enrtree, discovered peers)
 * instead of hardcoding the mesh in every application.yml.
 */
public class RequesterSeedDiscoveryTest {

    private static void inject(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    /** NetworkParameters stub: serverSeeds overridable, dnsSeeds injectable. */
    private NetworkParameters params(String[] serverSeeds, String[] dnsSeeds) throws Exception {
        NetworkParameters p = new NetworkParameters() {
            @Override
            public String[] serverSeeds() {
                return serverSeeds;
            }
        };
        Field f = NetworkParameters.class.getDeclaredField("dnsSeeds");
        f.setAccessible(true);
        f.set(p, dnsSeeds);
        return p;
    }

    private RequesterSeedDiscovery discovery(String requester, NetworkParameters p) throws Exception {
        RequesterSeedDiscovery d = new RequesterSeedDiscovery();
        ServerConfiguration c = new ServerConfiguration();
        c.setRequester(requester);
        inject(d, "networkParameters", p);
        inject(d, "serverConfiguration", c);
        return d;
    }

    @Test
    public void staticConfigUsedAloneInOrder() throws Exception {
        RequesterSeedDiscovery d = discovery("http://a:1, http://b:2 ,http://a:1,",
                params(new String[] { "5.6.7.8:80" }, new String[0]));
        d.refresh();
        // Operator override: no seed/peer merge, config order, trimmed+deduped.
        assertEquals(List.of("http://a:1", "http://b:2"), d.getRequesters());
    }

    @Test
    public void probedPrunedPeersMoveBehindFullNodes() throws Exception {
        RequesterSeedDiscovery d = discovery("http://pruned:1,http://full:2,http://unprobed:3",
                params(new String[0], new String[0]));
        d.refresh();
        d.recordPrunedChainLength("http://pruned:1", 5000);
        d.recordPrunedChainLength("http://full:2", 0);
        assertEquals(List.of("http://full:2", "http://unprobed:3", "http://pruned:1"), d.getRequesters());
        assertEquals(5000L, d.prunedChainLength(" http://pruned:1 "));
        assertEquals(null, d.prunedChainLength("http://unprobed:3"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void verifiedPeersListSelfAndFreshlyProbedPeers() throws Exception {
        RequesterSeedDiscovery d = discovery("http://a:1", params(new String[0], new String[0]));
        ServerConfiguration c = (ServerConfiguration) get(d, "serverConfiguration");
        c.setServerurl("https://self.example");
        c.setChain("L0");
        d.recordPrunedChainLength("http://full:2", 0);
        d.recordPrunedChainLength("http://pruned:3", 5000);
        d.recordPrunedChainLength("http://stale:4", 0);
        ((java.util.Map<String, Long>) get(d, "lastProbeMillis")).put("http://stale:4",
                System.currentTimeMillis() - RequesterSeedDiscovery.SHARE_FRESH_MS - 1);

        java.util.Map<String, String> modes = new java.util.HashMap<>();
        for (net.bigtai.response.ServerInfo s : d.verifiedPeers()) {
            assertEquals("L0", s.getChain());
            modes.put(s.getUrl(), s.getServermode());
        }
        assertEquals(java.util.Map.of("https://self.example", "fullnode", "http://full:2", "fullnode",
                "http://pruned:3", "fullpruned"), modes);
    }

    @Test
    public void peerExchangeAddsVerifiedPeersOfKnownNodes() throws Exception {
        com.sun.net.httpserver.HttpServer peer = com.sun.net.httpserver.HttpServer
                .create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        byte[] body = ("{\"serverInfoList\":[{\"url\":\"http://5.6.7.8:9\",\"chain\":\"L0\",\"status\":\"active\"},"
                + "{\"url\":\"http://other-chain:9\",\"chain\":\"SOCIAL\",\"status\":\"active\"},"
                + "{\"url\":\"file:///etc/passwd\",\"chain\":\"L0\",\"status\":\"active\"},"
                + "{\"url\":\"http://127.0.0.1:8081\",\"chain\":\"L0\",\"status\":\"active\"},"
                + "{\"url\":\"http://localhost:8081\",\"chain\":\"L0\",\"status\":\"active\"},"
                + "{\"url\":\"http://169.254.169.254/latest/meta-data\",\"chain\":\"L0\",\"status\":\"active\"},"
                + "{\"url\":\"http://[::1]:8081\",\"chain\":\"L0\",\"status\":\"active\"},"
                + "{\"url\":\"http://user:pass@5.6.7.8:9\",\"chain\":\"L0\",\"status\":\"active\"}]}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        peer.createContext("/serverinfolist", ex -> {
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        peer.start();
        try {
            String peerUrl = "http://127.0.0.1:" + peer.getAddress().getPort();
            RequesterSeedDiscovery d = discovery(null, params(new String[] { peerUrl }, new String[0]));
            ((ServerConfiguration) get(d, "serverConfiguration")).setChain("L0");
            d.refresh();
            d.refresh();
            assertEquals(List.of(peerUrl, "http://5.6.7.8:9"), d.getRequesters());
        } finally {
            peer.stop(0);
        }
    }

    @Test
    public void discoveredEndpointsAreCappedAndRejectLoopbackOrLinkLocal() {
        java.util.Set<String> found = new java.util.LinkedHashSet<>();
        // Unsafe literal targets are rejected; ordinary hostnames are kept.
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.addDiscovered(found, "http://127.0.0.1:8081"));
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.addDiscovered(found, "http://[::1]:8081"));
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.addDiscovered(found, "http://169.254.169.254/latest"));
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.addDiscovered(found, "localhost:8081"));
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.addDiscovered(found, "http://localhost.:8081"));
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.addDiscovered(found, "http://unresolvable.invalid:8081"));
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.addDiscovered(found, "ftp://peer:21"));
        org.junit.jupiter.api.Assertions.assertTrue(found.isEmpty());
        org.junit.jupiter.api.Assertions.assertTrue(
                RequesterSeedDiscovery.addDiscovered(found, "http://5.6.7.8:8081"));

        // A Sybil flood cannot grow the candidate list past the cap.
        for (int i = 0; i < RequesterSeedDiscovery.MAX_REQUESTERS + 50; i++) {
            RequesterSeedDiscovery.addDiscovered(found, "http://5.6.7.8:" + (10000 + i));
        }
        assertEquals(RequesterSeedDiscovery.MAX_REQUESTERS, found.size());
    }

    @Test
    public void trailingDotAndAmbiguousNumericAliasesAreRejected() {
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.isSafeDiscoveredUrl("http://localhost.:8081"));
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.isSafeDiscoveredUrl("http://127.0.0.1.:8081"));
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.isSafeDiscoveredUrl("http://127.1:8081"));
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.isSafeDiscoveredUrl("http://0x7f.0.0.1:8081"));
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.isSafeDiscoveredUrl("http://0177.0.0.1:8081"));
        java.util.Set<String> found = new java.util.LinkedHashSet<>();
        org.junit.jupiter.api.Assertions.assertFalse(
                RequesterSeedDiscovery.addDiscovered(found, "http://localhost.:8081"));
        org.junit.jupiter.api.Assertions.assertTrue(found.isEmpty());
    }

    private static Object get(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    @Test
    public void blankConfigFallsBackToServerSeeds() throws Exception {
        RequesterSeedDiscovery d = discovery(null, params(new String[] { "5.6.7.8:8081" }, new String[0]));
        d.refresh();
        assertEquals(List.of("http://5.6.7.8:8081"), d.getRequesters());

        RequesterSeedDiscovery d2 = discovery("  ", params(new String[] { "5.6.7.8:8081" }, new String[0]));
        d2.refresh();
        assertEquals(List.of("http://5.6.7.8:8081"), d2.getRequesters());
    }

    @Test
    public void unresolvableDnsSeedIsTolerated() throws Exception {
        // Malformed/unresolvable enrtree must be skipped, not break refresh.
        RequesterSeedDiscovery d = discovery(null,
                params(new String[] { "5.6.7.8:8081" }, new String[] { "enrtree://bad@requester-seed.invalid" }));
        d.refresh();
        assertEquals(List.of("http://5.6.7.8:8081"), d.getRequesters());
    }

    @Test
    public void noSeedsYieldsEmptyNeverNull() throws Exception {
        RequesterSeedDiscovery d = discovery(null, params(new String[0], new String[0]));
        d.refresh();
        assertNotNull(d.getRequesters());
        assertTrue(d.getRequesters().isEmpty());
    }

    @Test
    public void toUrlKeepsSchemePrefixesBareHostPort() {
        assertEquals("https://eu1.bigtangle.org", RequesterSeedDiscovery.toUrl(" https://eu1.bigtangle.org "));
        assertEquals("http://5.6.7.8:8081", RequesterSeedDiscovery.toUrl("5.6.7.8:8081"));
    }

    @Test
    public void registrySeedsComeFromConfigWhenSet() throws Exception {
        RequesterSeedDiscovery d = discovery(null, params(new String[0], new String[0]));
        ServerConfiguration c = new ServerConfiguration();
        c.getSeeds().setUrls("http://reg1:8089, http://reg2:8089");
        inject(d, "serverConfiguration", c);
        assertEquals(2, d.registrySeeds().length);
    }

    @Test
    public void registrySeedsFallBackToParams() throws Exception {
        NetworkParameters p = new NetworkParameters() {
            @Override
            public String[] serverSeeds() {
                return new String[0];
            }

            @Override
            public String[] registrySeeds() {
                return new String[] { "http://reg.example:8089" };
            }
        };
        RequesterSeedDiscovery d = discovery(null, p);
        assertEquals(1, d.registrySeeds().length);
    }
}
