package net.bigtangle.l1.order.security;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.MultiSignAddress;
import net.bigtangle.core.MultiSignBy;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.SecurityActionInfo;
import net.bigtangle.core.SecurityClaimInfo;
import net.bigtangle.core.SecurityProfile;
import net.bigtangle.core.StablecoinPolicy;
import net.bigtangle.core.Token;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UserData;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.pq.PQScriptUtils;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.response.MultiSignByRequest;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.utils.Json;

/**
 * Shared lookup/validation helpers for the typed security action/claim blocks.
 *
 * <p>v1 stores the typed payloads as {@code UserData} rows (the stablecoin
 * policy does the same), so no new SQL table is required for this slice. The
 * action row is keyed by {@code actionId}; the claim row by {@code nullifier}.
 * A later slice can project these into dedicated indexed tables without
 * changing the wire payload.</p>
 */
public final class SecurityActionSupport {

    public static final String ACTION_DATA_CLASS = SecurityActionInfo.DATA_CLASS_NAME;
    public static final String CLAIM_DATA_CLASS = SecurityClaimInfo.DATA_CLASS_NAME;

    private SecurityActionSupport() {
    }

    public static Transaction onlyTransaction(Block block) {
        if (block == null || block.getTransactions() == null || block.getTransactions().size() != 1) {
            return null;
        }
        return block.getTransactions().get(0);
    }

    public static SecurityActionInfo parseAction(Block block) {
        Transaction tx = onlyTransaction(block);
        if (tx == null || tx.getData() == null || !ACTION_DATA_CLASS.equals(tx.getDataClassName())) {
            return null;
        }
        try {
            return new SecurityActionInfo().parse(tx.getData());
        } catch (Exception e) {
            return null;
        }
    }

    public static SecurityClaimInfo parseClaim(Block block) {
        Transaction tx = onlyTransaction(block);
        if (tx == null || tx.getData() == null || !CLAIM_DATA_CLASS.equals(tx.getDataClassName())) {
            return null;
        }
        try {
            return new SecurityClaimInfo().parse(tx.getData());
        } catch (Exception e) {
            return null;
        }
    }

    public static Token latestToken(BlockStoreInterface store, String tokenid) throws BlockStoreException {
        if (store == null || tokenid == null || tokenid.isEmpty()) {
            return null;
        }
        List<Token> tokens = store.getTokenID(tokenid);
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        Token latestAny = null;
        Token latestConfirmed = null;
        for (Token token : tokens) {
            if (latestAny == null || token.getTokenindex() > latestAny.getTokenindex()) {
                latestAny = token;
            }
            if (token.isConfirmed()
                    && (latestConfirmed == null || token.getTokenindex() > latestConfirmed.getTokenindex())) {
                latestConfirmed = token;
            }
        }
        return latestConfirmed != null ? latestConfirmed : latestAny;
    }

