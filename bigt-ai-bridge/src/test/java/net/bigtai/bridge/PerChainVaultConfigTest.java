package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;

/**
 * Item 7 (2026-12-26 review): vault custody is per bridge destination chain.
 * Each chain resolves its own public script, signing keys, threshold and
 * operator URLs, and the co-located-key guard is applied to every configured
 * vault instead of only the legacy global one.
 */
class PerChainVaultConfigTest {

    private static String hex(byte[] bytes) {
        return Utils.HEX.encode(bytes);
    }

    private static Map<String, String> genesisVaults(Script a, Script b) {
        return Map.of("chain-a", hex(a.getProgram()), "chain-b", hex(b.getProgram()));
    }

    @Test
    void eachChainUsesItsOwnMultisigScriptAndKeyMode() throws Exception {
        PQKey a1 = PQKey.createNew();
        PQKey a2 = PQKey.createNew();
        PQKey b1 = PQKey.createNew();
        PQKey b2 = PQKey.createNew();
        Script aRedeem = ScriptBuilder.createRedeemScript(2, List.of(a1, a2));
        Script bRedeem = ScriptBuilder.createRedeemScript(2, List.of(b1, b2));
        Script aScript = ScriptBuilder.createP2SHOutputScript(aRedeem);
        Script bScript = ScriptBuilder.createP2SHOutputScript(bRedeem);
        TestParams params = new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return genesisVaults(aScript, bScript);
            }
        };
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        // The global legacy vault is configured as a single key, while both
        // chains override it with their own multisig vault.
        PQKey global = PQKey.createNew();
        config.setVaultPubKeyHex(hex(global.getPubKey()));
        config.setVaultPriKeyHex(global.getPrivateKeySeedAsHex());
        config.setVaults(new LinkedHashMap<>(Map.of(
                "chain-a", chainVault(2, List.of(a1, a2), List.of(a1, a2)),
                "chain-b", chainVault(2, List.of(b1, b2), List.of(b1)))));

        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", config);
        set(service, "networkParameters", params);

        assertArrayEquals(aScript.getProgram(), service.vaultScript("chain-a").getProgram());
        assertArrayEquals(bScript.getProgram(), service.vaultScript("chain-b").getProgram());
        assertFalse(aScript.getProgram().length == bScript.getProgram().length
                        && java.util.Arrays.equals(aScript.getProgram(), bScript.getProgram()),
                "two chains must resolve different vault scripts");
        assertTrue(service.canSignVaultRelease("chain-a"));
        assertFalse(service.canSignVaultRelease("chain-b"),
                "chain-b only holds one of two required signers");
        assertTrue(service.canAttemptVaultRelease());
    }

    @Test
    void colocatedKeyGuardAppliesPerVault() throws Exception {
        PQKey a1 = PQKey.createNew();
        PQKey a2 = PQKey.createNew();
        PQKey b1 = PQKey.createNew();
        PQKey b2 = PQKey.createNew();
        Script aScript = ScriptBuilder.createP2SHOutputScript(
                ScriptBuilder.createRedeemScript(2, List.of(a1, a2)));
        Script bScript = ScriptBuilder.createP2SHOutputScript(
                ScriptBuilder.createRedeemScript(2, List.of(b1, b2)));
        TestParams params = new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return genesisVaults(aScript, bScript);
            }
        };
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setVaults(new LinkedHashMap<>(Map.of(
                "chain-a", chainVault(2, List.of(a1, a2), List.of(a1, a2)),
                "chain-b", chainVault(2, List.of(b1, b2), List.of(b1)))));
        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", config);
        set(service, "networkParameters", params);
        Method guard = BridgeService.class.getDeclaredMethod("validateColocatedVaultKeys");
        guard.setAccessible(true);
        InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                () -> guard.invoke(service),
                "holding both chain-a keys on one host must refuse startup");
        assertTrue(String.valueOf(failure.getCause().getMessage()).contains("chain chain-a"),
                "the guard must name the offending chain: " + failure.getCause().getMessage());

        config.setAllowColocatedVaultKeys(true);
        guard.invoke(service);
    }

    private static BridgeConfiguration.ChainVault chainVault(int m, List<PQKey> publicKeys,
            List<PQKey> privateKeys) {
        BridgeConfiguration.ChainVault chain = new BridgeConfiguration.ChainVault();
        chain.setVaultPubKeyHexList(publicKeys.stream().map(k -> hex(k.getPubKey())).toList());
        chain.setVaultPriKeyHexList(privateKeys.stream()
                .map(PQKey::getPrivateKeySeedAsHex).toList());
        chain.setVaultM(m);
        return chain;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
