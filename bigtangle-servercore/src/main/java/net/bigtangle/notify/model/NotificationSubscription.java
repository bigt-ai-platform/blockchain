package net.bigtangle.notify.model;

/**
 * A webhook subscription. Exactly one of {@link #address} / {@link #txHash} is
 * set.
 *
 * <p>{@code cursorChainLength}/{@code cursorHash} are the keyset cursor over
 * confirmed outputs, so a poll only looks at payments after the last processed
 * one. Both are advanced only for FINALIZED blocks, which makes reorg handling
 * unnecessary: an unfinalized block is simply not scanned yet.
 */
public class NotificationSubscription {

    private String id;
    private String address;
    private String txHash;
    private String tokenId;
    private String callbackUrl;
    private String event;
    private String finality;
    private boolean active;
    private int consecutiveFailures;
    private long createdTime;
    private Long lastSuccessTime;
    private Long lastScannedTime;
    private long cursorChainLength;
    private String cursorHash;
    private String pubkey;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getAddress() {
        return address;
    }

    public void setAddress(String address) {
        this.address = address;
    }

    public String getTxHash() {
        return txHash;
    }

    public void setTxHash(String txHash) {
        this.txHash = txHash;
    }

    public String getTokenId() {
        return tokenId;
    }

    public void setTokenId(String tokenId) {
        this.tokenId = tokenId;
    }

    public String getCallbackUrl() {
        return callbackUrl;
    }

    public void setCallbackUrl(String callbackUrl) {
        this.callbackUrl = callbackUrl;
    }

    public String getEvent() {
        return event;
    }

    public void setEvent(String event) {
        this.event = event;
    }

    public String getFinality() {
        return finality;
    }

    public void setFinality(String finality) {
        this.finality = finality;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    public int getConsecutiveFailures() {
        return consecutiveFailures;
    }

    public void setConsecutiveFailures(int consecutiveFailures) {
        this.consecutiveFailures = consecutiveFailures;
    }

    public long getCreatedTime() {
        return createdTime;
    }

    public void setCreatedTime(long createdTime) {
        this.createdTime = createdTime;
    }

    public Long getLastSuccessTime() {
        return lastSuccessTime;
    }

    public void setLastSuccessTime(Long lastSuccessTime) {
        this.lastSuccessTime = lastSuccessTime;
    }

    public Long getLastScannedTime() {
        return lastScannedTime;
    }

    public void setLastScannedTime(Long lastScannedTime) {
        this.lastScannedTime = lastScannedTime;
    }

    public long getCursorChainLength() {
        return cursorChainLength;
    }

    public void setCursorChainLength(long cursorChainLength) {
        this.cursorChainLength = cursorChainLength;
    }

    public String getCursorHash() {
        return cursorHash;
    }

    public void setCursorHash(String cursorHash) {
        this.cursorHash = cursorHash;
    }

    public String getPubkey() {
        return pubkey;
    }

    public void setPubkey(String pubkey) {
        this.pubkey = pubkey;
    }
}
