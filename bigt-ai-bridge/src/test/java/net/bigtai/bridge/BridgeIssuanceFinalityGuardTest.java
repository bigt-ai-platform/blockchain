package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * H-1 fail-closed guard: an unfinalized issuance mode must be an explicit
 * operator opt-in. Without it, the poller refuses to mint from endpoint-claimed
 * L0 lock/finality data.
 */
class BridgeIssuanceFinalityGuardTest {

    @Test
    void unfinalizedIssuanceWithoutExplicitOptInMintsNothing() throws Exception {
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setRequireFinality(false);
        config.setAllowUnfinalizedIssuance(false);
        config.setTrustedL0Source(true);

        AnchorConfiguration anchorConfig = new AnchorConfiguration();
        anchorConfig.setL0Url("http://127.0.0.1:1");

        BridgeService bridge = new BridgeService();
        set(bridge, "bridgeConfiguration", config);
        set(bridge, "anchorConfiguration", anchorConfig);
        set(bridge, "networkParameters", TestParams.get());

        TestBridgeStore fake = new TestBridgeStore();
        BlockStoreInterface store = fake.proxy();
        bridge.processPegInFromL0(store);
        assertTrue(fake.blocks.isEmpty(), "no issuance may be created without finality evidence or explicit opt-in");
        assertTrue(fake.vaults.isEmpty(), "the refused poll must not leave an issued marker");
    }

    @Test
    void defaultFinalityPathStillRequiresExplicitTrustedL0Source() throws Exception {
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        // Production defaults: requireFinality=true, allowUnfinalizedIssuance=false.
        // Without the explicit trust opt-in L1 must not mint from the endpoint.

        AnchorConfiguration anchorConfig = new AnchorConfiguration();
        anchorConfig.setL0Url("http://127.0.0.1:1");

        BridgeService bridge = new BridgeService();
        set(bridge, "bridgeConfiguration", config);
        set(bridge, "anchorConfiguration", anchorConfig);
        set(bridge, "networkParameters", TestParams.get());

        TestBridgeStore fake = new TestBridgeStore();
        bridge.processPegInFromL0(fake.proxy());
        assertTrue(fake.blocks.isEmpty(),
                "the default finality path must fail closed without bridge.trustedL0Source=true");
        assertTrue(fake.vaults.isEmpty(), "the refused poll must not leave an issued marker");
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = BridgeService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
