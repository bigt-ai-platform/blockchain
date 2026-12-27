package net.bigtai.bridge.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import net.bigtai.bridge.AnchorConfiguration;
import net.bigtai.bridge.AnchorService;
import net.bigtai.bridge.BridgeConfiguration;
import net.bigtai.bridge.L0AnchorVerdict;
import net.bigtai.bridge.TestBridgeStore;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * C1 (2026-12-26 review): in light-client mode the L0 endpoint's "confirmed"
 * flag is an availability hint, never proof. A valid finalized inclusion proof
 * must adopt even when every endpoint reports confirmed=false, a confirmed=true
 * claim without a valid proof must be rejected, and a flood of unconfirmed rows
 * cannot starve an honest unconfirmed anchor forever.
 */
class AnchorWatcherLightClientTest {

    private static final class CountingAnchorService extends AnchorService {
        final Set<Sha256Hash> verified = new HashSet<>();
        final List<Sha256Hash> requests = new ArrayList<>();
        volatile Sha256Hash lastRequested;

        CountingAnchorService(Sha256Hash... hashes) {
            this.verified.addAll(List.of(hashes));
        }

        @Override
        public L0AnchorVerdict verifyL0AnchorRecord(AnchorRecord record, List<String> l0Urls,
                BlockStoreInterface store, long deadlineNanos) {
            if (record == null || record.getBlockHash() == null) {
                return L0AnchorVerdict.UNKNOWN;
            }
            requests.add(record.getBlockHash());
            lastRequested = record.getBlockHash();
            return verified.contains(record.getBlockHash())
                    ? L0AnchorVerdict.VERIFIED : L0AnchorVerdict.UNKNOWN;
        }
    }

    private static final class AdoptingWatcher extends AnchorWatcherService {
        final AtomicInteger reorgs = new AtomicInteger();

        @Override
        boolean reorgToAnchoredTip(AnchorRecord anchor, BlockStoreInterface store) {
            reorgs.incrementAndGet();
            return true;
        }
    }

