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

    @Test
    void aGenesisFixedChainNeverFallsBackToNodeConfig() throws Exception {
        NetworkParameters fixed = new TestParams() {
            @Override
            public boolean anchorSignersGenesisFixed() {
                return true;
            }
        };
        AnchorConfiguration config = new AnchorConfiguration();
        config.setPubKeyHex("02bb");

        AnchorService service = service(fixed, config);
        AnchorService.SignerPolicy policy = service.signerPolicy("ordermatch");

        assertTrue(policy.genesisFixed(), "V1: the chain is genesis-fixed");
        assertTrue(policy.keys().isEmpty(),
                "V1: an empty genesis set authorizes nobody and never falls back to anchor.*");
    }

    @Test
    void twoDifferentNodeConfigsAgreeOnAGenesisFixedChain() throws Exception {
        NetworkParameters fixed = new TestParams() {
            @Override
            public boolean anchorSignersGenesisFixed() {
                return true;
            }
        };
        fixed.setAnchorChainPubKeys(Map.of("ordermatch", List.of("02aa")));
        fixed.setAnchorChainSignersRequired(2);

        AnchorConfiguration configured = new AnchorConfiguration();
        configured.setPubKeyHex("02bb");
        configured.setChainPubKeys(Map.of("ordermatch", List.of("02cc")));
        AnchorConfiguration unconfigured = new AnchorConfiguration();

        AnchorService.SignerPolicy a = service(fixed, configured).signerPolicy("ordermatch");
        AnchorService.SignerPolicy b = service(fixed, unconfigured).signerPolicy("ordermatch");

        assertEquals(List.of("02aa"), a.keys(),
                "V1: the genesis set wins over a different node config");
        assertEquals(a.keys(), b.keys(), "V1: both nodes derive the same signer set");
        assertEquals(a.required(), b.required(), "V1: both nodes derive the same quorum");
        assertTrue(a.genesisFixed() && b.genesisFixed());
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
