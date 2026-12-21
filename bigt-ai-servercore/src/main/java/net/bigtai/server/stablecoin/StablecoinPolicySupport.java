package net.bigtai.server.stablecoin;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import java.math.BigInteger;
import java.util.ArrayList;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.KeyValue;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.StablecoinPolicyMode;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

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
        Token latestConfirmed = null;
        for (Token token : tokens) {
            if (token != null && token.isConfirmed()
                    && (latestConfirmed == null || token.getTokenindex() > latestConfirmed.getTokenindex())) {
                latestConfirmed = token;
            }
        }
        return latestConfirmed;
    }

    /**
     * The confirmed first issuance (lowest token index) for a token id. The
     * stablecoin classification is frozen on this row: a later reissue that
     * drops {@code asset.class} must not silently disable policy enforcement,
     * and an unconfirmed row must not enable it early.
     */
    public static Token firstIssuanceToken(BlockStoreInterface store, String tokenid) throws BlockStoreException {
        List<Token> tokens = store.getTokenID(tokenid);
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        Token first = null;
        for (Token token : tokens) {
            if (token == null || !token.isConfirmed()) {
                continue;
            }
            if (first == null
                    || token.getTokenindex() < first.getTokenindex()
                    || (token.getTokenindex() == first.getTokenindex()
                        && compareBlockHash(token, first) < 0)) {
                first = token;
            }
        }
        return first;
    }

    private static int compareBlockHash(Token a, Token b) {
        String ah = a.getBlockHash() == null ? "" : a.getBlockHash().toString();
        String bh = b.getBlockHash() == null ? "" : b.getBlockHash().toString();
        return ah.compareTo(bh);
    }

    /**
     * Chain-derived stablecoin classification: true only when the confirmed
     * first issuance carries {@code asset.class=stablecoin}. Later reissues
     * inherit the classification; unconfirmed rows do not activate it.
     */
    public static boolean isStablecoinTokenId(BlockStoreInterface store, String tokenid) throws BlockStoreException {
        return isStablecoinToken(firstIssuanceToken(store, tokenid));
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
     * Number of chainlength blocks a confirmed policy waits before it binds.
     * The delay lives in {@link NetworkParameters} so every validator on the
     * chain derives the same in-force height from its chain parameters, not
     * from a JVM property or local setting.
     */
    public static int policyDelay(NetworkParameters params) {
        return params == null ? POLICY_DELAY_BLOCKS : Math.max(1, params.getStablecoinPolicyDelay());
    }

    /** Default delay for callers without chain parameters (tests/L0). */
    public static final int POLICY_DELAY_BLOCKS = 1;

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
        for (net.bigtai.core.MultiSignBy signature : request.getMultiSignBies()) {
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

    /**
     * Policy verdict for one payout destination that may have more than one
     * literal string encoding. A PQ key exposes both the address derived from
     * its output script and the hex serialization of {@code PQAddress}
     * ({@code toBase58()} returns hex for that type), while a policy hashes
     * literal strings, so a list can contain either form.
     *
     * <p>Before the hardening gate the first eligible encoding won, which let a
     * denylist rejection on one form be overridden by the other even though the
     * payout still went to the rejected script. Hardened, a denial on any
     * encoding of the same key is final under a denylist; an allowlist is
     * satisfied by any listed encoding. No derivable encoding is ineligible.</p>
     */
    public static boolean payoutEligible(StablecoinPolicy policy, java.util.List<String> addressForms,
            boolean hardened) {
        if (policy == null || addressForms == null || addressForms.isEmpty()) {
            return false;
        }
        java.util.List<byte[]> hashes = new java.util.ArrayList<>(addressForms.size());
        for (String address : addressForms) {
            byte[] hash = addressHash(address);
            if (hash != null) {
                hashes.add(hash);
            }
        }
        if (hashes.isEmpty()) {
            return false;
        }
        boolean anyEligible = false;
        for (byte[] hash : hashes) {
            if (policy.isEligible(hash)) {
                anyEligible = true;
            } else if (hardened && policy.getModeEnum() == StablecoinPolicyMode.DENYLIST) {
                return false;
            }
        }
        return anyEligible;
    }

    /** The two literal encodings a PQ key exposes to a policy list. */
    public static List<String> addressForms(byte[] pubkey, NetworkParameters params) {
        List<String> forms = new ArrayList<>(2);
        if (pubkey == null) {
            return forms;
        }
        try {
            Address address = ScriptBuilder.createOutputScript(PQKey.fromPublicOnly(pubkey)).getToAddress(params);
            if (address != null) {
                forms.add(address.toBase58());
            }
        } catch (Exception e) {
            // not a pay-to-address script; the PQ encoding is still checked
        }
        try {
            forms.add(PQKey.fromPublicOnly(pubkey).toAddress(params).toBase58());
        } catch (Exception e) {
            // no PQ encoding either
        }
        return forms;
    }

    /**
     * The one eligibility decision for an ORDER_OPEN block, used by both the
     * confirmation pre-check and the matcher. They must agree: the matcher used
     * to evaluate only the beneficiary, while confirmation evaluates the actual
     * transaction (funding input owners + outputs), so an order funded by one
     * address for a different beneficiary could be vetoed at confirmation yet
     * still enter matching.
     *
     * <p>No policy on either side means eligible without reading the block. With
     * a policy: the whole transaction must satisfy the transfer rules and the
     * beneficiary must be eligible (deny-final once hardened).</p>
     */
    public static boolean orderOpenEligible(Block orderBlock, String offerTokenid, String targetTokenid,
            byte[] beneficiaryPubkey, NetworkParameters params, BlockStoreInterface store, long maxChainlength,
            boolean hardened) throws BlockStoreException {
        if (orderBlock == null || orderBlock.getTransactions().isEmpty()) {
            return false;
        }
        // v1 payloads omit the offer token; derive it from what the block burns
        // so confirmation and matching resolve the same token.
        if (offerTokenid == null || offerTokenid.isEmpty()) {
            offerTokenid = burnedTokenid(orderBlock, store);
        }
        // EVERY transaction in the block, not just transaction zero: order
        // funding is counted across the block, and a policy-controlled input or
        // output outside the declared pair (or in a sibling transaction) must
        // still be checked.
        for (Transaction tx : orderBlock.getTransactions()) {
            if (!StablecoinTransferHandler.isTransactionEligibleAt(tx, store, params, maxChainlength)) {
                return false;
            }
        }
        return orderPayoutEligible(offerTokenid, targetTokenid, beneficiaryPubkey, params, store, maxChainlength,
                hardened);
    }

    /**
     * The payout-side decision for an order whose funding is already committed:
     * pause on both declared tokens (independent of list membership) and the
     * beneficiary's eligibility. It reads policy state only — never the order
     * block or its funding inputs — so a node that pruned spent history reaches
     * the same verdict as one that kept it.
     */
    public static boolean orderPayoutEligible(String offerTokenid, String targetTokenid, byte[] beneficiaryPubkey,
            NetworkParameters params, BlockStoreInterface store, long maxChainlength, boolean hardened)
            throws BlockStoreException {
        StablecoinPolicy offerPolicy = policyAt(store, offerTokenid, maxChainlength);
        StablecoinPolicy targetPolicy = policyAt(store, targetTokenid, maxChainlength);
        // Pause is independent of address membership: an order buying a paused
        // token need not carry that token in its funding transaction.
        if (offerPolicy != null && offerPolicy.isPaused()) {
            return false;
        }
        if (targetPolicy != null && targetPolicy.isPaused()) {
            return false;
        }
        if (beneficiaryPubkey != null) {
            List<String> forms = addressForms(beneficiaryPubkey, params);
            if (offerPolicy != null && !payoutEligible(offerPolicy, forms, hardened)) {
                return false;
            }
            if (targetPolicy != null && !payoutEligible(targetPolicy, forms, hardened)) {
                return false;
            }
        }
        return true;
    }

    /**
     * The confirmation and matching decision for an order-cancel block: every
     * transaction in it is checked for a policy-controlled input or output.
     * Both paths must use this predicate so a vetoed cancellation can never
     * refund an order from the matcher while confirmation rejects the block.
     */
    public static boolean orderCancelEligible(Block cancelBlock, NetworkParameters params, BlockStoreInterface store,
            long maxChainlength) throws BlockStoreException {
        if (cancelBlock == null || cancelBlock.getTransactions() == null) {
            return false;
        }
        for (Transaction tx : cancelBlock.getTransactions()) {
            if (!StablecoinTransferHandler.isTransactionEligibleAt(tx, store, params, maxChainlength)) {
                return false;
            }
        }
        return true;
    }

    /** The token this order-open block burns (the v1 escrow token). */
    private static String burnedTokenid(Block block, BlockStoreInterface store) throws BlockStoreException {
        for (Transaction tx : block.getTransactions()) {
            if (tx.isCoinBase()) {
                continue;
            }
            for (TransactionInput in : tx.getInputs()) {
                if (in.getOutpoint() == null) {
                    continue;
                }
                UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                        in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
                if (prevOut != null && prevOut.getValue() != null) {
                    return Utils.HEX.encode(prevOut.getValue().getTokenid());
                }
            }
        }
        return null;
    }

    private static StablecoinPolicy policyAt(BlockStoreInterface store, String tokenid, long maxChainlength)
            throws BlockStoreException {
        if (tokenid == null || NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenid)) {
            return null;
        }
        ActivePolicy active = activePolicy(store, tokenid, maxChainlength);
        return active == null ? null : active.policy;
    }

    public static byte[] addressHash(String address) {
        return StablecoinPolicy.addressHash(address);
    }
}
