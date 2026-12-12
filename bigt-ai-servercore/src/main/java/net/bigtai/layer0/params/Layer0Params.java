package net.bigtai.layer0.params;

import java.util.EnumSet;

import net.bigtai.core.BlockType;
import net.bigtai.params.MainNetParams;

/**
 * Layer 0 {@link net.bigtai.params.NetworkParameters}: the minimal
 * settlement chain (payments, beacons, cross-tangle anchors, PoS lifecycle).
 * A Layer 0 node (layer0-server) uses these parameters so
 * {@code ServiceBaseCheck.checkBlockBeforeSave} rejects every application or
 * Layer 1 block type (orders, contracts, user data/files/governance, token
 * issuance). See {@code LAYERING-PLAN.md}.
 *
 * <p>L0 no longer issues tokens: {@code BLOCKTYPE_TOKEN_CREATION} is removed
 * from the allowed set, so {@code signToken}, gossip/sync and local save all
 * reject it. Issuer assets live on the L1 chain that hosts them (for example
 * {@code OrderMatchL1Params}); L0 only carries BIG and wrapped/bridged value.
 *
 * <p>Extends {@link MainNetParams} so genesis, address headers and difficulty
 * are identical to the main chain - only the allowed block-type set is
 * restricted.
 */
public class Layer0Params extends MainNetParams {

    /**
     * V1 (2026-12-17 review): the authorized CROSSTANGLE anchor signers, fixed
     * at genesis. FILL THIS WITH THE PRODUCTION KEYS BEFORE CUTTING GENESIS.
     * While it is empty, no anchor is valid (fail closed); node-local
     * {@code anchor.*} configuration is never consulted on L0.
     *
     * <p>Keys are public-key hex, per L1 chain id. The quorum is the number of
     * distinct authorized keys required.</p>
     */
    public static final java.util.Map<String, java.util.List<String>> ANCHOR_CHAIN_PUBKEYS =
            java.util.Map.of();
    public static final int ANCHOR_SIGNERS_REQUIRED = 1;

    /**
     * Item 2 (2026-12-19 review): bridge vault scripts per L1 chain id, FIXED AT
     * GENESIS. A CROSSTANGLE block is fee-exempt as a protocol message only
     * when it pays or spends one of these scripts. FILL THIS BEFORE CUTTING
     * GENESIS; while it is empty no vault spend is exempt (fail closed), and a
     * bridge peg-in/release must pay the normal fee.
     *
     * <p>Value is the output script hex. The minimum exempt amount is in the
     * chain's smallest unit.</p>
     */
    public static final java.util.Map<String, String> BRIDGE_VAULT_SCRIPTS =
            java.util.Map.of();
    public static final long BRIDGE_VAULT_MIN_AMOUNT = 0L;

    public Layer0Params() {
        super();
        this.chainId = "L0";
        setAnchorChainPubKeys(ANCHOR_CHAIN_PUBKEYS);
        setAnchorChainSignersRequired(ANCHOR_SIGNERS_REQUIRED);
        setBridgeVaultScripts(BRIDGE_VAULT_SCRIPTS);
        setBridgeVaultMinAmount(BRIDGE_VAULT_MIN_AMOUNT);
    }

    /** V1: L0 never falls back to node-local {@code anchor.*} signer config. */
    @Override
    public boolean anchorSignersGenesisFixed() {
        return true;
    }

    /**
     * Minimal settlement set: genesis, payments, consensus, cross-chain
     * anchors and PoS lifecycle. Application payload types (USERDATA, FILE,
     * GOVERNANCE), asset issuance and stablecoin policy belong to L1 chains.
     */
    @Override
    public EnumSet<BlockType> getAllowedBlockTypes() {
        return EnumSet.of(
                BlockType.BLOCKTYPE_INITIAL,
                BlockType.BLOCKTYPE_TRANSFER,
                BlockType.BLOCKTYPE_BEACON,
                BlockType.BLOCKTYPE_CROSSTANGLE,
                BlockType.BLOCKTYPE_STAKE,
                BlockType.BLOCKTYPE_SLASHING,
                BlockType.BLOCKTYPE_EXIT);
    }
}
