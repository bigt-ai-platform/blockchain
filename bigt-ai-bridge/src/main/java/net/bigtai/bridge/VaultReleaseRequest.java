package net.bigtai.bridge;

import java.io.IOException;

import net.bigtai.core.Sha256Hash;
import net.bigtai.utils.Json;

/**
 * C4 (2026-12-25 review): a deterministic vault-release request. Every field
 * comes from chain facts (the confirmed anchor burn and the locked vault
 * output), so every operator derives the same {@code txDigest} and can sign
 * independently. The coordinator never sends a node-local transaction.
 */
public final class VaultReleaseRequest {

    private String chainId;
    private String anchorBlockHash;
    private String vaultRef;
    private String recipient;
    private long amount;
    private String tokenIdHex;
    /** Hex of the release transaction's vault-input sighash. */
    private String txDigest;

    public VaultReleaseRequest() {
    }

    public VaultReleaseRequest(String chainId, String anchorBlockHash, String vaultRef,
            String recipient, long amount, String tokenIdHex, String txDigest) {
        this.chainId = chainId;
        this.anchorBlockHash = anchorBlockHash;
        this.vaultRef = vaultRef;
        this.recipient = recipient;
        this.amount = amount;
        this.tokenIdHex = tokenIdHex;
        this.txDigest = txDigest;
    }

    public VaultReleaseRequest(VaultReleaseInfo info, String txDigest) {
        this(info == null ? null : info.getChainId(),
                info == null ? null : info.getAnchorBlockHash(),
                info == null ? null : info.getVaultRef(),
                info == null ? null : info.getRecipient(),
                info == null ? 0L : info.getAmount(),
                info == null ? null : info.getTokenIdHex(),
                txDigest);
    }

    public String getChainId() { return chainId; }
    public void setChainId(String chainId) { this.chainId = chainId; }
    public String getAnchorBlockHash() { return anchorBlockHash; }
    public void setAnchorBlockHash(String anchorBlockHash) { this.anchorBlockHash = anchorBlockHash; }
    public String getVaultRef() { return vaultRef; }
    public void setVaultRef(String vaultRef) { this.vaultRef = vaultRef; }
    public String getRecipient() { return recipient; }
    public void setRecipient(String recipient) { this.recipient = recipient; }
    public long getAmount() { return amount; }
    public void setAmount(long amount) { this.amount = amount; }
    public String getTokenIdHex() { return tokenIdHex; }
    public void setTokenIdHex(String tokenIdHex) { this.tokenIdHex = tokenIdHex; }
    public String getTxDigest() { return txDigest; }
    public void setTxDigest(String txDigest) { this.txDigest = txDigest; }

    public VaultReleaseInfo toReleaseInfo() {
        return new VaultReleaseInfo(chainId, anchorBlockHash, vaultRef, recipient, amount, tokenIdHex);
    }

    /** Stable store key: binds partial signatures to one exact request. */
    public String key() {
        return String.valueOf(chainId) + "|" + String.valueOf(anchorBlockHash) + "|"
                + String.valueOf(vaultRef) + "|" + String.valueOf(txDigest);
    }

    public byte[] toBytes() throws IOException {
        return Json.jsonmapper().writeValueAsBytes(this);
    }

    public static VaultReleaseRequest fromBytes(byte[] data) throws IOException {
        if (data == null || data.length == 0) {
            return null;
        }
        return Json.jsonmapper().readValue(data, VaultReleaseRequest.class);
    }

    public static VaultReleaseRequest fromJson(String json) throws IOException {
        if (json == null || json.isBlank()) {
            return null;
        }
        return Json.jsonmapper().readValue(json, VaultReleaseRequest.class);
    }

    /** True when every field needed to verify and combine this request is present. */
    public boolean structurallyValid() {
        if (chainId == null || chainId.isBlank()
                || anchorBlockHash == null || !isHexHash(anchorBlockHash)
                || vaultRef == null || vaultRef.isBlank()
                || recipient == null || recipient.isBlank()
                || tokenIdHex == null || tokenIdHex.isBlank()
                || txDigest == null || !isHexHash(txDigest)
                || amount <= 0L) {
            return false;
        }
        try {
            Sha256Hash.wrap(anchorBlockHash);
            Sha256Hash.wrap(txDigest);
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static boolean isHexHash(String value) {
        return value != null && value.matches("[0-9a-fA-F]{64}");
    }

    @Override
    public String toString() {
        return "VaultReleaseRequest{chainId=" + chainId + ", anchor=" + anchorBlockHash
                + ", vaultRef=" + vaultRef + ", amount=" + amount + ", token=" + tokenIdHex
                + ", txDigest=" + txDigest + "}";
    }
}
