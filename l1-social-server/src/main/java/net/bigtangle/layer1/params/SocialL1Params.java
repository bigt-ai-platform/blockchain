package net.bigtangle.layer1.params;

import java.util.EnumSet;

import net.bigtangle.core.BlockType;
import net.bigtangle.params.MainNetParams;

public class SocialL1Params extends MainNetParams {

    public SocialL1Params() {
        this("SOCIAL");
    }

    public SocialL1Params(String chainId) {
        super();
        this.chainId = chainId;
    }

    @Override
    public boolean genesisMintsBIG() { return false; }

    /** Above prod SOCIAL history (height 179941 on 2026-10-23). */
    @Override
    public long stakeInputCheckHeight() { return 195_000L; }

    @Override
    public long compactSlotDataHeight() { return 205_000L; }

    @Override
    public long randaoRevealEndHeight() { return 215_000L; }

    /** Slot 21_680_000 is about 2026-10-26 11:00 UTC; before it unbound BLS keys were accepted. */
    @Override
    public long attestationBlsBindingSlot() { return 21_680_000L; }

    /** Slot 21_725_000 is about 2026-11-02 05:00 UTC: ML-DSA attestations, once per epoch. */
    @Override
    public long mldsaAttestationSlot() { return 21_725_000L; }

    @Override
    public long epochAttestationSlot() { return 21_725_000L; }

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
