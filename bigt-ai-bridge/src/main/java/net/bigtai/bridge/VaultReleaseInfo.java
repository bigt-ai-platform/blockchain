package net.bigtai.bridge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import net.bigtai.core.Sha256Hash;
import net.bigtai.utils.Json;

/**
 * 2026-12-23 bridge redesign: binds an L0 vault-spending release transaction to
 * the confirmed {@link LayerAnchor} and its signature-covered burn.
 *
 * <p>The former release shape only proved the scriptSig spent the configured
 * vault script; a vault key holder could release collateral without any burn.
 * The release transaction now carries this record and L0 consensus requires the
 * named anchor block to be confirmed with a burn matching the release input,
 * output, recipient, amount and token.</p>
 */
public final class VaultReleaseInfo {

    public static final String DATA_CLASS = "VaultReleaseInfo";

    private String chainId;
    private String anchorBlockHash;
    private String vaultRef;
    private String recipient;
    private long amount;
    private String tokenIdHex;

    public VaultReleaseInfo() {
    }

    public VaultReleaseInfo(String chainId, String anchorBlockHash, String vaultRef,
            String recipient, long amount, String tokenIdHex) {
        this.chainId = chainId;
        this.anchorBlockHash = anchorBlockHash;
        this.vaultRef = vaultRef;
        this.recipient = recipient;
        this.amount = amount;
        this.tokenIdHex = tokenIdHex;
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

    public byte[] toBytes() throws IOException {
        return Json.jsonmapper().writeValueAsBytes(this);
    }

    public static VaultReleaseInfo fromBytes(byte[] data) throws IOException {
        if (data == null || data.length == 0) {
            return null;
        }
        return Json.jsonmapper().readValue(data, VaultReleaseInfo.class);
    }

    @SuppressWarnings("unchecked")
    public static VaultReleaseInfo fromJsonMap(byte[] data) throws IOException {
        Map<String, Object> map = Json.jsonmapper().readValue(data, Map.class);
        VaultReleaseInfo info = new VaultReleaseInfo();
        info.chainId = map.get("chainId") == null ? null : map.get("chainId").toString();
        info.anchorBlockHash = map.get("anchorBlockHash") == null ? null : map.get("anchorBlockHash").toString();
        info.vaultRef = map.get("vaultRef") == null ? null : map.get("vaultRef").toString();
        info.recipient = map.get("recipient") == null ? null : map.get("recipient").toString();
        info.amount = map.get("amount") instanceof Number ? ((Number) map.get("amount")).longValue() : 0L;
        info.tokenIdHex = map.get("tokenIdHex") == null ? null : map.get("tokenIdHex").toString();
        return info;
    }

    public static String canonicalVaultRef(Sha256Hash blockHash, long index) {
        if (blockHash == null) {
            return null;
        }
        return blockHash.toString() + ":" + index;
    }

    public boolean matches(Sha256Hash blockHash, long index) {
        return vaultRef != null && vaultRef.equals(canonicalVaultRef(blockHash, index));
    }
}