    @Test
    void unconfirmedEndpointClaimIsStillVerifiedAndAdoptedInLightClientMode() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        Sha256Hash anchorHash = Sha256Hash.of("lc-honest-anchor".getBytes());
        AnchorRecord remote = row(params, anchorHash, 7L, false);
        HttpServer server = anchorsServer(List.of(remote));
        try {
            TestBridgeStore fake = baseStore();
            CountingAnchorService anchorService = new CountingAnchorService(anchorHash);
            AdoptingWatcher watcher = watcher(params, server, fake, anchorService);

            watcher.watchAnchors();

            assertTrue(anchorService.requests.contains(anchorHash),
                    "a confirmed=false row must still be verified against a finalized proof");
            AnchorRecord adopted = fake.anchors.get(anchorHash);
            assertTrue(adopted != null, "the verified anchor must be adopted");
            assertTrue(adopted.isConfirmed(),
                    "a verified finalized proof is the confirmation evidence");
            assertEquals(1, watcher.reorgs.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void confirmedEndpointClaimWithoutValidProofIsRejectedInLightClientMode() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        Sha256Hash anchorHash = Sha256Hash.of("lc-unproven-anchor".getBytes());
        AnchorRecord remote = row(params, anchorHash, 7L, true);
        HttpServer server = anchorsServer(List.of(remote));
        try {
            TestBridgeStore fake = baseStore();
            CountingAnchorService anchorService = new CountingAnchorService();
            AdoptingWatcher watcher = watcher(params, server, fake, anchorService);

            watcher.watchAnchors();

            assertTrue(anchorService.requests.contains(anchorHash),
                    "a confirmed=true row must still be verified in light-client mode");
            assertFalse(fake.anchors.containsKey(anchorHash),
                    "confirmed=true without a valid finalized proof must not adopt");
            assertEquals(0, watcher.reorgs.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unconfirmedFloodIsBoundedAndRotatedSoTheHonestRowIsReached() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        Sha256Hash honestHash = Sha256Hash.of("lc-honest-low".getBytes());
        List<AnchorRecord> rows = new ArrayList<>();
        rows.add(row(params, honestHash, 5L, false));
        for (int i = 0; i < 20; i++) {
            rows.add(row(params, Sha256Hash.of(("lc-junk-" + i).getBytes()), 10L + i, false));
        }
        HttpServer server = anchorsServer(rows);
        try {
            TestBridgeStore fake = baseStore();
            CountingAnchorService anchorService = new CountingAnchorService(honestHash);
            AdoptingWatcher watcher = watcher(params, server, fake, anchorService);

            for (int attempt = 0; attempt < 4 && !fake.anchors.containsKey(honestHash);
                    attempt++) {
                int before = anchorService.requests.size();
                watcher.watchAnchors();
                assertTrue(anchorService.requests.size() - before
                                <= AnchorWatcherService.MAX_LIGHT_CLIENT_ANCHOR_CHECKS,
                        "every pass stays bounded");
            }
            assertTrue(fake.anchors.containsKey(honestHash),
                    "a later rotated pass reaches and adopts the honest unconfirmed anchor");
            assertTrue(fake.anchors.get(honestHash).isConfirmed());
            assertTrue(anchorService.requests.size()
                    <= 4 * AnchorWatcherService.MAX_LIGHT_CLIENT_ANCHOR_CHECKS,
                    "every pass stays bounded");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void confirmedRowFloodSharesTheBoundedRotatedBudget() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        Sha256Hash honestHash = Sha256Hash.of("lc-honest-low-confirmed-flood".getBytes());
        List<AnchorRecord> rows = new ArrayList<>();
        rows.add(row(params, honestHash, 5L, false));
        for (int i = 0; i < 20; i++) {
            rows.add(row(params, Sha256Hash.of(("lc-confirmed-junk-" + i).getBytes()),
                    10L + i, true));
        }
        HttpServer server = anchorsServer(rows);
        try {
            TestBridgeStore fake = baseStore();
            CountingAnchorService anchorService = new CountingAnchorService(honestHash);
            AdoptingWatcher watcher = watcher(params, server, fake, anchorService);

            for (int pass = 0; pass < 4 && !fake.anchors.containsKey(honestHash); pass++) {
                int before = anchorService.requests.size();
                watcher.watchAnchors();
                assertTrue(anchorService.requests.size() - before
                                <= AnchorWatcherService.MAX_LIGHT_CLIENT_ANCHOR_CHECKS,
                        "a confirmed=true flood must not bypass the single verification budget");
            }
            assertTrue(fake.anchors.containsKey(honestHash),
                    "rotation reaches the honest row despite the confirmed-row flood");
            assertTrue(fake.anchors.get(honestHash).isConfirmed());
            assertTrue(anchorService.requests.size()
                    <= 4 * AnchorWatcherService.MAX_LIGHT_CLIENT_ANCHOR_CHECKS,
                    "every pass stays bounded");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void changingHashUnconfirmedFloodAdvancesBySortedPosition() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        Sha256Hash honestHash = Sha256Hash.of("lc-honest-changing-flood".getBytes());
        AtomicInteger pass = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/getAnchors", exchange -> {
            exchange.getRequestBody().readAllBytes();
            List<AnchorRecord> rows = new ArrayList<>();
            rows.add(row(params, honestHash, 5L, false));
            int p = pass.incrementAndGet();
            for (int i = 0; i < 20; i++) {
                rows.add(row(params, Sha256Hash.of(("lc-changing-" + p + "-" + i).getBytes()),
                        10L + i, false));
            }
            byte[] response = Json.jsonmapper().writeValueAsBytes(rows);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            TestBridgeStore fake = baseStore();
            CountingAnchorService anchorService = new CountingAnchorService(honestHash);
            AdoptingWatcher watcher = watcher(params, server, fake, anchorService);

            for (int attempt = 0; attempt < 4 && !fake.anchors.containsKey(honestHash);
                    attempt++) {
                int before = anchorService.requests.size();
                watcher.watchAnchors();
                assertTrue(anchorService.requests.size() - before
                                <= AnchorWatcherService.MAX_LIGHT_CLIENT_ANCHOR_CHECKS,
                        "every pass stays bounded");
            }
            assertTrue(fake.anchors.containsKey(honestHash),
                    "when the previous row hash changes every pass, the sorted-position cursor "
                            + "still advances and reaches the honest row");
            assertTrue(fake.anchors.get(honestHash).isConfirmed());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void promotingTheLastCheckedHashToTheFrontEveryPassCannotStarveTheHonestRow()
            throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        Sha256Hash honestHash = Sha256Hash.of("lc-honest-promoted-front".getBytes());
        List<Sha256Hash> fakeHashes = new ArrayList<>();
        java.util.Map<String, Long> heights = new java.util.HashMap<>();
        for (int i = 0; i < 20; i++) {
            Sha256Hash hash = Sha256Hash.of(("lc-promote-junk-" + i).getBytes());
            fakeHashes.add(hash);
            heights.put(hash.toString(), 10L + i);
        }
        heights.put(honestHash.toString(), 5L);
        CountingAnchorService anchorService = new CountingAnchorService(honestHash);
        AtomicInteger pass = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/getAnchors", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int currentPass = pass.incrementAndGet();
            Sha256Hash promoted = anchorService.lastRequested;
            if (promoted != null && heights.containsKey(promoted.toString())) {
                heights.put(promoted.toString(), 1000L + currentPass * 100L);
            }
            List<AnchorRecord> rows = new ArrayList<>();
            rows.add(row(params, honestHash, heights.get(honestHash.toString()), false));
            for (Sha256Hash fake : fakeHashes) {
                rows.add(row(params, fake, heights.get(fake.toString()), false));
            }
            byte[] response = Json.jsonmapper().writeValueAsBytes(rows);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            TestBridgeStore fake = baseStore();
            AdoptingWatcher watcher = watcher(params, server, fake, anchorService);

            for (int attempt = 0; attempt < 4 && !fake.anchors.containsKey(honestHash);
                    attempt++) {
                int before = anchorService.requests.size();
                watcher.watchAnchors();
                assertTrue(anchorService.requests.size() - before
                                <= AnchorWatcherService.MAX_LIGHT_CLIENT_ANCHOR_CHECKS,
                        "every pass stays bounded");
            }
            assertTrue(fake.anchors.containsKey(honestHash),
                    "promoting the last checked hash to the front every pass must not starve "
                            + "the honest row");
            assertTrue(fake.anchors.get(honestHash).isConfirmed());
            assertEquals(1, watcher.reorgs.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rowsForAnotherChainAreDroppedBeforeTheVerificationBudget() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        Sha256Hash honestHash = Sha256Hash.of("lc-honest-chain-filter".getBytes());
        List<AnchorRecord> rows = new ArrayList<>();
        rows.add(row(params, honestHash, 5L, false));
        for (int i = 0; i < 20; i++) {
            Sha256Hash fakeHash = Sha256Hash.of(("lc-foreign-" + i).getBytes());
            rows.add(new AnchorRecord("another-chain",
                    Sha256Hash.of(("foreign-head-" + i).getBytes()), 50L + i,
                    Sha256Hash.of(("foreign-root-" + i).getBytes()), "sig", fakeHash, true));
        }
        HttpServer server = anchorsServer(rows);
        try {
            TestBridgeStore fake = baseStore();
            CountingAnchorService anchorService = new CountingAnchorService(honestHash);
            AdoptingWatcher watcher = watcher(params, server, fake, anchorService);

            watcher.watchAnchors();

            assertEquals(List.of(honestHash), anchorService.requests,
                    "foreign-chain rows must not consume this chain's verification budget");
            assertTrue(fake.anchors.containsKey(honestHash));
            assertTrue(fake.anchors.get(honestHash).isConfirmed());
        } finally {
            server.stop(0);
        }
    }

    private static AnchorRecord row(NetworkParameters params, Sha256Hash blockHash, long height,
            boolean confirmed) {
        return new AnchorRecord(params.getChainId(), Sha256Hash.of(("head-" + blockHash).getBytes()),
                height, Sha256Hash.of(("root-" + blockHash).getBytes()), "sig", blockHash,
                confirmed);
    }

    private static TestBridgeStore baseStore() {
        TestBridgeStore fake = new TestBridgeStore();
        TXReward reward = new TXReward();
        reward.setBlockHash(Sha256Hash.of("lc-tip".getBytes()));
        reward.setPrevBlockHash(Sha256Hash.of("lc-prev".getBytes()));
        reward.setChainLength(10L);
        fake.maxReward = reward;
        return fake;
    }

    private static AdoptingWatcher watcher(NetworkParameters params, HttpServer server,
            TestBridgeStore fake, AnchorService anchorService) throws Exception {
        AnchorConfiguration anchorConfig = new AnchorConfiguration();
        anchorConfig.setActive(true);
        anchorConfig.setL0Url("http://127.0.0.1:" + server.getAddress().getPort());
        ScheduleConfiguration schedule = new ScheduleConfiguration();
        schedule.setChainlength_active(true);
        ServerConfiguration serverConfig = new ServerConfiguration();
        serverConfig.setServiceReady(true);
        AdoptingWatcher watcher = new AdoptingWatcher();
        set(watcher, "anchorConfiguration", anchorConfig);
        set(watcher, "bridgeConfiguration", new BridgeConfiguration());
        set(watcher, "scheduleConfiguration", schedule);
        set(watcher, "serverConfiguration", serverConfig);
        set(watcher, "networkParameters", params);
        set(watcher, "cacheBlockService", new CacheBlockService());
        set(watcher, "jsonmapper", Json.jsonmapper());
        set(watcher, "anchorService", anchorService);
        set(watcher, "storeService", new StoreService() {
            @Override
            public BlockStoreInterface getStore() {
                return fake.proxy();
            }
        });
        return watcher;
    }

    private static HttpServer anchorsServer(List<AnchorRecord> rows) throws Exception {
        byte[] response = Json.jsonmapper().writeValueAsBytes(rows);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/getAnchors", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = AnchorWatcherService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
