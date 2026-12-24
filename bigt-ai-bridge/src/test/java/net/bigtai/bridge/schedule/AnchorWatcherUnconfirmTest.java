package net.bigtai.bridge.schedule;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import net.bigtai.bridge.AnchorConfiguration;
import net.bigtai.bridge.BridgeConfiguration;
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
import net.bigtai.utils.Json;

/**
 * C-3 regression: L0 unconfirmation must not leave the local L1 anchor row
 * permanently confirmed. The watcher polls unconfirmed rows and downgrades the
 * matching local confirmation (unwind policy).
 */
class AnchorWatcherUnconfirmTest {

    @Test
    void anAnchorUnconfirmedOnL0IsDowngradedLocally() throws Exception {
        NetworkParameters params = TestParams.get();
        String chainId = params.getChainId();
        Sha256Hash blockHash = Sha256Hash.of("anchor-block".getBytes());
        AnchorRecord local = new AnchorRecord(chainId, Sha256Hash.of("head".getBytes()), 7L,
                Sha256Hash.of("root".getBytes()), "sig", blockHash, true);
        AnchorRecord remoteUnconfirmed = new AnchorRecord(chainId, Sha256Hash.of("head".getBytes()), 7L,
                Sha256Hash.of("root".getBytes()), "sig", blockHash, false);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/getAnchors", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] response = Json.jsonmapper().writeValueAsBytes(List.of(remoteUnconfirmed));
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            TestBridgeStore fake = new TestBridgeStore();
            fake.anchors.put(blockHash, local);
            TXReward reward = new TXReward();
            reward.setBlockHash(Sha256Hash.of("local-tip".getBytes()));
            reward.setPrevBlockHash(Sha256Hash.of("local-prev".getBytes()));
            reward.setChainLength(10L);
            fake.maxReward = reward;

            AnchorConfiguration anchorConfig = new AnchorConfiguration();
            anchorConfig.setActive(true);
            anchorConfig.setL0Url("http://127.0.0.1:" + server.getAddress().getPort());
            ScheduleConfiguration schedule = new ScheduleConfiguration();
            schedule.setChainlength_active(true);
            ServerConfiguration serverConfig = new ServerConfiguration();
            serverConfig.setServiceReady(true);

            AnchorWatcherService watcher = new AnchorWatcherService();
            set(watcher, "anchorConfiguration", anchorConfig);
            set(watcher, "bridgeConfiguration", trustedBridge());
            set(watcher, "scheduleConfiguration", schedule);
            set(watcher, "serverConfiguration", serverConfig);
            set(watcher, "networkParameters", params);
            set(watcher, "cacheBlockService", new CacheBlockService());
            set(watcher, "jsonmapper", Json.jsonmapper());
            set(watcher, "storeService", new StoreService() {
                @Override
                public net.bigtai.store.BlockStoreInterface getStore() {
                    return fake.proxy();
                }
            });

            assertTrue(fake.anchors.get(blockHash).isConfirmed(), "fixture starts locally confirmed");
            watcher.watchAnchors();
            assertFalse(fake.anchors.get(blockHash).isConfirmed(),
                    "an anchor unconfirmed on L0 must not stay confirmed on L1");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anAnchorBelowTheConfirmedFloorIsStillCheckedAndDowngraded() throws Exception {
        NetworkParameters params = TestParams.get();
        String chainId = params.getChainId();
        Sha256Hash lowHash = Sha256Hash.of("anchor-low".getBytes());
        Sha256Hash highHash = Sha256Hash.of("anchor-high".getBytes());
        AnchorRecord localLow = new AnchorRecord(chainId, Sha256Hash.of("head-low".getBytes()), 5L,
                Sha256Hash.of("root-low".getBytes()), "sig", lowHash, true);
        AnchorRecord localHigh = new AnchorRecord(chainId, Sha256Hash.of("head-high".getBytes()), 10L,
                Sha256Hash.of("root-high".getBytes()), "sig", highHash, true);
        AnchorRecord remoteLowUnconfirmed = new AnchorRecord(chainId, Sha256Hash.of("head-low".getBytes()), 5L,
                Sha256Hash.of("root-low".getBytes()), "sig", lowHash, false);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/getAnchors", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> request =
                    (java.util.Map<String, Object>) Json.jsonmapper().readValue(body, java.util.Map.class);
            List<AnchorRecord> rows;
            Object blockHash = request.get("blockHash");
            if (blockHash != null) {
                rows = lowHash.toString().equals(blockHash.toString())
                        ? List.of(remoteLowUnconfirmed) : List.of();
            } else {
                // The paged scan starts at the highest locally confirmed anchor
                // (height 10), so the height-5 anchor is not returned here.
                long sinceHeight = ((Number) request.getOrDefault("sinceHeight", 0)).longValue();
                rows = sinceHeight > 5L ? List.of() : List.of(remoteLowUnconfirmed);
            }
            byte[] response = Json.jsonmapper().writeValueAsBytes(rows);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            TestBridgeStore fake = new TestBridgeStore();
            fake.anchors.put(lowHash, localLow);
            fake.anchors.put(highHash, localHigh);
            TXReward reward = new TXReward();
            reward.setBlockHash(Sha256Hash.of("local-tip".getBytes()));
            reward.setPrevBlockHash(Sha256Hash.of("local-prev".getBytes()));
            reward.setChainLength(20L);
            fake.maxReward = reward;

            AnchorConfiguration anchorConfig = new AnchorConfiguration();
            anchorConfig.setActive(true);
            anchorConfig.setL0Url("http://127.0.0.1:" + server.getAddress().getPort());
            ScheduleConfiguration schedule = new ScheduleConfiguration();
            schedule.setChainlength_active(true);
            ServerConfiguration serverConfig = new ServerConfiguration();
            serverConfig.setServiceReady(true);

            AnchorWatcherService watcher = new AnchorWatcherService();
            set(watcher, "anchorConfiguration", anchorConfig);
            set(watcher, "bridgeConfiguration", trustedBridge());
            set(watcher, "scheduleConfiguration", schedule);
            set(watcher, "serverConfiguration", serverConfig);
            set(watcher, "networkParameters", params);
            set(watcher, "cacheBlockService", new CacheBlockService());
            set(watcher, "jsonmapper", Json.jsonmapper());
            set(watcher, "storeService", new StoreService() {
                @Override
                public net.bigtai.store.BlockStoreInterface getStore() {
                    return fake.proxy();
                }
            });

            watcher.watchAnchors();
            assertFalse(fake.anchors.get(lowHash).isConfirmed(),
                    "a lower anchor unconfirmed on L0 must be downgraded even below the fetch floor");
            assertTrue(fake.anchors.get(highHash).isConfirmed(),
                    "the higher still-confirmed anchor must stay confirmed");
        } finally {
            server.stop(0);
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = AnchorWatcherService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static BridgeConfiguration trustedBridge() {
        BridgeConfiguration bridge = new BridgeConfiguration();
        bridge.setTrustedL0Source(true);
        return bridge;
    }
}
