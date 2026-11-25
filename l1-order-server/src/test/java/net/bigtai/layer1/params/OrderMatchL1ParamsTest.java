package net.bigtai.layer1.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockType;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.base.ServiceBaseReward;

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

    @Test
    public void rewardEligibilityPreservesTheLegacyOrderSet() {
        for (NetworkParameters params : List.of(new OrderMatchL1Params(), new OrderMatchL1TestParams())) {
            Set<BlockType> actual = new HashSet<>(ServiceBaseReward.rewardEligibleBlockTypes(params));
            actual.retainAll(params.getAllowedBlockTypes());

            EnumSet<BlockType> expected = EnumSet.allOf(BlockType.class);
            expected.remove(BlockType.BLOCKTYPE_BEACON);
            expected.remove(BlockType.BLOCKTYPE_NFT);
            expected.retainAll(params.getAllowedBlockTypes());

            assertEquals(expected, actual);
        }
    }
}
