package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * VX-5 (2026-12-17 review): a genesis-fixed anchor signer set must win over the
 * node-local {@code anchor.*} configuration, so two nodes with different Spring
 * config still agree on whether a CROSSTANGLE anchor is valid. When the genesis
 * set is unset, the legacy node config is still used.
 */
class AnchorSignerPolicyTest {

    @Test
    void genesisSignersOverrideNodeConfig() throws Exception {
        NetworkParameters params = new TestParams();
        params.setAnchorChainPubKeys(Map.of("ordermatch", List.of("02aa")));
        params.setAnchorChainSignersRequired(2);

        AnchorConfiguration config = new AnchorConfiguration();
        config.setPubKeyHex("02bb");

        AnchorService service = service(params, config);
        AnchorService.SignerPolicy policy = service.signerPolicy("ordermatch");

        assertTrue(policy.genesisFixed(), "the genesis set must be authoritative");
        assertEquals(List.of("02aa"), policy.keys());
        assertEquals(2, policy.required());
    }

    @Test
    void nodeConfigIsUsedWhenGenesisHasNoSetForTheChain() throws Exception {
        NetworkParameters params = new TestParams();
        params.setAnchorChainPubKeys(Map.of("other-chain", List.of("02aa")));

        AnchorConfiguration config = new AnchorConfiguration();
        config.setPubKeyHex("02bb");

        AnchorService service = service(params, config);
        AnchorService.SignerPolicy policy = service.signerPolicy("ordermatch");

        assertFalse(policy.genesisFixed(), "an unset chain falls back to node config");
        assertEquals(List.of("02bb"), policy.keys());
    }

    private static AnchorService service(NetworkParameters params, AnchorConfiguration config)
            throws Exception {
        AnchorService service = new AnchorService();
        set(service, "networkParameters", params);
        set(service, "anchorConfiguration", config);
        return service;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
