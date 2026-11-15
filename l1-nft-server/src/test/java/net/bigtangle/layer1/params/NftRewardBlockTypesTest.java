package net.bigtangle.layer1.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.BlockType;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.service.base.ServiceBaseReward;

/**
 * The NFT chain allows {@code BLOCKTYPE_NFT}, but the historical reward set did
 * not reward it. Keep the effective reward set unchanged until a coordinated
 * activation changes the rule for every node.
 */
class NftRewardBlockTypesTest {

    @Test
    void nftIsNotRewardedEvenWhenTheAllowSetContainsIt() {
        for (NetworkParameters params : List.of(new NftL1Params(), new NftL1TestParams())) {
            Set<BlockType> actual = new HashSet<>(ServiceBaseReward.rewardEligibleBlockTypes(params));
            assertFalse(actual.contains(BlockType.BLOCKTYPE_NFT));
            assertFalse(actual.contains(BlockType.BLOCKTYPE_BEACON));

            actual.retainAll(params.getAllowedBlockTypes());
            EnumSet<BlockType> expected = EnumSet.allOf(BlockType.class);
            expected.remove(BlockType.BLOCKTYPE_BEACON);
            expected.remove(BlockType.BLOCKTYPE_NFT);
            expected.retainAll(params.getAllowedBlockTypes());

            assertEquals(expected, actual);
        }
    }
}
