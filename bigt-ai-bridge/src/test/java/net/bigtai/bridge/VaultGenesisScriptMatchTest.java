package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Utils;
import net.bigtai.layer0.params.Layer0TestParams;
import net.bigtai.params.TestParams;
import net.bigtai.script.ScriptBuilder;

/**
 * 2026-12-20 review item 26: the genesis fixes the vault SCRIPT, but the bridge
 * acted on a node-local key. A mismatch let this node sign releases for a script
 * the chain does not exempt (or vice versa). Startup must fail closed.
 */
class VaultGenesisScriptMatchTest {

    @Test
    void aMatchingVaultScriptStarts() throws Exception {
        PQKey vault = PQKey.createNew();
        String script = Utils.HEX.encode(ScriptBuilder.createOutputScript(vault).getProgram());
        assertDoesNotThrow(() -> bridge(vault, script).validateVaultConfiguration());
    }

    @Test
    void aMismatchedVaultScriptRefusesToStart() throws Exception {
        PQKey vault = PQKey.createNew();
        assertThrows(IllegalStateException.class,
                () -> bridge(vault, "76a914000000000000000000000000000000000000000088ac")
                        .validateVaultConfiguration());
    }

    @Test
    void anotherChainsGenesisVaultScriptRefusesToStart() throws Exception {
        PQKey vault = PQKey.createNew();
        String otherScript = Utils.HEX.encode(ScriptBuilder.createOutputScript(vault).getProgram());
        TestParams params = new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return Map.of(getChainId(), "76a914000000000000000000000000000000000000000088ac",
                        "another-chain", otherScript);
            }
        };
        BridgeConfiguration configuration = new BridgeConfiguration();
        configuration.setActive(true);
        configuration.setVaultPubKeyHex(Utils.HEX.encode(vault.getPubKey()));
        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", configuration);
        set(service, "networkParameters", params);
        assertThrows(IllegalStateException.class, service::validateVaultConfiguration,
                "a node must not start with another chain's vault script");
    }

    /**
     * helper/fulltest/remote.sh configures the harness vault as the per-chain
     * ordermatch entry. Layer0TestParams commits distinct scripts for L0,
     * ordermatch and SOCIAL, so that entry must start against the harness L0.
     */
    @Test
    void perChainOrdermatchVaultOnHarnessParamsStarts() throws Exception {
        PQKey vault = PQKey.fromPrivateKeyHex(
                "1111111111111111111111111111111111111111111111111111111111111111");
        BridgeConfiguration configuration = new BridgeConfiguration();
        configuration.setActive(true);
        BridgeConfiguration.ChainVault ordermatch = new BridgeConfiguration.ChainVault();
        ordermatch.setVaultPubKeyHex(Utils.HEX.encode(vault.getPubKey()));
        Map<String, BridgeConfiguration.ChainVault> vaults = new LinkedHashMap<>();
        vaults.put("ordermatch", ordermatch);
        configuration.setVaults(vaults);

        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", configuration);
        set(service, "networkParameters", new Layer0TestParams());
        assertDoesNotThrow(service::validateVaultConfiguration);
    }

    /**
     * The legacy global vault config is checked against L0's own genesis
     * script. The harness vault is ordermatch's script, so remote.sh must not
     * use the legacy property on an L0 node with the current test params.
     */
    @Test
    void legacyGlobalVaultOnHarnessParamsRefusesToStart() throws Exception {
        PQKey vault = PQKey.fromPrivateKeyHex(
                "1111111111111111111111111111111111111111111111111111111111111111");
        BridgeConfiguration configuration = new BridgeConfiguration();
        configuration.setActive(true);
        configuration.setVaultPubKeyHex(Utils.HEX.encode(vault.getPubKey()));

        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", configuration);
        set(service, "networkParameters", new Layer0TestParams());
        assertThrows(IllegalStateException.class, service::validateVaultConfiguration);
    }

    private BridgeService bridge(PQKey vault, String genesisScript) throws Exception {
        BridgeConfiguration configuration = new BridgeConfiguration();
        configuration.setActive(true);
        configuration.setVaultPubKeyHex(Utils.HEX.encode(vault.getPubKey()));

        TestParams params = new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return Map.of(getChainId(), genesisScript);
            }
        };

        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", configuration);
        set(service, "networkParameters", params);
        return service;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
