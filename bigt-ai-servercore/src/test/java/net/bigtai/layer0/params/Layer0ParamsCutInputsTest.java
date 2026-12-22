package net.bigtai.layer0.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.MainNetParams;

/**
 * The 2026-12-23 production L0 cut inputs: each L1 chain has its own 2-of-3
 * anchor signer subset (one offline key cannot stop anchors) and its own
 * 2-of-3 P2SH multisig vault script (no single key and no shared script for
 * all seven chains). Both digests are committed by the genesis hash.
 */
class Layer0ParamsCutInputsTest {

    @Test
    void everySupportedL1ChainHasItsOwnTwoOfThreeSignerSubset() {
        Layer0Params params = new Layer0Params();
        assertEquals(2, params.getAnchorChainSignersRequired());
        java.util.Set<java.util.List<String>> subsets = new java.util.HashSet<>();
        for (String chain : List.of("ordermatch", "SOCIAL", "prediction", "PAYMENT",
                "L1-contract", "evm", "nft")) {
            List<String> keys = params.getAnchorChainPubKeys(chain);
            assertEquals(3, keys.size(), "chain " + chain + " must list a three-signer subset");
            assertTrue(subsets.add(keys), "chain " + chain + " must not reuse another chain's signer subset");
        }
    }

    @Test
    void everyChainHasItsOwnMultisigVaultScriptAndGenesisCommitsIt() {
        Layer0Params params = new Layer0Params();
        assertFalse(params.getBridgeVaultScripts().isEmpty());
        assertEquals(7, params.getBridgeVaultScripts().size());
        assertEquals(7, new java.util.HashSet<>(params.getBridgeVaultScripts().values()).size(),
                "all seven chains must have distinct vault scripts");
        assertTrue(params.getBridgeVaultScripts().values().stream()
                .allMatch(s -> s.startsWith("a914") && s.endsWith("87")),
                "a P2SH multisig vault script");
        assertEquals(1L, params.getBridgeVaultMinAmount());

        String digest = params.bridgeVaultDigest();
        assertFalse(digest.isEmpty());
        assertFalse(params.anchorSignersDigest().isEmpty());

        // Both digests are genesis input.
        MainNetParams plain = new MainNetParams();
        assertFalse(UtilGeneseBlock.createGenesis(params).getHash()
                .equals(UtilGeneseBlock.createGenesis(plain).getHash()));
    }
}
