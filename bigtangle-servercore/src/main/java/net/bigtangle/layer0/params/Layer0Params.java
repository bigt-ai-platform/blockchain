package net.bigtangle.layer0.params;

import java.util.EnumSet;

import net.bigtangle.core.BlockType;
import net.bigtangle.params.MainNetParams;

/**
 * Layer 0 {@link net.bigtangle.params.NetworkParameters}: the minimal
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

    public Layer0Params() {
        super();
        this.chainId = "L0";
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
