package net.bigtai.layer1.params;

import java.util.EnumSet;

import net.bigtai.core.BlockType;
import net.bigtai.params.TestParams;

public class ContractL1TestParams extends TestParams {

    public ContractL1TestParams() {
        this("L1-contract");
    }

    public ContractL1TestParams(String chainId) {
        super();
        this.chainId = chainId;
        this.id = ID_UNITTESTNET + "-" + chainId;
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
                BlockType.BLOCKTYPE_CONTRACT_EVENT,
                BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                BlockType.BLOCKTYPE_EVM_DEPLOY,
                BlockType.BLOCKTYPE_EVM_CALL,
                BlockType.BLOCKTYPE_STAKE,
                BlockType.BLOCKTYPE_SLASHING,
                BlockType.BLOCKTYPE_EXIT);
    }

}
