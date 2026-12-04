package net.bigtai.core;

import java.math.BigInteger;

/**
 * One bonded output: a single STAKE block's deposit output.
 *
 * <p>
 * C6 models bonds as a SET, not a scalar. {@link StakeRecord} keeps the
 * aggregate a validator is selected and weighted by, but a top-up must not be
 * allowed to rewrite the identity of the original deposit: the spend guard
 * looks a bond up by the exact outpoint
 * {@code (blockHash, txHash, outputIndex)}, so every bonded output has to stay
 * representable. A deposit ADDS a row; confiscation burns every row of the
 * validator; the refund is {@code sum(bonds) - penalty}.
 *
 * <p>
 * The primary key is {@code (blockHash, txHash, outputIndex)}, which also makes
 * {@code applyStakeBlock} idempotent per block hash without comparing an
 * overwritten column.
 */
public class StakeBond {

    private Sha256Hash blockHash;
    private Sha256Hash txHash;
    private long outputIndex;
    private byte[] pubkey;
    private BigInteger amount;
    /** Chain epoch at which this bond became part of the active stake. */
    private long activatedEpoch = -1;
    /** Chain position at which a penalty burned this bond, or -1 while live. */
    private long burnedAt = -1;
    /**
     * C2 (2026-12-06 review): the block that burned this bond (a beacon for an
     * inactivity leak, the SLASHING container for a slash, null for a processed
     * withdrawal). A burn only affects an anchor whose reward ancestry contains
     * this block; a burn on a competing branch must not change its weight.
     */
    private Sha256Hash burnedBy;

    public StakeBond() {
    }

    public StakeBond(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex, byte[] pubkey,
            BigInteger amount, long activatedEpoch) {
        this.blockHash = blockHash;
        this.txHash = txHash;
        this.outputIndex = outputIndex;
        this.pubkey = pubkey;
        this.amount = amount;
        this.activatedEpoch = activatedEpoch;
    }

    public Sha256Hash getBlockHash() {
        return blockHash;
    }

    public void setBlockHash(Sha256Hash blockHash) {
        this.blockHash = blockHash;
    }

    public Sha256Hash getTxHash() {
        return txHash;
    }

    public void setTxHash(Sha256Hash txHash) {
        this.txHash = txHash;
    }

    public long getOutputIndex() {
        return outputIndex;
    }

    public void setOutputIndex(long outputIndex) {
        this.outputIndex = outputIndex;
    }

    public byte[] getPubkey() {
        return pubkey;
    }

    public void setPubkey(byte[] pubkey) {
        this.pubkey = pubkey;
    }

    public BigInteger getAmount() {
        return amount;
    }

    public void setAmount(BigInteger amount) {
        this.amount = amount;
    }

    public long getBurnedAt() {
        return burnedAt;
    }

    public void setBurnedAt(long burnedAt) {
        this.burnedAt = burnedAt;
    }

    public Sha256Hash getBurnedBy() {
        return burnedBy;
    }

    public void setBurnedBy(Sha256Hash burnedBy) {
        this.burnedBy = burnedBy;
    }

    public long getActivatedEpoch() {
        return activatedEpoch;
    }

    public void setActivatedEpoch(long activatedEpoch) {
        this.activatedEpoch = activatedEpoch;
    }

    @Override
    public String toString() {
        return "StakeBond{outpoint=" + (blockHash == null ? "null" : blockHash.toString()) + ":"
                + (txHash == null ? "null" : txHash.toString()) + ":" + outputIndex
                + ", pubkey=" + (pubkey == null ? "null" : Utils.HEX.encode(pubkey))
                + ", amount=" + amount + ", activatedEpoch=" + activatedEpoch + "}";
    }
}
