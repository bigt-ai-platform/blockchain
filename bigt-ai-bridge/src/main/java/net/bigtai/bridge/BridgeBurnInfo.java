package net.bigtai.bridge;

import java.io.IOException;
import net.bigtai.core.Address;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.utils.Json;

/**
 * C1/H3 (2026-12-23 connect review): a layer-1 burn transaction. It spends
 * wrapped tokens and declares exactly how much of which token is destroyed,
 * and for which L0 vault / recipient the peg-out is being requested.
 *
 * <p>The burn itself is consensus-validated on L1: {@code L1CrosstangleHandler}
 * requires the input minus output difference for the declared token to equal
 * {@link #getAmount()} and all other tokens to conserve value exactly. An
 * anchor signer can therefore only embed a burn that actually happened on the
 * confirmed L1 branch, instead of inventing an {@code AnchorBurn} from an
 * arbitrary unsigned value message.</p>
 */
public class BridgeBurnInfo {

    public static final String DATA_CLASS = "BridgeBurnInfo";

    static {
        // Register the server-core fee seam as soon as the bridge payload class
        // is loaded (covers direct handler/unit use as well as Spring startup).
        net.bigtai.server.service.BridgeBurnFeePolicyRegistry.register(
                new net.bigtai.bridge.BridgeBurnFeePolicyImpl());
    }

    private static final java.util.regex.Pattern CANONICAL_HASH =
            java.util.regex.Pattern.compile("[0-9a-f]{64}");
    /**
     * Token ids are variable-length byte strings: the native BIG token is the
     * 1-byte id {@code bc} (2 hex chars) while issued tokens are 32 bytes.
     * Requiring a 64-char id rejected every burn of the wrapped native token.
     */
    private static final java.util.regex.Pattern CANONICAL_TOKEN_ID =
            java.util.regex.Pattern.compile("([0-9a-f]{2}){1,32}");

    /** Canonical lowercase-hex token id check shared by burn/anchor validation. */
    public static boolean isCanonicalTokenId(String tokenIdHex) {
        return tokenIdHex != null && CANONICAL_TOKEN_ID.matcher(tokenIdHex).matches();
    }

    /** Normalize a token id for conflict/replay keys so case cannot fork them. */
    public static String normalizeTokenId(String tokenIdHex) {
        return tokenIdHex == null ? null
                : tokenIdHex.toLowerCase(java.util.Locale.ROOT);
    }

    private String chainId;
    /** Canonical L0 vault output reference {@code <64-lowercase-hex>:0}. */
    private String vaultRef;
    /** L0 recipient address (base58 for this network). */
    private String recipient;
    private long amount;
    /** Wrapped token id being destroyed (canonical 64-lowercase-hex). */
    private String tokenIdHex;

    public BridgeBurnInfo() {
    }

    public BridgeBurnInfo(String chainId, String vaultRef, String recipient, long amount, String tokenIdHex) {
        this.chainId = chainId;
        this.vaultRef = vaultRef;
        this.recipient = recipient;
        this.amount = amount;
        this.tokenIdHex = tokenIdHex;
    }

    public String getChainId() {
        return chainId;
    }

    public void setChainId(String chainId) {
        this.chainId = chainId;
    }

    public String getVaultRef() {
        return vaultRef;
    }

    public void setVaultRef(String vaultRef) {
        this.vaultRef = vaultRef;
    }

    public String getRecipient() {
        return recipient;
    }

    public void setRecipient(String recipient) {
        this.recipient = recipient;
    }

    public long getAmount() {
        return amount;
    }

    public void setAmount(long amount) {
        this.amount = amount;
    }

    public String getTokenIdHex() {
        return tokenIdHex;
    }

    public void setTokenIdHex(String tokenIdHex) {
        this.tokenIdHex = tokenIdHex;
    }

    public byte[] toBytes() throws IOException {
        return Json.jsonmapper().writeValueAsBytes(this);
    }

    public static BridgeBurnInfo fromBytes(byte[] data) throws IOException {
        if (data == null || data.length == 0) {
            throw new IOException("empty BridgeBurnInfo payload");
        }
        try {
            BridgeBurnInfo info = Json.jsonmapper().readValue(data, BridgeBurnInfo.class);
            if (info == null) {
                throw new IOException("null BridgeBurnInfo payload");
            }
            return info;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Cannot parse BridgeBurnInfo", e);
        }
    }

    /**
     * Deterministic L1 consensus validation. Rejects malformed chain id,
     * vaultRef, recipient, token id or non-positive amount.
     */
    public void validate(NetworkParameters params) throws BlockInvalidException {
        if (chainId == null || chainId.isEmpty() || params == null
                || !chainId.equals(params.getChainId())) {
            throw new BlockInvalidException(
                    "BridgeBurnInfo chainId must equal this chain (" + (params == null ? null : params.getChainId()) + ")");
        }
        if (!isCanonicalVaultRef(vaultRef)) {
            throw new BlockInvalidException(
                    "BridgeBurnInfo vaultRef must be the canonical lower-hex <peg-in-block-hash>:0");
        }
        if (amount <= 0) {
            throw new BlockInvalidException("BridgeBurnInfo burn amount must be positive");
        }
        if (!isCanonicalTokenId(tokenIdHex)) {
            throw new BlockInvalidException(
                    "BridgeBurnInfo tokenIdHex must be a canonical lowercase-hex token id (2..64 chars)");
        }
        if (recipient == null || recipient.isEmpty()) {
            throw new BlockInvalidException("BridgeBurnInfo recipient is missing");
        }
        try {
            Address.fromBase58(params, recipient);
        } catch (Exception e) {
            throw new BlockInvalidException("BridgeBurnInfo recipient is not a valid address", e);
        }
    }

    public LayerAnchor.AnchorBurn toAnchorBurn() {
        return new LayerAnchor.AnchorBurn(vaultRef, recipient, amount, tokenIdHex);
    }

    public static boolean isCanonicalVaultRef(String vaultRef) {
        if (vaultRef == null || vaultRef.length() != 66 || vaultRef.charAt(64) != ':'
                || vaultRef.charAt(65) != '0') {
            return false;
        }
        String hash = vaultRef.substring(0, 64);
        return CANONICAL_HASH.matcher(hash).matches();
    }
}
