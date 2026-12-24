package net.bigtai.layer1.params;

import java.util.EnumSet;

import net.bigtai.core.BlockType;
import net.bigtai.params.MainNetParams;

public class ContractL1Params extends MainNetParams {

    public ContractL1Params() {
        this("L1-contract");
    }

    public ContractL1Params(String chainId) {
        super();
        this.chainId = chainId;
        this.id = ID_MAINNET + "-" + chainId;
        // 2026-12-20 review item 12: consensus clock/election values are CHAIN
        // facts; the node-local properties may only confirm them.
        setSlotIntervalMs(12_000L);
        setForkOrderLengthLead(128L);
        setSingleProposer(false);
        setBridgeLightClientEnabled(true);
        String bridgeVault = net.bigtai.layer0.params.Layer0Params.BRIDGE_VAULT_SCRIPTS.get(chainId);
        if (bridgeVault != null) {
            setBridgeVaultScripts(java.util.Map.of(chainId, bridgeVault));
        }
        loadShippedIssuanceKey();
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

    /**
     * C2: pin the chain's shipped issuance key into genesis-fixed parameters
     * (1-of-1 rule) when a resource exists for this chain id. Custom/test chain
     * ids without a shipped resource keep the legacy resolver fallback.
     */
    private void loadShippedIssuanceKey() {
        try {
            String key = net.bigtai.bridge.ChainIssuanceKey.read(
                    net.bigtai.bridge.ChainIssuanceKey.resourceFor(this));
            setIssuanceChainPubKeys(java.util.Map.of(getChainId(), java.util.List.of(key)));
            setIssuanceChainSignersRequired(1);
        } catch (Exception missingForCustomChain) {
            // no shipped issuance key for this chain id
        }
    }

}