    public static boolean isHex32(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        try {
            return Utils.HEX.decode(value).length == 32;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static String addressHash(String address) {
        byte[] hash = StablecoinPolicy.addressHash(address);
        return hash == null ? null : Utils.HEX.encode(hash);
    }

    /**
     * Verify the issuer/trustee M-of-N signatures in the transaction data
     * signature. The signed hash is the security action payload plus chain id,
     * so the fee payer can add fee inputs/outputs after signing.
     */
    public static boolean verifyActionAuthority(Block block, Token token, BlockStoreInterface store, String chainId)
            throws BlockStoreException {
        Transaction tx = onlyTransaction(block);
        if (tx == null || tx.getDataSignature() == null || token == null) {
            return false;
        }
        List<MultiSignAddress> addresses = store.getMultiSignAddressListByTokenidAndBlockHashHex(
                token.getTokenid(), token.getBlockHash());
        if (addresses == null || addresses.isEmpty() || token.getSignnumber() <= 0) {
            return false;
        }
        Set<String> allowed = new HashSet<>();
        for (MultiSignAddress address : addresses) {
            if (address != null && address.getPubKeyHex() != null) {
                allowed.add(address.getPubKeyHex().toLowerCase());
            }
        }
        MultiSignByRequest request;
        try {
            request = Json.jsonmapper().readValue(new String(tx.getDataSignature(), StandardCharsets.UTF_8),
                    MultiSignByRequest.class);
        } catch (Exception e) {
            return false;
        }
        if (request == null || request.getMultiSignBies() == null) {
            return false;
        }
        SecurityActionInfo action = parseAction(block);
        if (action == null) {
            return false;
        }
        Sha256Hash signedHash = SecurityActionInfo.signingHash(chainId, action);
        Set<String> used = new HashSet<>();
        int valid = 0;
        for (MultiSignBy signature : request.getMultiSignBies()) {
            if (signature == null || signature.getPublickey() == null || signature.getSignature() == null) {
                continue;
            }
            String pubKey = signature.getPublickey().toLowerCase();
            if (!allowed.contains(pubKey) || !used.add(pubKey)) {
                continue;
            }
            try {
                boolean ok = PQScriptUtils.verifyPQ(Utils.HEX.decode(signature.getPublickey()),
                        Utils.HEX.decode(signature.getSignature()), signedHash);
                if (ok) {
                    valid++;
                }
            } catch (Exception e) {
                // invalid encoding is not a valid signature
            }
        }
        return valid >= token.getSignnumber();
    }

    /** Confirmed action row by action id, or null. */
    public static StoredAction confirmedAction(BlockStoreInterface store, String actionId)
            throws BlockStoreException {
        if (store == null || actionId == null) {
            return null;
        }
        List<UserData> rows = store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal());
        for (UserData row : rows) {
            if (row.getBlockhash() == null || !ACTION_DATA_CLASS.equals(row.getDataclassname())
                    || !store.isBlockConfirmed(row.getBlockhash())) {
                continue;
            }
            try {
                SecurityActionInfo info = new SecurityActionInfo().parse(row.getData());
                if (actionId.equals(info.computeActionId())) {
                    return new StoredAction(info, row.getBlockhash());
                }
            } catch (Exception e) {
                // ignore malformed row
            }
        }
        return null;
    }

    /** Latest confirmed action for a token, or null. */
    public static StoredAction latestConfirmedAction(BlockStoreInterface store, String tokenId)
            throws BlockStoreException {
        if (store == null || tokenId == null) {
            return null;
        }
        List<UserData> rows = store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal());
        StoredAction latest = null;
        for (UserData row : rows) {
            if (row.getBlockhash() == null || !ACTION_DATA_CLASS.equals(row.getDataclassname())
                    || !store.isBlockConfirmed(row.getBlockhash())) {
                continue;
            }
            try {
                SecurityActionInfo info = new SecurityActionInfo().parse(row.getData());
                if (!tokenId.equals(info.getTokenId())) {
                    continue;
                }
                if (latest == null || info.getSequence() > latest.info.getSequence()
                        || (info.getSequence() == latest.info.getSequence()
                                && row.getBlockhash().toString().compareTo(latest.blockHash.toString()) < 0)) {
                    latest = new StoredAction(info, row.getBlockhash());
                }
            } catch (Exception e) {
                // ignore malformed row
            }
        }
        return latest;
    }

    /** True when the claim nullifier has a confirmed claim row. */
    public static boolean isNullifierUsed(BlockStoreInterface store, String nullifier)
            throws BlockStoreException {
        if (store == null || nullifier == null || nullifier.isEmpty()) {
            return false;
        }
        List<UserData> rows = store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_CLAIM.ordinal());
        for (UserData row : rows) {
            if (row.getBlockhash() == null || !CLAIM_DATA_CLASS.equals(row.getDataclassname())
                    || !store.isBlockConfirmed(row.getBlockhash())) {
                continue;
            }
            try {
                SecurityClaimInfo claim = new SecurityClaimInfo().parse(row.getData());
                if (nullifier.equals(claim.computeNullifier())) {
                    return true;
                }
            } catch (Exception e) {
                // ignore malformed row
            }
        }
        return false;
    }

    public static boolean sameAssetClass(SecurityActionInfo action, Token token) {
        if (action == null || token == null) {
            return false;
        }
        String assetClass = SecurityProfile.assetClass(token);
        return assetClass != null && assetClass.equals(action.getAssetClass());
    }

    public static boolean isKnownAuthority(String tokenId, String pubKeyHex) {
        if (tokenId == null || pubKeyHex == null) {
            return false;
        }
        try {
            PQKey.fromPublicOnly(Utils.HEX.decode(pubKeyHex));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static final class StoredAction {
        public final SecurityActionInfo info;
        public final Sha256Hash blockHash;

        public StoredAction(SecurityActionInfo info, Sha256Hash blockHash) {
            this.info = info;
            this.blockHash = blockHash;
        }
    }
}
