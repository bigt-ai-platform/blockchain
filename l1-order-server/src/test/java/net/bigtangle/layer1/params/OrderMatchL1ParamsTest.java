package net.bigtangle.layer1.params;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.BlockType;

public class OrderMatchL1ParamsTest {

    @Test
    public void securityBlockTypesAreAllowed() {
        assertTrue(new OrderMatchL1Params().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_SECURITY_ACTION));
        assertTrue(new OrderMatchL1Params().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_SECURITY_CLAIM));
        assertTrue(new OrderMatchL1TestParams().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_SECURITY_ACTION));
        assertTrue(new OrderMatchL1TestParams().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_SECURITY_CLAIM));
    }

    @Test
    public void predictionContractBlockTypesAreAllowed() {
        assertTrue(new OrderMatchL1Params().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_CONTRACT_EVENT));
        assertTrue(new OrderMatchL1Params().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL));
        assertTrue(new OrderMatchL1TestParams().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_CONTRACT_EVENT));
        assertTrue(new OrderMatchL1TestParams().getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL));
    }
}
