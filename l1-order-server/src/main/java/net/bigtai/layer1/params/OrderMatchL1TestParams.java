package net.bigtai.layer1.params;

import java.util.EnumSet;

import net.bigtai.core.BlockType;
import net.bigtai.params.TestParams;

public class OrderMatchL1TestParams extends TestParams {

    public OrderMatchL1TestParams() {
        this("ordermatch");
    }

    public OrderMatchL1TestParams(String chainId) {
        super();
        this.chainId = chainId;
        // 2026-12-21 review item 10 (decision 2): the ORDER chain's real fee.
        setDefaultFee(1_000_000L);
        // Test-chain ORDER is disposable: the fixed-width v3 order money format
        // AND the defect-hardening rules (D3) are enabled from genesis,
        // matching OrderMatchL1Params on the reset prod-test chain. A staging
        // mesh running SERVER_NET=Test must not silently drop the hardened
        // payout/security/prediction rules the production chain enforces.
        setMoneyFormatChainlength(0L);
        setHardeningChainlength(0L);
        OrderMatchL1Params.validateActivationHeights(this);
    }

    @Override
    public boolean genesisMintsBIG() { return false; }

    @Override
    public boolean genesisCarryoverAllowed() { return true; }

    @Override
    public boolean orderSettlementChain() { return true; }

    @Override
    public EnumSet<BlockType> getAllowedBlockTypes() {
        return EnumSet.of(
                BlockType.BLOCKTYPE_INITIAL,
                BlockType.BLOCKTYPE_TRANSFER,
                BlockType.BLOCKTYPE_BEACON,
                BlockType.BLOCKTYPE_CROSSTANGLE,
                BlockType.BLOCKTYPE_TOKEN_CREATION,
                BlockType.BLOCKTYPE_ORDER_OPEN,
                BlockType.BLOCKTYPE_ORDER_CANCEL,
                BlockType.BLOCKTYPE_STAKE,
                BlockType.BLOCKTYPE_SLASHING,
                BlockType.BLOCKTYPE_EXIT,
                BlockType.BLOCKTYPE_STABLECOIN_POLICY,
                BlockType.BLOCKTYPE_SECURITY_ACTION,
                BlockType.BLOCKTYPE_SECURITY_CLAIM,
                BlockType.BLOCKTYPE_CONTRACT_EVENT,
                BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL);
    }

}
