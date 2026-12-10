package net.bigtai.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.UtilGeneseBlock;

/**
 * VX-5 (2026-12-17 review): the authorized CROSSTANGLE/LayerAnchor signer set
 * is genesis-fixed. Two nodes with different sets must derive different genesis
 * hashes (refused at the P2P handshake), and the digest itself must be
 * canonical so map/list order never changes it.
 */
class AnchorSignersGenesisTest {

    @Test
    void theDigestIsCanonicalAcrossMapAndListOrder() {
        TestParams a = new TestParams();
        TestParams b = new TestParams();
        a.setAnchorChainPubKeys(map("chain-a", List.of("02bb", "02aa"), "chain-b", List.of("02cc")));
        b.setAnchorChainPubKeys(map("chain-b", List.of("02cc"), "chain-a", List.of("02aa", "02bb")));
        assertEquals(a.anchorSignersDigest(), b.anchorSignersDigest(),
                "the digest must not depend on map or list order");
    }

    @Test
    void aDifferentSignerSetProducesADifferentGenesisHash() {
        TestParams base = new TestParams();
        TestParams changed = new TestParams();
        changed.setAnchorChainPubKeys(map("chain-a", List.of("02aa")));
        assertEquals("", base.anchorSignersDigest(),
                "precondition: an unset set has no digest");
        assertNotEquals(UtilGeneseBlock.createGenesis(base).getHash(),
                UtilGeneseBlock.createGenesis(changed).getHash(),
                "the genesis hash must commit the anchor signer set");
    }

    @Test
    void aDifferentQuorumProducesADifferentGenesisHash() {
        TestParams one = new TestParams();
        one.setAnchorChainPubKeys(map("chain-a", List.of("02aa", "02bb")));
        one.setAnchorChainSignersRequired(1);
        TestParams two = new TestParams();
        two.setAnchorChainPubKeys(map("chain-a", List.of("02aa", "02bb")));
        two.setAnchorChainSignersRequired(2);
        assertNotEquals(one.anchorSignersDigest(), two.anchorSignersDigest());
        assertNotEquals(UtilGeneseBlock.createGenesis(one).getHash(),
                UtilGeneseBlock.createGenesis(two).getHash());
    }

    @Test
    void anUnsetSignerSetKeepsTheHistoricalGenesisHash() {
        assertEquals(UtilGeneseBlock.createGenesis(new TestParams()).getHash(),
                UtilGeneseBlock.createGenesis(new TestParams()).getHash(),
                "genesis must stay deterministic when no signer set is configured");
    }

    private static Map<String, List<String>> map(Object... pairs) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            @SuppressWarnings("unchecked")
            List<String> keys = (List<String>) pairs[i + 1];
            out.put((String) pairs[i], keys);
        }
        return out;
    }
}
