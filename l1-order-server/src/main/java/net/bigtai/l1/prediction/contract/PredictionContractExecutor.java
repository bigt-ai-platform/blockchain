package net.bigtai.l1.prediction.contract;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.ContractEventCancelInfo;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.MemoInfo;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.utils.Base58;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.handler.ContractConnectSupport;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.l1.contract.executor.ContractExecutor;
import net.bigtai.store.BlockStoreInterface;

/**
 * Deterministic prediction-market engine (CTF-style complete-set split/merge
 * over N winner-take-all outcome tokens, M-of-N committee or staked optimistic
 * oracle with bonded disputes). Registered under the contract classname
 * {@link #CLASSNAME}; invoked from the beacon confirmation path.
 *
 * <p>State is the prev-checkpoint ({@code ContractExecutionResult.extraData})
 * plus the ordered events of this beacon window — recomputed on every node,
 * never derived from mutable token metadata. Amounts are always read from the
 * events' actual UTXO burns (inputs minus outputs per token), so the action
 * JSON cannot lie about value. The conservation invariant of the design doc is
 * asserted after every batch.
 */
public class PredictionContractExecutor implements ContractExecutor {

    public static final String CLASSNAME = "net.bigtai.server.service.PredictionContract";

    private static final Logger log = LoggerFactory.getLogger(PredictionContractExecutor.class);

    private static final String ACTION_CREATE = "create";
    private static final String ACTION_SPLIT = "split";
    private static final String ACTION_MERGE = "merge";
    private static final String ACTION_RESOLVE = "resolve";
    private static final String ACTION_DISPUTE = "dispute";
    private static final String ACTION_VOTE = "vote";
    private static final String ACTION_REDEEM = "redeem";
    /**
     * Internal action for a funded event that a cancellation removed from the
     * execution set. It never changes market state; it only returns the net
     * burns that confirmation still spends.
     */
    private static final String ACTION_CANCEL_REFUND = "cancel-refund";

    private static final String OUTCOME_INVALID = PredictionState.OUTCOME_INVALID;
    private static final String OUTCOME_YES = "yes";
    private static final String OUTCOME_NO = "no";

    /**
     * True when a legacy Base58 address can supply its own P2PKH payout
     * script. P2SH is rejected: {@link Address#fromBase58} discards the encoded
     * version and would otherwise emit a P2PKH script for a script hash.
     */
    public static boolean isBase58Address(NetworkParameters networkParameters, String address) {
        return base58P2PKHAddress(networkParameters, address) != null;
    }

    /** The P2PKH address encoded by {@code encoded}, or null for P2SH/invalid. */
    public static Address base58P2PKHAddress(NetworkParameters networkParameters, String encoded) {
        if (networkParameters == null || encoded == null || encoded.isEmpty()) {
            return null;
        }
        try {
            byte[] versionAndData = Base58.decodeChecked(encoded);
            if (versionAndData.length < 1
                    || (versionAndData[0] & 0xff) != networkParameters.getAddressHeader()) {
                return null;
            }
            return Address.fromBase58(networkParameters, encoded);
        } catch (RuntimeException notBase58) {
            return null;
        }
    }

    /** Contract ids are KBs of PQ-key hex — never log one whole. */
    private static String shortId(String id) {
        return id.length() > 24 ? id.substring(0, 24) + ".." : id;
    }

    @Override
    public ContractExecutionResult executeContract(ContractConnectSupport support, NetworkParameters networkParameters,
            Block beaconBlock, BlockStoreInterface store, String contractid, Contractresult prevResult,
            Set<Sha256Hash> referencedBlocks) throws BlockStoreException {
        return executeContract(support, networkParameters, beaconBlock, store, contractid, prevResult,
                referencedBlocks, null);
    }

    @Override
    public ContractExecutionResult executeContract(ContractConnectSupport support, NetworkParameters networkParameters,
            Block beaconBlock, BlockStoreInterface store, String contractid, Contractresult prevResult,
            Set<Sha256Hash> referencedBlocks, ReferenceVerdicts.Result referenceVerdict) throws BlockStoreException {
        Token contract = requireContractToken(store, contractid);
        PredictionConfig cfg = PredictionConfig.fromToken(contractid, contract);
        long execChainlength = prevResult.getChainlength() + 1;
        // The rules key on the confirming BEACON's chainlength, not on the
        // contract's execution count: a market created late has
        // prevResult.chainlength 0, so its first execution is "1" while the
        // chain is already far past the first settlement window. Using the
        // execution count let new/infrequent markets select different rules
        // from prevalidation.
        long beaconChainlength = beaconChainlength(beaconBlock, store);
        // D3/F7: prediction hardening binds from block 0 on ORDER. The mode
        // flag below is now only a DEFERRAL signal: a negative (unknown)
        // beacon chainlength means "no chain to judge yet", never "legacy
        // rules". No activation height is consulted anywhere in this engine.
        if (beaconChainlength < 0) {
            throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                    "prediction settlement beacon chainlength is unavailable");
        }
        final boolean hardening = true;
        validateVaultTokens(store, cfg, beaconChainlength, hardening, networkParameters);
        PredictionState state = loadPrevState(prevResult);
        if (hardening) {
            // A checkpoint written below activation may hold the same resolver
            // under two spellings. Reconcile once at the boundary before any
            // liveness tally or new event, so historical aliases cannot count
            // one identity twice.
            state.reconcileIdentityAliases(cfg);
        }
        long now = beaconBlock.getTimeSeconds();

        List<Event> events = collect(support, store, referencedBlocks, cfg, networkParameters, hardening,
                referenceVerdict);
        TreeMap<String, TreeMap<String, BigInteger>> payouts = new TreeMap<>();
        applyLiveness(state, cfg, now, payouts, hardening);

        Map<String, byte[]> payoutScripts = new TreeMap<>();
        // Durable destinations: an obligation created in an earlier beacon (a
        // staked proposer's bond refund, say) must still be payable now, when
        // that beneficiary's event is no longer referenced.
        for (Map.Entry<String, String> e : state.payoutScripts.entrySet()) {
            byte[] script = decodeScript(e.getValue());
            if (script != null) {
                payoutScripts.put(e.getKey(), script);
            }
        }
        for (Event e : events) {
            if (e.beneficiary == null || e.payoutScript == null) {
                continue;
            }
            if (hardening) {
                if (!e.authenticated) {
                    continue;
                }
                state.payoutScripts.putIfAbsent(e.beneficiary, Utils.HEX.encode(e.payoutScript));
            }
            payoutScripts.putIfAbsent(e.beneficiary, e.payoutScript);
        }

