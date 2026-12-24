package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.schedule.PegOutRetryService;
import net.bigtai.core.Sha256Hash;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H1 (2026-12-23 review): one malformed/failing burn must not abort the whole
 * retry loop and starve every later valid peg-out.
 */
class PegOutRetryIsolationTest {

    @Test
    void aFailingBurnDoesNotBlockALaterValidPegOut() throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        AnchorRecord bad = new AnchorRecord("L1", Sha256Hash.ZERO_HASH, 5L,
                Sha256Hash.ZERO_HASH, "sig", Sha256Hash.of("bad".getBytes()), true);
        bad.setBurnJson("{\"amount\":1}");
        AnchorRecord good = new AnchorRecord("L1", Sha256Hash.ZERO_HASH, 6L,
                Sha256Hash.ZERO_HASH, "sig", Sha256Hash.of("good".getBytes()), true);
        good.setBurnJson("{\"amount\":2}");
        // Insertion order: the failing anchor is processed first.
        fake.anchors.put(bad.getBlockHash(), bad);
        fake.anchors.put(good.getBlockHash(), good);

        FlakyBridge bridge = new FlakyBridge(bad.getBlockHash());
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        PegOutRetryService retry = new PegOutRetryService();
        set(retry, "bridgeService", bridge);
        set(retry, "bridgeConfiguration", config);
        set(retry, "storeService", new StoreService() {
            @Override
            public BlockStoreInterface getStore() {
                return fake.proxy();
            }
        });
        ScheduleConfiguration schedule = new ScheduleConfiguration();
        schedule.setChainlength_active(true);
        set(retry, "scheduleConfiguration", schedule);
        ServerConfiguration server = new ServerConfiguration();
        server.setServiceReady(true);
        set(retry, "serverConfiguration", server);

        retry.retryPendingPegOuts();

        assertEquals(1, bridge.validCalls, "the later valid burn must still be retried");
        assertTrue(bridge.sawGood, "the valid anchor must be reached after the failure");
    }

    private static final class FlakyBridge extends BridgeService {
        private final Sha256Hash badHash;
        int validCalls;
        boolean sawGood;

        FlakyBridge(Sha256Hash badHash) {
            this.badHash = badHash;
        }

        @Override
        public boolean canSignVaultRelease() {
            return true;
        }

        @Override
        public void processPegOut(AnchorRecord anchor, BlockStoreInterface store) {
            if (badHash.equals(anchor.getBlockHash())) {
                throw new IllegalStateException("malformed burn payload");
            }
            validCalls++;
            sawGood = true;
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
