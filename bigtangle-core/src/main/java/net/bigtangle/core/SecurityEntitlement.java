package net.bigtangle.core;

import java.math.BigInteger;

/** One holder entitlement in a corporate-action snapshot. */
public class SecurityEntitlement {

    private String actionId;
    private String addressHash;
    private String address;
    private BigInteger amount = BigInteger.ZERO;
    private String proof;
    private boolean claimed;
    private Sha256Hash claimBlockHash;
    private Sha256Hash claimTxHash;

    public String getActionId() {
        return actionId;
    }

    public void setActionId(String actionId) {
        this.actionId = actionId;
    }

    public String getAddressHash() {
        return addressHash;
    }

    public void setAddressHash(String addressHash) {
        this.addressHash = addressHash;
    }

    public String getAddress() {
        return address;
    }

    public void setAddress(String address) {
        this.address = address;
    }

    public BigInteger getAmount() {
        return amount;
    }

    public void setAmount(BigInteger amount) {
        this.amount = amount == null ? BigInteger.ZERO : amount;
    }

    public String getProof() {
        return proof;
    }

    public void setProof(String proof) {
        this.proof = proof;
    }

    public boolean isClaimed() {
        return claimed;
    }

    public void setClaimed(boolean claimed) {
        this.claimed = claimed;
    }

    public Sha256Hash getClaimBlockHash() {
        return claimBlockHash;
    }

    public void setClaimBlockHash(Sha256Hash claimBlockHash) {
        this.claimBlockHash = claimBlockHash;
    }

    public Sha256Hash getClaimTxHash() {
        return claimTxHash;
    }

    public void setClaimTxHash(Sha256Hash claimTxHash) {
        this.claimTxHash = claimTxHash;
    }
}
