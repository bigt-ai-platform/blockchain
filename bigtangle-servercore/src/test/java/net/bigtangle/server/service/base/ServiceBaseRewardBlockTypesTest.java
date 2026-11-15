package net.bigtangle.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.BlockType;
import net.bigtangle.params.TestParams;

/** Pins the reward eligibility rule shared by reward building and PoS proposal. */
class ServiceBaseRewardBlockTypesTest {

    private static final class SelectedParams extends TestParams {
        @Override
        public EnumSet<BlockType> getAllowedBlockTypes() {
            return EnumSet.of(
                    BlockType.BLOCKTYPE_INITIAL,
                    BlockType.BLOCKTYPE_TRANSFER,
                    BlockType.BLOCKTYPE_BEACON,
                    BlockType.BLOCKTYPE_NFT,
                    BlockType.BLOCKTYPE_ORDER_OPEN,
                    BlockType.BLOCKTYPE_SECURITY_ACTION);
        }
    }

    @Test
    void excludesBeaconAndNftForTheFullAllowSet() {
        List<BlockType> types = ServiceBaseReward.rewardEligibleBlockTypes(new TestParams());

        EnumSet<BlockType> expected = EnumSet.allOf(BlockType.class);
        expected.remove(BlockType.BLOCKTYPE_BEACON);
        expected.remove(BlockType.BLOCKTYPE_NFT);
        assertEquals(expected, EnumSet.copyOf(types));
    }

    @Test
    void derivesChainTypesFromAllowSetButKeepsHistoricalCoreTypes() {
        EnumSet<BlockType> types = EnumSet
                .copyOf(ServiceBaseReward.rewardEligibleBlockTypes(new SelectedParams()));

        assertTrue(types.contains(BlockType.BLOCKTYPE_ORDER_OPEN));
        assertTrue(types.contains(BlockType.BLOCKTYPE_SECURITY_ACTION));
        // Historical core entries remain eligible even when the allow-set omits
        // them; this keeps old chains' reward sets unchanged.
        assertTrue(types.contains(BlockType.BLOCKTYPE_TOKEN_CREATION));
        assertTrue(types.contains(BlockType.BLOCKTYPE_USERDATA));
        assertFalse(types.contains(BlockType.BLOCKTYPE_BEACON));
        assertFalse(types.contains(BlockType.BLOCKTYPE_NFT));
    }
}
