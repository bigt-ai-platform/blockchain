package net.bigtai.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.UtilGeneseBlock;

/**
 * 2026-12-23 review parameter-identity cut: chain ids, genesis tags and DNS
 * bootstrap values are consensus/network identity, not shared placeholders.
 */
class ParameterIdentityGenesisDnsTest {

    private static final class ChainParams extends TestParams {
        ChainParams(String chainId) {
            super();
            this.chainId = chainId;
        }
    }

    @Test
    void chainIdParticipatesInIdentityGenesisTagAndGenesisHash() {
        ChainParams a = new ChainParams("chain-a");
        ChainParams b = new ChainParams("chain-b");

        assertNotEquals(a, b, "different chain ids must not compare equal parameters");
        assertNotEquals(a.hashCode(), b.hashCode(), "hashCode must distinguish chain ids");
        assertEquals("pq-2026-10-chain-a", a.genesisTag(),
                "the genesis tag must name the chain, not a shared Mainnet tag");
        assertNotEquals(a.genesisTag(), b.genesisTag());

        Block genesisA = UtilGeneseBlock.createGenesis(a);
        Block genesisB = UtilGeneseBlock.createGenesis(b);
        assertNotEquals(genesisA.getHash(), genesisB.getHash(),
                "different chain ids must cut different genesis blocks");
    }

    @Test
    void identicalChainIdentityStillComparesEqual() {
        ChainParams a = new ChainParams("chain-a");
        ChainParams b = new ChainParams("chain-a");
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertEquals(a.genesisTag(), b.genesisTag());
    }

    @Test
    void productionAndTestDnsSeedsHaveNoAllZeroPlaceholder() {
        for (NetworkParameters params : new NetworkParameters[] { new MainNetParams(), new TestParams() }) {
            String[] seeds = params.getDnsSeeds();
            assertTrue(seeds != null, "dnsSeeds must be an empty array, never null");
            assertFalse(seeds.length > 0 && params instanceof MainNetParams
                            && seeds[0].contains("00000000000000000000000000000000"),
                    "an all-zero enrtree placeholder must not be shipped as a DNS seed");
            for (String seed : seeds) {
                assertFalse(seed != null && seed.matches(".*0{32,}.*"),
                        "DNS seed must not carry an all-zero placeholder key: " + seed);
            }
        }
    }
}
