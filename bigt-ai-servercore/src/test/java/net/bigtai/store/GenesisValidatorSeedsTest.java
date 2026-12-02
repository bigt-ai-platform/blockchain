package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Utils;

/**
 * Finding 1 (2026-11-30 review): the production genesis-validator list is the
 * only bootstrap identity a seedless fresh chain has. Its parser must be strict
 * enough that a malformed entry never silently seeds a different key.
 */
public class GenesisValidatorSeedsTest {

    private static final String PUB_A = "aa".repeat(32);
    private static final String PUB_B = "bb".repeat(32);

    @Test
    public void parsesConfiguredList() {
        List<GenesisValidatorSeeds.Seed> seeds =
                GenesisValidatorSeeds.parse(PUB_A + ":32000000000," + PUB_B + ":64000000000");
        assertEquals(2, seeds.size());
        assertArrayEquals(Utils.HEX.decode(PUB_A), seeds.get(0).pubkey);
        assertEquals(new BigInteger("32000000000"), seeds.get(0).amount);
        assertArrayEquals(Utils.HEX.decode(PUB_B), seeds.get(1).pubkey);
        assertEquals(new BigInteger("64000000000"), seeds.get(1).amount);
    }

    @Test
    public void ignoresBlankListElementsButRejectsMalformedOnes() {
        List<GenesisValidatorSeeds.Seed> seeds =
                GenesisValidatorSeeds.parse(" ," + PUB_A + ":100, ,");
        assertEquals(1, seeds.size(), "only blank list elements are ignored");
        assertArrayEquals(Utils.HEX.decode(PUB_A), seeds.get(0).pubkey);

        // Finding 4: a typo must fail fast, not silently seed a different set.
        assertThrows(IllegalArgumentException.class,
                () -> GenesisValidatorSeeds.parse("not-a-key:100"));
        assertThrows(IllegalArgumentException.class,
                () -> GenesisValidatorSeeds.parse(PUB_A + ":0"));
        assertThrows(IllegalArgumentException.class,
                () -> GenesisValidatorSeeds.parse(PUB_A + ":abc"));
        assertThrows(IllegalArgumentException.class,
                () -> GenesisValidatorSeeds.parse(PUB_A + ":100," + PUB_A + ":200"));
    }

    @Test
    public void configuredSeedResolvesMembershipAndAmount() {
        System.setProperty(GenesisValidatorSeeds.PROPERTY, PUB_A + ":100," + PUB_B + ":200");
        try {
            GenesisValidatorSeeds.Seed a = GenesisValidatorSeeds.configuredSeed(Utils.HEX.decode(PUB_A));
            assertTrue(a != null);
            assertEquals(new BigInteger("100"), a.amount);
            GenesisValidatorSeeds.Seed b = GenesisValidatorSeeds.configuredSeed(Utils.HEX.decode(PUB_B));
            assertTrue(b != null);
            assertEquals(new BigInteger("200"), b.amount);
            org.junit.jupiter.api.Assertions.assertNull(
                    GenesisValidatorSeeds.configuredSeed(Utils.HEX.decode("cc".repeat(32))));
            org.junit.jupiter.api.Assertions.assertNull(GenesisValidatorSeeds.configuredSeed(null));
        } finally {
            System.clearProperty(GenesisValidatorSeeds.PROPERTY);
        }
    }

    @Test
    public void disabledWhenUnset() {
        assertTrue(GenesisValidatorSeeds.parse(null).isEmpty());
        assertTrue(GenesisValidatorSeeds.parse("").isEmpty());
        assertTrue(GenesisValidatorSeeds.parse("  ").isEmpty());
    }

