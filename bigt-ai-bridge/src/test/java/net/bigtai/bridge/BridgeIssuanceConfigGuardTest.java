package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.params.NetworkParameters;

/**
 * C2 (2026-12-23 review): the chain issuance rule resolves exactly one key.
 * An active bridge configured for M-of-N issuance, or with a key that does not
 * match the chain's key, would produce mints every peer rejects, stranding the
 * L0 collateral. Startup must fail closed.
 */
class BridgeIssuanceConfigGuardTest {

    private static final byte[] SEED_A = seed(1);
    private static final byte[] SEED_B = seed(2);

    private static byte[] seed(int marker) {
        byte[] seed = new byte[32];
        seed[0] = (byte) marker;
        for (int i = 1; i < seed.length; i++) {
            seed[i] = (byte) (marker * 31 + i);
        }
        return seed;
    }

    private static BridgeService service(BridgeConfiguration config) throws Exception {
        return service(config, new TestParams());
    }

    private static BridgeService service(BridgeConfiguration config, NetworkParameters params)
            throws Exception {
        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", config);
        set(service, "networkParameters", params);
        return service;
    }

    @Test
    void mOfNIssuanceConfigurationRefusesToStartAnActiveBridge() throws Exception {
        PQKey a = PQKey.fromMLDSA(SEED_A);
        PQKey b = PQKey.fromMLDSA(SEED_B);
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setIssuancePubKeyHexList(List.of(
                Utils.HEX.encode(a.getPublicKeyBytes()), Utils.HEX.encode(b.getPublicKeyBytes())));
        config.setIssuancePriKeyHexList(List.of(Utils.HEX.encode(SEED_A), Utils.HEX.encode(SEED_B)));
        config.setIssuanceM(2);
        assertThrows(IllegalStateException.class,
                () -> service(config).validateVaultConfiguration(),
                "M-of-N issuance must be refused while the chain rule verifies a single key");
    }

    @Test
    void matchingSingleIssuanceKeyStarts() throws Exception {
        PQKey key = PQKey.fromMLDSA(SEED_A);
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setIssuancePubKeyHex(Utils.HEX.encode(key.getPublicKeyBytes()));
        config.setIssuancePriKeyHex(Utils.HEX.encode(SEED_A));
        assertDoesNotThrow(() -> service(config).validateVaultConfiguration());
    }

    @Test
    void privateKeyNotMatchingTheConfiguredIssuanceKeyRefusesToStart() throws Exception {
        PQKey a = PQKey.fromMLDSA(SEED_A);
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setIssuancePubKeyHex(Utils.HEX.encode(a.getPublicKeyBytes()));
        config.setIssuancePriKeyHex(Utils.HEX.encode(SEED_B));
        assertThrows(IllegalStateException.class,
                () -> service(config).validateVaultConfiguration(),
                "a private key that signs for a different public key would be rejected by every peer");
    }

    @Test
    void inactiveBridgeWithListConfigurationDoesNotFailStartup() throws Exception {
        PQKey a = PQKey.fromMLDSA(SEED_A);
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(false);
        config.setIssuancePubKeyHexList(List.of(Utils.HEX.encode(a.getPublicKeyBytes())));
        assertDoesNotThrow(() -> service(config).validateVaultConfiguration());
    }

    @Test
    void matchingGenesisFixedMofNIssuanceConfigurationStarts() throws Exception {
        PQKey a = PQKey.fromMLDSA(SEED_A);
        PQKey b = PQKey.fromMLDSA(SEED_B);
        PQKey c = PQKey.fromMLDSA(seed(3));
        NetworkParameters params = new TestParams();
        params.setIssuanceChainPubKeys(Map.of(params.getChainId(), List.of(
                Utils.HEX.encode(a.getPublicKeyBytes()),
                Utils.HEX.encode(b.getPublicKeyBytes()),
                Utils.HEX.encode(c.getPublicKeyBytes()))));
        params.setIssuanceChainSignersRequired(2);
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setIssuancePubKeyHexList(List.of(
                Utils.HEX.encode(a.getPublicKeyBytes()),
                Utils.HEX.encode(b.getPublicKeyBytes()),
                Utils.HEX.encode(c.getPublicKeyBytes())));
        config.setIssuancePriKeyHexList(List.of(Utils.HEX.encode(SEED_A), Utils.HEX.encode(SEED_B)));
        config.setIssuanceM(2);
        assertDoesNotThrow(() -> service(config, params).validateVaultConfiguration());
    }

    @Test
    void genesisFixedIssuanceRuleMismatchRefusesToStart() throws Exception {
        PQKey a = PQKey.fromMLDSA(SEED_A);
        PQKey b = PQKey.fromMLDSA(SEED_B);
        NetworkParameters params = new TestParams();
        params.setIssuanceChainPubKeys(Map.of(params.getChainId(), List.of(
                Utils.HEX.encode(a.getPublicKeyBytes()),
                Utils.HEX.encode(b.getPublicKeyBytes()))));
        params.setIssuanceChainSignersRequired(2);

        BridgeConfiguration wrongThreshold = new BridgeConfiguration();
        wrongThreshold.setActive(true);
        wrongThreshold.setIssuancePubKeyHexList(List.of(
                Utils.HEX.encode(a.getPublicKeyBytes()),
                Utils.HEX.encode(b.getPublicKeyBytes())));
        wrongThreshold.setIssuancePriKeyHexList(List.of(Utils.HEX.encode(SEED_A), Utils.HEX.encode(SEED_B)));
        wrongThreshold.setIssuanceM(1);
        assertThrows(IllegalStateException.class,
                () -> service(wrongThreshold, params).validateVaultConfiguration());

        BridgeConfiguration unauthorizedSigner = new BridgeConfiguration();
        unauthorizedSigner.setActive(true);
        unauthorizedSigner.setIssuancePubKeyHexList(List.of(
                Utils.HEX.encode(a.getPublicKeyBytes()),
                Utils.HEX.encode(b.getPublicKeyBytes())));
        unauthorizedSigner.setIssuancePriKeyHexList(List.of(
                Utils.HEX.encode(SEED_A), Utils.HEX.encode(seed(9))));
        unauthorizedSigner.setIssuanceM(2);
        assertThrows(IllegalStateException.class,
                () -> service(unauthorizedSigner, params).validateVaultConfiguration());

        BridgeConfiguration singleKeyOnMofN = new BridgeConfiguration();
        singleKeyOnMofN.setActive(true);
        singleKeyOnMofN.setIssuancePubKeyHex(Utils.HEX.encode(a.getPublicKeyBytes()));
        singleKeyOnMofN.setIssuancePriKeyHex(Utils.HEX.encode(SEED_A));
        assertThrows(IllegalStateException.class,
                () -> service(singleKeyOnMofN, params).validateVaultConfiguration());
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
