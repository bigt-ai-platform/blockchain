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
