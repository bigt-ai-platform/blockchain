package net.bigtai.layer1.params;

import java.util.EnumSet;

import net.bigtai.core.BlockType;
import net.bigtai.params.MainNetParams;

public class OrderMatchL1Params extends MainNetParams {

    /**
     * Chainlength from which the ORDER defect-hardening consensus rules bind
     * (denylist-final payout verdicts, store-error abort, security-claim
     * settlement, prediction beneficiary binding/policy/durable payouts).
     *
     * <p>Consensus rule: every validator must run a build with the same value.
     * D3 (2026-12-02): the ORDER chain is re-cut from genesis, so the hardened
     * rules bind from block 0 — there is no pre-hardening history to replay and
     * no mixed-version window to protect. {@link Long#MAX_VALUE} was the old
     * "inactive" sentinel for a running chain; it must not be used on a fresh
     * chain or the denylist-final payout, store-error abort, security-claim
     * settlement and prediction binding/policy/durable-payout rules stay off
     * while {@code plan/fresh-reset-l0-order.md} §3 says they are on.</p>
     */
    public static final long HARDENING_ACTIVATION_CHAINLENGTH = 0L;

    /**
     * Chainlength from which the fixed-width order money format (v3
     * {@code OrderOpenInfo}: 32-byte unsigned amounts and price) is valid on
     * ORDER. Below it only v1/v2 payloads are accepted. Set it to the agreed
     * rollout height before enabling v3 clients; every validator must ship the
     * same value.
     */
    public static final long MONEY_FORMAT_ACTIVATION_CHAINLENGTH = 0L;

    /** Stablecoin policy blocks bind from genesis on the fresh ORDER chain. */
    public static final long STABLECOIN_POLICY_ACTIVATION_CHAINLENGTH = 0L;

    public OrderMatchL1Params() {
        this("ordermatch");
    }

    public OrderMatchL1Params(String chainId) {
        super();
        this.chainId = chainId;
        this.id = ID_MAINNET + "-" + chainId;
        // 2026-12-20 review item 12: consensus clock/election values are CHAIN
        // facts; the node-local properties may only confirm them.
        setSlotIntervalMs(12_000L);
        setForkOrderLengthLead(128L);
        setSingleProposer(false);
        setHardeningChainlength(HARDENING_ACTIVATION_CHAINLENGTH);
        setMoneyFormatChainlength(MONEY_FORMAT_ACTIVATION_CHAINLENGTH);
        // A stablecoin policy must be at least one finality window old before
        // it binds value. Finality is ~2 epochs (2 * slotsPerEpoch slots at
        // 12s/slot); chainlength advances with the beacon chain, so pin the
        // delay to that chain-derived window instead of the 1-block test
        // default.
        setStablecoinPolicyDelay((int) Math.max(1L, 2L * getSlotsPerEpoch()));
        setStablecoinPolicyActivationChainlength(STABLECOIN_POLICY_ACTIVATION_CHAINLENGTH);
        setBridgeLightClientEnabled(true);
        String bridgeVault = net.bigtai.layer0.params.Layer0Params.BRIDGE_VAULT_SCRIPTS.get(chainId);
        if (bridgeVault != null) {
            setBridgeVaultScripts(java.util.Map.of(chainId, bridgeVault));
        }
        validateActivationHeights(this);
        loadShippedIssuanceKey();
    }

    /**
     * ORDER guard (2026-12-02 review): the fresh chain has no pre-hardening or
     * pre-v3 history, so both rules MUST bind from block 0. A non-zero value
     * silently re-enables the legacy branches this review is removing from the
     * ORDER paths, so refuse to start instead of forking the mesh on a typo.
     */
    static void validateActivationHeights(net.bigtai.params.NetworkParameters params) {
        if (params == null) {
            throw new IllegalStateException("ORDER parameters are required");
        }
        if (params.getHardeningChainlength() != 0L) {
            throw new IllegalStateException("ORDER hardening must bind from block 0, not "
                    + params.getHardeningChainlength());
        }
        if (params.getMoneyFormatChainlength() != 0L) {
            throw new IllegalStateException("ORDER v3 money format must bind from block 0, not "
                    + params.getMoneyFormatChainlength());
        }
        if (params.getStablecoinPolicyActivationChainlength() != 0L) {
            throw new IllegalStateException("ORDER stablecoin policy must bind from block 0, not "
                    + params.getStablecoinPolicyActivationChainlength());
        }
    }

    @Override
    public boolean genesisMintsBIG() { return false; }

    /**
     * ORDER may replay its pre-reset BIG ledger into a fresh genesis so a reset
     * preserves every holder (including later L1 transferees), not only the
     * original L0 depositor.
     */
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
