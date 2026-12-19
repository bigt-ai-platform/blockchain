package net.bigtai.core;

import java.math.BigInteger;
import java.util.Arrays;

public class StakeRecord {

    private byte[] pubkey;
    private BigInteger amount;
    private byte[] withdrawalCredentials;
    private long activatedEpoch = -1;
    private boolean slashed = false;
    private boolean exiting = false;
    private long withdrawableEpoch = -1;
    /**
     * True when this record is not a validator deposit but a spend LOCK on a
     * slashing refund mint (forced exit). Refund locks are keyed by the
     * synthetic mint tx hash, are never active stake, and are ignored by every
     * validator-set computation.
     */
    private boolean refundLock = false;
    /** Validator RANDAO proposer commitment carried by its STAKE registration, or null. */
    private byte[] randaoCommitment;
    private Sha256Hash blockHash;
    private Sha256Hash txHash;

    public StakeRecord() {}

    public StakeRecord(byte[] pubkey, BigInteger amount, byte[] withdrawalCredentials) {
        this.pubkey = pubkey;
        this.amount = amount;
        this.withdrawalCredentials = withdrawalCredentials;
    }

    public boolean isExiting() { return exiting; }
    public void setExiting(boolean exiting) { this.exiting = exiting; }

    public byte[] getPubkey() { return pubkey; }
    public void setPubkey(byte[] pubkey) { this.pubkey = pubkey; }
    public BigInteger getAmount() { return amount; }
    public void setAmount(BigInteger amount) { this.amount = amount; }
    public byte[] getWithdrawalCredentials() { return withdrawalCredentials; }
    public void setWithdrawalCredentials(byte[] c) { this.withdrawalCredentials = c; }
    public long getActivatedEpoch() { return activatedEpoch; }
    public void setActivatedEpoch(long e) { this.activatedEpoch = e; }
    public boolean isSlashed() { return slashed; }
    public void setSlashed(boolean s) { this.slashed = s; }
    public boolean isRefundLock() { return refundLock; }
    public void setRefundLock(boolean refundLock) { this.refundLock = refundLock; }
    public byte[] getRandaoCommitment() { return randaoCommitment; }
    public void setRandaoCommitment(byte[] randaoCommitment) { this.randaoCommitment = randaoCommitment; }
    public long getWithdrawableEpoch() { return withdrawableEpoch; }
    public void setWithdrawableEpoch(long e) { this.withdrawableEpoch = e; }
    public Sha256Hash getBlockHash() { return blockHash; }
    public void setBlockHash(Sha256Hash h) { this.blockHash = h; }
    public Sha256Hash getTxHash() { return txHash; }
    public void setTxHash(Sha256Hash h) { this.txHash = h; }

    @Override
    public String toString() {
        return "StakeRecord{pubkey=" + Utils.HEX.encode(pubkey)
            + ", amount=" + amount + ", slashed=" + slashed + "}";
    }
}
