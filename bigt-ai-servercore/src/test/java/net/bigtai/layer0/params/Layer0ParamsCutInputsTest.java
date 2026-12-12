package net.bigtai.layer0.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.MainNetParams;

/**
 * The production L0 cut inputs: 5-of-5 L0 validators authorize anchors, and the
 * operator key locks bridge collateral. Both digests are committed by the
 * genesis hash, so two nodes with different values cannot share a chain.
 */
class Layer0ParamsCutInputsTest {

    @Test
    void everySupportedL1ChainRequiresAllFiveSigners() {
        Layer0Params params = new Layer0Params();
        assertEquals(5, params.getAnchorChainSignersRequired());
        for (String chain : List.of("ordermatch", "social", "prediction", "payment", "contract")) {
            assertEquals(5, params.getAnchorChainPubKeys(chain).size(),
                    "chain " + chain + " must list all five L0 signers");
        }
    }

    @Test
    void theVaultScriptIsPublishedAndGenesisCommitsIt() {
        Layer0Params params = new Layer0Params();
        assertFalse(params.getBridgeVaultScripts().isEmpty());
        assertTrue(params.getBridgeVaultScripts().values().stream()
                .allMatch(s -> s.startsWith("76a914") && s.endsWith("88ac")),
                "a P2PKH vault script");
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
