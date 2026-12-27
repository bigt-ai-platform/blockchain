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
        this.id = ID_UNITTESTNET + "-" + chainId;
        // L1-SOCIAL is fee-free. 2026-12-20 review item 13: this is a CHAIN
        // parameter, not the node-local bigtangle.fee.default property.
        setDefaultFee(0L);
        setFeeSchedule(net.bigtai.core.FeeSchedule.disabled());
        // 2026-12-21 review item 16: rotate the sole proposer every 8 slots.
        setSingleProposerRotationSlots(8L);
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
