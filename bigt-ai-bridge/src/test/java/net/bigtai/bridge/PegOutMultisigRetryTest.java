package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.schedule.PegOutRetryService;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * C-4 regression: M-of-N vault retries were disabled because the scheduler
 * gated only on the legacy single vaultPriKeyHex. The shared predicate must
 * accept a quorum of keys that actually match the redeem script and reject an
 * insufficient set.
 */
class PegOutMultisigRetryTest {

    private static byte[] seed(int marker) {
        byte[] seed = new byte[32];
        seed[0] = (byte) marker;
        for (int i = 1; i < seed.length; i++) {
            seed[i] = (byte) (marker * 31 + i);
        }
        return seed;
    }

    private static BridgeService service(BridgeConfiguration config) throws Exception {
        BridgeService bridge = new BridgeService();
        set(bridge, "bridgeConfiguration", config);
        return bridge;
    }

    @Test
    void multisigCapacityNeedsTheConfiguredThresholdOfMatchingKeys() throws Exception {
        byte[] s1 = seed(1);
        byte[] s2 = seed(2);
        byte[] s3 = seed(3);
        PQKey v1 = PQKey.fromMLDSA(s1);
        PQKey v2 = PQKey.fromMLDSA(s2);
        PQKey v3 = PQKey.fromMLDSA(s3);

        BridgeConfiguration config = new BridgeConfiguration();
        config.setVaultPubKeyHexList(List.of(
                Utils.HEX.encode(v1.getPublicKeyBytes()),
                Utils.HEX.encode(v2.getPublicKeyBytes()),
                Utils.HEX.encode(v3.getPublicKeyBytes())));
        config.setVaultM(2);
        config.setVaultPriKeyHexList(List.of(Utils.HEX.encode(s1), Utils.HEX.encode(s2)));
        config.setVaultPriKeyHex(null);

        assertTrue(service(config).canSignVaultRelease(),
                "2 matching keys satisfy a 2-of-3 vault even with the legacy key unset");

        config.setVaultPriKeyHexList(List.of(Utils.HEX.encode(s1)));
        assertFalse(service(config).canSignVaultRelease(),
                "one key cannot satisfy a 2-of-3 vault");

        config.setVaultPriKeyHexList(List.of(
                Utils.HEX.encode(s1), Utils.HEX.encode(seed(99))));
        assertFalse(service(config).canSignVaultRelease(),
                "an unrelated key does not count toward the redeem script quorum");

        config.setVaultPriKeyHexList(new ArrayList<>());
        config.setVaultPubKeyHexList(new ArrayList<>());
        config.setVaultPriKeyHex(Utils.HEX.encode(s1));
        assertTrue(service(config).canSignVaultRelease(), "single-key mode still requires vaultPriKeyHex");
        config.setVaultPriKeyHex(null);
        assertFalse(service(config).canSignVaultRelease(), "missing single key cannot sign");
    }

    @Test
    void retryServiceRunsForMultisigAndSkipsWithoutSigningCapacity() throws Exception {
        RecordingBridgeService capable = new RecordingBridgeService(true);
        int calls = runRetry(capable);
        assertTrue(calls == 1, "a multisig-capable node must retry a confirmed burn");

        RecordingBridgeService incapable = new RecordingBridgeService(false);
        int skipped = runRetry(incapable);
        assertTrue(skipped == 0, "a node without quorum keys must not attempt a release");
    }

    private int runRetry(RecordingBridgeService bridge) throws Exception {
        TestBridgeStore fake = new TestBridgeStore();
        BlockStoreInterface store = fake.proxy();
        AnchorRecord confirmed = new AnchorRecord("L1", Sha256Hash.ZERO_HASH, 5L,
                Sha256Hash.ZERO_HASH, "sig", Sha256Hash.of("anchor".getBytes()), true);
        confirmed.setBurnJson("{\"amount\":1}");
        fake.anchors.put(confirmed.getBlockHash(), confirmed);

        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        PegOutRetryService retry = new PegOutRetryService();
        set(retry, "bridgeService", bridge);
        set(retry, "bridgeConfiguration", config);
        set(retry, "storeService", new StoreService() {
            @Override
            public BlockStoreInterface getStore() {
                return store;
            }
        });
        ScheduleConfiguration schedule = new ScheduleConfiguration();
        schedule.setChainlength_active(true);
        set(retry, "scheduleConfiguration", schedule);
        ServerConfiguration server = new ServerConfiguration();
        server.setServiceReady(true);
        set(retry, "serverConfiguration", server);

        retry.retryPendingPegOuts();
        return bridge.calls;
    }

    private static final class RecordingBridgeService extends BridgeService {
        private final boolean capable;
        int calls;

        RecordingBridgeService(boolean capable) {
            this.capable = capable;
        }

        @Override
        public boolean canSignVaultRelease() {
            return capable;
        }

        @Override
        public void processPegOut(AnchorRecord anchor, BlockStoreInterface store) {
            calls++;
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
