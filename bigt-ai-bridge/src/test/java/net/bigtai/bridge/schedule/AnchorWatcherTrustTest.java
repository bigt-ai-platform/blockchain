package net.bigtai.bridge.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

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
 * H2 (2026-12-23 review): the watcher must not adopt or downgrade anchors from
 * an L0 endpoint unless the operator explicitly trusted it. A false/forged
 * "confirmed" flag must change neither the L1 head nor local anchor rows.
 */
class AnchorWatcherTrustTest {

    @Test
    void untrustedWatcherIgnoresConfirmedAndUnconfirmedL0Rows() throws Exception {
        NetworkParameters params = TestParams.get();
        String chainId = params.getChainId();
        Sha256Hash localHash = Sha256Hash.of("local-anchor".getBytes());
        Sha256Hash remoteHash = Sha256Hash.of("remote-anchor".getBytes());
        AnchorRecord local = new AnchorRecord(chainId, Sha256Hash.of("local-head".getBytes()), 5L,
                Sha256Hash.of("local-root".getBytes()), "sig", localHash, true);
        AnchorRecord remoteConfirmed = new AnchorRecord(chainId, Sha256Hash.of("remote-head".getBytes()), 6L,
                Sha256Hash.of("remote-root".getBytes()), "sig", remoteHash, true);
        AnchorRecord remoteUnconfirmed = new AnchorRecord(chainId, Sha256Hash.of("local-head".getBytes()), 5L,
                Sha256Hash.of("local-root".getBytes()), "sig", localHash, false);

        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/getAnchors", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] response = Json.jsonmapper().writeValueAsBytes(List.of(remoteUnconfirmed, remoteConfirmed));
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            TestBridgeStore fake = new TestBridgeStore();
            fake.anchors.put(localHash, local);
            TXReward reward = new TXReward();
            reward.setBlockHash(Sha256Hash.of("tip".getBytes()));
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
            set(watcher, "bridgeConfiguration", new BridgeConfiguration()); // trustedL0Source=false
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

            assertEquals(0, requests.get(), "an untrusted watcher must not even poll the L0 endpoint");
            assertTrue(fake.anchors.get(localHash).isConfirmed(),
                    "an L0 'unconfirmed' flag must not downgrade a local row without trust");
            assertFalse(fake.anchors.containsKey(remoteHash),
                    "an L0 'confirmed' flag must not be adopted without trust");
        } finally {
            server.stop(0);
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = AnchorWatcherService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
