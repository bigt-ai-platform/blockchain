package net.bigtangle.server.stablecoin;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockEvaluation;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.KeyValue;
import net.bigtangle.core.MultiSignAddress;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StablecoinPolicy;
import net.bigtangle.core.Token;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UserData;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.pq.PQScriptUtils;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.response.MultiSignByRequest;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.utils.Json;

/**
 * Shared helpers for the Track B stablecoin policy. The policy is stored as a
 * {@code UserData} row with the policy block type; no new SQL table is needed
 * for this first implementation.
 */
public final class StablecoinPolicySupport {

    public static final String DATA_CLASS_NAME = StablecoinPolicy.DATA_CLASS_NAME;
    public static final String ASSET_CLASS_KEY = "asset.class";
    public static final String ASSET_CLASS_STABLECOIN = "stablecoin";

    private StablecoinPolicySupport() {
    }

    public static boolean isStablecoinToken(Token token) {
        if (token == null || token.getTokenKeyValues() == null
                || token.getTokenKeyValues().getKeyvalues() == null) {
            return false;
        }
        for (KeyValue kv : token.getTokenKeyValues().getKeyvalues()) {
            if (kv != null && ASSET_CLASS_KEY.equals(kv.getKey())
                    && ASSET_CLASS_STABLECOIN.equals(kv.getValue())) {
                return true;
            }
        }
        return false;
    }

