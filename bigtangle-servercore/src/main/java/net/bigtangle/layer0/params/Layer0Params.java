package net.bigtangle.layer0.params;

import java.util.EnumSet;

import net.bigtangle.core.BlockType;
import net.bigtangle.params.MainNetParams;

/**
 * Layer 0 {@link net.bigtangle.params.NetworkParameters}: the settlement chain
 * that accepts token creation, transfer/payment, reward/mining and the
 * cross-tangle anchor. A Layer 0 node (layer0-server) uses these
 * parameters so {@code ServiceBaseCheck.checkBlockBeforeSave} rejects any
 * Layer 1 block type (order / contract). See {@code LAYERING-PLAN.md}.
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

    /** Above prod L0 history (height 156577 on 2026-10-23). */
    @Override
    public long stakeInputCheckHeight() {
        return 170_000L;
    }

    @Override
    public long compactSlotDataHeight() {
        return 180_000L;
    }

    @Override
    public long randaoRevealEndHeight() {
        return 190_000L;
    }

    /** Slot 21_680_000 is about 2026-10-26 11:00 UTC; before it unbound BLS keys were accepted. */
    @Override
    public long attestationBlsBindingSlot() {
        return 21_680_000L;
    }

    /** Slot 21_725_000 is about 2026-11-02 05:00 UTC: ML-DSA attestations, once per epoch. */
    @Override
    public long mldsaAttestationSlot() {
        return 21_725_000L;
    }

    @Override
    public long epochAttestationSlot() {
        return 21_725_000L;
    }

    @Override
    public EnumSet<BlockType> getAllowedBlockTypes() {
        return EnumSet.of(
                BlockType.BLOCKTYPE_INITIAL,
                BlockType.BLOCKTYPE_TRANSFER,
                BlockType.BLOCKTYPE_TOKEN_CREATION,
                BlockType.BLOCKTYPE_BEACON,
                BlockType.BLOCKTYPE_CROSSTANGLE,
                BlockType.BLOCKTYPE_USERDATA,
                BlockType.BLOCKTYPE_FILE,
                BlockType.BLOCKTYPE_GOVERNANCE,
                BlockType.BLOCKTYPE_STAKE,
                BlockType.BLOCKTYPE_SLASHING,
                BlockType.BLOCKTYPE_EXIT);
    }
}
