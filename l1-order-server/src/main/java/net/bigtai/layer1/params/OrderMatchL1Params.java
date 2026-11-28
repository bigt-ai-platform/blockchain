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
     * It MUST be set to a beacon chainlength above the confirmed tip at the
     * agreed rollout point before this release is tagged; {@link Long#MAX_VALUE}
     * keeps the hardened rules inactive, so an unset value can never change a
     * historical or mixed-version result. Below the height each site computes
     * the original (pre-hardening) result.</p>
     */
    public static final long HARDENING_ACTIVATION_CHAINLENGTH = Long.MAX_VALUE;

    /**
     * Chainlength from which the fixed-width order money format (v3
     * {@code OrderOpenInfo}: 32-byte unsigned amounts and price) is valid on
     * ORDER. Below it only v1/v2 payloads are accepted. Set it to the agreed
     * rollout height before enabling v3 clients; every validator must ship the
     * same value.
     */
    public static final long MONEY_FORMAT_ACTIVATION_CHAINLENGTH = 0L;

    public OrderMatchL1Params() {
        this("ordermatch");
    }

    public OrderMatchL1Params(String chainId) {
        super();
        this.chainId = chainId;
        setHardeningChainlength(HARDENING_ACTIVATION_CHAINLENGTH);
        setMoneyFormatChainlength(MONEY_FORMAT_ACTIVATION_CHAINLENGTH);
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

}
