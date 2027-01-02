package net.bigtai.server.service.base;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UTXO;
import net.bigtai.params.NetworkParameters;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.core.ConflictCandidate;
import net.bigtai.server.core.ConflictPoint;
import net.bigtai.store.BlockStoreInterface;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The blocks a beacon settles.
 *
 * <p>Two paths exist on purpose. The ORDER (L1) path selects a bounded set in a
 * stable order derived from the immutable reference hashes only. An order-open
 * block in that set is deferred unless every block that funds it was confirmed
 * by an earlier beacon, so a funding veto later in this confirmation pass can
 * never invalidate a virtual payout that was already written. Confirmation, the
 * matcher and virtual payout generation all use the same rule and the same
 * beacon height, so two nodes that received the same blocks in a different
 * order produce the same result. The L0 path ranks by DAG height then block
 * hash (see {@link #selectOldest}); it does not apply the ORDER funding rule,
 * so a chain without an order book is not changed by an L1 rule.</p>
 *
 * <p>ORDER selection never ranks by a mutable evaluation value: ranking is by
 * block hash only. The only mutable fact it reads is whether a funding block
 * was confirmed by a strictly earlier beacon, which none of this beacon's own
 * confirmations can change. A missing row aborts the calculation with a
 * dependency to retry; it never re-ranks the set.</p>
 */
public final class SettlementReferences {

    private static final Logger logger = LoggerFactory.getLogger(SettlementReferences.class);

    /** Ranked subset per cycle: at most this many independently selected blocks. */
    public static final int MAX_PER_CYCLE = 40;

    private static final Comparator<Sha256Hash> BY_HASH = Comparator.comparing(Sha256Hash::toString);

    private SettlementReferences() {
    }

    /** The selected references and the shared verdict for one beacon. */
    public static final class BeaconSettlement {
        private final List<Sha256Hash> selectedReferences;
        private final ReferenceVerdicts.Result verdict;

        BeaconSettlement(List<Sha256Hash> selectedReferences, ReferenceVerdicts.Result verdict) {
            this.selectedReferences = java.util.Collections.unmodifiableList(
                    new ArrayList<>(selectedReferences == null ? List.of() : selectedReferences));
            this.verdict = verdict;
        }

        public List<Sha256Hash> selectedReferences() {
            return selectedReferences;
        }

        public ReferenceVerdicts.Result verdict() {
            return verdict;
        }
    }

    /**
     * Select the references a beacon will evaluate and confirm from the declared
     * (or candidate) set. An ORDER chain retains references already recorded
     * accepted on the beacon's branch and selects only the remaining
     * unaccepted/unvetoed references with the funding-aware rule; L0 keeps the
     * historical oldest-first selection. One implementation is shared by
     * proposal, validation and confirmation so all three derive the same fee
     * set and the same accepted/deferred split.
     */
    public static List<Sha256Hash> selectForBeacon(Set<Sha256Hash> declared, boolean orderSettlement,
            long beaconChainlength, Sha256Hash rewardParent, BlockStoreInterface store,
            ReferenceVerdicts.BranchRecorded recorded) throws BlockStoreException {
        return selectForBeacon(declared, orderSettlement, beaconChainlength, rewardParent, store,
                recorded, false, null);
    }

    /** Validation-time selection with the handler base for derived ancestry. */
    public static List<Sha256Hash> selectForBeaconForValidation(Set<Sha256Hash> declared,
            boolean orderSettlement, long beaconChainlength, Sha256Hash rewardParent,
            BlockStoreInterface store, ReferenceVerdicts.BranchRecorded recorded, ServiceBase base)
            throws BlockStoreException {
        return selectForBeacon(declared, orderSettlement, beaconChainlength, rewardParent, store,
                recorded, true, base);
    }

    private static List<Sha256Hash> selectForBeacon(Set<Sha256Hash> declared, boolean orderSettlement,
            long beaconChainlength, Sha256Hash rewardParent, BlockStoreInterface store,
            ReferenceVerdicts.BranchRecorded recorded, boolean allowUnconfirmedParent,
            ServiceBase base) throws BlockStoreException {
        if (!allowUnconfirmedParent && ReferenceVerdicts.isValidationView(store)) {
            allowUnconfirmedParent = true;
            if (base == null) {
                base = ReferenceVerdicts.validationBaseOf(store);
            }
        }
        if (declared == null || declared.isEmpty()) {
            return List.of();
        }
        if (!orderSettlement) {
            return selectOldest(declared, store);
        }
        ReferenceVerdicts.BranchRecorded branchRecorded = recorded != null
                ? recorded
                : (allowUnconfirmedParent
                        ? ReferenceVerdicts.recordedOnBranchForValidation(store, rewardParent, base)
                        : ReferenceVerdicts.recordedOnBranch(store, rewardParent));
        Set<Sha256Hash> selectable = new LinkedHashSet<>();
        List<Sha256Hash> retainedRecordedAccepted = new ArrayList<>();
        for (Sha256Hash hash : declared) {
            if (hash == null) {
                continue;
            }
            if (branchRecorded.isAccepted(hash)) {
                // A recorded accepted reference named again by this beacon
                // remains part of the accepted set (and its fee is still
                // enforced), but it is not re-selected or re-confirmed.
                retainedRecordedAccepted.add(hash);
            } else if (!branchRecorded.isVetoed(hash)) {
                selectable.add(hash);
            }
        }
        retainedRecordedAccepted.sort(BY_HASH);
        if (retainedRecordedAccepted.size() >= MAX_PER_CYCLE) {
            // The proposal sweep can name an unbounded candidate set on an
            // epoch-start beacon and retain every previously accepted
            // reference. Validation/confirmation reject any declared set above
            // MAX_PER_CYCLE, so keep only the deterministic hash prefix of the
            // retained references and never overflow the beacon.
            return new ArrayList<>(retainedRecordedAccepted.subList(0, MAX_PER_CYCLE));
        }
        LinkedHashSet<Sha256Hash> settlement = new LinkedHashSet<>(retainedRecordedAccepted);
        List<Sha256Hash> newlySelected = select(selectable, store, beaconChainlength, rewardParent,
                base, allowUnconfirmedParent);
        for (Sha256Hash hash : newlySelected) {
            if (settlement.size() >= MAX_PER_CYCLE) {
                break;
            }
            settlement.add(hash);
        }
        return new ArrayList<>(settlement);
    }

    /**
     * Evaluate the selected references with the one shared verdict and account
     * for every declared hash selection omitted as explicitly deferred (never
     * accepted, never vetoed). Confirmation records that result; validation and
     * proposal consume the same accepted set, excluding deferred references from
     * their fee total.
     */
    public static ReferenceVerdicts.Result evaluateForBeacon(Collection<Sha256Hash> selected,
            Collection<Sha256Hash> declared, long beaconChainlength, Sha256Hash rewardParent,
            BlockStoreInterface store, ServiceBase base) throws BlockStoreException {
        return evaluateForBeacon(selected, declared, beaconChainlength, rewardParent, store, base,
                false);
    }

    private static ReferenceVerdicts.Result evaluateForBeacon(Collection<Sha256Hash> selected,
            Collection<Sha256Hash> declared, long beaconChainlength, Sha256Hash rewardParent,
            BlockStoreInterface store, ServiceBase base, boolean allowUnconfirmedParent)
            throws BlockStoreException {
        if (!allowUnconfirmedParent && ReferenceVerdicts.isValidationView(store)) {
            allowUnconfirmedParent = true;
            if (base == null) {
                base = ReferenceVerdicts.validationBaseOf(store);
            }
        }
        ReferenceVerdicts.Result verdict = allowUnconfirmedParent
                ? ReferenceVerdicts.evaluateForValidation(beaconChainlength, selected, store, base,
                        rewardParent, rewardParent)
                : ReferenceVerdicts.evaluate(beaconChainlength, selected, store, base, rewardParent,
                        rewardParent);
        return ReferenceVerdicts.withUnexaminedDeclaredDeferred(verdict, declared);
    }

    /** Compose selection and evaluation for callers with no extra selected-set filter. */
    public static BeaconSettlement resolveForBeacon(Set<Sha256Hash> declared, boolean orderSettlement,
            long beaconChainlength, Sha256Hash rewardParent, BlockStoreInterface store,
            ServiceBase base, ReferenceVerdicts.BranchRecorded recorded) throws BlockStoreException {
        return resolveForBeacon(declared, orderSettlement, beaconChainlength, rewardParent, store,
                base, recorded, false);
    }

    /**
     * Validation-time composition for a candidate block that may extend an
     * unconfirmed candidate parent beacon. The parent's own declared references
     * are derived deterministically from its confirmed ancestry; confirmation
     * still uses {@link #resolveForBeacon} and defers until the parent summary
     * exists.
     */
    public static BeaconSettlement resolveForValidation(Set<Sha256Hash> declared,
            boolean orderSettlement, long beaconChainlength, Sha256Hash rewardParent,
            BlockStoreInterface store, ServiceBase base, ReferenceVerdicts.BranchRecorded recorded)
            throws BlockStoreException {
        return resolveForBeacon(declared, orderSettlement, beaconChainlength, rewardParent, store,
                base, recorded, true);
    }

    private static BeaconSettlement resolveForBeacon(Set<Sha256Hash> declared, boolean orderSettlement,
            long beaconChainlength, Sha256Hash rewardParent, BlockStoreInterface store,
            ServiceBase base, ReferenceVerdicts.BranchRecorded recorded,
            boolean allowUnconfirmedParent) throws BlockStoreException {
        if (!allowUnconfirmedParent && ReferenceVerdicts.isValidationView(store)) {
            allowUnconfirmedParent = true;
            if (base == null) {
                base = ReferenceVerdicts.validationBaseOf(store);
            }
        }
        List<Sha256Hash> selected = selectForBeacon(declared, orderSettlement, beaconChainlength,
                rewardParent, store, recorded, allowUnconfirmedParent, base);
        ReferenceVerdicts.Result verdict = evaluateForBeacon(selected, declared, beaconChainlength,
                rewardParent, store, base, allowUnconfirmedParent);
        return new BeaconSettlement(selected, verdict);
    }

    /**
     * Proposal-time selection and verdict for a candidate pool, applying the
     * ordered pre-confirm veto BEFORE the per-cycle reference cap.
     *
     * <p>{@link #selectForBeacon} takes at most {@value #MAX_PER_CYCLE}
     * candidates by rank. Evaluating that bounded set afterwards lets vetoed
     * candidates consume every slot and starve a valid candidate behind them.
     * The proposal therefore repeatedly selects from the remaining pool,
     * evaluates the shared verdict, removes the vetoed candidates, and fills
     * the freed slots. Validation and confirmation still consume the beacon's
     * declared set through {@link #resolveForBeacon}, so all three derive the
     * same accepted set and fee.
     */
    public static BeaconSettlement resolveForProposal(Set<Sha256Hash> candidates,
            boolean orderSettlement, long beaconChainlength, Sha256Hash rewardParent,
            BlockStoreInterface store, ServiceBase base, ReferenceVerdicts.BranchRecorded recorded)
            throws BlockStoreException {
        boolean allowUnconfirmedParent = ReferenceVerdicts.isValidationView(store);
        if (allowUnconfirmedParent && base == null) {
            base = ReferenceVerdicts.validationBaseOf(store);
        }
        if (candidates == null || candidates.isEmpty()) {
            ReferenceVerdicts.Result empty = evaluateForBeacon(List.of(), List.of(),
                    beaconChainlength, rewardParent, store, base, allowUnconfirmedParent);
            return new BeaconSettlement(List.of(), empty);
        }
        LinkedHashSet<Sha256Hash> rejected = new LinkedHashSet<>();
        while (true) {
            Set<Sha256Hash> pool = new LinkedHashSet<>(candidates);
            pool.removeAll(rejected);
            List<Sha256Hash> selected = selectForBeacon(pool, orderSettlement, beaconChainlength,
                    rewardParent, store, recorded, allowUnconfirmedParent, base);
            if (selected.isEmpty()) {
                ReferenceVerdicts.Result empty = evaluateForBeacon(List.of(), List.of(),
                        beaconChainlength, rewardParent, store, base, allowUnconfirmedParent);
                return new BeaconSettlement(List.of(), empty);
            }
            ReferenceVerdicts.Result verdict = evaluateForBeacon(selected, selected,
                    beaconChainlength, rewardParent, store, base, allowUnconfirmedParent);
            LinkedHashSet<Sha256Hash> newlyRejected = new LinkedHashSet<>();
            for (Sha256Hash hash : selected) {
                if (!verdict.isAccepted(hash)) {
                    newlyRejected.add(hash);
                }
            }
            if (newlyRejected.isEmpty()) {
                return new BeaconSettlement(new ArrayList<>(verdict.accepted()), verdict);
            }
            if (logger.isDebugEnabled()) {
                for (Sha256Hash hash : newlyRejected) {
                    logger.debug("Beacon reference {} vetoed at chainlength {} (vetoed={}, deferred={})",
                            hash, beaconChainlength, verdict.vetoed().contains(hash),
                            verdict.wasEvaluated(hash) && !verdict.isAccepted(hash));
                }
            }
            rejected.addAll(newlyRejected);
        }
    }

    /**
     * C1 (2026-12-06 review): validate the DECLARED reference set without
     * consulting node-local reachability. A beacon must not be marked Invalid
     * because an output it names was spent on a competing branch this node
     * happens to have applied.
     *
     * <p>Every conflict is decided from the beacon's own chain content:
     * <ul>
     *   <li>two references in the declared set spending the same output (visible
     *       from block content alone, grouped by {@link ConflictPoint});</li>
     *   <li>an input already spent by a different block that a beacon on the
     *       beacon's own {@code prevRewardHash} ancestry confirmed — the
     *       confirming beacon's {@code RewardInfo.blocks} is the membership
     *       proof, never this node's {@code confirmed} flag; and</li>
     *   <li>an input marked burned with {@link Sha256Hash#ZERO_HASH}, where the
     *       burn is visible through a bond whose {@code burned_by} is on that
     *       ancestry (a burn on a competing branch does not count).</li>
     * </ul>
     *
     * <p>A missing block/output is not a verdict: it raises
     * {@link VerificationException.MissingDependencyException} so the caller
     * retries. A store failure propagates as {@link BlockStoreException}.
     *
     * @return {@code true} when the declared set is conflict-free,
     *         {@code false} when it is provably invalid on the beacon's chain
     */
    public static boolean validateDeclared(Set<Sha256Hash> declared, Sha256Hash beaconPrevRewardHash,
            Sha256Hash beaconHash, BlockStoreInterface store) throws BlockStoreException {
        return validateDeclared(declared, beaconPrevRewardHash, beaconHash, store, false, null);
    }

    /** Validation-time variant for a candidate extending an unconfirmed parent. */
    public static boolean validateDeclaredForValidation(Set<Sha256Hash> declared,
            Sha256Hash beaconPrevRewardHash, Sha256Hash beaconHash, BlockStoreInterface store)
            throws BlockStoreException {
        return validateDeclared(declared, beaconPrevRewardHash, beaconHash, store, true, null);
    }

    /** Validation-time variant carrying the handler base for derived ancestry. */
    public static boolean validateDeclaredForValidation(Set<Sha256Hash> declared,
            Sha256Hash beaconPrevRewardHash, Sha256Hash beaconHash, BlockStoreInterface store,
            ServiceBase base) throws BlockStoreException {
        return validateDeclared(declared, beaconPrevRewardHash, beaconHash, store, true, base);
    }

    private static boolean validateDeclared(Set<Sha256Hash> declared, Sha256Hash beaconPrevRewardHash,
            Sha256Hash beaconHash, BlockStoreInterface store, boolean allowUnconfirmedParent,
            ServiceBase base) throws BlockStoreException {
        if (!allowUnconfirmedParent && ReferenceVerdicts.isValidationView(store)) {
            allowUnconfirmedParent = true;
            if (base == null) {
                base = ReferenceVerdicts.validationBaseOf(store);
            }
        }
        if (declared == null || declared.isEmpty()) {
            return true;
        }
        if (store == null) {
            throw new VerificationException.MissingDependencyException("settlement reference store unavailable");
        }
        List<BlockWrap> wraps = new ArrayList<>();
        Map<Sha256Hash, Block> byHash = new HashMap<>();
        // Load branch-recorded outcomes BEFORE any body read so a recorded
        // accepted/vetoed reference is never loaded through getBlockWrap on a
        // pruned node. Strict confirmation treats a missing summary at a
        // confirmed parent, or an unconfirmed parent with declared references,
        // as missing state and DEFERS. Validation derives an unconfirmed
        // parent's own outcomes from its confirmed ancestry so the candidate
        // sees the same branch position as a node where the parent is confirmed.
        ReferenceVerdicts.BranchRecorded recorded = allowUnconfirmedParent
                ? ReferenceVerdicts.recordedOnBranchForValidation(store, beaconPrevRewardHash, base)
                : ReferenceVerdicts.recordedOnBranch(store, beaconPrevRewardHash);
        for (Sha256Hash hash : declared) {
            if (hash == null) {
                return false;
            }
            if (recorded != null && recorded.isDecided(hash)) {
                continue;
            }
            BlockWrap wrap = store.getBlockWrap(hash);
            if (wrap == null) {
                throw new VerificationException.MissingDependencyException(
                        "settlement reference block unavailable " + hash);
            }
            wraps.add(wrap);
            byHash.put(hash, wrap.getBlock());
        }

        // Intra-set conflicts are a pure function of the declared block
        // content: two different blocks naming the same conflict point can
        // never both settle.
        Map<ConflictPoint, Sha256Hash> conflictOwner = new HashMap<>();
        for (BlockWrap wrap : wraps) {
            for (ConflictCandidate candidate : wrap.toConflictCandidates()) {
                Sha256Hash previous = conflictOwner.putIfAbsent(candidate.getConflictPoint(), wrap.getBlockHash());
                if (previous != null && !previous.equals(wrap.getBlockHash())) {
                    return false;
                }
            }
        }

        // Every outpoint the declared set claims, with the block that claims
        // it. Two declared blocks claiming one outpoint is an intra-set
        // conflict, visible from content alone.
        Map<TransactionOutPoint, Sha256Hash> claimed = new HashMap<>();
        for (Block referenced : byHash.values()) {
            if (referenced == null || referenced.getTransactions() == null) {
                return false;
            }
            for (Transaction tx : referenced.getTransactions()) {
                if (tx.isCoinBase() || tx.getInputs() == null) {
                    continue;
                }
                for (TransactionInput input : tx.getInputs()) {
                    TransactionOutPoint outpoint = input.getOutpoint();
                    if (outpoint == null) {
                        continue;
                    }
                    Sha256Hash previous = claimed.putIfAbsent(outpoint, referenced.getHash());
                    if (previous != null && !previous.equals(referenced.getHash())) {
                        return false;
                    }
                }
            }
        }
        if (claimed.isEmpty()) {
            return true;
        }

        // Branch scope: only blocks a beacon on this beacon's own reward
        // ancestry confirmed can conflict. The walk is bounded to the same
        // window settlement references live in (above the CHAINLENGTH_CUTOFF
        // height cutoff), so validation stays O(window), not O(history).
        Set<Sha256Hash> confirmedOnAncestry = confirmedBlocksOnAncestry(beaconPrevRewardHash, store,
                NetworkParameters.CHAINLENGTH_CUTOFF, -1L, base, allowUnconfirmedParent);

        Map<TransactionOutPoint, Boolean> burnChecked = new HashMap<>();
        for (Map.Entry<TransactionOutPoint, Sha256Hash> entry : claimed.entrySet()) {
            TransactionOutPoint outpoint = entry.getKey();
            Sha256Hash referenced = entry.getValue();
            UTXO output = store.getTransactionOutput(outpoint.getBlockHash(), outpoint.getTxHash(),
                    outpoint.getIndex());
            if (output == null) {
                throw new VerificationException.MissingDependencyException(
                        "referenced input output unavailable " + outpoint);
            }
            // R-4 (2026-12-15 review): a settled set must be closed under its
            // funding blocks. A block may only spend an output whose source
            // block is either in this same declared set or already confirmed on
            // this beacon's ancestry; otherwise the set can spend an output
            // that never confirms (creating value / double spending it later).
            Sha256Hash fundingBlock = outpoint.getBlockHash();
            // A self-referential outpoint is not a funding dependency; ordinary
            // transaction validation rejects it. Test fixtures and legacy
            // coinbase-shaped blocks use this shape, and treating the block as
            // its own funding source would reject the whole beacon.
            if (fundingBlock != null && !fundingBlock.equals(referenced)
                    && !declared.contains(fundingBlock)
                    && !fundingConfirmedOnAncestry(fundingBlock, beaconPrevRewardHash,
                            store, base, allowUnconfirmedParent)) {
                return false;
            }
            Sha256Hash spender = output.getSpenderBlockHash();
            if (spender == null || spender.equals(referenced)
                    || (beaconHash != null && spender.equals(beaconHash))) {
                continue;
            }
            if (Sha256Hash.ZERO_HASH.equals(spender)) {
                // A burn only invalidates this beacon when the burning block is
                // on this beacon's ancestry. The bond row carries that branch
                // identity; a non-bond marker has no branch identity and is
                // treated as a burn (it is only written while applying a
                // confirmed block).
                Boolean visible = burnChecked.get(outpoint);
                if (visible == null) {
                    visible = burnVisibleOnAncestry(outpoint, beaconPrevRewardHash, store);
                    burnChecked.put(outpoint, visible);
                }
                if (visible) {
                    return false;
                }
                continue;
            }
            if (byHash.containsKey(spender) || confirmedOnAncestry.contains(spender)) {
                return false;
            }
            // N1 (2026-12-14 review): the 40-beacon window above cannot see an
            // older spender. The durable, branch-scoped spend index can. A spent
            // output with no index row is missing state, not a pass.
            List<BlockStoreInterface.SpendIndexEntry> indexRows = store.getSpendIndexes(
                    outpoint.getBlockHash(), outpoint.getTxHash(), outpoint.getIndex());
            if (indexRows == null || indexRows.isEmpty()) {
                throw new VerificationException.MissingDependencyException(
                        "spend index has no row for a confirmed spend " + outpoint);
            }
            for (BlockStoreInterface.SpendIndexEntry idxEntry : indexRows) {
                if (idxEntry.confirmingBeaconHash() == null) {
                    throw new VerificationException.MissingDependencyException(
                            "spend-index row has no confirming beacon for " + outpoint);
                }
                if (confirmedOnAncestry(idxEntry.confirmingBeaconHash(), beaconPrevRewardHash, -1L,
                        store, base, allowUnconfirmedParent)) {
                    return false;
                }
            }
        }

        // The store's single spender row is an index, not the branch truth: a
        // node that saw a different spender must still reject a block whose
        // output was spent by a block THIS ancestry confirmed. Re-scan the
        // confirmed block content for the same outpoints.
        Map<Sha256Hash, Boolean> scanned = new HashMap<>();
        for (Sha256Hash confirmed : confirmedOnAncestry) {
            if (confirmed == null || confirmed.equals(beaconHash)
                    || scanned.put(confirmed, Boolean.TRUE) != null) {
                continue;
            }
            if (store.isBlockPruned(confirmed)) {
                // Branch-derived spend rows/spend index cover a pruned body;
                // additional body validation is not possible or required.
                continue;
            }
            BlockWrap wrap = store.getBlockWrap(confirmed);
            if (wrap == null) {
                throw new VerificationException.MissingDependencyException(
                        "ancestry-confirmed block unavailable " + confirmed);
            }
            Block block = wrap.getBlock();
            if (block == null || block.getTransactions() == null) {
                continue;
            }
            for (Transaction tx : block.getTransactions()) {
                if (tx.isCoinBase() || tx.getInputs() == null) {
                    continue;
                }
                for (TransactionInput input : tx.getInputs()) {
                    TransactionOutPoint outpoint = input.getOutpoint();
                    if (outpoint == null) {
                        continue;
                    }
                    Sha256Hash owner = claimed.get(outpoint);
                    if (owner != null && !owner.equals(confirmed)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * H-1/H-2 (2026-12-17 review): the source block of a claimed outpoint must
     * be a chain fact on the beacon's own reward ancestry. This is decided from
     * the durable, branch-scoped confirmation index ({@code blocks.confirmingbeacon}),
     * never from this node's {@code outputs.confirmed} flag: two nodes with
     * different local histories must return the same verdict.
     *
     * <p>A pruned source still has its confirmation row, so it gets a
     * deterministic answer. Only a pruned source with no index row is missing
     * state, and that defers instead of guessing.</p>
     */
    private static boolean fundingConfirmedOnAncestry(Sha256Hash sourceHash, Sha256Hash anchorHash,
            BlockStoreInterface store, ServiceBase base, boolean allowUnconfirmedParent)
            throws BlockStoreException {
        if (sourceHash == null || anchorHash == null) {
            return false;
        }
        Block source = store.get(sourceHash);
        if (source != null && source.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
            return true; // genesis is always a chain fact
        }

        // 1. Durable confirmation index: the beacon that confirmed the source.
        //    A beacon on this anchor's reward ancestry proves the source is a
        //    chain fact here; a beacon on a competing branch does not.
        Sha256Hash confirmingBeacon = store.getConfirmingBeacon(sourceHash);
        if (confirmingBeacon != null && confirmedOnAncestry(confirmingBeacon, anchorHash, -1L, store,
                base, allowUnconfirmedParent)) {
            return true;
        }

        // 2. Derive the fact from the anchor's own recorded beacon sets. The
        //    source position is itself a branch fact; never bound the walk
        //    with a node-local BlockEvaluation.chainlength.
        try {
            if (confirmedOnAncestry(sourceHash, anchorHash, -1L, store, base,
                    allowUnconfirmedParent)) {
                return true;
            }
        } catch (VerificationException.MissingDependencyException e) {
            if (!store.isBlockPruned(sourceHash)) {
                throw e;
            }
            // Pruned source with no index row: fall through to the verdict.
        }

        // 3. No confirmation on this ancestry. A pruned source without a
        //    durable row cannot be resolved from content, so defer; an
        //    unpruned source that this ancestry never confirmed is invalid.
        if (store.isBlockPruned(sourceHash)) {
            throw new VerificationException.MissingDependencyException(
                    "funding source confirmation is not provable for pruned block " + sourceHash);
        }
        return false;
    }

    /**
     * True when {@code beaconHash} is on {@code anchorHash}'s reward ancestry at
     * or below {@code positionBound}. {@code positionBound} is the highest
     * allowed position, so a boundary above it is not visible; the ancestry walk
     * itself is bounded by the boundary's OWN chainlength. Passing the bound as
     * the walk's stop-below value instead inverted the answer for every earlier
     * epoch's leak (2026-12-12 review).
     *
     * <p>Resolving the boundary's position and walking the ancestry use the
     * {@code txreward} link when a beacon's bytes have been pruned, so a
     * {@code fullpruned} node still reaches a verdict instead of deferring
     * forever.
     */
    public static boolean beaconConfirmedOnAncestryAtOrBelow(Sha256Hash beaconHash,
            Sha256Hash anchorHash, long positionBound, BlockStoreInterface store)
            throws BlockStoreException {
        if (beaconHash == null || anchorHash == null || store == null) {
            return false;
        }
        long beaconChainlength = cachedRewardChainlength(beaconHash, store);
        if (positionBound >= 0 && beaconChainlength > positionBound) {
            return false;
        }
        // Canonical fast path: the hash that is the confirmed beacon at its own
        // chainlength is on the confirmed chain, so when the anchor is also the
        // confirmed beacon at its chainlength the ancestry question is answered
        // by two indexed rows. Without this, every inactivity-leak boundary
        // re-walked the full reward chain from the anchor (thousands of steps
        // per boundary, from several hot threads at once).
        if (canonicalBeaconAncestry(beaconHash, beaconChainlength, anchorHash, store)) {
            return true;
        }
        return beaconOnAncestry(beaconHash, anchorHash, beaconChainlength, store);
    }

    /**
     * R-6: true only when both hashes are the confirmed beacon at their own
     * reward chainlength. The check is conservative: any missing row or
     * non-canonical hash falls back to the full walk, which produces the real
     * dependency error. The confirmed row is looked up for a given height, so
     * this never invents ancestry between two branches.
     */
    private static boolean canonicalBeaconAncestry(Sha256Hash candidateBeacon, long candidateChainlength,
            Sha256Hash anchorHash, BlockStoreInterface store) throws BlockStoreException {
        if (candidateBeacon == null || anchorHash == null || candidateChainlength < 0) {
            return false;
        }
        if (candidateBeacon.equals(anchorHash)) {
            return true;
        }
        AncestryProof proof = new AncestryProof(candidateBeacon, anchorHash);
        if (CANONICAL_ANCESTRY_CACHE.contains(proof)) {
            return true;
        }
        long anchorChainlength = cachedRewardChainlength(anchorHash, store);
        if (anchorChainlength < candidateChainlength) {
            return false;
        }
        // The anchor being validated is usually a NEW beacon whose reward parent
        // is the canonical head, so it has no confirmed row of its own yet. Walk
        // its reward links back only until they meet the confirmed canonical
        // chain; every candidate canonical beacon at or below that height is an
        // ancestor. Cache that meeting height per anchor: validation reads the
        // leak boundaries repeatedly from several prewarm threads.
        long canonicalAnchorHeight = canonicalAnchorConfirmedHeight(anchorHash, anchorChainlength, store);
        if (canonicalAnchorHeight < candidateChainlength) {
            return false;
        }
        net.bigtai.core.TXReward candidateRow = store
                .getRewardConfirmedAtHeight(candidateChainlength);
        boolean proven = candidateRow != null
                && candidateBeacon.equals(candidateRow.getBlockHash());
        if (proven) {
            // Ancestry is a pure chain-content fact: the reward links between
            // two blocks never change, so a proven pair stays proven even if a
            // later reorg replaces the canonical beacon at either height.
            if (CANONICAL_ANCESTRY_CACHE.size() >= CANONICAL_ANCESTRY_CACHE_MAX) {
                CANONICAL_ANCESTRY_CACHE.clear();
            }
            CANONICAL_ANCESTRY_CACHE.add(proof);
        }
        return proven;
    }

    /**
     * Highest reward height on {@code anchorHash}'s own ancestry whose block is
     * still the confirmed beacon at that height. A confirmed anchor answers with
     * its own height; an unconfirmed beacon (the candidate block being validated,
     * or a prefetched descendant of the confirmed head) walks back through its
     * reward links only a bounded number of steps until it reaches the confirmed
     * chain. Returns -1 when no such ancestor is provable, leaving the caller to
     * fall back to the full walk.
     */
    private static long canonicalAnchorConfirmedHeight(Sha256Hash anchorHash, long anchorChainlength,
            BlockStoreInterface store) throws BlockStoreException {
        Long cached = CANONICAL_ANCHOR_HEIGHT_CACHE.get(anchorHash);
        if (cached != null) {
            return cached;
        }
        Sha256Hash cursor = anchorHash;
        long cursorChainlength = anchorChainlength;
        for (int steps = 0; steps < MAX_CANONICAL_ANCHOR_BACKTRACK
                && cursor != null && cursorChainlength >= 0; steps++) {
            net.bigtai.core.TXReward row = store.getRewardConfirmedAtHeight(cursorChainlength);
            if (row != null && cursor.equals(row.getBlockHash())) {
                if (CANONICAL_ANCHOR_HEIGHT_CACHE.size() >= CANONICAL_ANCESTRY_CACHE_MAX) {
                    CANONICAL_ANCHOR_HEIGHT_CACHE.clear();
                }
                CANONICAL_ANCHOR_HEIGHT_CACHE.putIfAbsent(anchorHash, cursorChainlength);
                return cursorChainlength;
            }
            try {
                RewardStep step = rewardStep(cursor, store);
                if (step.terminal()) {
                    return -1L;
                }
                cursor = step.prevRewardHash();
                if (cursor == null || Sha256Hash.ZERO_HASH.equals(cursor)) {
                    return -1L;
                }
                cursorChainlength = cachedRewardChainlength(cursor, store);
            } catch (BlockStoreException | VerificationException e) {
                // Let the full walk raise the real missing-dependency error.
                return -1L;
            }
        }
        return -1L;
    }

    private record AncestryProof(Sha256Hash candidate, Sha256Hash anchor) {
    }

    private static final Set<AncestryProof> CANONICAL_ANCESTRY_CACHE =
            ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<Sha256Hash, Long> CANONICAL_ANCHOR_HEIGHT_CACHE =
            new ConcurrentHashMap<>();
    private static final int MAX_CANONICAL_ANCHOR_BACKTRACK = 4_096;
    private static final int CANONICAL_ANCESTRY_CACHE_MAX = 50_000;

    /** Reward chainlength using the memoized step when already resolved. */
    private static long cachedRewardChainlength(Sha256Hash beaconHash, BlockStoreInterface store)
            throws BlockStoreException {
        RewardStep cached = REWARD_STEP_CACHE.get(beaconHash);
        if (cached != null && !cached.terminal()) {
            return cached.chainlength();
        }
        Long fast = FAST_REWARD_LENGTH_CACHE.get(beaconHash);
        if (fast != null) {
            return fast;
        }
        long resolved = beaconRewardChainlength(beaconHash, store);
        if (resolved >= 0) {
            // Reward chainlength of a beacon is immutable once assigned.
            if (FAST_REWARD_LENGTH_CACHE.size() >= CANONICAL_ANCESTRY_CACHE_MAX) {
                FAST_REWARD_LENGTH_CACHE.clear();
            }
            FAST_REWARD_LENGTH_CACHE.putIfAbsent(beaconHash, resolved);
        }
        return resolved;
    }

    private static final ConcurrentHashMap<Sha256Hash, Long> FAST_REWARD_LENGTH_CACHE =
            new ConcurrentHashMap<>();

    /** The beacon's own reward-chainlength, from its header or the txreward row. */
    private static long beaconRewardChainlength(Sha256Hash beaconHash, BlockStoreInterface store)
            throws BlockStoreException {
        Block beacon = store.get(beaconHash);
        if (beacon != null) {
            if (beacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return 0L;
            }
            try {
                RewardInfo reward = new RewardInfo()
                        .parseChecked(beacon.getTransactions().get(0).getData());
                if (reward != null && reward.getChainlength() >= 0) {
                    return reward.getChainlength();
                }
            } catch (Exception ignored) {
                // fall through to the durable reward row
            }
        }
        long stored = store.getRewardChainLength(beaconHash);
        if (stored < 0) {
            throw new VerificationException.MissingDependencyException(
                    "reward ancestry block unavailable " + beaconHash);
        }
        return stored;
    }

    /**
     * True when {@code blockHash} was confirmed by a beacon on (or is itself)
     * {@code anchorHash}'s reward ancestry. Pure chain content: the walk parses
     * {@code RewardInfo} only, so this node's {@code confirmed} flag and local
     * chainlength never decide it. Missing chain data is retryable.
     */
    public static boolean confirmedOnAncestry(Sha256Hash blockHash, Sha256Hash anchorHash,
            BlockStoreInterface store) throws BlockStoreException {
        return confirmedOnAncestry(blockHash, anchorHash, -1L, store);
    }

    /**
     * H4 (2026-12-09 review): {@code stopBelowChainlength} bounds the walk. A
     * block confirmed at chainlength {@code L} cannot be referenced by a beacon
     * below {@code L}, so once the cursor beacon's own chainlength drops below
     * that bound the answer is already known. A negative bound keeps the
     * unbounded, result-identical walk.
     */
    public static boolean confirmedOnAncestry(Sha256Hash blockHash, Sha256Hash anchorHash,
            long stopBelowChainlength, BlockStoreInterface store) throws BlockStoreException {
        boolean allowUnconfirmedParent = ReferenceVerdicts.isValidationView(store);
        ServiceBase base = allowUnconfirmedParent ? ReferenceVerdicts.validationBaseOf(store) : null;
        return confirmedOnAncestry(blockHash, anchorHash, stopBelowChainlength, store, base,
                allowUnconfirmedParent);
    }

    private static boolean confirmedOnAncestry(Sha256Hash blockHash, Sha256Hash anchorHash,
            long stopBelowChainlength, BlockStoreInterface store, ServiceBase base,
            boolean allowUnconfirmedParent) throws BlockStoreException {
        if (!allowUnconfirmedParent && ReferenceVerdicts.isValidationView(store)) {
            allowUnconfirmedParent = true;
            if (base == null) {
                base = ReferenceVerdicts.validationBaseOf(store);
            }
        }
        if (blockHash == null || anchorHash == null || store == null) {
            return false;
        }
        if (blockHash.equals(anchorHash)) {
            return true;
        }
        // R-6 (2026-12-15 review): the common case is a canonical beacon on a
        // canonical anchor. Two O(1) reward-row reads answer it, instead of
        // walking one beacon at a time all the way back (which eventually hits
        // the 200k-step give-up and defers every active-set read).
        try {
            long candidateChainlength = beaconRewardChainlength(blockHash, store);
            long anchorChainlength = beaconRewardChainlength(anchorHash, store);
            if (candidateChainlength >= 0 && anchorChainlength >= candidateChainlength) {
                net.bigtai.core.TXReward candidateRow = store
                        .getRewardConfirmedAtHeight(candidateChainlength);
                net.bigtai.core.TXReward anchorRow = store.getRewardConfirmedAtHeight(anchorChainlength);
                if (candidateRow != null && anchorRow != null
                        && blockHash.equals(candidateRow.getBlockHash())
                        && anchorHash.equals(anchorRow.getBlockHash())) {
                    return true;
                }
            }
        } catch (Exception e) {
            // Fall through to the full walk, which raises the real dependency.
        }
        Block candidate = store.get(blockHash);
        if (candidate == null) {
            throw new VerificationException.MissingDependencyException(
                    "ancestry candidate block unavailable " + blockHash);
        }
        if (candidate.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            return beaconOnAncestry(blockHash, anchorHash, stopBelowChainlength, store);
        }
        return confirmedBlocksOnAncestry(anchorHash, store, Integer.MAX_VALUE, stopBelowChainlength,
                base, allowUnconfirmedParent).contains(blockHash);
    }

    /**
     * VAL-7 (review 2026-12-05): the reward-chainlength of the beacon on
     * {@code anchorHash}'s ancestry that confirmed {@code blockHash} (or the
     * block itself when it is a beacon on that ancestry), or {@code -1} when
     * this ancestry never confirmed it. This is a chain fact; the local
     * {@code blocks.chainlength}/confirmed row is not consulted.
     */
    public static long confirmationChainlengthOnAncestry(Sha256Hash blockHash, Sha256Hash anchorHash,
            BlockStoreInterface store) throws BlockStoreException {
        return confirmationChainlengthOnAncestry(blockHash, anchorHash, -1L, store);
    }

    /**
     * Bounded variant: a block positioned at {@code blockPosition} can only be
     * confirmed by a beacon ABOVE it, so the walk stops once the cursor drops to
     * or below that position (a negative bound keeps the unbounded walk).
     */
    public static long confirmationChainlengthOnAncestry(Sha256Hash blockHash, Sha256Hash anchorHash,
            long blockPosition, BlockStoreInterface store) throws BlockStoreException {
        if (blockHash == null || anchorHash == null || store == null) {
            return -1L;
        }
        Sha256Hash cursor = anchorHash;
        Set<Sha256Hash> visited = new LinkedHashSet<>();
        boolean allowUnconfirmedParent = ReferenceVerdicts.isValidationView(store);
        ServiceBase base = allowUnconfirmedParent ? ReferenceVerdicts.validationBaseOf(store) : null;
        while (cursor != null && visited.add(cursor)) {
            Block beacon = store.get(cursor);
            if (beacon == null) {
                throw new VerificationException.MissingDependencyException(
                        "reward ancestry block unavailable " + cursor);
            }
            if (beacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return blockHash.equals(cursor) ? 0L : -1L;
            }
            RewardInfo reward;
            try {
                reward = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            } catch (Exception e) {
                throw new VerificationException.MissingDependencyException(
                        "reward ancestry header unreadable " + cursor);
            }
            if (reward == null) {
                throw new VerificationException.MissingDependencyException(
                        "reward ancestry header unreadable " + cursor);
            }
            if (blockHash.equals(cursor)) {
                return reward.getChainlength();
            }
            if (reward.getBlocks() != null && reward.getBlocks().contains(blockHash)
                    && acceptedReferencesForWalk(store, cursor, reward.getBlocks(), base,
                            allowUnconfirmedParent).contains(blockHash)) {
                return reward.getChainlength();
            }
            if (blockPosition >= 0 && reward.getChainlength() >= 0 && reward.getChainlength() <= blockPosition) {
                return -1L; // below the block's own position: nothing lower can confirm it
            }
            cursor = reward.getPrevRewardHash();
        }
        return -1L;
    }

    /**
     * The hashes of blocks the beacons on {@code anchorHash}'s reward ancestry
     * (including the anchor itself) confirmed. Each beacon's
     * {@code RewardInfo.blocks} is the only input, so the answer is a chain
     * fact. {@code maxBeacons} bounds the walk; reaching the bound is clean
     * termination (references outside the settlement window cannot conflict).
     */
    public static Set<Sha256Hash> confirmedBlocksOnAncestry(Sha256Hash anchorHash, BlockStoreInterface store,
            int maxBeacons) throws BlockStoreException {
        return confirmedBlocksOnAncestry(anchorHash, store, maxBeacons, -1L);
    }

    /**
     * H4: stop once the walked beacon's chainlength drops below
     * {@code stopBelowChainlength}. A lower beacon cannot confirm a block at or
     * above that position, so the extra history is irrelevant (and was the
     * per-burned-bond walk-to-genesis cost).
     */
    public static Set<Sha256Hash> confirmedBlocksOnAncestry(Sha256Hash anchorHash, BlockStoreInterface store,
            int maxBeacons, long stopBelowChainlength) throws BlockStoreException {
        boolean allowUnconfirmedParent = ReferenceVerdicts.isValidationView(store);
        ServiceBase base = allowUnconfirmedParent ? ReferenceVerdicts.validationBaseOf(store) : null;
        return confirmedBlocksOnAncestry(anchorHash, store, maxBeacons, stopBelowChainlength, base,
                allowUnconfirmedParent);
    }

    private static Set<Sha256Hash> confirmedBlocksOnAncestry(Sha256Hash anchorHash,
            BlockStoreInterface store, int maxBeacons, long stopBelowChainlength, ServiceBase base,
            boolean allowUnconfirmedParent) throws BlockStoreException {
        if (!allowUnconfirmedParent && ReferenceVerdicts.isValidationView(store)) {
            allowUnconfirmedParent = true;
            if (base == null) {
                base = ReferenceVerdicts.validationBaseOf(store);
            }
        }
        Set<Sha256Hash> confirmed = new LinkedHashSet<>();
        if (anchorHash == null || store == null || maxBeacons <= 0) {
            return confirmed;
        }
        Sha256Hash cursor = anchorHash;
        Set<Sha256Hash> visited = new LinkedHashSet<>();
        int walked = 0;
        while (cursor != null && visited.add(cursor) && walked < maxBeacons) {
            walked++;
            Block beacon = store.get(cursor);
            if (beacon == null) {
                throw new VerificationException.MissingDependencyException(
                        "reward ancestry block unavailable " + cursor);
            }
            if (beacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                break;
            }
            RewardInfo reward;
            try {
                reward = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            } catch (Exception e) {
                throw new VerificationException.MissingDependencyException(
                        "reward ancestry header unreadable " + cursor);
            }
            if (reward == null) {
                throw new VerificationException.MissingDependencyException(
                        "reward ancestry header unreadable " + cursor);
            }
            if (stopBelowChainlength >= 0 && reward.getChainlength() >= 0
                    && reward.getChainlength() < stopBelowChainlength) {
                break; // a lower beacon cannot confirm the block at/above the bound
            }
            // Only blocks this ancestry CONFIRMED. The beacon itself is not a
            // settlement reference (beacon-on-ancestry has its own walk).
            if (reward.getBlocks() != null) {
                confirmed.addAll(acceptedReferencesForWalk(store, cursor, reward.getBlocks(),
                        base, allowUnconfirmedParent));
            }
            cursor = reward.getPrevRewardHash();
        }
        if (walked >= maxBeacons && cursor != null && !visited.contains(cursor)) {
            // Bound reached before genesis: that is the intended window edge.
            // Do not treat it as missing data.
            return confirmed;
        }
        return confirmed;
    }

    /** True when {@code candidateBeacon} is {@code anchor}'s reward ancestor (content walk). */
    static boolean beaconOnAncestry(Sha256Hash candidateBeacon, Sha256Hash anchor, BlockStoreInterface store)
            throws BlockStoreException {
        return beaconOnAncestry(candidateBeacon, anchor, -1L, store);
    }

    /** H4: bounded form; see {@link #confirmedOnAncestry(Sha256Hash, Sha256Hash, long, BlockStoreInterface)}. */
    static boolean beaconOnAncestry(Sha256Hash candidateBeacon, Sha256Hash anchor,
            long stopBelowChainlength, BlockStoreInterface store) throws BlockStoreException {
        if (candidateBeacon == null || anchor == null) {
            return false;
        }
        if (candidateBeacon.equals(anchor)) {
            return true;
        }
        // R-6 canonical fast path (see canonicalBeaconAncestry). A stop bound
        // at or below the candidate's chainlength still admits the candidate;
        // a higher bound must keep the bounded walk's early-exit semantics.
        try {
            long candidateChainlength = cachedRewardChainlength(candidateBeacon, store);
            if (stopBelowChainlength < 0 || candidateChainlength + 1 >= stopBelowChainlength) {
                if (canonicalBeaconAncestry(candidateBeacon, candidateChainlength, anchor, store)) {
                    return true;
                }
            }
        } catch (BlockStoreException | VerificationException e) {
            // Fall through to the full walk, which raises the real dependency.
        }
        Sha256Hash cursor = anchor;
        Set<Sha256Hash> visited = new LinkedHashSet<>();
        while (cursor != null && visited.add(cursor)) {
            if (cursor.equals(candidateBeacon)) {
                return true;
            }
            RewardStep step = rewardStep(cursor, store);
            if (step.terminal()) {
                return false;
            }
            if (stopBelowChainlength >= 0 && step.chainlength() >= 0
                    && step.chainlength() < stopBelowChainlength) {
                return false; // a lower beacon cannot confirm the candidate
            }
            cursor = step.prevRewardHash();
            if (visited.size() > 200_000) {
                throw new VerificationException.MissingDependencyException(
                        "reward ancestry walk exceeded its bound for " + candidateBeacon);
            }
        }
        return false;
    }

    /** One reward-chain step, read from the block header or its durable txreward row. */
    public record RewardStep(long chainlength, Sha256Hash prevRewardHash, boolean terminal) {
    }

    /**
     * Reward-chain steps are immutable chain facts keyed by block hash: the
     * beacon header's RewardInfo and the durable txreward row for a given hash
     * never change. Finality/leak/stake folds repeatedly walk the same reward
     * ancestry from each hot thread (API reads, connect, bridge poll, P2P);
     * without memoizing one step each walk pays a full block-row read per
     * ancestor, which on a small host turns into thousands of DB queries per
     * call and starves the API. Successful steps only; misses and transient
     * errors are never cached.
     */
    private static final ConcurrentHashMap<Sha256Hash, RewardStep> REWARD_STEP_CACHE =
            new ConcurrentHashMap<>();
    private static final int REWARD_STEP_CACHE_MAX = 100_000;

    /** Clears the memoized reward-chain steps. Test isolation only. */
    public static void clearRewardStepCacheForTest() {
        REWARD_STEP_CACHE.clear();
        CANONICAL_ANCESTRY_CACHE.clear();
        CANONICAL_ANCHOR_HEIGHT_CACHE.clear();
        FAST_REWARD_LENGTH_CACHE.clear();
    }

    /**
     * Resolves one reward-chain step. A pruned/archived beacon has no block
     * bytes but keeps its {@code txreward} row, which is the same chain fact;
     * using it here prevents a {@code fullpruned} node from deferring forever on
     * a boundary it has deliberately pruned.
     */
    public static RewardStep rewardStep(Sha256Hash cursor, BlockStoreInterface store)
            throws BlockStoreException {
        RewardStep cached = REWARD_STEP_CACHE.get(cursor);
        if (cached != null) {
            return cached;
        }
        RewardStep step = resolveRewardStep(cursor, store);
        if (REWARD_STEP_CACHE.size() >= REWARD_STEP_CACHE_MAX) {
            REWARD_STEP_CACHE.clear();
        }
        RewardStep raced = REWARD_STEP_CACHE.putIfAbsent(cursor, step);
        return raced != null ? raced : step;
    }

    private static RewardStep resolveRewardStep(Sha256Hash cursor, BlockStoreInterface store)
            throws BlockStoreException {
        Block beacon = store.get(cursor);
        if (beacon != null) {
            if (beacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return new RewardStep(0L, null, true);
            }
            RewardInfo reward = null;
            try {
                reward = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            } catch (Exception ignored) {
                // fall through to the durable reward row
            }
            if (reward != null) {
                return new RewardStep(reward.getChainlength(), reward.getPrevRewardHash(), false);
            }
        }
        long stored = store.getRewardChainLength(cursor);
        if (stored < 0) {
            throw new VerificationException.MissingDependencyException(
                    "reward ancestry block unavailable " + cursor);
        }
        Sha256Hash prev = store.getRewardPrevBlockHash(cursor);
        if (prev == null) {
            if (stored == 0L) {
                return new RewardStep(0L, null, true);
            }
            throw new VerificationException.MissingDependencyException(
                    "reward ancestry link unavailable " + cursor);
        }
        return new RewardStep(stored, prev, false);
    }

    /**
     * Whether the burn marker on this outpoint is visible on {@code anchor}'s
     * ancestry. A bond records the burning block in {@code burned_by}; a burn
     * on a competing branch is not visible here. Non-bond markers carry no
     * branch identity and are treated as visible (they are written only while
     * applying a confirmed block).
     */
    private static boolean burnVisibleOnAncestry(TransactionOutPoint outpoint, Sha256Hash anchor,
            BlockStoreInterface store) throws BlockStoreException {
        net.bigtai.core.StakeBond bond = store.getStakeBondByOutput(outpoint.getBlockHash(),
                outpoint.getTxHash(), outpoint.getIndex());
        if (bond == null) {
            // VAL-N9 (2026-12-15 review): a missing bond row is missing state,
            // not proof that the burn is on every branch. Defer.
            throw new VerificationException.MissingDependencyException(
                    "burn bond row is unavailable for " + outpoint);
        }
        if (bond.getBurnedAt() < 0 && bond.getBurnedBy() == null) {
            return false; // not burned here
        }
        if (bond.getBurnedBy() == null) {
            // A legacy burn without a branch identity cannot be attributed to
            // this ancestry; defer instead of rejecting the beacon everywhere.
            throw new VerificationException.MissingDependencyException(
                    "burn branch identity is missing for " + outpoint);
        }
        for (Sha256Hash burnedBy : net.bigtai.server.service.StakeService.burnAncestry(bond, store)) {
            if (burnedBy != null && (burnedBy.equals(anchor)
                    || confirmedOnAncestry(burnedBy, anchor, store))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Select the blocks a reward chain settles on an ORDER chain.
     *
     * <p>References are walked in deterministic block-hash order and at most
     * {@value #MAX_PER_CYCLE} ELIGIBLE blocks are selected. An order-open block
     * may only settle once the value that funds it is already final: every
     * input's source block must have been confirmed by an EARLIER beacon (a
     * lower reward chainlength). A funding block that is merely referenced by
     * this same beacon, or that is unconfirmed anywhere, defers the order — it
     * is skipped and does NOT consume a slot, so the funding transfer (even if
     * it ranks later) can confirm in this beacon and the order settles in the
     * next one. Slicing the first 40 and removing deferred orders afterwards
     * could return an empty set and re-reference the same blocks forever.</p>
     *
     * <p>The same rule applies to TRANSFER blocks: a transfer is deferred until
     * its own sources were confirmed by an earlier beacon. A transfer must not
     * confirm while a source is pending and can still be vetoed; otherwise the
     * confirmed child would later be accepted as final funding.</p>
     *
     * <p>This is deliberately stricter than "settle them together". Generating
     * the virtual payout happens during solidification, before the referenced
     * blocks are confirmed and before their pre-confirm vetoes run; if the
     * order depended on one of those blocks, a later veto could invalidate a
     * payout that was already written. Requiring earlier confirmation removes
     * that window, so virtual generation, confirmation and reversal all see
     * the same funding state. A veto anywhere in the chain leaves a block
     * unconfirmed, so the dependent order is deferred as well.</p>
     *
     * <p>Deferral is transitive: a deferred order is unconfirmed, so any order
     * that spends its output fails the same check and is deferred too.</p>
     */
    public static List<Sha256Hash> select(Set<Sha256Hash> refs, BlockStoreInterface store, long beaconChainlength)
            throws BlockStoreException {
        return select(refs, store, beaconChainlength, null);
    }

    /**
     * C1/H-b (latest review): the same selection, scoped to the beacon's own
     * reward ancestry. With an {@code anchorHash} the "already confirmed" and
     * "funding confirmed earlier" facts come from the {@code RewardInfo.blocks}
     * of the beacons walked back from the anchor, never from this node's
     * {@code confirmed}/{@code chainlength} columns. Every node therefore
     * settles the same ORDER subset for the same beacon.
     */
    public static List<Sha256Hash> select(Set<Sha256Hash> refs, BlockStoreInterface store, long beaconChainlength,
            Sha256Hash anchorHash) throws BlockStoreException {
        return select(refs, store, beaconChainlength, anchorHash, null, false);
    }

    private static List<Sha256Hash> select(Set<Sha256Hash> refs, BlockStoreInterface store,
            long beaconChainlength, Sha256Hash anchorHash, ServiceBase base,
            boolean allowUnconfirmedParent) throws BlockStoreException {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        List<Sha256Hash> ordered = new ArrayList<>(refs);
        ordered.sort(BY_HASH);

        LinkedHashSet<Sha256Hash> accepted = new LinkedHashSet<>();
        Caches caches = new Caches();
        AncestryIndex ancestry = anchorHash == null ? null
                : AncestryIndex.build(anchorHash, store, NetworkParameters.CHAINLENGTH_CUTOFF,
                        base, allowUnconfirmedParent);

        // Walk references in deterministic hash order and take eligible blocks
        // until the bound is full. A deferred order does NOT consume a slot:
        // its funding transfer (which may rank later) can then confirm first,
        // and the order settles in a later beacon. Taking the first 40 and
        // removing ineligible orders afterwards could return an empty set and
        // re-reference the same blocks forever.
        for (Sha256Hash hash : ordered) {
            if (accepted.size() >= MAX_PER_CYCLE) {
                break;
            }
            if (isConfirmed(hash, store, caches, ancestry)) {
                // Historical reward reference. Re-confirming it would write
                // this beacon's height over the original one and invalidate the
                // strict "funding confirmed earlier" proof for its dependents.
                continue;
            }
            // Inspect the actual transaction inputs instead of exempting block
            // types. A policy block, CROSSTANGLE, token creation, contract
            // event, stake/exit, transfer or order all may carry inputs whose
            // value must be final. A genuinely inputless block naturally has
            // no funding dependency and keeps its issuance rules.
            if (!fundingConfirmedBefore(hash, store, beaconChainlength, caches, ancestry)) {
                if (logger.isDebugEnabled()) {
                    logger.debug("Beacon reference {} deferred at chainlength {}: a funding block is "
                            + "not confirmed by an earlier beacon", hash, beaconChainlength);
                }
                continue;
            }
            accepted.add(hash);
        }

        List<Sha256Hash> result = new ArrayList<>(accepted);
        result.sort(BY_HASH);
        return result;
    }

    /**
     * True when every input's source block was confirmed by a beacon strictly
     * earlier than this one. An inputless block has no funding dependency.
     */
    private static boolean fundingConfirmedBefore(Sha256Hash block, BlockStoreInterface store, long beaconChainlength,
            Caches caches, AncestryIndex ancestry) throws BlockStoreException {
        for (Sha256Hash dependency : fundingDependencies(block, store, caches.dependencies)) {
            if (!confirmedEarlier(dependency, store, beaconChainlength, caches, ancestry)) {
                return false;
            }
        }
        return true;
    }

    /** True when the block row says confirmed, at any height. */
    private static boolean isConfirmed(Sha256Hash hash, BlockStoreInterface store, Caches caches,
            AncestryIndex ancestry) throws BlockStoreException {
        if (ancestry != null) {
            return ancestry.isConfirmed(hash, store);
        }
        return net.bigtai.server.service.CanonicalConfirmation.confirmedChainlength(hash, store) >= 0;
    }

    /** Confirmed by a beacon with a strictly lower reward chainlength. */
    private static boolean confirmedEarlier(Sha256Hash hash, BlockStoreInterface store, long beaconChainlength,
            Caches caches, AncestryIndex ancestry) throws BlockStoreException {
        if (ancestry != null) {
            return ancestry.confirmedEarlier(hash, beaconChainlength, store);
        }
        long confirmedAt = net.bigtai.server.service.CanonicalConfirmation
                .confirmedChainlength(hash, store);
        return confirmedAt >= 0 && confirmedAt < beaconChainlength;
    }

    /**
     * The blocks whose outputs this block spends. These are the funding (and
     * fee) dependencies that must already be final for an order to settle.
     */
    private static List<Sha256Hash> fundingDependencies(Sha256Hash hash, BlockStoreInterface store,
            Map<Sha256Hash, List<Sha256Hash>> cache) throws BlockStoreException {
        List<Sha256Hash> cached = cache.get(hash);
        if (cached != null) {
            return cached;
        }
        BlockWrap wrap = store.getBlockWrap(hash);
        if (wrap == null) {
            throw new VerificationException.MissingDependencyException();
        }
        Set<Sha256Hash> dependencies = new LinkedHashSet<>();
        Block block = wrap.getBlock();
        for (Transaction tx : block.getTransactions()) {
            if (tx.isCoinBase()) {
                continue;
            }
            for (TransactionInput input : tx.getInputs()) {
                if (input.getOutpoint() == null) {
                    continue;
                }
                Sha256Hash dependency = input.getOutpoint().getBlockHash();
                if (dependency != null && !Sha256Hash.ZERO_HASH.equals(dependency) && !dependency.equals(hash)) {
                    // A transaction may spend another transaction of the SAME
                    // block; that output is settled by this block itself and
                    // must not make the block depend on itself.
                    dependencies.add(dependency);
                }
            }
        }
        List<Sha256Hash> result = new ArrayList<>(dependencies);
        cache.put(hash, result);
        return result;
    }

    /**
     * Chain-derived confirmation facts for a beacon's reward ancestry. A block
     * maps to the LOWEST reward chainlength of a beacon that confirmed it, so
     * "confirmed by an earlier beacon" is a pure content comparison.
     *
     * <p>The walk is bounded by {@code CHAINLENGTH_CUTOFF} beacons, so it only
     * covers the RECENT window. A block confirmed before that window (a wallet
     * output minted hundreds of chainlengths ago, say) is absent from the
     * window, and reading its absence as "unconfirmed" deferred the spending
     * block forever: the 2026-12-24 bridge drill burned a wrapped output whose
     * funding block was confirmed at chainlength 95 and the burn block was
     * never referenced by any beacon. Anything whose canonical reward position
     * is strictly BELOW the window floor was confirmed by an earlier beacon by
     * definition, and the canonical reward rows are branch facts (not the
     * node-local {@code confirmed} flag). A block the canonical index places
     * INSIDE the window but the walk did not see is not trusted: the walk is
     * complete for that range, so the disagreement defers.
     */
    private static final class AncestryIndex {
        private final Map<Sha256Hash, Long> confirmedAt;
        /** Lowest chainlength the walk covered; 0 when the walk reached genesis. */
        private final long floorChainlength;
        private final Map<Sha256Hash, Long> canonicalOlder = new HashMap<>();

        private AncestryIndex(Map<Sha256Hash, Long> confirmedAt, long floorChainlength) {
            this.confirmedAt = confirmedAt;
            this.floorChainlength = floorChainlength;
        }

        boolean isConfirmed(Sha256Hash hash, BlockStoreInterface store) {
            return confirmedAt(hash, store) != null;
        }

        boolean confirmedEarlier(Sha256Hash hash, long beaconChainlength, BlockStoreInterface store) {
            Long at = confirmedAt(hash, store);
            return at != null && at >= 0 && at < beaconChainlength;
        }

        /** Reward chainlength that confirmed {@code hash}, or null when unknown. */
        private Long confirmedAt(Sha256Hash hash, BlockStoreInterface store) {
            if (hash == null) {
                return null;
            }
            Long at = confirmedAt.get(hash);
            if (at != null) {
                return at;
            }
            if (floorChainlength <= 0 || store == null) {
                return null;
            }
            Long cached = canonicalOlder.get(hash);
            if (cached != null) {
                return cached == Long.MIN_VALUE ? null : cached;
            }
            long canonical = net.bigtai.server.service.CanonicalConfirmation
                    .confirmedChainlength(hash, store);
            if (canonical >= 0 && canonical < floorChainlength) {
                canonicalOlder.put(hash, canonical);
                return canonical;
            }
            canonicalOlder.put(hash, Long.MIN_VALUE);
            return null;
        }

        static AncestryIndex build(Sha256Hash anchorHash, BlockStoreInterface store, int maxBeacons)
                throws BlockStoreException {
            return build(anchorHash, store, maxBeacons, null, false);
        }

        static AncestryIndex build(Sha256Hash anchorHash, BlockStoreInterface store, int maxBeacons,
                ServiceBase base, boolean allowUnconfirmedParent) throws BlockStoreException {
            Map<Sha256Hash, Long> confirmedAt = new HashMap<>();
            if (anchorHash == null || store == null || maxBeacons <= 0) {
                return new AncestryIndex(confirmedAt, 0L);
            }
            Sha256Hash cursor = anchorHash;
            Set<Sha256Hash> visited = new LinkedHashSet<>();
            int walked = 0;
            long floor = 0L;
            boolean complete = false;
            while (cursor != null && visited.add(cursor) && walked < maxBeacons) {
                walked++;
                Block beacon = store.get(cursor);
                if (beacon == null) {
                    throw new VerificationException.MissingDependencyException(
                            "reward ancestry block unavailable " + cursor);
                }
                if (beacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    // Genesis is the root of trust and is final by definition. If
                    // it is not recorded, every transfer that spends a genesis
                    // output defers forever on an order-settlement chain (its
                    // funding block never appears "confirmed earlier").
                    confirmedAt.merge(cursor, 0L, Math::min);
                    complete = true;
                    break;
                }
                RewardInfo reward;
                try {
                    reward = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
                } catch (Exception e) {
                    throw new VerificationException.MissingDependencyException(
                            "reward ancestry header unreadable " + cursor);
                }
                if (reward == null) {
                    throw new VerificationException.MissingDependencyException(
                            "reward ancestry header unreadable " + cursor);
                }
                long at = reward.getChainlength();
                floor = at;
                confirmedAt.merge(cursor, at, Math::min);
                if (reward.getBlocks() != null) {
                    for (Sha256Hash block : acceptedReferencesForWalk(store, cursor,
                            reward.getBlocks(), base, allowUnconfirmedParent)) {
                        confirmedAt.merge(block, at, Math::min);
                    }
                }
                cursor = reward.getPrevRewardHash();
            }
            if (cursor == null) {
                complete = true;
            }
            return new AncestryIndex(confirmedAt, complete ? 0L : floor);
        }
    }

    private static Set<Sha256Hash> acceptedReferencesForWalk(BlockStoreInterface store,
            Sha256Hash beaconHash, Collection<Sha256Hash> declared, ServiceBase base,
            boolean allowUnconfirmedParent) throws BlockStoreException {
        return allowUnconfirmedParent
                ? ReferenceVerdicts.acceptedReferencesOnBranchForValidation(store, beaconHash,
                        declared, base)
                : ReferenceVerdicts.acceptedReferencesOnBranch(store, beaconHash, declared);
    }

    /** Per-selection read caches: one DB read per hash, never a re-rank. */
    private static final class Caches {
        final Map<Sha256Hash, List<Sha256Hash>> dependencies = new HashMap<>();
    }

    /**
     * The L0 selection: at most {@value #MAX_PER_CYCLE} references, oldest by
     * DAG height first, block hash as the tie-break.
     *
     * <p>L0-1 (2026-12-02): this used to rank by the evaluation's local
     * insertion time, so with more than {@value #MAX_PER_CYCLE} references two
     * nodes that received the blocks in a different order confirmed different
     * subsets — different UTXO spends, STAKE/SLASHING/EXIT transitions and
     * {@code confirmed} flags from one beacon. Height and hash are block data,
     * so every node selects the same subset; height keeps honest traffic
     * roughly first-in first-out. A missing evaluation defers the beacon
     * instead of re-ranking the set. Genesis-bound.</p>
     */
    public static List<Sha256Hash> selectOldest(Set<Sha256Hash> refs, BlockStoreInterface store)
            throws BlockStoreException {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        if (refs.size() <= MAX_PER_CYCLE) {
            return new ArrayList<>(refs);
        }
        Map<Sha256Hash, Long> heights = new HashMap<>();
        for (Sha256Hash h : refs) {
            BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(h);
            if (evaluation == null) {
                throw new VerificationException.MissingDependencyException(
                        "settlement reference evaluation unavailable " + h);
            }
            heights.put(h, evaluation.getHeight());
        }
        List<Sha256Hash> ordered = new ArrayList<>(refs);
        ordered.sort(Comparator.comparingLong((Sha256Hash h) -> heights.get(h)).thenComparing(BY_HASH));
        return new ArrayList<>(ordered.subList(0, MAX_PER_CYCLE));
    }
}
