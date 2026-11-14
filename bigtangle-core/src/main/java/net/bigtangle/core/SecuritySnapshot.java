package net.bigtangle.core;

import java.math.BigInteger;

/** Persisted holder snapshot for one corporate action. */
public class SecuritySnapshot {

    private String actionId;
    private String tokenId;
    private long recordChainlength;
    private Sha256Hash blockHash;
    private long holderCount;
    private BigInteger totalAmount = BigInteger.ZERO;
    private String merkleRoot;
    private String registrarSignature;
    private long createdTime;

    public String getActionId() {
        return actionId;
    }

    public void setActionId(String actionId) {
        this.actionId = actionId;
    }

    public String getTokenId() {
        return tokenId;
    }

    public void setTokenId(String tokenId) {
        this.tokenId = tokenId;
    }

    public long getRecordChainlength() {
        return recordChainlength;
    }

    public void setRecordChainlength(long recordChainlength) {
        this.recordChainlength = recordChainlength;
    }

    public Sha256Hash getBlockHash() {
        return blockHash;
    }

    public void setBlockHash(Sha256Hash blockHash) {
        this.blockHash = blockHash;
    }

    public long getHolderCount() {
        return holderCount;
    }

    public void setHolderCount(long holderCount) {
        this.holderCount = holderCount;
    }

    public BigInteger getTotalAmount() {
        return totalAmount;
    }

    public void setTotalAmount(BigInteger totalAmount) {
        this.totalAmount = totalAmount == null ? BigInteger.ZERO : totalAmount;
    }

    public String getMerkleRoot() {
        return merkleRoot;
    }

    public void setMerkleRoot(String merkleRoot) {
        this.merkleRoot = merkleRoot;
    }

    public String getRegistrarSignature() {
        return registrarSignature;
    }

    public void setRegistrarSignature(String registrarSignature) {
        this.registrarSignature = registrarSignature;
    }

    public long getCreatedTime() {
        return createdTime;
    }

    public void setCreatedTime(long createdTime) {
        this.createdTime = createdTime;
    }
}