    /**
     * D1 (2026-12-02): the bootstrap rule is chain-neutral. ORDER/SOCIAL need
     * it exactly like L0 — the L1 genesis bootstrap only funds stake, and the
     * STAKE blocks it funds still need a first beacon to confirm them.
     */
    @Test
    public void everyChainMustHaveGenesisValidatorsOnAFreshStore() throws Exception {
        assertThrows(net.bigtai.exception.BlockStoreException.class,
                () -> GenesisValidatorSeeds.requireSeedsForChain(
                        "ordermatch", "Mainnet", List.of(), List.of()),
                "a fresh ORDER chain without a seed cannot author its first beacon");
        assertThrows(net.bigtai.exception.BlockStoreException.class,
                () -> GenesisValidatorSeeds.requireSeedsForChain(
                        "SOCIAL", "Mainnet", List.of(), List.of()));
        assertThrows(net.bigtai.exception.BlockStoreException.class,
                () -> GenesisValidatorSeeds.requireSeedsForChain(
                        "L0", "Mainnet", List.of(), List.of()));
        // Configured seeds, or an already-staked chain, are accepted.
        GenesisValidatorSeeds.requireSeedsForChain("ordermatch", "Mainnet",
                GenesisValidatorSeeds.parse(PUB_A + ":100"), List.of());
        GenesisValidatorSeeds.requireSeedsForChain("ordermatch", "Mainnet",
                List.of(), List.of("existing-row"));
    }

    /**
     * The Test network is a real deployment (prodsim, staging), so it is
     * enforced too. Only the Maven test configuration may opt out, and the
     * opt-out never applies to a non-Test network.
     */
    @Test
    public void everyNetworkIsEnforcedUnlessTheMavenTestHarnessOptsOut() throws Exception {
        String previous = System.getProperty(GenesisValidatorSeeds.OPTIONAL_PROPERTY);
        try {
            System.setProperty(GenesisValidatorSeeds.OPTIONAL_PROPERTY, "false");
            assertThrows(net.bigtai.exception.BlockStoreException.class,
                    () -> GenesisValidatorSeeds.requireForFreshChain(
                            net.bigtai.params.TestParams.get(), List.of()),
                    "a fresh Test-net store is a real mesh and must configure validators");
            assertThrows(net.bigtai.exception.BlockStoreException.class,
                    () -> GenesisValidatorSeeds.requireForFreshChain(
                            new net.bigtai.layer0.params.Layer0Params(), List.of()));

            System.setProperty(GenesisValidatorSeeds.OPTIONAL_PROPERTY, "true");
            GenesisValidatorSeeds.requireForFreshChain(net.bigtai.params.TestParams.get(), List.of());
            GenesisValidatorSeeds.requireForFreshChain(new net.bigtai.layer0.params.Layer0Params(), List.of());
        } finally {
            if (previous == null) {
                System.clearProperty(GenesisValidatorSeeds.OPTIONAL_PROPERTY);
            } else {
                System.setProperty(GenesisValidatorSeeds.OPTIONAL_PROPERTY, previous);
            }
        }
    }

    @Test
    public void legacyNameResolvesToTheSameList() {
        String previousNew = System.getProperty(GenesisValidatorSeeds.PROPERTY);
        String previousLegacy = System.getProperty(GenesisValidatorSeeds.LEGACY_PROPERTY);
        try {
            System.setProperty(GenesisValidatorSeeds.PROPERTY, PUB_A + ":100");
            String current = GenesisValidatorSeeds.configuredDigest();
            System.clearProperty(GenesisValidatorSeeds.PROPERTY);
            System.setProperty(GenesisValidatorSeeds.LEGACY_PROPERTY, PUB_A + ":100");
            assertEquals(current, GenesisValidatorSeeds.configuredDigest(),
                    "L0_GENESIS_VALIDATORS must keep working as an alias");
        } finally {
            restore(GenesisValidatorSeeds.PROPERTY, previousNew);
            restore(GenesisValidatorSeeds.LEGACY_PROPERTY, previousLegacy);
        }
    }

    private static void restore(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    @Test
    public void digestIsOrderIndependentAndChangesWithTheSet() {
        List<GenesisValidatorSeeds.Seed> a =
                GenesisValidatorSeeds.parse(PUB_A + ":100," + PUB_B + ":200");
        List<GenesisValidatorSeeds.Seed> b =
                GenesisValidatorSeeds.parse(PUB_B + ":200," + PUB_A + ":100");
        assertEquals(GenesisValidatorSeeds.digest(a), GenesisValidatorSeeds.digest(b));
        assertNotEquals(GenesisValidatorSeeds.digest(a),
                GenesisValidatorSeeds.digest(GenesisValidatorSeeds.parse(PUB_A + ":100")));
    }
}
