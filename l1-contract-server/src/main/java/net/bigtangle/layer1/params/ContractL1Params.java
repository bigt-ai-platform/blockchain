package net.bigtangle.layer1.params;

import java.util.EnumSet;

import net.bigtangle.core.BlockType;
import net.bigtangle.params.MainNetParams;

public class ContractL1Params extends MainNetParams {

    public ContractL1Params() {
        this("L1-contract");
    }

    public ContractL1Params(String chainId) {
        super();
        this.chainId = chainId;
    }

    @Override
    public boolean genesisMintsBIG() { return false; }

    @Override
    public long compactSlotDataHeight() { return 0L; }

    @Override
    public long randaoRevealEndHeight() { return 0L; }

    @Override
    public long mldsaAttestationSlot() { return 0L; }

    @Override
    public long epochAttestationSlot() { return 0L; }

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
