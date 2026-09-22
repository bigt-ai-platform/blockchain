package net.bigtangle.bridge;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "anchor")
public class AnchorConfiguration {

    private int postInterval = 10;
    private boolean active = false;
    private String l0Url;
    /**
     * Ordered L0 API base URLs for failover ({@code anchor.l0Urls}). Every L0
     * call tries them in order and moves to the next on error, so one down L0
     * node (e.g. eu1) does not stall the L1 bridge. When empty the legacy
     * single {@link #l0Url} is used.
     */
    private java.util.List<String> l0Urls = new java.util.ArrayList<>();
    private String priKeyHex;
    private String pubKeyHex;
    /** Optional M-of-N production keys: the posting node signs with EVERY key it
     *  holds, producing a multi-signature anchor. Empty = single-key (priKeyHex). */
    private java.util.List<String> priKeyHexList = new java.util.ArrayList<>();
    private long rewardAmount;
    private String feePoolPriKeyHex;
    private String feePoolPubKeyHex;

    /** M-of-N quorum: how many distinct authorized signers an anchor needs (default 1). */
    private int chainSignersRequired = 1;

    /**
     * Per-chain registry of authorized anchor signers (chainId -> public key
     * hexes). An anchor for a chain is valid if signed by ANY key in that
     * chain's list. Chains with no explicit entry fall back to the global
     * {@link #pubKeyHex}. Rotation = updating a chain's list (any-of).
     */
    private java.util.Map<String, java.util.List<String>> chainPubKeys = new java.util.HashMap<>();

    /**
     * L0-side freeze list ({@code anchor.disabledChains}): chain ids whose
     * anchors L0 must reject. This is the halt/recovery control for a
     * compromised or buggy L1 — while a chain is disabled, L0 accepts NO new
     * anchor from it and ignores every (even previously confirmed) peg-out burn,
     * so the vault collateral on L0 is protected and can later be returned to
     * the original depositors (L0 keeps the peg-in records).
     */
    private java.util.Set<String> disabledChains = new java.util.HashSet<>();

    public int getPostInterval() {
        return postInterval;
    }

    public void setPostInterval(int postInterval) {
        this.postInterval = postInterval;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    public String getL0Url() {
        return l0Url;
    }

    public void setL0Url(String l0Url) {
        this.l0Url = l0Url;
    }

    public java.util.List<String> getL0Urls() {
        return l0Urls;
    }

    public void setL0Urls(java.util.List<String> l0Urls) {
        this.l0Urls = l0Urls != null ? l0Urls : new java.util.ArrayList<>();
    }

    /** Normalized (trailing slashes stripped) base URL, or null when blank. */
    private static String normalize(String url) {
        if (url == null) {
            return null;
        }
        String u = url.trim().replaceAll("/+$", "");
        return u.isEmpty() ? null : u;
    }

    /**
     * Effective ordered list of L0 base URLs used for failover: the configured
     * {@link #l0Urls} when non-empty, otherwise the legacy {@link #l0Url}.
     * Returns an empty list when neither is set (bridge disabled).
     */
    public java.util.List<String> getEffectiveL0Urls() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (l0Urls != null) {
            for (String u : l0Urls) {
                String n = normalize(u);
                if (n != null && !out.contains(n)) {
                    out.add(n);
                }
            }
        }
        if (out.isEmpty()) {
            String n = normalize(l0Url);
            if (n != null) {
                out.add(n);
            }
        }
        return out;
    }

    /** True when at least one L0 endpoint is configured. */
    public boolean hasL0() {
        return !getEffectiveL0Urls().isEmpty();
    }

    /** Expands each base URL with {@code /<req>} so a failover array can be built. */
    public static String[] paths(java.util.List<String> bases, String req) {
        String[] out = new String[bases.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = bases.get(i) + "/" + req;
        }
        return out;
    }

    public String getPriKeyHex() {
        return priKeyHex;
    }

    public void setPriKeyHex(String priKeyHex) {
        this.priKeyHex = priKeyHex;
    }

    public String getPubKeyHex() {
        return pubKeyHex;
    }

    public void setPubKeyHex(String pubKeyHex) {
        this.pubKeyHex = pubKeyHex;
    }

    public java.util.List<String> getPriKeyHexList() {
        return priKeyHexList;
    }

    public void setPriKeyHexList(java.util.List<String> priKeyHexList) {
        this.priKeyHexList = priKeyHexList != null ? priKeyHexList : new java.util.ArrayList<>();
    }

    public long getRewardAmount() {
        return rewardAmount;
    }

    public void setRewardAmount(long rewardAmount) {
        this.rewardAmount = rewardAmount;
    }

    public String getFeePoolPriKeyHex() {
        return feePoolPriKeyHex;
    }

    public void setFeePoolPriKeyHex(String feePoolPriKeyHex) {
        this.feePoolPriKeyHex = feePoolPriKeyHex;
    }

    public String getFeePoolPubKeyHex() {
        return feePoolPubKeyHex;
    }

    public void setFeePoolPubKeyHex(String feePoolPubKeyHex) {
        this.feePoolPubKeyHex = feePoolPubKeyHex;
    }

    public java.util.Map<String, java.util.List<String>> getChainPubKeys() {
        return chainPubKeys;
    }

    public void setChainPubKeys(java.util.Map<String, java.util.List<String>> chainPubKeys) {
        this.chainPubKeys = chainPubKeys != null ? chainPubKeys : new java.util.HashMap<>();
    }

    /**
     * The authorized signer public keys for {@code chainId}: the chain's own
     * registry entry if present, otherwise the global {@link #pubKeyHex} (legacy
     * single-key fallback). A compromised global key can no longer forge anchors
     * for a chain that has its own registry entry.
     */
    public java.util.List<String> getChainPubKeys(String chainId) {
        java.util.List<String> keys = chainPubKeys.get(chainId);
        if (keys != null && !keys.isEmpty()) {
            return keys;
        }
        if (pubKeyHex != null && !pubKeyHex.isEmpty()) {
            return java.util.List.of(pubKeyHex);
        }
        return new java.util.ArrayList<>();
    }

    public int getChainSignersRequired() {
        return chainSignersRequired;
    }

    public void setChainSignersRequired(int chainSignersRequired) {
        this.chainSignersRequired = Math.max(1, chainSignersRequired);
    }

    public java.util.Set<String> getDisabledChains() {
        return disabledChains;
    }

    public void setDisabledChains(java.util.Set<String> disabledChains) {
        this.disabledChains = disabledChains != null ? disabledChains : new java.util.HashSet<>();
    }

    /** True when L0 has frozen {@code chainId} (its anchors and peg-outs are ignored). */
    public boolean isChainDisabled(String chainId) {
        return chainId != null && disabledChains.contains(chainId);
    }
}
