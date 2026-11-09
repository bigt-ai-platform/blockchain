package net.bigtangle.layer0.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.BlockType;

class Layer0ParamsTest {

    @Test
    void layer0IsMinimalSettlementOnly() {
        Layer0Params params = new Layer0Params();
        // Core settlement types.
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_INITIAL));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_TRANSFER));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_BEACON));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_CROSSTANGLE));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_STAKE));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_SLASHING));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_EXIT));
        // Application payload types are L1 concerns.
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_USERDATA));
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_FILE));
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_GOVERNANCE));
        // No asset issuance / stablecoin policy on production L0.
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_TOKEN_CREATION));
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_STABLECOIN_POLICY));
    }

    @Test
    void testHarnessMatchesProductionL0() {
        // The test harness must not widen L0's consensus surface: tests that
        // need L1-only block types run against the L1 chain instead.
        assertEquals(new Layer0Params().getAllowedBlockTypes(),
                new Layer0TestParams().getAllowedBlockTypes());
    }
}