    /**
     * A stablecoin token may only be created on a chain that accepts the
     * stablecoin policy block type. Production L0 and every L1 except
     * L1-order exclude that type, so they reject the creation itself.
     */
    public static boolean stablecoinCreationAllowed(NetworkParameters params, Token token) {
        if (!isStablecoinToken(token)) {
            return true;
        }
        return params != null
                && params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_STABLECOIN_POLICY);
    }

    public static Token latestToken(BlockStoreInterface store, String tokenid) throws BlockStoreException {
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

    public static StablecoinPolicy parsePolicy(Block block) {
        Transaction tx = onlyTransaction(block);
        if (tx == null || !DATA_CLASS_NAME.equals(tx.getDataClassName()) || tx.getData() == null) {
            return null;
        }
        return new StablecoinPolicy().parseChecked(tx.getData());
    }

    public static Transaction onlyTransaction(Block block) {
        if (block == null || block.getTransactions() == null || block.getTransactions().size() != 1) {
            return null;
        }
        return block.getTransactions().get(0);
    }

    /**
     * Latest policy for the token. When {@code confirmedOnly} is true, blocks
     * above the confirmed checkpoint are ignored; this is the state used for
     * transfer enforcement.
     */
    public static StablecoinPolicy latestPolicy(BlockStoreInterface store, String tokenid, boolean confirmedOnly)
            throws BlockStoreException {
        List<UserData> rows = store.getUserDataListWithBlocktypePubKeyList(
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal(), List.of(tokenid));
        StablecoinPolicy latest = null;
        Sha256Hash latestHash = null;
        for (UserData row : rows) {
            if (row.getData() == null) {
                continue;
            }
            if (confirmedOnly && !isConfirmed(store, row.getBlockhash())) {
                continue;
            }
            StablecoinPolicy policy;
            try {
                policy = new StablecoinPolicy().parse(row.getData());
            } catch (Exception e) {
                continue;
            }
            // Deterministic tie-break: if two blocks carry the same version
            // (competing branches), every node must pick the same one. Use the
            // lowest block hash. Full conflict-point rejection of duplicate
            // versions is still tracked in plan/stablecoin-policy.md.
            if (latest == null
                    || policy.getPolicyversion() > latest.getPolicyversion()
                    || (policy.getPolicyversion() == latest.getPolicyversion()
                        && latestHash != null && row.getBlockhash() != null
                        && row.getBlockhash().compareTo(latestHash) < 0)) {
                latest = policy;
                latestHash = row.getBlockhash();
            }
        }
        return latest;
    }

    /**
     * Confirmed block hash for a given (tokenid, version), or {@code null}.
     * Used by the POLICYISSUANCE conflict point and by the confirmation-time
     * continuity check.
     */
    public static Sha256Hash confirmedPolicyBlockHash(BlockStoreInterface store, String tokenid, long version)
            throws BlockStoreException {
        List<UserData> rows = store.getUserDataListWithBlocktypePubKeyList(
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal(), List.of(tokenid));
        for (UserData row : rows) {
            if (row.getData() == null || row.getBlockhash() == null || !isConfirmed(store, row.getBlockhash())) {
                continue;
            }
            try {
                if (new StablecoinPolicy().parse(row.getData()).getPolicyversion() == version) {
                    return row.getBlockhash();
                }
            } catch (Exception e) {
                // ignore malformed row
            }
        }
        return null;
    }

    /**
     * Number of blocks a confirmed policy waits before it binds transfers.
     * Default 1 so a policy and a transfer confirmed in the same beacon do not
     * race on insertion order. Production should set this at least to the
     * finality depth; the system property keeps testnets configurable.
     */
    public static int policyDelay() {
        return Math.max(0, Integer.getInteger("bigtangle.stablecoin.policyDelay", 1));
    }

    /** A policy together with the confirmation position that makes it binding. */
    public static final class ActivePolicy {
        public final StablecoinPolicy policy;
        public final Sha256Hash blockHash;
        public final long chainlength;

        ActivePolicy(StablecoinPolicy policy, Sha256Hash blockHash, long chainlength) {
            this.policy = policy;
            this.blockHash = blockHash;
            this.chainlength = chainlength;
        }
    }

    /**
     * Highest-version policy confirmed at or before {@code maxChainlength}.
     * Reads only confirmed rows plus the chainlength recorded at confirmation,
     * so every node that has confirmed the same beacon agrees on the result.
     * Equal versions are tie-broken by block hash (conflict points will reject
     * duplicates outright).
     */
    public static ActivePolicy activePolicy(BlockStoreInterface store, String tokenid, long maxChainlength)
            throws BlockStoreException {
        return activePolicy(store, tokenid, maxChainlength, null);
    }

    /**
     * @param excludeBlockHash a policy block to ignore. The confirmation-time
     *            check passes the block being confirmed so a re-confirmation
     *            after a reorg does not treat its own stored row as a
     *            predecessor.
     */
    public static ActivePolicy activePolicy(BlockStoreInterface store, String tokenid, long maxChainlength,
            Sha256Hash excludeBlockHash) throws BlockStoreException {
        List<UserData> rows = store.getUserDataListWithBlocktypePubKeyList(
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal(), List.of(tokenid));
        ActivePolicy best = null;
        for (UserData row : rows) {
            if (row.getData() == null || row.getBlockhash() == null
                    || row.getBlockhash().equals(excludeBlockHash)) {
                continue;
            }
            BlockEvaluation eval = store.getBlockEvaluationsByhashs(row.getBlockhash());
            if (eval == null || !eval.isConfirmed() || eval.getChainlength() < 0
                    || eval.getChainlength() > maxChainlength) {
                continue;
            }
            StablecoinPolicy policy;
            try {
                policy = new StablecoinPolicy().parse(row.getData());
            } catch (Exception e) {
                continue;
            }
            if (best == null
                    || policy.getPolicyversion() > best.policy.getPolicyversion()
                    || (policy.getPolicyversion() == best.policy.getPolicyversion()
                        && row.getBlockhash().compareTo(best.blockHash) < 0)) {
                best = new ActivePolicy(policy, row.getBlockhash(), eval.getChainlength());
            }
        }
        return best;
    }

    public static boolean isConfirmed(BlockStoreInterface store, Sha256Hash blockhash) throws BlockStoreException {
        if (blockhash == null) {
            return false;
        }
        BlockWrap wrap = store.getBlockWrap(blockhash);
        return wrap != null && wrap.getBlockEvaluation() != null && wrap.getBlockEvaluation().isConfirmed();
    }

    /**
     * Verifies that the transaction data signature is a valid M-of-N signature
     * from the token's current permissioned address set.
     */
    public static boolean verifyAuthority(Block block, Token token, BlockStoreInterface store, String chainId)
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
            request = Json.jsonmapper().readValue(
                    new String(tx.getDataSignature(), StandardCharsets.UTF_8), MultiSignByRequest.class);
        } catch (Exception e) {
            return false;
        }
        if (request == null || request.getMultiSignBies() == null) {
            return false;
        }
        Set<String> used = new HashSet<>();
        int valid = 0;
        // Sign the chain-scoped policy payload, not the transaction hash: the
        // fee inputs/outputs are added after the issuer signs.
        StablecoinPolicy policy = parsePolicy(block);
        if (policy == null) {
            return false;
        }
        Sha256Hash signedHash = StablecoinPolicy.signingHash(chainId, policy);
        for (net.bigtangle.core.MultiSignBy signature : request.getMultiSignBies()) {
            if (signature == null || signature.getPublickey() == null || signature.getSignature() == null) {
                continue;
            }
            String pubKey = signature.getPublickey().toLowerCase();
            if (!allowed.contains(pubKey) || !used.add(pubKey)) {
                continue;
            }
            try {
                boolean ok = PQScriptUtils.verifyPQ(
                        Utils.HEX.decode(signature.getPublickey()),
                        Utils.HEX.decode(signature.getSignature()),
                        signedHash);
                if (ok) {
                    valid++;
                }
            } catch (Exception e) {
                // Invalid encoding is not a valid signature.
            }
        }
        return valid >= token.getSignnumber();
    }

    public static byte[] addressHash(String address) {
        return StablecoinPolicy.addressHash(address);
    }
}
