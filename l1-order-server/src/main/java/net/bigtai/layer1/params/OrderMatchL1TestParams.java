package net.bigtai.layer1.params;

import java.util.EnumSet;
import java.util.Map;

import net.bigtai.core.BlockType;
import net.bigtai.layer0.params.Layer0TestParams;
import net.bigtai.params.TestParams;

public class OrderMatchL1TestParams extends TestParams {

    public OrderMatchL1TestParams() {
        this("ordermatch");
    }

    public OrderMatchL1TestParams(String chainId) {
        super();
        this.chainId = chainId;
        this.id = ID_UNITTESTNET + "-" + chainId;
        // Test-chain ORDER is disposable: the fixed-width v3 order money format
        // AND the defect-hardening rules (D3) are enabled from genesis,
        // matching OrderMatchL1Params on the reset prod-test chain. A staging
        // mesh running SERVER_NET=Test must not silently drop the hardened
        // payout/security/prediction rules the production chain enforces.
        setMoneyFormatChainlength(0L);
        setHardeningChainlength(0L);
        OrderMatchL1Params.validateActivationHeights(this);
        if (Layer0TestParams.bridgeLightClientRequested()) {
            // Local bridge drill: the light-client mint validator requires the
            // genesis-fixed vault script for this chain id. The value matches
            // Layer0TestParams so both sides commit the same harness vault.
            setBridgeLightClientEnabled(true);
            setBridgeVaultScripts(Map.of(chainId,
                    Layer0TestParams.harnessVaultScript()));
        }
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