        Set<String> committeeDestinations = new HashSet<>();
        if (hardening) {
            for (String member : cfg.committee) {
                committeeDestinations.add(cfg.payoutDestination(member));
            }
        }
        // Resolve a committee destination only when a payout is actually being
        // considered. Pre-recovering every member at execution start scanned
        // history (and could defer the whole settlement) even for an ordinary
        // split or redemption that owes the committee nothing.
        Predicate<String> payable = hardening
                ? beneficiary -> {
                    if (payoutScripts.containsKey(beneficiary)
                            || isBase58Address(networkParameters, beneficiary)) {
                        return true;
                    }
                    if (!committeeDestinations.contains(beneficiary)) {
                        return false;
                    }
                    try {
                        byte[] recovered =
                                recoverPayoutScript(store, prevResult, beneficiary, networkParameters);
                        if (recovered == null) {
                            return false;
                        }
                        payoutScripts.put(beneficiary, recovered);
                        state.payoutScripts.putIfAbsent(beneficiary, Utils.HEX.encode(recovered));
                        return true;
                    } catch (net.bigtai.exception.BlockStoreException e) {
                        throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                                "prediction payout destination unavailable: " + e.getMessage());
                    }
                }
                : beneficiary -> true;
        Set<Sha256Hash> eventRefs = new HashSet<>();
        for (Event e : events) {
            if (hardening && !e.authenticated) {
                // The beneficiary did not sign the event transaction: it must
                // not move value or count a vote under a key it cannot prove it
                // holds. Rejecting the EVENT ITSELF happens in its pre-confirm
                // check (PredictionContractEventHandler) before any spend is
                // recorded; this guard keeps the engine consistent if a block
                // from below the activation height is replayed. It applies to
                // `create` too: a cancelled create needs a verified refund
                // destination.
                log.warn("prediction contract {}: ignoring unauthenticated event {} for beneficiary {}",
                        shortId(contractid), e.blockHash, e.beneficiary == null ? "<none>" : "present");
                continue;
            }
            if (hardening && e.beneficiary != null && prevResult != null
                    && prevResult.getContracttokenid() != null) {
                // A newly referenced authenticated event can invalidate an
                // earlier "no destination" completion marker for this key.
                clearPayoutScan(store, payoutScanKey(networkParameters, prevResult.getBlockHash(),
                        prevResult.getContracttokenid(), e.beneficiary));
            }
            boolean settled = false;
            try {
                applyEvent(state, cfg, e, payouts, now, hardening, payable);
                settled = true;
            } catch (net.bigtai.exception.VerificationException.MissingDependencyException ex) {
                // A payout destination or signing input is unavailable right
                // now. Do NOT skip the event (an archival node can still apply
                // it); defer the whole settlement for retry.
                throw ex;
            } catch (Exception ex) {
                // A throwing event is not settled and its input must stay with
                // the sender; do not add it to the result's referenced set
                // under the hardened rules. Legacy replay keeps the original
                // referenced membership.
                log.warn("prediction contract {}: skipping event {}: {}", shortId(contractid), e.blockHash, ex.toString());
            }
            if (settled || !hardening) {
                eventRefs.add(e.blockHash);
            }
        }
        state.checkConservation(cfg);
        if (log.isInfoEnabled()) {
            // Contract ids are KBs of PQ-key hex: one summary line per execution,
            // never the raw id or the per-event burns maps.
            StringBuilder applied = new StringBuilder();
            for (Event e : events) {
                if (applied.length() > 0) applied.append(' ');
                applied.append(e.action).append(':').append(e.blockHash.toString(), 0, 8);
                if (!e.burns.isEmpty()) applied.append("(burns=").append(e.burns.size()).append(')');
            }
            BigInteger burned = BigInteger.ZERO;
            for (Event e : events) burned = burned.add(e.burnCollateral);
            // Payout keys are beneficiary/token PQ ids, also KBs: totals only.
            Map<String, BigInteger> payoutTotals = new TreeMap<>();
            int beneficiaries = 0;
            for (Map.Entry<String, TreeMap<String, BigInteger>> payout : payouts.entrySet()) {
                beneficiaries++;
                for (Map.Entry<String, BigInteger> token : payout.getValue().entrySet()) {
                    payoutTotals.merge(shortId(token.getKey()), token.getValue(), BigInteger::add);
                }
            }
            log.info(
                    "prediction contract {}: events={} initialized={} status={} beneficiaries={} payouts={} collateralBurned={}",
                    shortId(contractid), applied, state.initialized, state.status, beneficiaries, payoutTotals, burned);
        }

        Transaction tx = createPayoutTransaction(networkParameters, beaconBlock, payouts, payoutScripts, hardening,
                store, prevResult, contractid, state);
        log.info("prediction contract {}: payoutTx outputs={} hash={}", shortId(contractid), tx.getOutputs().size(),
                tx.getHash().toString().substring(0, 12));
        Set<Sha256Hash> cancelRefs = new HashSet<>();
        Set<Sha256Hash> allRefs = new HashSet<>(referencedBlocks);
        cancelRefs.addAll(allRefs);
        cancelRefs.removeAll(eventRefs);
        // Confirmation spends every block in the result's referenced set. An
        // event the engine refused (unauthenticated, unparseable, or a create
        // without a refund destination) must therefore be left out: its input
        // stays with the sender instead of being spent with no payout.
        Set<Sha256Hash> settlementRefs = new HashSet<>(eventRefs);
        if (hardening) {
            for (Sha256Hash h : referencedBlocks) {
                Block b = support.getBlock(h, store);
                if (b != null && b.getBlockType() == BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL) {
                    settlementRefs.add(h);
                }
            }
        } else {
            // Historical result: every referenced block was confirmed.
            settlementRefs.addAll(cancelRefs);
        }

        ContractExecutionResult result = new ContractExecutionResult(contractid, tx.getHash(), tx,
                prevResult.getBlockHash(), cancelRefs, eventRefs, now, null, settlementRefs,
                execChainlength);
        result.setExtraData(state.toBytes());
        return result;
    }

    /**
     * The confirming beacon's chainlength. This is the height the hardening
     * rules key on for validation, authentication and policy lookup — never the
     * contract's own execution count (see executeContract).
     *
     * <p>It is the beacon's {@code RewardInfo.getChainlength()}, raised to the
     * stored reward chainlength when the beacon is re-adopted. That is exactly
     * the chainlength {@code ServiceVerifyReward} hands to confirmation, so the
     * event pre-confirm (which only sees the confirming chainlength) and the
     * engine select the same rules.</p>
     */
    public static long beaconChainlength(Block beaconBlock, BlockStoreInterface store)
            throws BlockStoreException {
        if (beaconBlock == null || beaconBlock.getTransactions().isEmpty()) {
            return -1;
        }
        long reward;
        try {
            reward = new RewardInfo().parseChecked(beaconBlock.getTransactions().get(0).getData()).getChainlength();
        } catch (RuntimeException e) {
            return -1;
        }
        long stored = store == null ? 0L : store.getRewardChainLength(beaconBlock.getHash());
        return Math.max(reward, stored);
    }

    private PredictionState loadPrevState(Contractresult prevResult) {
        byte[] blob = prevResult == null ? null : prevResult.getContractExecutionResult();
        if (blob == null || blob.length == 0) {
            return PredictionState.fresh();
        }
        try {
            ContractExecutionResult prev = new ContractExecutionResult().parseChecked(blob);
            return PredictionState.fromBytes(prev.getExtraData());
        } catch (Exception ex) {
            throw new IllegalStateException("prediction contract: unreadable prev checkpoint", ex);
        }
    }

    /**
     * Hard invariant of §2.5/§4.2: every outcome token must be fixed-supply
     * ({@code tokenstop=true}, minted to exactly S), otherwise the issuer could
     * mint extra winning shares and drain the vault; and the collateral must be
     * whitelisted — native BIG or another {@code tokenstop} token — so a
     * re-issuable "collateral" cannot be inflated. Violations abort execution
     * (the beacon rejects the contract result).
     */
    /** Hardened markets require one distinct token id per outcome. */
    static void requireDistinctOutcomes(PredictionConfig cfg) {
        if (new java.util.HashSet<>(cfg.outcomeTokenids).size() != cfg.outcomeTokenids.size()) {
            throw new IllegalStateException(
                    "prediction contract " + cfg.contractid + ": outcome token ids must be distinct");
        }
    }

    /** Hardened markets require one distinct resolver identity per committee seat. */
    public static void requireDistinctCommittee(PredictionConfig cfg) {
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String member : cfg.committee) {
            if (member == null || !seen.add(member.toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalStateException(
                        "prediction contract " + cfg.contractid + ": committee identities must be distinct");
            }
        }
    }

    static void validateVaultTokens(BlockStoreInterface store, PredictionConfig cfg, long chainlength,
            boolean hardening, NetworkParameters networkParameters) throws BlockStoreException {
        if (hardening) {
            requireDistinctOutcomes(cfg);
        }        for (String outcome : cfg.outcomeTokenids) {
            Token t = firstToken(store, outcome);
            if (t == null) {
                throw new IllegalStateException(
                        "prediction contract " + cfg.contractid + ": unknown outcome token " + outcome);
            }
            if (!t.isTokenstop()) {
                throw new IllegalStateException("prediction contract " + cfg.contractid + ": outcome token " + outcome
                        + " is re-issuable (tokenstop=false)");
            }
            if (t.getAmount().compareTo(cfg.supply) != 0) {
                throw new IllegalStateException("prediction contract " + cfg.contractid + ": outcome token " + outcome
                        + " supply " + t.getAmount() + " != S " + cfg.supply);
            }
        }
        if (!isCollateralAllowed(store, cfg.collateralTokenid)) {
            throw new IllegalStateException("prediction contract " + cfg.contractid + ": collateral token "
                    + cfg.collateralTokenid + " is not whitelisted (native BIG or tokenstop)");
        }
        if (!hardening) {
            return;
        }
        // Settlement pays collateral AND outcome tokens as virtual outputs that
        // never pass the stablecoin transfer handler. A policy-controlled token
        // on either side would settle around a pause or a denylist, so such a
        // market is unsupported (rejected before any settlement is applied).
        enforceNotPolicyControlled(store, cfg.contractid, "collateral", cfg.collateralTokenid, chainlength,
                networkParameters);
        for (String outcome : cfg.outcomeTokenids) {
            enforceNotPolicyControlled(store, cfg.contractid, "outcome", outcome, chainlength, networkParameters);
        }
    }

    /**
     * Pre-execution market validation, so a beacon settlement can reject an
     * unsupported market before the executor computes anything (and before any
     * sibling contract is applied).
     */
    public static void validateMarket(BlockStoreInterface store, NetworkParameters networkParameters, String contractid,
            long chainlength) throws BlockStoreException {
        Token contract = requireContractToken(store, contractid);
        PredictionConfig cfg = PredictionConfig.fromToken(contractid, contract);
        // D3/F7: no activation height on ORDER. A negative chainlength still
        // takes the deferral path (no policy check without a chain height).
        validateVaultTokens(store, cfg, chainlength, chainlength >= 0, networkParameters);
    }

    private static void enforceNotPolicyControlled(BlockStoreInterface store, String contractid, String role,
            String tokenid, long chainlength, NetworkParameters networkParameters) throws BlockStoreException {
        if (NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenid)) {
            return;
        }
        boolean policyControlled = StablecoinPolicySupport.isStablecoinTokenId(store, tokenid);
        if (!policyControlled) {
            policyControlled = StablecoinPolicySupport.activePolicy(store, tokenid,
                    chainlength - StablecoinPolicySupport.policyDelay(networkParameters)) != null;
        }
        if (policyControlled) {
            throw new IllegalStateException("prediction contract " + contractid + ": stablecoin " + role + " token "
                    + tokenid + " is not supported (virtual settlement payouts cannot enforce the stablecoin policy)");
        }
    }

    void enforceCollateralPolicy(BlockStoreInterface store, PredictionConfig cfg, long chainlength,
            NetworkParameters networkParameters) throws BlockStoreException {
        enforceNotPolicyControlled(store, cfg.contractid, "collateral", cfg.collateralTokenid, chainlength,
                networkParameters);
    }

    private static boolean isCollateralAllowed(BlockStoreInterface store, String collateralTokenid)
            throws BlockStoreException {
        if (NetworkParameters.BIGT_AI_TOKENID_STRING.equals(collateralTokenid)) {
            return true;
        }
        Token t = firstToken(store, collateralTokenid);
        return t != null && t.isTokenstop();
    }

    private static Token firstToken(BlockStoreInterface store, String tokenid) throws BlockStoreException {
        return net.bigtai.l1.order.token.CanonicalToken.of(store, tokenid);
    }

    /** The canonical market token row; an unknown market cannot be settled. */
    private static Token requireContractToken(BlockStoreInterface store, String contractid)
            throws BlockStoreException {
        Token contract = net.bigtai.l1.order.token.CanonicalToken.of(store, contractid);
        if (contract == null) {
            throw new IllegalStateException("prediction contract token " + contractid + " is unknown");
        }
        return contract;
    }

    List<Event> collect(ContractConnectSupport support, BlockStoreInterface store,
            Set<Sha256Hash> referencedBlocks, PredictionConfig cfg, NetworkParameters networkParameters,
            boolean hardening) throws BlockStoreException {
        return collect(support, store, referencedBlocks, cfg, networkParameters, hardening, null);
    }

    List<Event> collect(ContractConnectSupport support, BlockStoreInterface store,
            Set<Sha256Hash> referencedBlocks, PredictionConfig cfg, NetworkParameters networkParameters,
            boolean hardening, ReferenceVerdicts.Result referenceVerdict) throws BlockStoreException {
        List<Event> events = new ArrayList<>();
        java.util.Map<Sha256Hash, List<Block>> localCancels = new java.util.HashMap<>();
        for (Sha256Hash h : referencedBlocks) {
            Block b = support.getBlock(h, store);
            if (b == null || b.getBlockType() != BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL) {
                continue;
            }
            try {
                ContractEventCancelInfo info = new ContractEventCancelInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                if (info.getBlockHash() != null) {
                    localCancels.computeIfAbsent(info.getBlockHash(), k -> new ArrayList<>()).add(b);
                }
            } catch (RuntimeException malformed) {
                // checkFull owns malformed cancellation payloads.
            }
        }
        for (Sha256Hash h : referencedBlocks) {
            Block b = support.getBlock(h, store);
            if (b == null || b.getBlockType() != BlockType.BLOCKTYPE_CONTRACT_EVENT) {
                continue;
            }
            ContractEventInfo info;
            JSONObject action;
            try {
                info = new ContractEventInfo().parseChecked(b.getTransactions().get(0).getData());
                String json = info.getOfferSystem();
                action = json == null || json.isEmpty() ? new JSONObject() : new JSONObject(json);
            } catch (Exception ex) {
                continue;
            }
            String owner = info.getBeneficiaryAddress();
            boolean isCancelled = false;
            for (Block cancelBlock : localCancels.getOrDefault(h, List.of())) {
                if (!hardening || isCancellationAuthorized(cancelBlock, b, owner, networkParameters)) {
                    isCancelled = true;
                    break;
                }
            }
            if (!isCancelled && hardening && store instanceof ContractBlockStore contractStore) {
                // A cancellation may have settled in an earlier beacon while
                // this event was deferred for pending funding. Only a cancel
                // confirmed at/after activation and carrying the committed
                // owner authorization may acquire effect: an upgraded store
                // (which has no rows for pre-fix cancellations) and a replayed
                // store must reach the same decision.
                for (Sha256Hash cancelBlockHash : contractStore.getContractEventCancelBlockHashes(h)) {
                    if (branchVetoed(cancelBlockHash, referenceVerdict)) {
                        // Rejected by the confirming beacon's branch verdict,
                        // never by this node's local solid parking flag.
                        continue;
                    }
                    var evaluation = store.getBlockEvaluationsByhashs(cancelBlockHash);
                    if (evaluation == null || !evaluation.isConfirmed()
                            || evaluation.getChainlength() < 0) {
                        continue;
                    }
                    Block cancelBlock = support.getBlock(cancelBlockHash, store);
                    if (cancelBlock == null) {
                        // The cancellation is confirmed and active, but its body
                        // is unavailable. It might be authorized (suppress and
                        // refund) or not (execute); we cannot decide yet, so
                        // retry the beacon instead of executing the target.
                        throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                                "prediction settlement missing confirmed cancellation block " + cancelBlockHash);
                    }
                    if (isCancellationAuthorized(cancelBlock, b, owner, networkParameters)) {
                        isCancelled = true;
                        break;
                    }
                }
            }
            if (isCancelled && !hardening) {
                // Legacy result: a cancelled event is simply dropped.
                continue;
            }
            Event e = new Event();
            e.blockHash = h;
            e.beneficiary = info.getBeneficiaryAddress();
            e.action = isCancelled ? ACTION_CANCEL_REFUND : action.optString("action", "");
            e.outcome = action.optString("outcome", "");
            e.blockTimeSec = b.getTimeSeconds();
            e.declaredOfferTokenid = info.getOfferTokenid();
            e.declaredCollateral = info.getOfferValue();
            try {
                fillBurns(e, b, store, cfg, hardening);
            } catch (UnderfundedCollateralException underfunded) {
                // checkPreConfirm rejects this before its inputs are spent; if one
                // still reaches settlement, drop only this event. Throwing here
                // aborted the whole beacon and stranded every honest event in it.
                log.warn("prediction event {} skipped: {}", h, underfunded.getMessage());
                continue;
            }
            if (hardening) {
                authenticate(e, b, store, networkParameters);
            }
            events.add(e);
        }
        events.sort(Comparator
                // The create initializes the contract state that every other
                // action reads, and sibling event blocks carry only a
                // second-resolution time, so a create and a later action can tie
                // (or a create can even arrive later) and the hash tie-break
                // would order them wrongly. Ordering creates first is
                // content-derived, so every node computes the same order.
                .comparing((Event e) -> ACTION_CREATE.equals(e.action) ? 0 : 1)
                .thenComparingLong((Event e) -> e.blockTimeSec)
                .thenComparing(e -> e.blockHash.toString()));
        return events;
    }

    private static boolean branchVetoed(Sha256Hash hash, ReferenceVerdicts.Result referenceVerdict) {
        if (hash == null || referenceVerdict == null) {
            return false;
        }
        return referenceVerdict.isVetoed(hash) || referenceVerdict.branchVetoed().contains(hash);
    }

    /**
     * Net amount of each token destroyed by the block (inputs minus outputs),
     * mirroring the burn counting used by the EVM deposit path. Fills the
     * event's collateral burn and per-outcome burn map. In legacy mode it also
     * attributes the first spent output as the payout target, preserving the
     * pre-hardening result.
     */
    void fillBurns(Event e, Block b, BlockStoreInterface store, PredictionConfig cfg, boolean hardening)
            throws BlockStoreException {
        BigInteger collateral = BigInteger.ZERO;
        Map<String, BigInteger> burns = new TreeMap<>();
        for (Transaction tx : b.getTransactions()) {
            for (TransactionInput in : tx.getInputs()) {
                if (tx.isCoinBase()) continue;
                var prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                        in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
                if (prevOut == null) {
                    throw new IllegalStateException("event spends non-existent output " + in.getOutpoint());
                }
                if (!hardening && e.payoutScript == null && prevOut.getScript() != null) {
                    e.payoutScript = prevOut.getScript().getProgram();
                }
                BigInteger v = prevOut.getValue().getValue();
                String tok = Utils.HEX.encode(prevOut.getValue().getTokenid());
                if (cfg.collateralTokenid.equals(tok)) collateral = collateral.add(v);
                else if (cfg.isOutcome(tok)) burns.merge(tok, v, BigInteger::add);
            }
            for (TransactionOutput out : tx.getOutputs()) {
                BigInteger v = out.getValue().getValue();
                String tok = Utils.HEX.encode(out.getValue().getTokenid());
                if (cfg.collateralTokenid.equals(tok)) collateral = collateral.subtract(v);
                else if (cfg.isOutcome(tok)) burns.merge(tok, v.negate(), BigInteger::add);
            }
        }
        e.burnCollateral = collateral;
        // Wallet.payContract adds FEE_DEFAULT to a BIG burn but records only
        // the declared offer as the contract value. Reconcile the three facts
        // (verified BIG burn, declared offer token/value, collateral token):
        //  - BIG collateral: only the declared BIG offer is collateral; any
        //    excess BIG burn is the native fee (never credited or refunded);
        //    an event that declares a non-BIG offer has no BIG collateral at
        //    all, so its BIG net burn is entirely fee.
        //  - non-BIG collateral: there is no native BIG fee to separate, so the
        //    actual burned collateral is the collateral, even if the declared
        //    offer is smaller (truncating it would burn value).
        if (hardening) {
            boolean bigCollateral = NetworkParameters.BIGT_AI_TOKENID_STRING.equals(cfg.collateralTokenid);
            if (bigCollateral) {
                BigInteger declared = declaredBigCollateral(e.declaredOfferTokenid, e.declaredCollateral);
                if (bigCollateralUnderfunded(declared, collateral, chainFee(store))) {
                    // The verified burn cannot fund both the declared
                    // collateral and the attached fee. Crediting the whole
                    // burn as collateral would refund/credit the fee; accept
                    // only a burn that actually separates the two amounts.
                    throw new UnderfundedCollateralException("prediction event " + e.blockHash
                            + " declares BIG collateral " + declared + " but burns only " + collateral
                            + " including the required fee " + net.bigtai.core.Coin.FEE_DEFAULT.getValue());
                }
                // Fee first, then collateral: any excess above the declaration
                // is fee revenue, never collateral.
                e.burnCollateral = collateral.min(declared);
                collateral = e.burnCollateral;
            } else {
                e.burnCollateral = collateral;
            }
        }
        burns.values().removeIf(v -> v.signum() == 0);
        e.burns = burns;
    }

    /** A BIG-collateral event whose verified burn cannot fund its declaration plus the fee. */
    public static final class UnderfundedCollateralException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        UnderfundedCollateralException(String message) {
            super(message);
        }
    }

    /** The BIG collateral an event declares; a non-BIG offer declares none. */
    static BigInteger declaredBigCollateral(String declaredOfferTokenid, BigInteger declaredValue) {
        return declaredValue != null && NetworkParameters.BIGT_AI_TOKENID_STRING.equals(declaredOfferTokenid)
                ? declaredValue.max(BigInteger.ZERO)
                : BigInteger.ZERO;
    }

    /** True when {@code netBurn} cannot cover {@code declared} BIG collateral plus the chain fee. */
    /** The chain fee; a manual/test store without params keeps the historical default. */
    private static long chainFee(BlockStoreInterface store) {
        if (store != null && store.getParams() != null) {
            net.bigtai.params.NetworkParameters p = store.getParams();
            return p.isFeeScheduleActive()
                    ? p.getFeeSchedule().getBaseFee()
                    : p.getDefaultFee();
        }
        return net.bigtai.core.Coin.FEE_DEFAULT.getValue().longValue();
    }

    static boolean bigCollateralUnderfunded(BigInteger declared, BigInteger netBurn, long fee) {
        return declared.signum() > 0
                && netBurn.compareTo(declared.add(java.math.BigInteger.valueOf(fee))) < 0;
    }

    /**
     * Pre-confirm form of the BIG collateral rule: the same predicate the
     * settlement applies, evaluated on the event block before its inputs are
     * spent. Only a BIG-collateral market declaring a BIG offer is affected.
     * A missing input output defers instead of deciding.
     */
    public static boolean isBigCollateralUnderfunded(Block block, ContractEventInfo info, PredictionConfig cfg,
            BlockStoreInterface store) throws BlockStoreException {
        if (!NetworkParameters.BIGT_AI_TOKENID_STRING.equals(cfg.collateralTokenid)) {
            return false;
        }
        BigInteger declared = declaredBigCollateral(info.getOfferTokenid(), info.getOfferValue());
        if (declared.signum() <= 0) {
            return false;
        }
        BigInteger net = BigInteger.ZERO;
        for (Transaction tx : block.getTransactions()) {
            if (!tx.isCoinBase()) {
                for (TransactionInput in : tx.getInputs()) {
                    var prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                            in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
                    if (prevOut == null) {
                        throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                                "prediction event input output unavailable " + in.getOutpoint());
                    }
                    if (prevOut.getValue().isBIG()) {
                        net = net.add(prevOut.getValue().getValue());
                    }
                }
            }
            for (TransactionOutput out : tx.getOutputs()) {
                if (out.getValue().isBIG()) {
                    net = net.subtract(out.getValue().getValue());
                }
            }
        }
        return bigCollateralUnderfunded(declared, net, chainFee(store));
    }

    /**
     * Binds an event to the key that authorized the transaction carrying its
     * payload (transaction zero).
     *
     * <p>The public key a scriptSig names is not proof by itself: the signature
     * must verify against the output being spent, and it must be in the event
     * transaction — not merely somewhere in the block. The payout destination
     * is then derived from that verified key, so a fee payer's input can never
     * become the beneficiary's payout target.</p>
     */
    void authenticate(Event e, Block b, BlockStoreInterface store, NetworkParameters networkParameters)
            throws BlockStoreException {
        e.authenticated = false;
        e.payoutScript = null;
        PQKey key = verifiedBeneficiaryKey(b, e.beneficiary, store, networkParameters);
        if (key != null) {
            e.authenticated = true;
            e.payoutScript = ScriptBuilder.createOutputScript(key).getProgram();
            // Canonical identity from the verified key: the supplied address was
            // matched case-insensitively, so proposer/challenger/voter maps must
            // use one stable spelling or the same key can become two participants.
            e.beneficiary = key.toAddressString(networkParameters);
        }
    }

    /**
     * True iff {@code cancelBlock} carries a committed authorization by the
     * target event's owner. The target hash, signer key and SignatureBundle
     * are in the cancellation transaction data, so this decision is identical
     * on every node that sees the same block. {@code dataSignature} is not
     * consulted (it is excluded from the transaction hash).
     */
    public static boolean isCancellationAuthorized(Block cancelBlock, Block targetEvent, String owner,
            NetworkParameters networkParameters) {
        if (cancelBlock == null || cancelBlock.getTransactions().isEmpty() || targetEvent == null
                || owner == null || owner.isEmpty() || networkParameters == null) {
            return false;
        }
        ContractEventCancelInfo info;
        try {
            info = new ContractEventCancelInfo().parseChecked(cancelBlock.getTransactions().get(0).getData());
        } catch (RuntimeException malformed) {
            return false;
        }
        if (info.getBlockHash() == null || !info.getBlockHash().equals(targetEvent.getHash())) {
            return false;
        }
        byte[] signerPubKey = info.getSignerPubKey();
        byte[] authorization = info.getAuthorization();
        if (signerPubKey == null || authorization == null) {
            return false;
        }
        PQKey ownerKey;
        try {
            ownerKey = PQKey.fromPublicOnly(signerPubKey);
        } catch (Exception malformedKey) {
            return false;
        }
        if (!owner.equalsIgnoreCase(ownerKey.toAddress(networkParameters).toHex())) {
            return false;
        }
        return PQScriptUtils.verifyPQ(signerPubKey, authorization,
                ContractEventCancelInfo.authorizationHash(targetEvent.getHash()));
    }

    /**
     * The payout script of {@code beneficiary} if the event transaction really
     * was authorized by that key, else {@code null}.
     *
     * <p>A public key found in a scriptSig is only a structural parse
     * ({@code Script.getPubKey()}), not proof that the key was the one
     * verified. For the supported pay-to-public-key-hash inputs this method
     * requires the spent output script to be exactly the script derived from
     * the claimed key — that binds the key to the hash the signature was
     * checked against — and then verifies the signature with
     * {@code correctlySpends}. Other script types have no authentication rule
     * here and are rejected rather than guessed at.</p>
     */
    public static byte[] verifiedPayoutScript(Block eventBlock, String beneficiary, BlockStoreInterface store,
            NetworkParameters networkParameters) throws BlockStoreException {
        return verifiedPayoutEvidence(eventBlock, beneficiary, store, networkParameters, false).script();
    }

    /**
     * The public key that provably authorized {@code eventBlock} for
     * {@code beneficiary}, or {@code null}. This is the key behind the payout
     * script; callers that need to verify a later signature by the same owner
     * (a cancellation) use the key itself, because the address is not
     * reversible.
     */
    public static PQKey verifiedBeneficiaryKey(Block eventBlock, String beneficiary, BlockStoreInterface store,
            NetworkParameters networkParameters) throws BlockStoreException {
        return verifiedPayoutEvidence(eventBlock, beneficiary, store, networkParameters, false).key();
    }

    /**
     * A verified payout destination, or an explicit "the evidence needed to
     * decide is unavailable" result. Pruning removes spent outputs routinely,
     * so a missing spent output is NOT an invalid signature: recovery must
     * defer instead of concluding that a resolver is unpayable (which would
     * burn a share an archival node pays).
     */
    private record PayoutEvidence(PQKey key, byte[] script, boolean unavailable) {
        static final PayoutEvidence NONE = new PayoutEvidence(null, null, false);
    }

    private static PayoutEvidence verifiedPayoutEvidence(Block eventBlock, String beneficiary,
            BlockStoreInterface store, NetworkParameters networkParameters, boolean deferWhenOutputUnavailable)
            throws BlockStoreException {
        if (eventBlock == null || eventBlock.getTransactions().isEmpty()
                || beneficiary == null || beneficiary.isEmpty()) {
            return PayoutEvidence.NONE;
        }
        Transaction eventTx = eventBlock.getTransactions().get(0);
        if (eventTx.isCoinBase()) {
            return PayoutEvidence.NONE;
        }
        boolean unavailable = false;
        List<TransactionInput> inputs = eventTx.getInputs();
        for (int index = 0; index < inputs.size(); index++) {
            TransactionInput in = inputs.get(index);
            if (in.getOutpoint() == null || in.getScriptSig() == null) {
                continue;
            }
            PQKey key;
            try {
                key = PQKey.fromPublicOnly(in.getScriptSig().getPubKey());
            } catch (Exception ex) {
                continue;
            }
            // The claimed key must be the beneficiary BEFORE we decide whether
            // its funding output is available: an unrelated pruned input must
            // not defer the whole event.
            if (!beneficiary.equalsIgnoreCase(key.toAddress(networkParameters).toHex())) {
                continue;
            }
            var prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                    in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
            if (prevOut == null || prevOut.getScript() == null) {
                if (deferWhenOutputUnavailable) {
                    // The output was spent by this very event and has since
                    // been pruned. We cannot prove this input, but another
                    // input by the same key may still do so.
                    unavailable = true;
                }
                continue;
            }
            byte[] derived = ScriptBuilder.createOutputScript(key).getProgram();
            if (!java.util.Arrays.equals(derived, prevOut.getScript().getProgram())) {
                // Not the supported P2PKH-to-this-key form: no rule to prove
                // this key authorized the spend.
                continue;
            }
            try {
                in.getScriptSig().correctlySpends(eventTx, index, prevOut.getScript(), Script.ALL_VERIFY_FLAGS);
            } catch (Exception ex) {
                continue;
            }
            return new PayoutEvidence(key, derived, false);
        }
        return unavailable ? new PayoutEvidence(null, null, true) : PayoutEvidence.NONE;
    }

    /**
     * Applies one event and reports whether it actually took effect. A
     * value-moving event that cannot take effect (a split competing for stock
     * the vault no longer has, a merge of an incomplete set, a late vote, ...)
     * must not consume its sender's collateral: the net burns are refunded to
     * the same authenticated beneficiary. Confirmation records the spend
     * independently of this engine, so returning the funds here is what keeps
     * "event accepted" and "state transition succeeded" equivalent.
     */
    boolean applyEvent(PredictionState state, PredictionConfig cfg, Event e,
            TreeMap<String, TreeMap<String, BigInteger>> payouts, long now) {
        return applyEvent(state, cfg, e, payouts, now, false);
    }

    /**
     * @param hardening the agreed activation boundary. Below it the historical
     *            result is preserved exactly; refunds, the cancellation
     *            refund, the tie refund and the liveness precedence only
     *            activate above it. In hardened mode a failed event without a
     *            proven destination (an unauthenticated `create`) cannot be
     *            refunded safely: leave its burn as before instead of turning
     *            a bad event into a beacon-liveness failure.
     */
    boolean applyEvent(PredictionState state, PredictionConfig cfg, Event e,
            TreeMap<String, TreeMap<String, BigInteger>> payouts, long now, boolean hardening) {
        return applyEvent(state, cfg, e, payouts, now, hardening, beneficiary -> true);
    }

    boolean applyEvent(PredictionState state, PredictionConfig cfg, Event e,
            TreeMap<String, TreeMap<String, BigInteger>> payouts, long now, boolean hardening,
            Predicate<String> payable) {
        if (hardening && ACTION_CREATE.equals(e.action)) {
            requireDistinctCommittee(cfg);
        }
        boolean applied = switch (e.action) {
        case ACTION_CREATE -> applyCreate(state, cfg, e);
        case ACTION_SPLIT -> applySplit(state, cfg, e, payouts);
        case ACTION_MERGE -> applyMerge(state, cfg, e, payouts, hardening);
        case ACTION_RESOLVE -> applyResolve(state, cfg, e, payouts, now, hardening);
        case ACTION_DISPUTE -> applyDispute(state, cfg, e, payouts, now, payable, hardening);
        case ACTION_VOTE -> applyVote(state, cfg, e, now, hardening);
        case ACTION_REDEEM -> applyRedeem(state, cfg, e, payouts, hardening);
        case ACTION_CANCEL_REFUND -> false;
        default -> false;
        };
        if (hardening && !applied && e.payoutScript != null) {
            refundUnappliedEvent(cfg, e, payouts);
        }
        return applied;
    }

    /** Return every net burn of an event that did not change state. */
    private void refundUnappliedEvent(PredictionConfig cfg, Event e,
            TreeMap<String, TreeMap<String, BigInteger>> payouts) {
        if (e == null || e.beneficiary == null || e.beneficiary.isEmpty()) {
            return;
        }
        if (e.burnCollateral != null && e.burnCollateral.signum() > 0) {
            payout(payouts, e.beneficiary, cfg.collateralTokenid, e.burnCollateral);
        }
        for (Map.Entry<String, BigInteger> burn : e.burns.entrySet()) {
            if (burn.getValue() != null && burn.getValue().signum() > 0) {
                payout(payouts, e.beneficiary, burn.getKey(), burn.getValue());
            }
        }
    }

    private boolean applyCreate(PredictionState state, PredictionConfig cfg, Event e) {
        if (state.initialized) return false;
        // create escrows S of every outcome into the vault in one block
        for (String outcome : cfg.outcomeTokenids) {
            BigInteger burned = e.burn(outcome);
            if (!burned.equals(cfg.supply)) return false;
        }
        state.initialized = true;
        state.status = PredictionState.OPEN;
        state.vaultCollateral = BigInteger.ZERO;
        state.vaultStock.clear();
        state.redeemed.clear();
        for (String outcome : cfg.outcomeTokenids) {
            state.stockUp(outcome, cfg.supply);
        }
        return true;
    }

    private boolean applySplit(PredictionState state, PredictionConfig cfg, Event e,
            TreeMap<String, TreeMap<String, BigInteger>> payouts) {
        if (!state.initialized || !PredictionState.OPEN.equals(state.status)) return false;
        BigInteger c = e.burnCollateral;
        if (c == null || c.signum() <= 0) return false;
        for (String outcome : cfg.outcomeTokenids) {
            if (state.vault(outcome).compareTo(c) < 0) return false;
        }
        for (String outcome : cfg.outcomeTokenids) {
            state.stockDown(outcome, c);
            payout(payouts, e.beneficiary, outcome, c);
        }
        state.vaultCollateral = state.vaultCollateral.add(c);
        return true;
    }

    private boolean applyMerge(PredictionState state, PredictionConfig cfg, Event e,
            TreeMap<String, TreeMap<String, BigInteger>> payouts, boolean hardening) {
        if (!state.initialized || !PredictionState.OPEN.equals(state.status)) return false;
        // Above activation a merge must burn a COMPLETE set: exactly C of every
        // outcome. Paying the minimum would silently consume the excess token
        // burn without crediting it. Below activation the historical
        // minimum-quantity result is preserved byte-for-byte for replay.
        BigInteger c = null;
        for (String outcome : cfg.outcomeTokenids) {
            BigInteger burned = e.burn(outcome);
            if (burned.signum() <= 0) return false;
            if (c == null) {
                c = burned;
            } else if (hardening && !burned.equals(c)) {
                return false;
            } else if (burned.compareTo(c) < 0) {
                c = burned;
            }
        }
        if (c == null || c.signum() <= 0) return false;
        if (state.vaultCollateral.compareTo(c) < 0) return false;
        for (String outcome : cfg.outcomeTokenids) {
            state.stockUp(outcome, c);
        }
        state.vaultCollateral = state.vaultCollateral.subtract(c);
        payout(payouts, e.beneficiary, cfg.collateralTokenid, c);
        return true;
    }

    private boolean applyResolve(PredictionState state, PredictionConfig cfg, Event e,
            TreeMap<String, TreeMap<String, BigInteger>> payouts, long now, boolean hardening) {
        if (!state.initialized) return false;
        if (PredictionState.FINAL.equals(state.status)) return false;
        if (e.blockTimeSec < cfg.resolutionTimeSec) return false;
        String outcome = normalizeOutcome(cfg, e.outcome);
        if (outcome == null) return false;
        if (cfg.staked) {
            return applyProposeStaked(state, cfg, e, outcome, now);
        }
        if (!(hardening ? cfg.isCommittee(e.beneficiary) : cfg.isCommitteeExact(e.beneficiary))) return false;
        if (PredictionState.PENDING.equals(state.status)) return false;
        String voter = hardening ? existingKeyIgnoreCase(state.votes, e.beneficiary) : null;
        state.votes.put(voter != null ? voter : e.beneficiary, outcome);
        if (state.quorumReached(cfg)) {
            state.status = PredictionState.PENDING;
            state.disputeDeadlineSec = now + cfg.disputeWindowSec;
        }
        return true;
    }

    /** staked mode: anyone proposes an outcome after resolutionTime by bonding collateral. */
    private boolean applyProposeStaked(PredictionState state, PredictionConfig cfg, Event e, String outcome, long now) {
        if (PredictionState.PENDING.equals(state.status) || PredictionState.VOTING.equals(state.status)) return false;
        BigInteger bond = e.burnCollateral;
        if (bond == null || bond.compareTo(cfg.proposalBond) < 0) return false;
        state.status = PredictionState.PENDING;
        state.proposer = e.beneficiary;
        state.proposalOutcome = outcome;
        state.proposerBond = bond;
        state.disputeDeadlineSec = now + cfg.disputeWindowSec;
        return true;
    }

    private boolean applyDispute(PredictionState state, PredictionConfig cfg, Event e,
            TreeMap<String, TreeMap<String, BigInteger>> payouts, long now, Predicate<String> payable,
            boolean hardening) {
        if (cfg.staked) {
            return applyChallengeStaked(state, cfg, e, now, hardening);
        }
        if (!PredictionState.PENDING.equals(state.status)) return false;
        if (now >= state.disputeDeadlineSec) return false;
        String contested = normalizeOutcome(cfg, e.outcome);
        if (contested == null || contested.equals(state.leadingOutcome())) return false;
        BigInteger bond = e.burnCollateral;
        if (bond == null || bond.compareTo(cfg.disputeBond) < 0) return false;
        // slash the bond to the resolver committee, remainder stays burned
        BigInteger share = bond.divide(BigInteger.valueOf(cfg.committee.size()));
        if (share.signum() > 0) {
            for (String resolver : cfg.committee) {
                // A resolver that has never produced an authenticated event
                // has no script; a PQ address cannot be base58-decoded. Its
                // share stays burned instead of making the whole settlement
                // throw during payout construction.
                String destination = hardening ? cfg.payoutDestination(resolver) : resolver;
                if (payable.test(destination)) {
                    payout(payouts, destination, cfg.collateralTokenid, share);
                }
            }
        }
        state.disputes++;
        state.votes.clear();
        state.status = PredictionState.OPEN;
        state.disputeDeadlineSec = 0;
        return true;
    }

    /** staked mode: a conflicting bonded outcome freezes the proposal and opens the vote. */
    private static boolean sameIdentity(String a, String b) {
        return a != null && a.equalsIgnoreCase(b);
    }

    private static String existingKeyIgnoreCase(Map<String, ?> map, String key) {
        for (String existing : map.keySet()) {
            if (existing.equalsIgnoreCase(key)) {
                return existing;
            }
        }
        return null;
    }

    private static String voterKey(PredictionState state, String identity) {
        String existing = existingKeyIgnoreCase(state.voteOutcomeByVoter, identity);
        if (existing != null) {
            return existing;
        }
        existing = existingKeyIgnoreCase(state.voteAmountByVoter, identity);
        return existing != null ? existing : identity;
    }

    private boolean applyChallengeStaked(PredictionState state, PredictionConfig cfg, Event e, long now,
            boolean hardening) {
        if (!PredictionState.PENDING.equals(state.status)) return false;
        if (now >= state.disputeDeadlineSec) return false;
        if (state.challenger != null) return false;
        String contested = normalizeOutcome(cfg, e.outcome);
        if (contested == null || contested.equals(state.proposalOutcome)) return false;
        if (e.beneficiary == null
                || (hardening ? sameIdentity(e.beneficiary, state.proposer)
                        : e.beneficiary.equals(state.proposer))) return false;
        BigInteger bond = e.burnCollateral;
        if (bond == null || bond.compareTo(cfg.proposalBond) < 0) return false;
        state.challenger = e.beneficiary;
        state.challengeOutcome = contested;
        state.challengerBond = bond;
        state.disputes++;
        state.status = PredictionState.VOTING;
        state.voteDeadlineSec = now + cfg.voteWindowSec;
        return true;
    }

    /** staked mode: a token holder bonds collateral to back one of the two live outcomes. */
    private boolean applyVote(PredictionState state, PredictionConfig cfg, Event e, long now, boolean hardening) {
        if (!cfg.staked) return false;
        if (!PredictionState.VOTING.equals(state.status)) return false;
        if (now >= state.voteDeadlineSec) return false;
        String outcome = normalizeOutcome(cfg, e.outcome);
        if (outcome == null) return false;
        if (!outcome.equals(state.proposalOutcome) && !outcome.equals(state.challengeOutcome)) return false;
        if (e.beneficiary == null) return false;
        BigInteger stake = e.burnCollateral;
        if (stake == null || stake.signum() <= 0) return false;
        String voter = hardening ? voterKey(state, e.beneficiary) : e.beneficiary;
        String prev = state.voteOutcomeByVoter.get(voter);
        if (prev != null && !prev.equals(outcome)) return false;
        state.voteWeights.merge(outcome, stake, BigInteger::add);
        state.voteOutcomeByVoter.put(voter, outcome);
        state.voteAmountByVoter.merge(voter, stake, BigInteger::add);
        return true;
    }

    private boolean applyRedeem(PredictionState state, PredictionConfig cfg, Event e,
            TreeMap<String, TreeMap<String, BigInteger>> payouts, boolean hardening) {
        if (!state.initialized || !PredictionState.FINAL.equals(state.status)) return false;
        if (OUTCOME_INVALID.equals(state.outcome)) {
            // Hardened: complete set exactly. Below activation: historical
            // minimum-quantity redemption for replay compatibility.
            BigInteger w = null;
            for (String outcome : cfg.outcomeTokenids) {
                BigInteger burned = e.burn(outcome);
                if (burned.signum() <= 0) return false;
                if (w == null) {
                    w = burned;
                } else if (hardening && !burned.equals(w)) {
                    return false;
                } else if (burned.compareTo(w) < 0) {
                    w = burned;
                }
            }
            if (w == null || w.signum() <= 0 || state.vaultCollateral.compareTo(w) < 0) return false;
            for (String outcome : cfg.outcomeTokenids) {
                state.redeemUp(outcome, w);
            }
            state.vaultCollateral = state.vaultCollateral.subtract(w);
            payout(payouts, e.beneficiary, cfg.collateralTokenid, w);
            return true;
        }
        String winner = state.outcome;
        if (winner == null || !cfg.isOutcome(winner)) return false;
        BigInteger w = e.burn(winner);
        if (w.signum() <= 0) return false;
        if (state.vaultCollateral.compareTo(w) < 0) return false;
        state.redeemUp(winner, w);
        state.vaultCollateral = state.vaultCollateral.subtract(w);
        payout(payouts, e.beneficiary, cfg.collateralTokenid, w);
        return true;
    }

    /** Auto-invalidation, proposal finalization and vote tallying; deterministic in beacon time. */
    void applyLiveness(PredictionState state, PredictionConfig cfg, long now) {
        applyLiveness(state, cfg, now, new TreeMap<>(), false);
    }

    void applyLiveness(PredictionState state, PredictionConfig cfg, long now,
            TreeMap<String, TreeMap<String, BigInteger>> payouts) {
        applyLiveness(state, cfg, now, payouts, false);
    }

    void applyLiveness(PredictionState state, PredictionConfig cfg, long now,
            TreeMap<String, TreeMap<String, BigInteger>> payouts, boolean hardening) {
        if (!state.initialized || PredictionState.FINAL.equals(state.status)) return;
        if (cfg.staked) {
            applyLivenessStaked(state, cfg, now, payouts, hardening);
            return;
        }
        if (hardening) {
            if (PredictionState.PENDING.equals(state.status)) {
                // A quorum already resolved the market; only its dispute
                // deadline still matters. Auto-invalidation is reserved for a
                // market that never reached a quorum, otherwise touching the
                // same PENDING market before vs. after the auto-invalid
                // deadline would produce two different outcomes for an
                // undisputed resolution.
                if (now < state.disputeDeadlineSec) return;
                state.status = PredictionState.FINAL;
                state.outcome = state.leadingOutcome();
                return;
            }
            if (now >= cfg.resolutionTimeSec + cfg.autoInvalidSec) {
                state.status = PredictionState.FINAL;
                state.outcome = OUTCOME_INVALID;
            }
            return;
        }
        // Historical (pre-activation) order: the auto-invalid branch wins over
        // a pending quorum when both deadlines have passed.
        boolean disputeWindowOpen = PredictionState.PENDING.equals(state.status) && now < state.disputeDeadlineSec;
        if (!disputeWindowOpen && now >= cfg.resolutionTimeSec + cfg.autoInvalidSec) {
            state.status = PredictionState.FINAL;
            state.outcome = OUTCOME_INVALID;
        } else if (PredictionState.PENDING.equals(state.status) && now >= state.disputeDeadlineSec) {
            state.status = PredictionState.FINAL;
            state.outcome = state.leadingOutcome();
        }
    }

    private void applyLivenessStaked(PredictionState state, PredictionConfig cfg, long now,
            TreeMap<String, TreeMap<String, BigInteger>> payouts, boolean hardening) {
        if (PredictionState.PENDING.equals(state.status)) {
            if (now < state.disputeDeadlineSec) return;
            // nobody challenged in time: the proposal stands and its bond is returned
            state.status = PredictionState.FINAL;
            state.outcome = state.proposalOutcome;
            payout(payouts, state.proposer, cfg.collateralTokenid, state.proposerBond);
            return;
        }
        if (PredictionState.VOTING.equals(state.status)) {
            if (now < state.voteDeadlineSec) return;
            resolveVote(state, cfg, payouts, hardening);
            return;
        }
        // OPEN and unresolved past the liveness deadline -> void
        if (now >= cfg.resolutionTimeSec + cfg.autoInvalidSec) {
            state.status = PredictionState.FINAL;
            state.outcome = OUTCOME_INVALID;
        }
    }

    /**
     * Token-holder vote tally (§3.3 phase 4): the outcome with the greater
     * bonded weight (proposer/challenger bond + voter stakes) wins; every
     * winner's stake is refunded plus a proportional share of the loser's
     * bond, and the remaining dust is burned, never credited.
     */
    private void resolveVote(PredictionState state, PredictionConfig cfg,
            TreeMap<String, TreeMap<String, BigInteger>> payouts, boolean hardening) {
        BigInteger pWeight = state.proposerBond
                .add(state.voteWeights.getOrDefault(state.proposalOutcome, BigInteger.ZERO));
        BigInteger cWeight = state.challengerBond
                .add(state.voteWeights.getOrDefault(state.challengeOutcome, BigInteger.ZERO));
        if (pWeight.equals(cWeight)) {
            // undecided -> void; no lie was proven, so every participant keeps
            // what they bonded: both parties AND every staked voter. Refunding
            // only the proposer/challenger would burn the voters' collateral
            // even though their votes carried real weight in the tie.
            state.status = PredictionState.FINAL;
            state.outcome = OUTCOME_INVALID;
            payout(payouts, state.proposer, cfg.collateralTokenid, state.proposerBond);
            payout(payouts, state.challenger, cfg.collateralTokenid, state.challengerBond);
            if (hardening) {
                for (Map.Entry<String, BigInteger> voter : state.voteAmountByVoter.entrySet()) {
                    payout(payouts, voter.getKey(), cfg.collateralTokenid, voter.getValue());
                }
            }
            return;
        }
        boolean proposalWins = pWeight.compareTo(cWeight) > 0;
        String winner = proposalWins ? state.proposalOutcome : state.challengeOutcome;
        String loser = proposalWins ? state.challengeOutcome : state.proposalOutcome;
        BigInteger loserBond = proposalWins ? state.challengerBond : state.proposerBond;
        BigInteger winnerBond = proposalWins ? state.proposerBond : state.challengerBond;
        String winnerParty = proposalWins ? state.proposer : state.challenger;
        state.status = PredictionState.FINAL;
        state.outcome = winner;

        // winner pool: the winning party's bond + the winning voters' stakes
        TreeMap<String, BigInteger> winnerStakes = new TreeMap<>();
        winnerStakes.merge(winnerParty, winnerBond, BigInteger::add);
        BigInteger total = winnerBond;
        for (Map.Entry<String, String> e : state.voteOutcomeByVoter.entrySet()) {
            if (!winner.equals(e.getValue())) continue;
            BigInteger stake = state.voteAmountByVoter.getOrDefault(e.getKey(), BigInteger.ZERO);
            if (stake.signum() <= 0) continue;
            winnerStakes.merge(e.getKey(), stake, BigInteger::add);
            total = total.add(stake);
        }
        BigInteger distributed = BigInteger.ZERO;
        for (Map.Entry<String, BigInteger> e : winnerStakes.entrySet()) {
            BigInteger stake = e.getValue();
            BigInteger bonus = total.signum() > 0 ? stake.multiply(loserBond).divide(total) : BigInteger.ZERO;
            distributed = distributed.add(bonus);
            payout(payouts, e.getKey(), cfg.collateralTokenid, stake.add(bonus));
        }
        // remainder (floor rounding) stays burned; losers' bonds and votes are slashed
        log.debug("prediction vote resolved: winner={} loser={} loserBond={} distributed={}", winner, loser,
                loserBond, distributed);
    }

    /**
     * Normalize an action outcome into a canonical outcome tokenid. Accepts an
     * explicit tokenid (multi-outcome), the binary shorthands {@code yes}/{@code no},
     * or {@code invalid}.
     */
    private static String normalizeOutcome(PredictionConfig cfg, String outcome) {
        if (outcome == null) return null;
        String lower = outcome.toLowerCase(java.util.Locale.ROOT);
        if (OUTCOME_INVALID.equals(lower)) return OUTCOME_INVALID;
        if (OUTCOME_YES.equals(lower)) return cfg.yesTokenid();
        if (OUTCOME_NO.equals(lower)) return cfg.noTokenid();
        if (cfg.isOutcome(outcome)) return outcome;
        return null;
    }

    private void payout(TreeMap<String, TreeMap<String, BigInteger>> payouts, String beneficiary, String tokenid,
            BigInteger amount) {
        if (beneficiary == null || beneficiary.isEmpty() || amount == null || amount.signum() <= 0) return;
        payouts.computeIfAbsent(beneficiary, k -> new TreeMap<>()).merge(tokenid, amount, BigInteger::add);
    }

    Transaction createPayoutTransaction(NetworkParameters networkParameters, Block block,
            TreeMap<String, TreeMap<String, BigInteger>> payouts, Map<String, byte[]> payoutScripts,
            boolean requireDestinations, BlockStoreInterface store, Contractresult prevResult, String contractid,
            PredictionState state) throws BlockStoreException {
        Transaction tx = new Transaction(networkParameters);
        for (Map.Entry<String, TreeMap<String, BigInteger>> payout : payouts.entrySet()) {
            String beneficiary = payout.getKey();
            byte[] script = payoutScripts.get(beneficiary);
            if (script == null && requireDestinations) {
                // A configured Base58 P2PKH destination determines its output
                // script. Derive it directly instead of walking history first:
                // the historical scan can hit its bounded limit (or a pruned
                // output) and then retry from the same checkpoint forever even
                // though the node already knows a valid destination.
                Address direct = base58P2PKHAddress(networkParameters, beneficiary);
                if (direct != null) {
                    script = ScriptBuilder.createOutputScript(direct).getProgram();
                    payoutScripts.put(beneficiary, script);
                } else {
                    // Migration: a checkpoint written before the hardening carries
                    // no payout-script map, so an obligation created before
                    // activation (a proposer's bond refund) has no destination even
                    // though its event is long past the current reference set.
                    // Recover it from verified historical events of this contract.
                    script = recoverPayoutScript(store, prevResult, beneficiary, networkParameters);
                    if (script != null) {
                        payoutScripts.put(beneficiary, script);
                        state.payoutScripts.putIfAbsent(beneficiary, Utils.HEX.encode(script));
                        log.info("prediction contract {}: recovered payout destination for an outstanding obligation",
                                shortId(contractid));
                    }
                }
            }
            for (Map.Entry<String, BigInteger> tokenProceeds : payout.getValue().entrySet()) {
                Coin value = new Coin(tokenProceeds.getValue(), tokenProceeds.getKey());
                // A PQ beneficiary's address is a 35-byte PQAddress hex, not base58, and the
                // output script cannot be derived from it (it commits to sha256(KeyBundle)).
                // Pay to the destination recorded for that authenticated key instead.
                if (script != null) {
                    tx.addOutput(value, new Script(script));
                    continue;
                }
                try {
                    if (requireDestinations) {
                        Address address = base58P2PKHAddress(networkParameters, beneficiary);
                        if (address == null) {
                            throw new IllegalArgumentException("unsupported payout address type");
                        }
                        tx.addOutput(value, address);
                    } else {
                        // Historical fallback: below activation a P2SH string
                        // was decoded to the ordinary P2PKH script. Preserve
                        // that replay exactly.
                        tx.addOutput(value, Address.fromBase58(networkParameters, beneficiary));
                    }
                } catch (Exception ex) {
                    if (requireDestinations) {
                        // A settlement that silently omits an output destroys the
                        // beneficiary's value. Fail so the beacon settlement is
                        // retried/rejected instead of finalizing a short payout.
                        throw new IllegalStateException("prediction contract settlement: no payout destination for "
                                + "beneficiary of token " + tokenProceeds.getKey() + " (amount "
                                + tokenProceeds.getValue() + ")");
                    }
                    log.warn("prediction contract: no payout target for beneficiary {} token {} amount {} - skipped",
                            beneficiary, tokenProceeds.getKey(), tokenProceeds.getValue());
                }
            }
        }
        TransactionInput input = TransactionInput.fromScriptBytes(networkParameters, tx, Script
                .createInputScript(block.getPrevBlockHash().getBytes(), block.getPrevBranchBlockHash().getBytes()));
        tx.addInput(input);
        tx.setMemo(new MemoInfo("contractExecution"));
        if (requireDestinations) {
            // The payout transaction is identified by its hash, and the UTXO
            // table keys an output by (hash, outputindex, blockhash). Two
            // markets in one beacon can pay the same amount of the same token
            // to the same owner; without a per-contract field their payout
            // transactions would be byte-identical and the refunds would
            // collapse onto one outpoint. data (unlike memo) is part of the
            // transaction hash, and this activates only with the hardened
            // rules so historical payout hashes keep replaying.
            tx.setDataClassName("PredictionPayout");
            tx.setData(Sha256Hash.of(("prediction-payout:" + contractid).getBytes(StandardCharsets.UTF_8))
                    .getBytes());
        }
        return tx;
    }

    /** How many historical checkpoints a destination recovery may walk. */
    private static final int HISTORY_SCAN_LIMIT = 10_000;

    /**
     * Recover a beneficiary's payout script from the contract's verified event
     * history. The obligation may predate the hardening, so the current
     * checkpoint has no record of the destination; its event block does.
     *
     * <p>Uses the persistent {@code contractevent} index first, so the lookup is
     * bounded by the contract's events instead of its checkpoint count. The
     * checkpoint walk remains only as a fallback for stores that have no event
     * index rows at all.</p>
     */
    byte[] recoverPayoutScript(BlockStoreInterface store, Contractresult prev, String beneficiary,
            NetworkParameters networkParameters) throws BlockStoreException {
        ContractBlockStore contractStore = null;
        String scanKey = null;
        Sha256Hash resumeFrom = null;
        boolean scanCompleted = false;
        if (prev != null && prev.getContracttokenid() != null) {
            scanKey = payoutScanKey(networkParameters, prev.getBlockHash(), prev.getContracttokenid(), beneficiary);
            resumeFrom = PAYOUT_SCAN_PROGRESS.get(scanKey);
            byte[] mark = store.getPosState(PAYOUT_SCAN_SERVICE, scanKey);
            if (mark != null && mark.length == Sha256Hash.LENGTH) {
                Sha256Hash doneOrCursor = Sha256Hash.wrap(mark);
                if (Sha256Hash.ZERO_HASH.equals(doneOrCursor)) {
                    scanCompleted = true;
                } else {
                    resumeFrom = doneOrCursor;
                }
            }
        }
        // Prefer the persistent event index for POSITIVE matches: it is bounded
        // by the contract's events, not by the number of checkpoints.
        if (prev != null && prev.getContracttokenid() != null) {
            contractStore = ContractBlockStore.of(store);
            List<net.bigtai.core.ContractEventRecord> indexed =
                    contractStore.getContractEventsByToken(prev.getContracttokenid());
            if (indexed != null && !indexed.isEmpty()) {
                for (net.bigtai.core.ContractEventRecord record : indexed) {
                    // The event-row flag is NOT the canonical confirmation:
                    // PredictionContractEventHandler inserts rows unconfirmed
                    // and the contract confirmation/rollback updates the BLOCK
                    // evaluation instead.
                    var evaluation = store.getBlockEvaluationsByhashs(record.getBlockHash());
                    if (evaluation == null || !evaluation.isConfirmed()) {
                        continue;
                    }
                    if (record.getBeneficiaryAddress() == null
                            || !beneficiary.equalsIgnoreCase(record.getBeneficiaryAddress())) {
                        continue;
                    }
                    Block eventBlock = store.get(record.getBlockHash());
                    if (eventBlock == null) {
                        throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                                "prediction payout event body unavailable " + record.getBlockHash());
                    }
                    PayoutEvidence evidence = verifiedPayoutEvidence(eventBlock, beneficiary, store,
                            networkParameters, true);
                    if (evidence.unavailable()) {
                        throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                                "prediction payout signing evidence pruned for event " + record.getBlockHash());
                    }
                    if (evidence.script() != null) {
                        clearPayoutScan(store, scanKey);
                        return evidence.script();
                    }
                }
                // A non-match is NOT proof of absence: the resolver's event row
                // (or its block evaluation) may be missing while unrelated
                // events are present. Fall through to the canonical checkpoint
                // history, whose completed result is persisted below.
            }
        }
        if (scanCompleted) {
            // A previous attempt walked the complete checkpoint history and
            // found no destination. This is authoritative only because it is a
            // completion marker, never because some unrelated event row
            // happened to be confirmed. Index positives above still win, so a
            // later event can replace the negative result.
            return null;
        }
        Sha256Hash cursor = resumeFrom != null ? resumeFrom : (prev == null ? null : prev.getBlockHash());
        int scanned = 0;
        while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor)) {
            if (scanned++ >= HISTORY_SCAN_LIMIT) {
                // Persist the resume point so a later retry continues instead
                // of restarting at the same checkpoint forever.
                rememberPayoutScanCursor(store, scanKey, cursor);
                throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "prediction payout history scan limit reached before " + cursor);
            }
            if (contractStore == null) {
                contractStore = ContractBlockStore.of(store);
            }
            Contractresult result = contractStore.getContractresult(cursor);
            if (result == null || !cursor.equals(result.getBlockHash())
                    || result.getContractExecutionResult() == null) {
                // A missing predecessor/checkpoint is NOT the end of history:
                // a node with it could still find the destination. Retry.
                throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "prediction payout history unavailable at " + cursor);
            }
            ContractExecutionResult exec;
            try {
                exec = new ContractExecutionResult().parseChecked(result.getContractExecutionResult());
            } catch (RuntimeException e) {
                throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "prediction payout history unreadable at " + cursor);
            }
            for (Sha256Hash h : exec.getReferencedBlocks()) {
                Block eventBlock = store.get(h);
                if (eventBlock == null) {
                    throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                            "prediction payout history event body unavailable " + h);
                }
                if (eventBlock.getBlockType() != BlockType.BLOCKTYPE_CONTRACT_EVENT
                        || eventBlock.getTransactions().isEmpty()) {
                    continue;
                }
                ContractEventInfo info;
                try {
                    info = new ContractEventInfo().parseChecked(eventBlock.getTransactions().get(0).getData());
                } catch (Exception e) {
                    throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                            "prediction payout history event unreadable " + h);
                }
                if (info.getBeneficiaryAddress() == null
                        || !beneficiary.equalsIgnoreCase(info.getBeneficiaryAddress())) {
                    continue;
                }
                PayoutEvidence evidence = verifiedPayoutEvidence(eventBlock, beneficiary, store,
                        networkParameters, true);
                if (evidence.unavailable()) {
                    // A pruned spent output is missing SIGNING EVIDENCE, not
                    // proof that the destination is invalid. Defer: treating it
                    // as unpayable would burn a share an archival node pays.
                    throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                            "prediction payout signing evidence pruned for event " + h);
                }
                if (evidence.script() != null) {
                    clearPayoutScan(store, scanKey);
                    return evidence.script();
                }
            }
            cursor = result.getPrevblockhash();
        }
        // The checkpoint history was walked to its root: persist a completion
        // marker so later lookups can treat this negative result as
        // authoritative without rescanning.
        rememberPayoutScanCursor(store, scanKey, Sha256Hash.ZERO_HASH);
        return null;
    }

    /** Local (non-consensus) cache of payout-recovery scan progress. */
    private static final String PAYOUT_SCAN_SERVICE = "payoutscan";
    private static final java.util.concurrent.ConcurrentHashMap<String, Sha256Hash> PAYOUT_SCAN_PROGRESS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String payoutScanKey(NetworkParameters networkParameters, Sha256Hash startResult,
            String contractid, String beneficiary) {
        String chain = networkParameters == null || networkParameters.getId() == null
                ? "" : networkParameters.getId();
        return chain + ":" + (startResult == null ? "" : startResult.toString()) + ":" + contractid + ":"
                + beneficiary.toLowerCase(java.util.Locale.ROOT);
    }

    private static void rememberPayoutScanCursor(BlockStoreInterface store, String scanKey, Sha256Hash cursor)
            throws BlockStoreException {
        if (scanKey != null) {
            if (Sha256Hash.ZERO_HASH.equals(cursor)) {
                PAYOUT_SCAN_PROGRESS.remove(scanKey);
            } else {
                // Keep progress across retries even if the surrounding
                // settlement transaction is aborted.
                PAYOUT_SCAN_PROGRESS.put(scanKey, cursor);
            }
            store.savePosState(PAYOUT_SCAN_SERVICE, scanKey, cursor.getBytes());
        }
    }

    private static void clearPayoutScan(BlockStoreInterface store, String scanKey) throws BlockStoreException {
        if (scanKey != null) {
            PAYOUT_SCAN_PROGRESS.remove(scanKey);
            store.deletePosState(PAYOUT_SCAN_SERVICE, scanKey);
        }
    }

    private static byte[] decodeScript(String hex) {
        if (hex == null || hex.isEmpty()) {
            return null;
        }
        try {
            return Utils.HEX.decode(hex);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static final class Event {
        Sha256Hash blockHash;
        String beneficiary;
        String action;
        String outcome;
        long blockTimeSec;
        BigInteger burnCollateral = BigInteger.ZERO;
        /** Split/action collateral declared by the wallet, excluding an attached BIG fee. */
        BigInteger declaredCollateral;
        /** Token id that {@link #declaredCollateral} is denominated in. */
        String declaredOfferTokenid;
        /** script of the output spent by the authenticated beneficiary - not the first input's. */
        byte[] payoutScript;
        /** true once an input proves the beneficiary's key signed the event. */
        boolean authenticated;
        /** outcome tokenid -> net burned amount (only non-zero entries kept). */
        Map<String, BigInteger> burns = new TreeMap<>();

        BigInteger burn(String tokenid) {
            return burns.getOrDefault(tokenid, BigInteger.ZERO);
        }
    }
}
