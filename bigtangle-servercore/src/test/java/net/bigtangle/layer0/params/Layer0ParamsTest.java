package net.bigtangle.layer0.params;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.BlockType;

class Layer0ParamsTest {

    @Test
    void layer0DoesNotIssueTokens() {
        Layer0Params params = new Layer0Params();
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_TOKEN_CREATION));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_TRANSFER));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_CROSSTANGLE));
    }

    @Test
    void testHarnessKeepsTokenCreationForL0Fixtures() {
        // The local/test harness still mints L0 fixtures so the existing token
        // and bridge tests can run. Production Layer0Params is the strict gate.
        assertTrue(new Layer0TestParams().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_TOKEN_CREATION));
    }
}
