package net.bigtai.layer1.params;

import java.util.EnumSet;

import net.bigtai.core.BlockType;
import net.bigtai.params.TestParams;

public class NftL1TestParams extends TestParams {

    public NftL1TestParams() {
        this("NFT");
    }

    public NftL1TestParams(String chainId) {
        super();
        this.chainId = chainId;
    }

    @Override
    public boolean genesisMintsBIG() { return false; }

    @Override
    public EnumSet<BlockType> getAllowedBlockTypes() {
        return new NftL1Params(chainId).getAllowedBlockTypes();
    }
}
