package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;

/**
 * 2026-12-21 review item 32: the RANDAO material must not depend on which
 * private-key representation happens to be available. A key upgraded from the
 * compact seed to the full ML-DSA key otherwise changes every epoch's secret
 * and creates a false withholding slash.
 */
class RandaoKeyMaterialStabilityTest {

    @Test
    void theMaterialIsTheStablePrivateKeyNotTheOptionalSeed() {
        PQKey key = PQKey.fromPrivateKeyHex("11".repeat(32));
        byte[] material = RandaoService.validatorSeedMaterial(key);
        assertArrayEquals(key.getMLDSAPrivateKey(), material,
                "the ML-DSA private key is the stable identity across key formats");
    }
}
