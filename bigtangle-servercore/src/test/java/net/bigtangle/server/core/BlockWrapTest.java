package net.bigtangle.server.core;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.params.TestParams;

class BlockWrapTest {

    @Test
    void nftBlockHasNoTypeSpecificConflictCandidates() {
        TestParams params = TestParams.get();
        Block block = new Block(params);
        block.setBlockType(BlockType.BLOCKTYPE_NFT);
        BlockWrap wrap = new BlockWrap(block, null, params);

        // NFT blocks have no protocol-level conflict point beyond their input
        // outpoints; they must not hit the "Blocktype not implemented" default.
        assertTrue(wrap.toConflictCandidates().isEmpty());
    }
}
