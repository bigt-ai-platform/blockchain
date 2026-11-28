package net.bigtai.layer1.params;

import java.util.EnumSet;

import net.bigtai.core.BlockType;
import net.bigtai.params.TestParams;

public class SocialL1TestParams extends TestParams {

    public SocialL1TestParams() {
        this("SOCIAL");
    }

    public SocialL1TestParams(String chainId) {
        super();
        this.chainId = chainId;
    }

    @Override
    public boolean genesisMintsBIG() { return false; }

    @Override
    public EnumSet<BlockType> getAllowedBlockTypes() {
        return EnumSet.of(
                BlockType.BLOCKTYPE_INITIAL,
                BlockType.BLOCKTYPE_TRANSFER,
                BlockType.BLOCKTYPE_BEACON,
                BlockType.BLOCKTYPE_CROSSTANGLE,
                BlockType.BLOCKTYPE_USERDATA,
                BlockType.BLOCKTYPE_STAKE,
                BlockType.BLOCKTYPE_SLASHING,
                BlockType.BLOCKTYPE_EXIT);
    }
}
