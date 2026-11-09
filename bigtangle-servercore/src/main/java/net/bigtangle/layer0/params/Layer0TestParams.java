package net.bigtangle.layer0.params;

import java.util.EnumSet;

import net.bigtangle.core.BlockType;
import net.bigtangle.params.TestParams;

/**
 * Test-network Layer 0 parameters: use the historical unit-test genesis and
 * address headers while keeping Layer 0's block-type boundary.
 */
public class Layer0TestParams extends TestParams {

    public Layer0TestParams() {
        super();
        this.chainId = "L0";
    }

    /**
     * Same minimal settlement set as production L0. Tests that need token
     * creation, user data or stablecoin policies must run against the L1 chain
     * that hosts those block types, not against the L0 test harness.
     */
    @Override
    public EnumSet<BlockType> getAllowedBlockTypes() {
        return EnumSet.of(
                BlockType.BLOCKTYPE_INITIAL,
                BlockType.BLOCKTYPE_TRANSFER,
                BlockType.BLOCKTYPE_BEACON,
                BlockType.BLOCKTYPE_CROSSTANGLE,
                BlockType.BLOCKTYPE_STAKE,
                BlockType.BLOCKTYPE_SLASHING,
                BlockType.BLOCKTYPE_EXIT);
    }
}