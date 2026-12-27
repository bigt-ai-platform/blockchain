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
import net.bigtai.core.BlockType;
import net.bigtai.core.KeyValue;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.RewardInfo;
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
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.CanonicalConfirmation;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.SettlementReferences;
import net.bigtai.server.service.base.handler.SolidityContext;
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
     * stablecoin policy block type. L0 and L1-order include that type, so
     * stablecoin issuance and policy are available there; chains without it
     * reject the creation itself.
     */
    public static boolean stablecoinCreationAllowed(NetworkParameters params, Token token) {
        if (!isStablecoinToken(token)) {
            return true;
        }
        return params != null
                && params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_STABLECOIN_POLICY);
    }

    public static Token latestToken(BlockStoreInterface store, String tokenid) throws BlockStoreException {
        return latestTokenOnAncestry(store, tokenid, null);
    }

    /**
     * Latest confirmed token row on the branch ending at {@code branchAnchor}.
     * Confirmation is derived from the branch ancestry (or the branch-effects
     * overlay), never from the row's node-local {@code Token.confirmed} flag.
     */
    public static Token latestTokenOnAncestry(BlockStoreInterface store, String tokenid,
            Sha256Hash branchAnchor) throws BlockStoreException {
        List<Token> tokens = store.getTokenID(tokenid);
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        Token latestConfirmed = null;
        for (Token token : tokens) {
            if (token == null || token.getBlockHash() == null
                    || branchConfirmationChainlength(store, token.getBlockHash(), branchAnchor) < 0) {
                continue;
            }
            if (latestConfirmed == null
                    || token.getTokenindex() > latestConfirmed.getTokenindex()
                    || (token.getTokenindex() == latestConfirmed.getTokenindex()
                        && compareBlockHash(token, latestConfirmed) < 0)) {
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
        return firstIssuanceTokenOnAncestry(store, tokenid, null);
    }

    public static Token firstIssuanceTokenOnAncestry(BlockStoreInterface store, String tokenid,
            Sha256Hash branchAnchor) throws BlockStoreException {
        List<Token> tokens = store.getTokenID(tokenid);
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        Token first = null;
        for (Token token : tokens) {
            if (token == null || token.getBlockHash() == null
                    || branchConfirmationChainlength(store, token.getBlockHash(), branchAnchor) < 0) {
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
        return isStablecoinTokenIdOnAncestry(store, tokenid, null);
    }

    public static boolean isStablecoinTokenIdOnAncestry(BlockStoreInterface store, String tokenid,
            Sha256Hash branchAnchor) throws BlockStoreException {
        return isStablecoinToken(firstIssuanceTokenOnAncestry(store, tokenid, branchAnchor));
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
        ActivePolicy confirmed = confirmedPolicyOnAncestry(store, tokenid, version, null);
        return confirmed == null ? null : confirmed.blockHash;
    }

    /**
     * Branch-scoped confirmed policy for an exact version. The chainlength is
     * the confirming beacon position on {@code branchAnchor}'s ancestry.
     */
    public static ActivePolicy confirmedPolicyOnAncestry(BlockStoreInterface store, String tokenid,
            long version, Sha256Hash branchAnchor) throws BlockStoreException {
        List<UserData> rows = store.getUserDataListWithBlocktypePubKeyList(
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal(), List.of(tokenid));
        ActivePolicy best = null;
        for (UserData row : rows) {
            if (row.getData() == null || row.getBlockhash() == null) {
                continue;
            }
            StablecoinPolicy policy;
            try {
                policy = new StablecoinPolicy().parse(row.getData());
            } catch (Exception e) {
                continue;
            }
            if (policy.getPolicyversion() != version) {
                continue;
            }
            long chainlength = branchConfirmationChainlength(store, row.getBlockhash(), branchAnchor);
            if (chainlength < 0) {
                continue;
            }
            if (best == null || row.getBlockhash().compareTo(best.blockHash) < 0) {
                best = new ActivePolicy(policy, row.getBlockhash(), chainlength);
            }
        }
        return best;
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
        return activePolicyOnAncestry(store, tokenid, null, maxChainlength, excludeBlockHash);
    }

    public static ActivePolicy activePolicyOnAncestry(BlockStoreInterface store, String tokenid,
            Sha256Hash branchAnchor, long maxChainlength, Sha256Hash excludeBlockHash)
            throws BlockStoreException {
        List<UserData> rows = store.getUserDataListWithBlocktypePubKeyList(
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal(), List.of(tokenid));
        ActivePolicy best = null;
        for (UserData row : rows) {
            if (row.getData() == null || row.getBlockhash() == null
                    || row.getBlockhash().equals(excludeBlockHash)) {
                continue;
            }
            long chainlength = branchConfirmationChainlength(store, row.getBlockhash(), branchAnchor);
            if (chainlength < 0 || chainlength > maxChainlength) {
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
                best = new ActivePolicy(policy, row.getBlockhash(), chainlength);
            }
        }
        return best;
    }

    public static boolean isConfirmed(BlockStoreInterface store, Sha256Hash blockhash) throws BlockStoreException {
        return branchConfirmationChainlength(store, blockhash, null) >= 0;
    }

    /**
     * The confirming reward-chainlength of {@code blockHash} on the branch
     * ending at {@code branchAnchor}, or {@code -1}. An anchor is required for
     * branch-specific verdicts; when null, a branch-scoped store supplies its
     * own anchor and a plain store uses the canonical confirmation fact. Read
     * failures throw the retryable {@link TransientCheckException}.
     */
    static long branchConfirmationChainlength(BlockStoreInterface store, Sha256Hash blockHash,
            Sha256Hash branchAnchor) throws BlockStoreException {
        if (store == null || blockHash == null) {
            return -1L;
        }
        Sha256Hash anchor = branchAnchor != null ? branchAnchor
                : ReferenceVerdicts.branchAnchorOf(store);
        if (anchor != null) {
            long onAncestry;
            try {
                onAncestry = SettlementReferences.confirmationChainlengthOnAncestry(
                        blockHash, anchor, -1L, store);
            } catch (TransientCheckException e) {
                throw e;
            } catch (VerificationException.MissingDependencyException e) {
                throw new TransientCheckException(
                        "stablecoin confirmation ancestry is unavailable for " + blockHash, e);
            } catch (BlockStoreException e) {
                throw new TransientCheckException(
                        "stablecoin confirmation ancestry is unreadable for " + blockHash, e);
            }
            if (onAncestry >= 0) {
                return onAncestry;
            }
            long effect = ReferenceVerdicts.effectConfirmationChainlength(store, blockHash);
            return effect >= 0 ? effect : -1L;
        }
        long effect = ReferenceVerdicts.effectConfirmationChainlength(store, blockHash);
        if (effect >= 0) {
            return effect;
        }
        return CanonicalConfirmation.confirmedChainlength(blockHash, store);
    }

    /**
     * Resolve the branch anchor for a handler context. Confirmation fallbacks
     * pass the confirming beacon in {@code branchAnchor}; use its reward parent
     * because the beacon's own summary is written after confirmation. Shared
     * reference-verdict contexts already pass the reward parent.
     */
    public static Sha256Hash branchAnchorFor(SolidityContext ctx, BlockStoreInterface store)
            throws BlockStoreException {
        if (ctx == null) {
            return null;
        }
        Sha256Hash anchor = ctx.branchAnchor();
        if (anchor != null && ctx.confirmingBeacon() != null
                && ctx.confirmingBeacon().equals(anchor)) {
            return rewardParentOf(anchor, store);
        }
        if (anchor != null) {
            return anchor;
        }
        return branchAnchorForBlock(ctx.block(), store);
    }

    /** Nearest stored beacon/genesis ancestor on the candidate's DAG ancestry. */
    public static Sha256Hash branchAnchorForBlock(Block block, BlockStoreInterface store)
            throws BlockStoreException {
        if (block == null || store == null) {
            return null;
        }
        if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            Sha256Hash prev = rewardParentOf(block.getHash(), store);
            if (prev != null) {
                return prev;
            }
        }
        java.util.ArrayDeque<Sha256Hash> queue = new java.util.ArrayDeque<>();
        java.util.Set<Sha256Hash> seen = new java.util.HashSet<>();
        if (block.getPrevBlockHash() != null) {
            queue.addLast(block.getPrevBlockHash());
        }
        if (block.getPrevBranchBlockHash() != null) {
            queue.addLast(block.getPrevBranchBlockHash());
        }
        int budget = 2 * NetworkParameters.CHAINLENGTH_CUTOFF;
        while (!queue.isEmpty() && budget-- > 0) {
            Sha256Hash hash = queue.removeFirst();
            if (hash == null || !seen.add(hash)) {
                continue;
            }
            Block parent = store.get(hash);
            if (parent == null) {
                continue;
            }
            if (parent.getBlockType() == BlockType.BLOCKTYPE_BEACON
                    || parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return parent.getHash();
            }
            if (parent.getPrevBlockHash() != null) {
                queue.addLast(parent.getPrevBlockHash());
            }
            if (parent.getPrevBranchBlockHash() != null) {
                queue.addLast(parent.getPrevBranchBlockHash());
            }
        }
        return null;
    }

    /**
     * Branch anchor for a conflict-point read. A branch-scoped store carries
     * its own anchor; otherwise the current confirmed chain head is the branch
     * a new candidate competes on. Falls back to the candidate's stored
     * beacon/genesis ancestor for fixtures without a reward head.
     */
    public static Sha256Hash branchAnchorForConflict(Block candidate, BlockStoreInterface store)
            throws BlockStoreException {
        Sha256Hash branchScoped = ReferenceVerdicts.branchAnchorOf(store);
        if (branchScoped != null) {
            return branchScoped;
        }
        if (store != null) {
            try {
                net.bigtai.core.TXReward head = store.getMaxConfirmedReward();
                if (head != null && head.getBlockHash() != null) {
                    return head.getBlockHash();
                }
            } catch (TransientCheckException e) {
                throw e;
            } catch (UnsupportedOperationException ignored) {
                // fixture store without a reward head
            } catch (Exception e) {
                throw new TransientCheckException(
                        "confirmed chain head is unreadable for conflict resolution", e);
            }
        }
        return branchAnchorForBlock(candidate, store);
    }

    private static Sha256Hash rewardParentOf(Sha256Hash beaconHash, BlockStoreInterface store) {
        if (beaconHash == null || store == null) {
            return null;
        }
        Block beacon;
        try {
            beacon = store.get(beaconHash);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "stablecoin branch anchor beacon is unreadable at " + beaconHash, e);
        }
        if (beacon != null) {
            if (beacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return beaconHash;
            }
            try {
                RewardInfo ri = new RewardInfo()
                        .parseChecked(beacon.getTransactions().get(0).getData());
                if (ri != null && ri.getPrevRewardHash() != null) {
                    return ri.getPrevRewardHash();
                }
            } catch (Exception e) {
                throw new TransientCheckException(
                        "stablecoin branch anchor reward header is unreadable at " + beaconHash, e);
            }
        }
        try {
            Sha256Hash prev = store.getRewardPrevBlockHash(beaconHash);
            if (prev != null) {
                return prev;
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "stablecoin branch anchor reward link is unreadable at " + beaconHash, e);
        }
        throw new TransientCheckException(
                "stablecoin branch anchor beacon is unavailable at " + beaconHash);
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
        return orderOpenEligible(orderBlock, offerTokenid, targetTokenid, beneficiaryPubkey, params, store,
                maxChainlength, hardened, null);
    }

    public static boolean orderOpenEligible(Block orderBlock, String offerTokenid, String targetTokenid,
            byte[] beneficiaryPubkey, NetworkParameters params, BlockStoreInterface store, long maxChainlength,
            boolean hardened, Sha256Hash branchAnchor) throws BlockStoreException {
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
            if (!StablecoinTransferHandler.isTransactionEligibleAt(tx, store, params, maxChainlength,
                    branchAnchor)) {
                return false;
            }
        }
        return orderPayoutEligible(offerTokenid, targetTokenid, beneficiaryPubkey, params, store, maxChainlength,
                hardened, branchAnchor);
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
        return orderPayoutEligible(offerTokenid, targetTokenid, beneficiaryPubkey, params, store, maxChainlength,
                hardened, null);
    }

    public static boolean orderPayoutEligible(String offerTokenid, String targetTokenid, byte[] beneficiaryPubkey,
            NetworkParameters params, BlockStoreInterface store, long maxChainlength, boolean hardened,
            Sha256Hash branchAnchor) throws BlockStoreException {
        StablecoinPolicy offerPolicy = policyAt(store, offerTokenid, maxChainlength, branchAnchor);
        StablecoinPolicy targetPolicy = policyAt(store, targetTokenid, maxChainlength, branchAnchor);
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
        return orderCancelEligible(cancelBlock, params, store, maxChainlength, null);
    }

    public static boolean orderCancelEligible(Block cancelBlock, NetworkParameters params, BlockStoreInterface store,
            long maxChainlength, Sha256Hash branchAnchor) throws BlockStoreException {
        if (cancelBlock == null || cancelBlock.getTransactions() == null) {
            return false;
        }
        for (Transaction tx : cancelBlock.getTransactions()) {
            if (!StablecoinTransferHandler.isTransactionEligibleAt(tx, store, params, maxChainlength,
                    branchAnchor)) {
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

    private static StablecoinPolicy policyAt(BlockStoreInterface store, String tokenid, long maxChainlength,
            Sha256Hash branchAnchor) throws BlockStoreException {
        if (tokenid == null || NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenid)) {
            return null;
        }
        ActivePolicy active = activePolicyOnAncestry(store, tokenid, branchAnchor, maxChainlength, null);
        return active == null ? null : active.policy;
    }

    public static byte[] addressHash(String address) {
        return StablecoinPolicy.addressHash(address);
    }
}
