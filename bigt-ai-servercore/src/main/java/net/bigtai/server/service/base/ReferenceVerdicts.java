package net.bigtai.server.service.base;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreInterface.OutputSpentStatus;
import net.bigtai.core.Utils;

/**
 * One reference-verdict function shared by every site that decides whether a
 * beacon reference is accepted: proposal construction, the producer sweep, the
 * mint check, reward enforcement and confirmation.
 *
 * <p>References are applied in a deterministic ordered transition: each
 * accepted reference contributes its confirmation effects (confirmed block,
 * user-data/action/policy rows, UTXO spends, token/order confirmation state) to
 * an overlay that later references in the same beacon observe. The verdict is
 * evaluated at the beacon's own chainlength and never rewrites branch-derived
 * prior vetoes ({@code solid < 0}).
 */
public final class ReferenceVerdicts {

    private ReferenceVerdicts() {
    }

    /**
     * Per-call validation-mode view of a store. Connect/validation passes this
     * view to active-set, ancestry and reference readers so an unconfirmed
     * candidate parent's own declared outcomes are derived from its confirmed
     * ancestry instead of deferring (or falling back to raw declared hashes).
     * Confirmation keeps using the plain store and stays strict. The view is a
     * wrapper object, never node-local or global state.
     */
    private interface ValidationView {
        ServiceBase validationBase();
        BlockStoreInterface rawStore();
    }

    /**
     * Implemented by per-call views so writers can reach the underlying plain
     * store without losing the view's branch-scoped reads. Validation views
     * carry their raw delegate directly; the effects overlay must expose its
     * delegate because its {@link ValidationView#rawStore()} preserves the
     * overlay for re-wrapping.
     */
    private interface WritableDelegate {
        BlockStoreInterface writableDelegate();
    }

    /** Marker for the branch-effects overlay proxy built by {@link #effectiveStore}. */
    private interface EffectsOverlay {
    }

    /** True when {@code store} is a branch-effects overlay carrying branch token truth. */
    public static boolean isBranchOverlay(BlockStoreInterface store) {
        return store instanceof EffectsOverlay;
    }

    /**
     * Branch-scoped facts carried by an effects overlay: the ancestry anchor
     * the overlay was built for and the confirmation position of a block
     * accepted in the current ordered pass. Consensus helpers read these
     * instead of inferring branch position from node-local rows.
     */
    private interface BranchScoped {
        Sha256Hash branchAnchor();
        long effectChainlength(Sha256Hash hash);
    }

    /**
     * Marker for call-scoped strict confirmation stores. The public
     * ServiceBaseCheck entry points auto-wrap a plain store in a validation
     * view; a strict view opts out so confirmation-time checks never derive
     * provisional unconfirmed-parent outcomes, even through those helpers.
     */
    private interface StrictView {
    }

    /**
     * Wrap {@code store} so a confirmation-time ServiceBaseCheck call cannot
     * silently switch it into validation-mode ancestry derivation. Any
     * validation view is unwrapped to its plain store first.
     */
    public static BlockStoreInterface strictView(BlockStoreInterface store) {
        if (store == null) {
            return null;
        }
        BlockStoreInterface delegate = store instanceof ValidationView view
                ? view.rawStore() : store;
        if (delegate instanceof StrictView) {
            return delegate;
        }
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BlockStoreInterface.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class, StrictView.class },
                (proxy, method, args) -> {
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause() == null ? e : e.getCause();
                    }
                });
    }

    /** Wrap {@code store} so ancestry/active-set readers derive unconfirmed parents. */
    public static BlockStoreInterface validationView(BlockStoreInterface store, ServiceBase base) {
        if (store == null) {
            return null;
        }
        if (store instanceof StrictView) {
            return store;
        }
        BlockStoreInterface raw = store;
        ServiceBase inheritedBase = null;
        if (store instanceof ValidationView existing) {
            inheritedBase = existing.validationBase();
            if (base == null || base == inheritedBase) {
                return store;
            }
            raw = existing.rawStore();
        }
        final BlockStoreInterface delegate = raw;
        final ServiceBase effectiveBase = base != null ? base : inheritedBase;
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BlockStoreInterface.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class, ValidationView.class, WritableDelegate.class },
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == ValidationView.class) {
                        if ("validationBase".equals(method.getName())) {
                            return effectiveBase;
                        }
                        if ("rawStore".equals(method.getName())) {
                            return delegate;
                        }
                    }
                    if (method.getDeclaringClass() == WritableDelegate.class) {
                        if ("writableDelegate".equals(method.getName())) {
                            return delegate;
                        }
                    }
                    String name = method.getName();
                    if ("getActiveStakeDepositsOnAncestry".equals(name)
                            && delegate instanceof BlockStoreInterface.ValidationAncestryReader reader
                            && args != null && args.length == 2) {
                        return reader.getActiveStakeDepositsOnAncestryForValidation(
                                ((Number) args[0]).longValue(), (Sha256Hash) args[1], effectiveBase);
                    }
                    if ("getActiveStakeDepositsOnAncestryAtPosition".equals(name)
                            && delegate instanceof BlockStoreInterface.ValidationAncestryReader reader
                            && args != null && args.length == 3) {
                        return reader.getActiveStakeDepositsOnAncestryAtPositionForValidation(
                                ((Number) args[0]).longValue(), (Sha256Hash) args[1],
                                ((Number) args[2]).longValue(), effectiveBase);
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause() == null ? e : e.getCause();
                    }
                });
    }

    /** True when {@code store} is a per-call validation-mode view. */
    static boolean isValidationView(BlockStoreInterface store) {
        return store instanceof ValidationView;
    }

    /** The plain store underneath a validation view, or {@code store} itself. */
    public static BlockStoreInterface rawStore(BlockStoreInterface store) {
        return store instanceof ValidationView view ? view.rawStore() : store;
    }

    /**
     * The plain writable store underneath any validation/effects view. Writers
     * that derived their value from a branch-scoped view must persist through
     * this store so the repair reaches the durable row instead of being lost in
     * a proxy that does not implement the module write capability.
     */
    public static BlockStoreInterface writableStore(BlockStoreInterface store) {
        BlockStoreInterface current = store;
        for (int depth = 0; current != null && depth < 8; depth++) {
            BlockStoreInterface next = null;
            if (current instanceof WritableDelegate writable) {
                next = writable.writableDelegate();
            } else if (current instanceof ValidationView view) {
                next = view.rawStore();
            }
            if (next == null || next == current) {
                break;
            }
            current = next;
        }
        return current;
    }

    /** The ancestry anchor an effects overlay was built for, or null. */
    public static Sha256Hash branchAnchorOf(BlockStoreInterface store) {
        return store instanceof BranchScoped scoped ? scoped.branchAnchor() : null;
    }

    /**
     * Confirmation chainlength of a block accepted earlier in the current
     * ordered branch-effects pass, or {@code -1}. Cumulative ancestor effects
     * are indistinguishable here from current-pass effects, so callers must
     * consult the ancestry summaries first when an anchor is available.
     */
    public static long effectConfirmationChainlength(BlockStoreInterface store, Sha256Hash hash) {
        if (store instanceof BranchScoped scoped && hash != null) {
            return scoped.effectChainlength(hash);
        }
        return -1L;
    }

    /** Public marker query for readers outside this class. */
    public static boolean isValidationStore(BlockStoreInterface store) {
        return store instanceof ValidationView;
    }

    /**
     * The accepted block that won {@code conflictKey} on the branch ending at
     * {@code branchAnchor}, from the branch's cumulative outcome summary. A
     * consensus reader must use this instead of a node-local pos_state marker:
     * two nodes with different local confirmation rows derive the same winner.
     * Missing branch data raises a deferrable exception.
     */
    public static Sha256Hash branchConflictWinner(BlockStoreInterface store,
            Sha256Hash branchAnchor, String conflictKey) throws BlockStoreException {
        if (store == null || branchAnchor == null || conflictKey == null
                || conflictKey.isEmpty()) {
            throw new VerificationException.MissingDependencyException(
                    "branch conflict lookup requires a branch anchor and key");
        }
        BranchState state = new BranchState();
        ServiceBase base = validationBase(store, validationBaseOf(store));
        boolean allowUnconfirmedParent = isValidationView(store);
        loadBranchSummary(store, branchAnchor, state, base, allowUnconfirmedParent);
        return state.winners.get(keyHash(conflictKey));
    }

    /** Base carried by a validation view, or null for a plain store. */
    static ServiceBase validationBaseOf(BlockStoreInterface store) {
        return store instanceof ValidationView view ? view.validationBase() : null;
    }

    private record OutpointKey(Sha256Hash blockHash, Sha256Hash txHash, long index) {
        static OutpointKey of(TransactionOutPoint op) {
            return new OutpointKey(op.getBlockHash(), op.getTxHash(), op.getIndex());
        }
    }

    /** One accepted reference's confirmation effect. */
    public static final class Effect {
        private final Sha256Hash blockHash;
        private final BlockType blockType;
        private final List<UserData> userData;

        Effect(Sha256Hash blockHash, BlockType blockType, List<UserData> userData) {
            this.blockHash = blockHash;
            this.blockType = blockType;
            this.userData = Collections.unmodifiableList(new ArrayList<>(userData));
        }

        public Sha256Hash blockHash() { return blockHash; }
        public BlockType blockType() { return blockType; }
        public List<UserData> userData() { return userData; }
    }

    /**
     * One block's reference outcome on the confirming branch.
     *
     * <p>A block may carry more than one uniqueness identity (for example a
     * domain token's token identity and its domain-name identity). Every key
     * must be carried into the branch summary, otherwise a later beacon naming
     * a duplicate under the secondary identity is accepted by validation
     * because only the primary key is visible on ancestry.
     */
    public record Outcome(String conflictKey, List<String> conflictKeys,
            Sha256Hash blockHash, boolean accepted) {
        public Outcome {
            conflictKeys = conflictKeys == null ? List.of() : List.copyOf(conflictKeys);
            if (conflictKey == null && !conflictKeys.isEmpty()) {
                conflictKey = conflictKeys.get(0);
            }
        }

        public Outcome(String conflictKey, Sha256Hash blockHash, boolean accepted) {
            this(conflictKey, conflictKey == null ? List.of() : List.of(conflictKey),
                    blockHash, accepted);
        }

        /** Every conflict key carried by this outcome (never null). */
        public List<String> allConflictKeys() {
            if (!conflictKeys.isEmpty()) {
                return conflictKeys;
            }
            return conflictKey == null ? List.of() : List.of(conflictKey);
        }
    }

    /** The single result carried between all consumers. */
    public static final class Result {
        private final long beaconChainlength;
        private final List<Sha256Hash> ordered;
        private final Set<Sha256Hash> accepted;
        private final Set<Sha256Hash> vetoed;
        private final List<Effect> effects;
        private final List<Outcome> outcomes;
        private final Set<Sha256Hash> branchVetoed;
        private final Map<Sha256Hash, java.math.BigInteger> feeSurplus;
        private final Set<Sha256Hash> deferred;
        private final Effects branchEffects;

        Result(long beaconChainlength, List<Sha256Hash> ordered, Set<Sha256Hash> accepted,
                Set<Sha256Hash> vetoed, List<Effect> effects, List<Outcome> outcomes,
                Set<Sha256Hash> branchVetoed) {
            this(beaconChainlength, ordered, accepted, vetoed, effects, outcomes, branchVetoed,
                    Collections.emptyMap(), Collections.emptySet(), null);
        }

        Result(long beaconChainlength, List<Sha256Hash> ordered, Set<Sha256Hash> accepted,
                Set<Sha256Hash> vetoed, List<Effect> effects, List<Outcome> outcomes,
                Set<Sha256Hash> branchVetoed, Map<Sha256Hash, java.math.BigInteger> feeSurplus) {
            this(beaconChainlength, ordered, accepted, vetoed, effects, outcomes, branchVetoed,
                    feeSurplus, Collections.emptySet(), null);
        }

        Result(long beaconChainlength, List<Sha256Hash> ordered, Set<Sha256Hash> accepted,
                Set<Sha256Hash> vetoed, List<Effect> effects, List<Outcome> outcomes,
                Set<Sha256Hash> branchVetoed, Map<Sha256Hash, java.math.BigInteger> feeSurplus,
                Set<Sha256Hash> deferred) {
            this(beaconChainlength, ordered, accepted, vetoed, effects, outcomes, branchVetoed,
                    feeSurplus, deferred, null);
        }

        Result(long beaconChainlength, List<Sha256Hash> ordered, Set<Sha256Hash> accepted,
                Set<Sha256Hash> vetoed, List<Effect> effects, List<Outcome> outcomes,
                Set<Sha256Hash> branchVetoed, Map<Sha256Hash, java.math.BigInteger> feeSurplus,
                Set<Sha256Hash> deferred, Effects branchEffects) {
            this.beaconChainlength = beaconChainlength;
            this.ordered = Collections.unmodifiableList(ordered);
            this.accepted = Collections.unmodifiableSet(accepted);
            this.vetoed = Collections.unmodifiableSet(vetoed);
            this.effects = Collections.unmodifiableList(effects);
            this.outcomes = Collections.unmodifiableList(outcomes);
            this.branchVetoed = Collections.unmodifiableSet(branchVetoed);
            this.feeSurplus = Collections.unmodifiableMap(
                    feeSurplus == null ? Collections.emptyMap() : feeSurplus);
            this.deferred = Collections.unmodifiableSet(
                    deferred == null ? Collections.emptySet() : deferred);
            this.branchEffects = branchEffects;
        }

        Effects branchEffects() {
            return branchEffects;
        }

        public long beaconChainlength() { return beaconChainlength; }
        public List<Sha256Hash> ordered() { return ordered; }
        public Set<Sha256Hash> accepted() { return accepted; }
        public Set<Sha256Hash> vetoed() { return vetoed; }
        public List<Effect> effects() { return effects; }
        public List<Outcome> outcomes() { return outcomes; }
        public Set<Sha256Hash> branchVetoed() { return branchVetoed; }
        public java.math.BigInteger feeSurplus(Sha256Hash hash) { return feeSurplus.get(hash); }
        public Map<Sha256Hash, java.math.BigInteger> feeSurpluses() { return feeSurplus; }
        public boolean wasEvaluated(Sha256Hash hash) {
            return accepted.contains(hash) || vetoed.contains(hash);
        }
        public boolean isAccepted(Sha256Hash hash) { return accepted.contains(hash); }
        public boolean isVetoed(Sha256Hash hash) { return vetoed.contains(hash); }
        public Set<Sha256Hash> deferred() { return deferred; }
        public boolean isDeferred(Sha256Hash hash) { return deferred.contains(hash); }
    }

    /**
     * Account for declared references that selection omitted before evaluation
     * (ORDER funding deferral / historical recorded losing references) as
     * explicitly deferred/unselected on this beacon. They are NOT confirmed
     * and they are NOT vetoed: a deferred reference may be selected and
     * confirmed by a later beacon once its funding was confirmed earlier. The
     * branch summary still carries an explicit {@code D|} entry for every
     * declared hash, so completeness checks do not defer forever, while
     * conflict resolution and ORDER selection do not treat deferral as a veto.
     */
    public static Result withUnexaminedDeclaredDeferred(Result result, Collection<Sha256Hash> declared) {
        if (result == null || declared == null || declared.isEmpty()) {
            return result;
        }
        List<Sha256Hash> missing = new ArrayList<>();
        Set<Sha256Hash> seen = new HashSet<>();
        for (Sha256Hash hash : declared) {
            if (hash != null && !result.wasEvaluated(hash) && !result.isDeferred(hash)
                    && !result.branchVetoed().contains(hash) && seen.add(hash)) {
                missing.add(hash);
            }
        }
        if (missing.isEmpty()) {
            return result;
        }
        missing.sort(Comparison::compareHash);
        List<Sha256Hash> ordered = new ArrayList<>(result.ordered());
        Set<Sha256Hash> deferred = new LinkedHashSet<>(result.deferred());
        for (Sha256Hash hash : missing) {
            ordered.add(hash);
            deferred.add(hash);
        }
        Map<Sha256Hash, java.math.BigInteger> fees = new LinkedHashMap<>(result.feeSurpluses());
        return new Result(result.beaconChainlength(), ordered, new LinkedHashSet<>(result.accepted()),
                new LinkedHashSet<>(result.vetoed()), result.effects(), new ArrayList<>(result.outcomes()),
                new LinkedHashSet<>(result.branchVetoed()), fees, deferred, result.branchEffects());
    }

    /** @deprecated use {@link #withUnexaminedDeclaredDeferred}; kept as an alias. */
    @Deprecated
    public static Result withUnexaminedDeclaredLosing(Result result, Collection<Sha256Hash> declared) {
        return withUnexaminedDeclaredDeferred(result, declared);
    }

    /** pos_state service: branch-indexed reference outcomes keyed by confirming beacon. */
    public static final String OUTCOME_SERVICE = "refout";

    /**
     * Branch-recorded outcomes at one reward position. Reading these is a
     * single pos_state lookup; it never loads referenced block bodies or walks
     * declared ancestry.
     */
    public static final class BranchRecorded {
        private final Set<Sha256Hash> accepted;
        private final Set<Sha256Hash> vetoed;
        private final Set<Sha256Hash> deferred;

        BranchRecorded(Set<Sha256Hash> accepted, Set<Sha256Hash> vetoed) {
            this(accepted, vetoed, Set.of());
        }

        BranchRecorded(Set<Sha256Hash> accepted, Set<Sha256Hash> vetoed, Set<Sha256Hash> deferred) {
            this.accepted = Collections.unmodifiableSet(new LinkedHashSet<>(
                    accepted == null ? Set.of() : accepted));
            this.vetoed = Collections.unmodifiableSet(new LinkedHashSet<>(
                    vetoed == null ? Set.of() : vetoed));
            this.deferred = Collections.unmodifiableSet(new LinkedHashSet<>(
                    deferred == null ? Set.of() : deferred));
        }

        public boolean isAccepted(Sha256Hash hash) {
            return hash != null && accepted.contains(hash);
        }

        public boolean isVetoed(Sha256Hash hash) {
            return hash != null && vetoed.contains(hash);
        }

        public boolean isDeferred(Sha256Hash hash) {
            return hash != null && deferred.contains(hash);
        }

        /** A final accepted/vetoed verdict (excludes still-deferred references). */
        public boolean isDecided(Sha256Hash hash) {
            return isAccepted(hash) || isVetoed(hash);
        }

        /** Any explicit recorded outcome: accepted, vetoed, or deferred. */
        public boolean isRecorded(Sha256Hash hash) {
            return isDecided(hash) || isDeferred(hash);
        }

        public Set<Sha256Hash> accepted() {
            return accepted;
        }

        public Set<Sha256Hash> vetoed() {
            return vetoed;
        }

        public Set<Sha256Hash> deferred() {
            return deferred;
        }

        /** Accepted/vetoed verdicts only; deferred references are still open. */
        public Set<Sha256Hash> allDecided() {
            Set<Sha256Hash> all = new LinkedHashSet<>(accepted);
            all.addAll(vetoed);
            return Collections.unmodifiableSet(all);
        }

        /** Every recorded outcome, including deferrals. */
        public Set<Sha256Hash> allRecorded() {
            Set<Sha256Hash> all = new LinkedHashSet<>(accepted);
            all.addAll(vetoed);
            all.addAll(deferred);
            return Collections.unmodifiableSet(all);
        }
    }

    /** Load the branch-recorded reference outcomes at {@code rewardParent}. */
    public static BranchRecorded recordedOnBranch(BlockStoreInterface store, Sha256Hash rewardParent)
            throws BlockStoreException {
        return recordedOnBranch(store, rewardParent, isValidationView(store), validationBaseOf(store));
    }

    /**
     * Branch outcomes for CONNECT/VALIDATION of a candidate block whose reward
     * parent may still be an unconfirmed candidate beacon. An unconfirmed
     * parent's own declared references are derived deterministically at the
     * parent's chainlength from its confirmed ancestry, using the same verdict
     * predicate as proposal and confirmation, so a node where the parent is
     * confirmed and a node where it is still unconfirmed agree on the child.
     * Confirmation and outcome recording remain strict
     * ({@link #recordedOnBranch}) and defer until the parent summary is
     * authoritative.
     */
    public static BranchRecorded recordedOnBranchForValidation(BlockStoreInterface store,
            Sha256Hash rewardParent) throws BlockStoreException {
        return recordedOnBranch(store, rewardParent, true, null);
    }

    /** Validation variant carrying the handler base needed to derive outcomes. */
    public static BranchRecorded recordedOnBranchForValidation(BlockStoreInterface store,
            Sha256Hash rewardParent, ServiceBase base) throws BlockStoreException {
        return recordedOnBranch(store, rewardParent, true, base);
    }

    private static BranchRecorded recordedOnBranch(BlockStoreInterface store, Sha256Hash rewardParent,
            boolean allowUnconfirmedParent, ServiceBase base) throws BlockStoreException {
        if (store == null || rewardParent == null) {
            return new BranchRecorded(Set.of(), Set.of());
        }
        if (!allowUnconfirmedParent && isValidationView(store)) {
            allowUnconfirmedParent = true;
            if (base == null) {
                base = validationBaseOf(store);
            }
        }
        ServiceBase effectiveBase = allowUnconfirmedParent
                ? validationBase(store, base) : base;
        ReferenceConflicts conflicts = new ReferenceConflicts(store, effectiveBase, rewardParent,
                allowUnconfirmedParent);
        conflicts.preload();
        return new BranchRecorded(conflicts.acceptedOnAncestry, conflicts.branchVetoed,
                conflicts.deferredOnAncestry);
    }

    /**
     * Handler-aware base for validation-mode derivation. Production callers pass
     * their existing service; helper callers without one get a minimal check
     * service carrying the globally registered layer handlers so conflict keys
     * and pre-confirm predicates are still evaluated.
     */
    static ServiceBase validationBase(BlockStoreInterface store, ServiceBase base) {
        if (base != null) {
            return base;
        }
        ServiceBase viewBase = validationBaseOf(store);
        if (viewBase != null) {
            return viewBase;
        }
        try {
            net.bigtai.params.NetworkParameters params = store == null ? null : store.getParams();
            if (params != null) {
                // This helper has no context owner: only global, unscoped
                // handler registrations are safe to consult. Owner-scoped
                // Spring-context handlers belong to that context and could
                // otherwise leak across chains/contexts sharing a JVM.
                net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry scoped =
                        new net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry();
                net.bigtai.server.service.base.handler.BlockTypeHandlerRegistrations
                        .populateUnscoped(scoped, params);
                return new ServiceBaseCheck(null, params, null, null, scoped);
            }
        } catch (Exception ignored) {
            // fall through to no base (minimal fixture store)
        }
        return null;
    }

    private static String keyHash(String key) {
        if (key == null) {
            return "-";
        }
        return Sha256Hash.of(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private static String outcomeKey(Sha256Hash beacon, String kind, String keyHash, Sha256Hash hash) {
        return Utils.HEX.encode(beacon.getBytes()) + "|" + kind + "|" + keyHash + "|" + hash;
    }

    private static final String SUMMARY_PREFIX = "sum|";

    private static String summaryKey(Sha256Hash beacon) {
        return SUMMARY_PREFIX + Utils.HEX.encode(beacon.getBytes());
    }

    /** Bound for following unconfirmed candidate reward parents to a summary. */
    private static final int MAX_BRANCH_ANCESTOR_WALK = 4096;

    /** Cumulative branch outcome state at one reward-chain position. */
    private static final class BranchState {
        final Map<String, Sha256Hash> winners = new LinkedHashMap<>();
        final Set<Sha256Hash> accepted = new LinkedHashSet<>();
        final Set<Sha256Hash> losing = new LinkedHashSet<>();
        final Map<Sha256Hash, java.math.BigInteger> fees = new LinkedHashMap<>();
        final Set<Sha256Hash> deferred = new LinkedHashSet<>();
        final Effects cumulativeEffects = new Effects(-1L);

        BranchRecorded recorded() {
            return new BranchRecorded(accepted, losing, deferred);
        }

        void merge(Result result) {
            if (result == null) {
                return;
            }
            if (result.branchEffects() != null) {
                cumulativeEffects.mergeFrom(result.branchEffects());
            }
            for (Outcome outcome : result.outcomes()) {
                if (outcome == null || outcome.blockHash() == null) {
                    continue;
                }
                if (outcome.accepted()) {
                    accepted.add(outcome.blockHash());
                    deferred.remove(outcome.blockHash());
                    for (String key : outcome.allConflictKeys()) {
                        if (key != null && !key.isEmpty()) {
                            winners.put(keyHash(key), outcome.blockHash());
                        }
                    }
                } else {
                    losing.add(outcome.blockHash());
                    deferred.remove(outcome.blockHash());
                }
            }
            losing.addAll(result.branchVetoed());
            accepted.addAll(result.accepted());
            deferred.addAll(result.deferred());
            deferred.removeAll(accepted);
            deferred.removeAll(losing);
            fees.putAll(result.feeSurpluses());
        }
    }

    private record PendingBeacon(Sha256Hash hash, net.bigtai.core.RewardInfo reward) {
    }

    /**
     * Load the cumulative reference outcomes at {@code startPosition}. A beacon
     * whose outcome summary has been materialized is authoritative. An
     * unconfirmed candidate beacon has no summary yet: in validation mode its
     * own declared references are derived deterministically at its chainlength
     * from its confirmed ancestry (recursively for a chain of unconfirmed
     * ancestors) using the same selection and verdict predicate as
     * confirmation, instead of skipping its pending outcomes. In strict mode an
     * unconfirmed parent with declared references still DEFERS until its
     * summary is authoritative. Genesis is the explicit empty branch position.
     */
    private static void loadBranchSummary(BlockStoreInterface store, Sha256Hash startPosition,
            BranchState state, ServiceBase base, boolean allowUnconfirmedParent)
            throws BlockStoreException {
        if (startPosition == null || Sha256Hash.ZERO_HASH.equals(startPosition) || store == null) {
            return;
        }
        Set<Sha256Hash> visited = new HashSet<>();
        List<PendingBeacon> pending = new ArrayList<>();
        Sha256Hash cursor = startPosition;
        int segmentSteps = 0;
        int segments = 0;
        while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor)) {
            if (!visited.add(cursor)) {
                throw new VerificationException(
                        "reference branch reward ancestry has a cycle at " + cursor);
            }
            if (segmentSteps >= MAX_BRANCH_ANCESTOR_WALK) {
                segmentSteps = 0;
                if (++segments >= 64) {
                    throw new VerificationException.MissingDependencyException(
                            "reference branch reward ancestry exceeds segmented walk budget at " + cursor);
                }
            }
            segmentSteps++;
            byte[] summary;
            try {
                summary = store.getPosState(OUTCOME_SERVICE, summaryKey(cursor));
            } catch (Exception e) {
                throw new TransientCheckException(
                        "reference branch summary is unreadable at " + cursor, e);
            }
            if (summary == null) {
                // Durable finalized-checkpoint shortcut: a checkpoint snapshot
                // stores the cumulative branch outcome summary at its exact
                // beacon, so a deep confirmed ancestry needs at most one
                // checkpoint interval of walking instead of the full history.
                summary = net.bigtai.server.service.AncestryCheckpointIndex
                        .outcomeSummary(store, cursor);
            }
            if (summary != null) {
                parseSummary(new String(summary, java.nio.charset.StandardCharsets.UTF_8),
                        state.winners, state.accepted, state.losing, state.fees, state.deferred);
                break;
            }
            Block block;
            try {
                block = store.get(cursor);
            } catch (Exception e) {
                throw new TransientCheckException(
                        "reference branch parent is unreadable at " + cursor, e);
            }
            if (block == null) {
                throw new VerificationException.MissingDependencyException(
                        "reference branch summary is missing at parent " + cursor);
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                break; // genesis is the explicit empty branch position
            }
            if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                throw new VerificationException(
                        "anchor reward ancestry reaches a non-beacon parent: " + cursor
                                + " type=" + block.getBlockType());
            }
            boolean confirmed;
            try {
                confirmed = net.bigtai.server.service.CanonicalConfirmation.isConfirmed(cursor, store);
            } catch (Exception e) {
                throw new TransientCheckException(
                        "reference branch parent confirmation is unreadable at " + cursor, e);
            }
            if (confirmed) {
                // Every confirmed beacon materializes its branch summary. A
                // missing row is missing state, never a trigger to drop its
                // cumulative outcomes and rescan the chain.
                throw new VerificationException.MissingDependencyException(
                        "reference branch summary is missing at parent beacon " + cursor);
            }
            // An unconfirmed candidate beacon has not materialized a summary
            // yet; fold its reward parent position instead of returning empty.
            net.bigtai.core.RewardInfo parentReward;
            try {
                if (block.getTransactions() == null || block.getTransactions().isEmpty()
                        || block.getTransactions().get(0) == null
                        || block.getTransactions().get(0).getData() == null) {
                    throw new IllegalArgumentException("missing reward transaction");
                }
                parentReward = new net.bigtai.core.RewardInfo()
                        .parseChecked(block.getTransactions().get(0).getData());
            } catch (Exception e) {
                throw new VerificationException(
                        "reference branch parent reward header is malformed at " + cursor, e);
            }
            if (!allowUnconfirmedParent) {
                if (parentReward.getBlocks() != null && !parentReward.getBlocks().isEmpty()) {
                    throw new VerificationException.MissingDependencyException(
                            "reference branch parent beacon " + cursor
                                    + " is unconfirmed and has unsettled reference outcomes");
                }
                cursor = parentReward.getPrevRewardHash();
                continue;
            }
            // Validation mode: remember the unconfirmed beacon's own declared
            // references and derive them once its ancestry state is loaded.
            if (parentReward.getBlocks() != null && !parentReward.getBlocks().isEmpty()) {
                pending.add(new PendingBeacon(cursor, parentReward));
            }
            cursor = parentReward.getPrevRewardHash();
        }
        // Apply unconfirmed ancestors from oldest to newest, each against the
        // cumulative state at its own reward parent. The derived outcome is the
        // same predicate proposal and confirmation consume, so a node where the
        // parent is confirmed and a node where it is unconfirmed agree.
        for (int i = pending.size() - 1; i >= 0; i--) {
            PendingBeacon beacon = pending.get(i);
            state.merge(deriveUnconfirmedOutcome(store, beacon.reward(), state, base));
        }
    }

    private static Result deriveUnconfirmedOutcome(BlockStoreInterface store,
            net.bigtai.core.RewardInfo reward, BranchState ancestry, ServiceBase base)
            throws BlockStoreException {
        Set<Sha256Hash> declared = reward.getBlocks() == null
                ? Set.of() : new LinkedHashSet<>(reward.getBlocks());
        long chainlength = reward.getChainlength();
        if (declared.isEmpty()) {
            return new Result(chainlength, List.of(), new LinkedHashSet<>(),
                    new LinkedHashSet<>(), List.of(), List.of(), new LinkedHashSet<>());
        }
        Sha256Hash prev = reward.getPrevRewardHash();
        boolean orderSettlement = orderSettlementChain(store, base);
        List<Sha256Hash> selected = SettlementReferences.selectForBeaconForValidation(declared,
                orderSettlement, chainlength, prev, store, ancestry.recorded(), base);
        Result verdict = evaluateWithAncestry(chainlength, selected, store, base, prev, prev, ancestry);
        return withUnexaminedDeclaredDeferred(verdict, declared);
    }

    private static Result deriveUnconfirmedBeaconOutcome(BlockStoreInterface store, Block beacon,
            ServiceBase base) throws BlockStoreException {
        net.bigtai.core.RewardInfo reward;
        try {
            if (beacon.getTransactions() == null || beacon.getTransactions().isEmpty()
                    || beacon.getTransactions().get(0) == null
                    || beacon.getTransactions().get(0).getData() == null) {
                throw new IllegalArgumentException("missing reward transaction");
            }
            reward = new net.bigtai.core.RewardInfo()
                    .parseChecked(beacon.getTransactions().get(0).getData());
        } catch (Exception e) {
            throw new VerificationException(
                    "reference branch beacon reward header is malformed at "
                            + beacon.getHash(), e);
        }
        BranchState ancestry = new BranchState();
        loadBranchSummary(store, reward.getPrevRewardHash(), ancestry, base, true);
        return deriveUnconfirmedOutcome(store, reward, ancestry, base);
    }

    private static boolean orderSettlementChain(BlockStoreInterface store, ServiceBase base) {
        if (base != null && base.getNetworkParameters() != null) {
            return base.getNetworkParameters().orderSettlementChain();
        }
        try {
            net.bigtai.params.NetworkParameters params = store == null ? null : store.getParams();
            return params != null && params.orderSettlementChain();
        } catch (Exception e) {
            return false;
        }
    }

    private static Sha256Hash rewardParentOf(Sha256Hash beaconHash, BlockStoreInterface store) {
        if (beaconHash == null || store == null) {
            return null;
        }
        try {
            Block b = store.get(beaconHash);
            if (b == null || b.getBlockType() != BlockType.BLOCKTYPE_BEACON
                    || b.getTransactions() == null || b.getTransactions().isEmpty()
                    || b.getTransactions().get(0).getData() == null) {
                return null;
            }
            net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                    .parseChecked(b.getTransactions().get(0).getData());
            return ri == null ? null : ri.getPrevRewardHash();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Record every outcome produced while confirming {@code beacon} on its
     * branch AND materialize the cumulative branch-position summary at this
     * beacon. A later reference queries that one summary at its parent: no
     * ancestry rescan and no loading of old referenced block bytes.
     */
    public static void recordOutcomes(BlockStoreInterface store, Sha256Hash beacon, Result result) {
        recordOutcomes(store, beacon, null, result);
    }

    /**
     * Record outcomes with the beacon's reward parent supplied explicitly by
     * the caller (already parsed from the beacon header), so recording never
     * re-reads the beacon body.
     */
    public static void recordOutcomes(BlockStoreInterface store, Sha256Hash beacon,
            Sha256Hash knownRewardParent, Result result) {
        if (store == null || beacon == null || result == null) {
            return;
        }
        try {
            BranchState state = new BranchState();
            Sha256Hash parent = knownRewardParent != null ? knownRewardParent
                    : rewardParentOf(beacon, store);
            if (parent != null && !Sha256Hash.ZERO_HASH.equals(parent)) {
                loadBranchSummary(store, parent, state, null, false);
            }
            state.merge(result);
            Map<String, Sha256Hash> winners = state.winners;
            Set<Sha256Hash> accepted = state.accepted;
            Set<Sha256Hash> losing = state.losing;
            Set<Sha256Hash> deferred = state.deferred;
            Map<Sha256Hash, java.math.BigInteger> fees = state.fees;
            // Explicit framing header: makes an intentionally empty branch
            // position distinguishable from a zero-byte/truncated side row.
            StringBuilder sb = new StringBuilder("B|1\n");
            for (Map.Entry<String, Sha256Hash> e : winners.entrySet()) {
                sb.append("W|").append(e.getKey()).append('|').append(e.getValue()).append('\n');
            }
            java.util.List<Sha256Hash> sortedAccepted = new ArrayList<>(accepted);
            sortedAccepted.sort(Comparison::compareHash);
            for (Sha256Hash h : sortedAccepted) {
                sb.append("A|").append(h).append('\n');
            }
            java.util.List<Sha256Hash> sortedFees = new ArrayList<>(fees.keySet());
            sortedFees.sort(Comparison::compareHash);
            for (Sha256Hash h : sortedFees) {
                java.math.BigInteger fee = fees.get(h);
                if (fee != null && accepted.contains(h)) {
                    sb.append("F|").append(h).append('|').append(fee).append('\n');
                }
            }
            java.util.List<Sha256Hash> sortedLosing = new ArrayList<>(losing);
            sortedLosing.sort(Comparison::compareHash);
            for (Sha256Hash h : sortedLosing) {
                sb.append("L|").append(h).append('\n');
            }
            java.util.List<Sha256Hash> sortedDeferred = new ArrayList<>(deferred);
            sortedDeferred.sort(Comparison::compareHash);
            for (Sha256Hash h : sortedDeferred) {
                sb.append("D|").append(h).append('\n');
            }
            byte[] framedSummary = frameSummary(sb.toString());
            // Only start writing after the entire result (including the parent
            // summary) has validated, so a missing/corrupt parent leaves no
            // partial child rows even outside an enclosing transaction.
            for (Outcome outcome : result.outcomes()) {
                if (outcome == null || outcome.blockHash() == null) {
                    continue;
                }
                List<String> keys = outcome.allConflictKeys();
                if (keys.isEmpty()) {
                    try {
                        String key = outcomeKey(beacon, outcome.accepted() ? "W" : "L",
                                keyHash(null), outcome.blockHash());
                        store.savePosState(OUTCOME_SERVICE, key, outcome.blockHash().getBytes());
                    } catch (UnsupportedOperationException unsupported) {
                        return;
                    }
                    continue;
                }
                for (String conflictKey : keys) {
                    try {
                        String kh = keyHash(conflictKey);
                        String key = outcomeKey(beacon, outcome.accepted() ? "W" : "L", kh,
                                outcome.blockHash());
                        store.savePosState(OUTCOME_SERVICE, key, outcome.blockHash().getBytes());
                    } catch (UnsupportedOperationException unsupported) {
                        return;
                    }
                }
            }
            store.savePosState(OUTCOME_SERVICE, summaryKey(beacon), framedSummary);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "reference outcomes could not be recorded for beacon " + beacon, e);
        }
    }

    /**
     * F6 (2026-12-26 review): the cumulative accepted-reference set recorded at
     * {@code beacon}'s branch position, or {@code null} when no framed summary
     * is stored there. This is a durable (pos_state) chain fact, never pruned
     * with the block bytes, and it is the exact sum of the beacon's
     * confirmed-reference deltas. Used to rebuild a missing delta on a pruned
     * node instead of deferring forever.
     */
    public static List<Sha256Hash> acceptedReferencesAt(BlockStoreInterface store,
            Sha256Hash beacon) {
        if (store == null || beacon == null) {
            return null;
        }
        byte[] raw;
        try {
            raw = store.getPosState(OUTCOME_SERVICE, summaryKey(beacon));
        } catch (UnsupportedOperationException unsupported) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "reference branch summary is unreadable at " + beacon, e);
        }
        if (raw == null) {
            return null;
        }
        Set<Sha256Hash> accepted = new LinkedHashSet<>();
        parseSummary(new String(raw, java.nio.charset.StandardCharsets.UTF_8),
                new HashMap<>(), accepted, new LinkedHashSet<>(), new HashMap<>(),
                new LinkedHashSet<>());
        return new ArrayList<>(accepted);
    }

    /**
     * Frame a summary body ({@code B|1\n} plus entry lines) with a terminal
     * sentinel and a checksum over every byte of the body. A line-boundary
     * truncation can never look like a complete summary because the terminal
     * line or the checksum no longer matches. Exposed so fixtures write the
     * same format as production.
     */
    public static byte[] frameSummary(String body) {
        if (body == null || !body.startsWith("B|1\n")) {
            throw new IllegalArgumentException("summary body must start with B|1");
        }
        String normalized = body.endsWith("\n") ? body : body + "\n";
        byte[] payload = normalized.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String checksum = Utils.HEX.encode(Sha256Hash.hash(payload));
        return (normalized + "E|" + checksum + "\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static final class Comparison {
        static int compareHash(Sha256Hash a, Sha256Hash b) {
            return a.toString().compareTo(b.toString());
        }
    }

    private static void parseSummary(String text, Map<String, Sha256Hash> winners,
            Set<Sha256Hash> accepted, Set<Sha256Hash> losing) {
        parseSummary(text, winners, accepted, losing, new HashMap<>(), new HashSet<>());
    }

    private static void parseSummary(String text, Map<String, Sha256Hash> winners,
            Set<Sha256Hash> accepted, Set<Sha256Hash> losing,
            Map<Sha256Hash, java.math.BigInteger> fees) {
        parseSummary(text, winners, accepted, losing, fees, new HashSet<>());
    }

    private static void parseSummary(String text, Map<String, Sha256Hash> winners,
            Set<Sha256Hash> accepted, Set<Sha256Hash> losing,
            Map<Sha256Hash, java.math.BigInteger> fees, Set<Sha256Hash> deferred) {
        if (text == null || text.isEmpty()) {
            throw new TransientCheckException(
                    "reference branch summary is empty");
        }
        // Every parse path requires the terminal sentinel and the checksum of
        // the whole body. Truncation at ANY line boundary, or a stale pre-frame
        // row, therefore defers instead of silently dropping later entries.
        if (!text.endsWith("\n")) {
            throw new TransientCheckException(
                    "reference branch summary is not terminated");
        }
        String[] allLines = text.split("\n", -1);
        if (allLines.length < 3 || !allLines[allLines.length - 1].isEmpty()) {
            throw new TransientCheckException(
                    "reference branch summary has no terminal sentinel");
        }
        String endLine = allLines[allLines.length - 2];
        if (!endLine.startsWith("E|")) {
            throw new TransientCheckException(
                    "reference branch summary has no terminal sentinel");
        }
        String checksum = endLine.substring(2);
        if (checksum.length() != 64) {
            throw new TransientCheckException(
                    "reference branch summary checksum is malformed");
        }
        String suffix = endLine + "\n";
        int endIndex = text.length() - suffix.length();
        if (endIndex < 0) {
            throw new TransientCheckException(
                    "reference branch summary framing is malformed");
        }
        String body = text.substring(0, endIndex);
        String expected = Utils.HEX.encode(Sha256Hash.hash(
                body.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        if (!expected.equals(checksum)) {
            throw new TransientCheckException(
                    "reference branch summary checksum does not match");
        }
        String[] lines = body.split("\n", -1);
        if (lines.length < 2 || !"B|1".equals(lines[0])
                || !lines[lines.length - 1].isEmpty()) {
            throw new TransientCheckException(
                    "reference branch summary framing is malformed");
        }
        for (int i = 1; i < lines.length - 1; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\|", -1);
            try {
                if ("W".equals(parts[0]) && parts.length >= 3) {
                    Sha256Hash h = Sha256Hash.wrap(parts[2]);
                    winners.put(parts[1], h);
                    accepted.add(h);
                } else if ("A".equals(parts[0]) && parts.length >= 2) {
                    accepted.add(Sha256Hash.wrap(parts[1]));
                } else if ("F".equals(parts[0]) && parts.length >= 3) {
                    fees.put(Sha256Hash.wrap(parts[1]), new java.math.BigInteger(parts[2]));
                } else if ("L".equals(parts[0]) && parts.length >= 2) {
                    losing.add(Sha256Hash.wrap(parts[1]));
                } else if ("D".equals(parts[0]) && parts.length >= 2) {
                    deferred.add(Sha256Hash.wrap(parts[1]));
                } else {
                    throw new IllegalArgumentException("unknown or truncated summary entry");
                }
            } catch (Exception malformed) {
                // A corrupted side row must never look like an empty losing set
                // (which would turn every recorded veto back into acceptance).
                throw new TransientCheckException(
                        "reference branch summary is malformed", malformed);
            }
        }
        // Accepted/vetoed are final decisions and take precedence over an
        // inherited deferral for the same hash.
        deferred.removeAll(accepted);
        deferred.removeAll(losing);
    }

    /**
     * True when the branch parent requires a materialized outcome summary:
     * genesis does not, an unconfirmed candidate beacon on a branch being
     * validated before adoption does not, and a confirmed beacon (or a missing
     * parent block / non-beacon ancestor) does. Only the unconfirmed-candidate
     * case may fall back to body validation; a missing summary at a confirmed
     * parent is missing chain state and must defer.
     */
    public static boolean branchParentRequiresSummary(BlockStoreInterface store, Sha256Hash rewardParent)
            throws BlockStoreException {
        if (rewardParent == null || Sha256Hash.ZERO_HASH.equals(rewardParent)) {
            return false;
        }
        Block parent;
        try {
            parent = store.get(rewardParent);
        } catch (Exception e) {
            throw new TransientCheckException(
                    "reference branch parent is unreadable at " + rewardParent, e);
        }
        if (parent == null) {
            return true; // missing parent block is never treated as an empty position
        }
        if (parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
            return false;
        }
        if (parent.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
            return true;
        }
        try {
            return net.bigtai.server.service.CanonicalConfirmation.isConfirmed(rewardParent, store);
        } catch (Exception e) {
            throw new TransientCheckException(
                    "reference branch parent confirmation is unreadable at " + rewardParent, e);
        }
    }

    /**
     * The declared references of {@code beaconHash} that were actually ACCEPTED
     * on its branch. The branch summary recorded at confirmation carries the
     * cumulative losing set; a reference listed in RewardInfo but vetoed by the
     * shared verdict must never be treated as confirmed by ancestry readers.
     *
     * <p>A missing or unreadable summary is missing chain state and DEFERS. It
     * is never inferred to mean "all declared references were accepted". Only
     * the explicit {@link #acceptedReferencesOnBeaconLegacy} entry point (for
     * pre-summary fixtures/tools) keeps the historical fail-open behavior.</p>
     */
    public static Set<Sha256Hash> acceptedReferencesOnBeacon(BlockStoreInterface store,
            Sha256Hash beaconHash, Collection<Sha256Hash> declared) throws BlockStoreException {
        return acceptedReferencesOnBeaconInternal(store, beaconHash, declared, false, false, null);
    }

    /**
     * An ancestry reader walking beacons on a branch (GHOST head accounting,
     * reward/active-set reads, ancestry folds, activation windows).
     *
     * <p>Every beacon with declared references must have its authoritative
     * outcome summary before its declared references may be counted as
     * confirmed. An unconfirmed beacon with declared references has not
     * materialized its accepted/vetoed/deferred outcomes yet, so returning its
     * raw {@code RewardInfo.blocks} would let a vetoed or deferred
     * STAKE/SLASHING/EXIT leak into a child's active set and reward split while
     * a node that has the parent confirmed excludes it. Such a beacon DEFERS.
     * A beacon with no declared references contributes no outcomes and is
     * skipped safely. This method deliberately has no raw-declared fallback.</p>
     */
    public static Set<Sha256Hash> acceptedReferencesOnBranch(BlockStoreInterface store,
            Sha256Hash beaconHash, Collection<Sha256Hash> declared) throws BlockStoreException {
        return acceptedReferencesOnBeaconInternal(store, beaconHash, declared, false, false, null);
    }

    /**
     * Validation-time ancestry read: an unconfirmed candidate beacon with
     * declared references derives its own outcome deterministically from its
     * confirmed ancestry (same predicate as confirmation) instead of skipping
     * the declared set. Confirmed beacons with missing/corrupt summaries still
     * defer. Confirmation and reward enforcement use the strict reader.
     */
    public static Set<Sha256Hash> acceptedReferencesOnBranchForValidation(
            BlockStoreInterface store, Sha256Hash beaconHash, Collection<Sha256Hash> declared)
            throws BlockStoreException {
        return acceptedReferencesOnBeaconInternal(store, beaconHash, declared, false, true, null);
    }

    /** Validation-time ancestry read with the handler base for derivation. */
    public static Set<Sha256Hash> acceptedReferencesOnBranchForValidation(
            BlockStoreInterface store, Sha256Hash beaconHash, Collection<Sha256Hash> declared,
            ServiceBase base) throws BlockStoreException {
        return acceptedReferencesOnBeaconInternal(store, beaconHash, declared, false, true, base);
    }

    /**
     * Explicit legacy mode: treat an absent branch summary as "no recorded
     * vetoes". Production callers must not use this; it exists only for
     * explicitly selected compatibility fixtures/tools.
     */
    public static Set<Sha256Hash> acceptedReferencesOnBeaconLegacy(BlockStoreInterface store,
            Sha256Hash beaconHash, Collection<Sha256Hash> declared) throws BlockStoreException {
        return acceptedReferencesOnBeaconInternal(store, beaconHash, declared, true, false, null);
    }

    /**
     * @param allowLegacyMissingSummary when false (production), an absent
     *        summary row defers; when true it is the explicitly selected legacy
     *        behavior that accepts every declared reference.
     */
    public static Set<Sha256Hash> acceptedReferencesOnBeacon(BlockStoreInterface store,
            Sha256Hash beaconHash, Collection<Sha256Hash> declared,
            boolean allowLegacyMissingSummary) throws BlockStoreException {
        return acceptedReferencesOnBeaconInternal(store, beaconHash, declared,
                allowLegacyMissingSummary, false, null);
    }

    private static Set<Sha256Hash> acceptedReferencesOnBeaconInternal(BlockStoreInterface store,
            Sha256Hash beaconHash, Collection<Sha256Hash> declared,
            boolean allowLegacyMissingSummary, boolean allowUnconfirmedParent, ServiceBase base)
            throws BlockStoreException {
        if (!allowLegacyMissingSummary && !allowUnconfirmedParent && isValidationView(store)) {
            allowUnconfirmedParent = true;
            if (base == null) {
                base = validationBaseOf(store);
            }
        }
        if (allowUnconfirmedParent) {
            base = validationBase(store, base);
        }
        Set<Sha256Hash> out = new LinkedHashSet<>();
        if (declared != null) {
            for (Sha256Hash h : declared) {
                if (h != null) {
                    out.add(h);
                }
            }
        }
        if (out.isEmpty() || store == null || beaconHash == null) {
            return out;
        }
        byte[] raw;
        try {
            raw = store.getPosState(OUTCOME_SERVICE, summaryKey(beaconHash));
        } catch (UnsupportedOperationException unsupported) {
            if (allowLegacyMissingSummary) {
                return out;
            }
            throw new VerificationException.MissingDependencyException(
                    "reference branch summary is not readable at " + beaconHash);
        } catch (Exception e) {
            throw new TransientCheckException(
                    "reference branch summary is unreadable at " + beaconHash, e);
        }
        if (raw == null) {
            if (allowLegacyMissingSummary) {
                return out;
            }
            Block beacon;
            try {
                beacon = store.get(beaconHash);
            } catch (Exception e) {
                throw new TransientCheckException(
                        "reference branch beacon is unreadable at " + beaconHash, e);
            }
            if (beacon != null && beacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return out; // genesis is the explicit empty branch position
            }
            if (beacon != null && beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                throw new VerificationException(
                        "reference branch ancestry reaches a non-beacon beacon: " + beaconHash
                                + " type=" + beacon.getBlockType());
            }
            if (allowUnconfirmedParent && beacon != null) {
                boolean confirmed;
                try {
                    confirmed = net.bigtai.server.service.CanonicalConfirmation
                            .isConfirmed(beaconHash, store);
                } catch (Exception e) {
                    throw new TransientCheckException(
                            "reference branch beacon confirmation is unreadable at " + beaconHash, e);
                }
                if (!confirmed) {
                    // Candidate beacon not yet applied: derive its own
                    // accepted declared references at its chainlength from its
                    // confirmed ancestry, exactly as confirmation will.
                    Result derived = deriveUnconfirmedBeaconOutcome(store, beacon, base);
                    out.retainAll(derived.accepted());
                    return out;
                }
            }
            throw new VerificationException.MissingDependencyException(
                    "reference branch summary is missing at beacon " + beaconHash);
        }
        Map<String, Sha256Hash> winners = new HashMap<>();
        Set<Sha256Hash> accepted = new LinkedHashSet<>();
        Set<Sha256Hash> losing = new LinkedHashSet<>();
        Set<Sha256Hash> deferred = new LinkedHashSet<>();
        parseSummary(new String(raw, java.nio.charset.StandardCharsets.UTF_8),
                winners, accepted, losing, new HashMap<>(), deferred);
        // A cleanly truncated summary can still parse line by line (for
        // example after its first A| line). Completeness against the beacon's
        // own declared references is the checksum: every declared hash must be
        // recorded as accepted, losing, or deferred before it may be omitted
        // as "not vetoed".
        for (Sha256Hash declaredHash : out) {
            if (!accepted.contains(declaredHash) && !losing.contains(declaredHash)
                    && !deferred.contains(declaredHash)) {
                throw new TransientCheckException(
                        "reference branch summary at " + beaconHash
                                + " omits declared reference " + declaredHash);
            }
        }
        out.removeAll(losing);
        out.removeAll(deferred);
        out.retainAll(accepted);
        return out;
    }

    /**
     * Drop the branch-indexed reference outcome summary and per-reference rows
     * written for an unconfirmed beacon, so a reorged node matches a fresh
     * replay of the surviving branch exactly.
     */
    public static void clearOutcomesForBeacon(BlockStoreInterface store, Sha256Hash beaconHash) {
        if (store == null || beaconHash == null) {
            return;
        }
        String beaconHex = Utils.HEX.encode(beaconHash.getBytes());
        try {
            store.deletePosState(OUTCOME_SERVICE, summaryKey(beaconHash));
            Map<String, byte[]> rows = store.getPosStateByServicePrefix(
                    OUTCOME_SERVICE, beaconHex + "|");
            if (rows != null) {
                for (String key : rows.keySet()) {
                    if (key != null && key.startsWith(beaconHex + "|")) {
                        store.deletePosState(OUTCOME_SERVICE, key);
                    }
                }
            }
        } catch (UnsupportedOperationException unsupported) {
            // minimal fixture store
        } catch (Exception e) {
            throw new TransientCheckException(
                    "reference outcomes could not be cleared for beacon " + beaconHash, e);
        }
    }

    /** Branch-local effects accumulated while applying references in order. */
    private static final class Effects {
        final long beaconChainlength;
        final Map<Sha256Hash, Boolean> verdicts = new HashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final List<UserData> userData = new ArrayList<>();
        final List<Effect> effects = new ArrayList<>();
        final Map<OutpointKey, Sha256Hash> spentOutputs = new HashMap<>();
        final Map<Sha256Hash, Token> confirmedTokensByBlock = new HashMap<>();
        final Map<String, List<Token>> confirmedTokensById = new HashMap<>();
        final Set<Sha256Hash> confirmedOrders = new HashSet<>();

        Effects(long beaconChainlength) {
            this.beaconChainlength = beaconChainlength;
        }

        void accept(Block block) {
            Sha256Hash hash = block.getHash();
            verdicts.put(hash, Boolean.TRUE);
            blocks.put(hash, block);
            List<UserData> added = effectsOf(block);
            userData.addAll(added);
            effects.add(new Effect(hash, block.getBlockType(), added));
            recordSpends(block, hash);
            recordConfirmedToken(block, hash);
            if (block.getBlockType() == BlockType.BLOCKTYPE_ORDER_OPEN) {
                confirmedOrders.add(hash);
            }
        }

        void veto(Block block) {
            verdicts.put(block.getHash(), Boolean.FALSE);
            blocks.put(block.getHash(), block);
        }

        Boolean verdict(Sha256Hash hash) {
            return verdicts.get(hash);
        }

        /** Fold accepted ancestor effects into this beacon's branch overlay. */
        void mergeFrom(Effects other) {
            if (other == null || other == this) {
                return;
            }
            verdicts.putAll(other.verdicts);
            blocks.putAll(other.blocks);
            for (UserData row : other.userData) {
                if (!containsRow(userData, row)) {
                    userData.add(row);
                }
            }
            for (Effect effect : other.effects) {
                boolean present = false;
                for (Effect existing : effects) {
                    if (existing != null && effect != null
                            && java.util.Objects.equals(existing.blockHash(), effect.blockHash())) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    effects.add(effect);
                }
            }
            for (Map.Entry<OutpointKey, Sha256Hash> e : other.spentOutputs.entrySet()) {
                spentOutputs.putIfAbsent(e.getKey(), e.getValue());
            }
            confirmedTokensByBlock.putAll(other.confirmedTokensByBlock);
            for (Map.Entry<String, List<Token>> e : other.confirmedTokensById.entrySet()) {
                List<Token> target = confirmedTokensById.computeIfAbsent(e.getKey(),
                        k -> new ArrayList<>());
                for (Token token : e.getValue()) {
                    boolean present = false;
                    for (Token existing : target) {
                        if (existing != null && token != null
                                && java.util.Objects.equals(existing.getBlockHash(),
                                        token.getBlockHash())) {
                            present = true;
                            break;
                        }
                    }
                    if (!present) {
                        target.add(token);
                    }
                }
            }
            confirmedOrders.addAll(other.confirmedOrders);
        }

        private void recordSpends(Block block, Sha256Hash spender) {
            if (block.getTransactions() == null) {
                return;
            }
            for (Transaction tx : block.getTransactions()) {
                if (tx == null || tx.isCoinBase() || tx.getInputs() == null) {
                    continue;
                }
                for (TransactionInput in : tx.getInputs()) {
                    if (in == null || in.getOutpoint() == null) {
                        continue;
                    }
                    TransactionOutPoint op = in.getOutpoint();
                    if (op.getBlockHash() == null || op.getTxHash() == null) {
                        continue;
                    }
                    spentOutputs.putIfAbsent(OutpointKey.of(op), spender);
                }
            }
        }

        private void recordConfirmedToken(Block block, Sha256Hash hash) {
            if (block.getBlockType() != BlockType.BLOCKTYPE_TOKEN_CREATION
                    || block.getTransactions() == null || block.getTransactions().isEmpty()) {
                return;
            }
            Transaction tx = block.getTransactions().get(0);
            if (tx == null || tx.getData() == null) {
                return;
            }
            try {
                TokenInfo info = new TokenInfo().parse(tx.getData());
                Token token = info.getToken();
                if (token == null) {
                    return;
                }
                token.setConfirmed(true);
                token.setBlockHash(hash);
                confirmedTokensByBlock.put(hash, token);
                if (token.getTokenid() != null) {
                    confirmedTokensById.computeIfAbsent(token.getTokenid(), k -> new ArrayList<>()).add(token);
                }
            } catch (Exception ignore) {
                // Malformed token creation is rejected elsewhere; no overlay effect.
            }
        }
    }

    /** Confirmation-visible user-data rows produced by an accepted reference. */
    private static List<UserData> effectsOf(Block block) {
        List<UserData> out = new ArrayList<>();
        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return out;
        }
        BlockType type = block.getBlockType();
        if (type == BlockType.BLOCKTYPE_STABLECOIN_POLICY) {
            StablecoinPolicy policy = StablecoinPolicySupport.parsePolicy(block);
            if (policy == null) {
                return out;
            }
            Transaction tx = block.getTransactions().get(0);
            UserData row = new UserData();
            row.setBlockhash(block.getHash());
            row.setDataclassname(StablecoinPolicySupport.DATA_CLASS_NAME);
            row.setData(tx.getData());
            row.setPubKey(policy.getTokenid());
            row.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());
            out.add(row);
        } else if (type == BlockType.BLOCKTYPE_SECURITY_ACTION
                || type == BlockType.BLOCKTYPE_SECURITY_CLAIM) {
            Transaction tx = block.getTransactions().get(0);
            if (tx == null || tx.getData() == null) {
                return out;
            }
            String pubKey = null;
            try {
                if (type == BlockType.BLOCKTYPE_SECURITY_ACTION) {
                    net.bigtai.core.SecurityActionInfo action =
                            new net.bigtai.core.SecurityActionInfo().parse(tx.getData());
                    pubKey = action == null ? null : action.computeActionId();
                } else {
                    net.bigtai.core.SecurityClaimInfo claim =
                            new net.bigtai.core.SecurityClaimInfo().parse(tx.getData());
                    pubKey = claim == null ? null : claim.computeNullifier();
                }
            } catch (Exception ignore) {
                pubKey = null;
            }
            UserData row = new UserData();
            row.setBlockhash(block.getHash());
            row.setDataclassname(tx.getDataClassName());
            row.setData(tx.getData());
            row.setPubKey(pubKey);
            row.setBlocktype(type.ordinal());
            out.add(row);
        }
        return out;
    }

    /**
     * Evaluate every referenced block at {@code beaconChainlength} in ordered,
     * branch-local transition order. Missing blocks are a retryable dependency;
     * handler/store failures propagate.
     */
    public static Result evaluate(long beaconChainlength, Collection<Sha256Hash> references,
            BlockStoreInterface store, ServiceBase base) throws BlockStoreException {
        return evaluate(beaconChainlength, references, store, base, null);
    }

    /**
     * Branch-anchored variant: {@code ancestryAnchor} is the confirming
     * beacon's reward parent (fixed before the candidate beacon is chosen).
     * Slashing applicability is judged on this branch, never on the SLASHING
     * container's submitter-chosen parent.
     */
    public static Result evaluate(long beaconChainlength, Collection<Sha256Hash> references,
            BlockStoreInterface store, ServiceBase base, Sha256Hash ancestryAnchor)
            throws BlockStoreException {
        Sha256Hash anchorParent = deriveAnchorParent(ancestryAnchor, references, store);
        return evaluate(beaconChainlength, references, store, base, ancestryAnchor, anchorParent);
    }

    /**
     * Explicit branch-anchored variant: {@code beaconRewardParent} is the
     * confirming beacon's own reward parent (never its submitter-chosen DAG
     * parent). Anchor conflicts are resolved strictly on that reward ancestry.
     */
    public static Result evaluate(long beaconChainlength, Collection<Sha256Hash> references,
            BlockStoreInterface store, ServiceBase base, Sha256Hash ancestryAnchor,
            Sha256Hash beaconRewardParent)
            throws BlockStoreException {
        return evaluate(beaconChainlength, references, store, base, ancestryAnchor,
                beaconRewardParent, false);
    }

    /**
     * Validation-time evaluation for a candidate block whose reward parent may
     * still be an unconfirmed candidate beacon. The parent's own declared
     * references are derived deterministically at its chainlength from its
     * confirmed ancestry, using the same predicate as confirmation, so both
     * nodes agree on the candidate. Confirmation and outcome recording use the
     * strict form and defer until the parent summary exists.
     */
    public static Result evaluateForValidation(long beaconChainlength,
            Collection<Sha256Hash> references, BlockStoreInterface store, ServiceBase base,
            Sha256Hash ancestryAnchor, Sha256Hash beaconRewardParent)
            throws BlockStoreException {
        return evaluate(beaconChainlength, references, store, base, ancestryAnchor,
                beaconRewardParent, true);
    }

    private static Result evaluate(long beaconChainlength, Collection<Sha256Hash> references,
            BlockStoreInterface store, ServiceBase base, Sha256Hash ancestryAnchor,
            Sha256Hash beaconRewardParent, boolean allowUnconfirmedParent)
            throws BlockStoreException {
        if (references != null && !references.isEmpty()) {
            requireBranchAnchor(store, ancestryAnchor, "reference verdict");
        }
        if (!allowUnconfirmedParent && isValidationView(store)) {
            allowUnconfirmedParent = true;
            if (base == null) {
                base = validationBaseOf(store);
            }
        }
        if (references == null || references.isEmpty()) {
            return new Result(beaconChainlength, List.of(), new LinkedHashSet<>(), new LinkedHashSet<>(),
                    List.of(), List.of(), new LinkedHashSet<>());
        }
        if (store == null) {
            throw new VerificationException.MissingDependencyException(
                    "reference verdict store unavailable");
        }
        ServiceBase effectiveBase = allowUnconfirmedParent
                ? validationBase(store, base) : base;
        ReferenceConflicts conflicts = new ReferenceConflicts(store, effectiveBase, beaconRewardParent,
                allowUnconfirmedParent);
        // Read branch-indexed effects BEFORE loading candidate block bytes: a
        // pruned node must still reject a recorded-losing reference (and accept
        // an idempotent recorded winner) without fetching old block bodies.
        conflicts.preload();
        return evaluateWithConflicts(beaconChainlength, references, store, effectiveBase, ancestryAnchor,
                beaconRewardParent, conflicts);
    }

    /**
     * Evaluate references against an already-derived branch state at
     * {@code beaconRewardParent}. Used when deriving an unconfirmed parent's
     * outcome during validation without re-walking its ancestry.
     */
    private static Result evaluateWithAncestry(long beaconChainlength,
            Collection<Sha256Hash> references, BlockStoreInterface store, ServiceBase base,
            Sha256Hash ancestryAnchor, Sha256Hash beaconRewardParent, BranchState ancestry)
            throws BlockStoreException {
        if (references == null || references.isEmpty()) {
            return new Result(beaconChainlength, List.of(), new LinkedHashSet<>(), new LinkedHashSet<>(),
                    List.of(), List.of(), new LinkedHashSet<>());
        }
        if (store == null) {
            throw new VerificationException.MissingDependencyException(
                    "reference verdict store unavailable");
        }
        ReferenceConflicts conflicts = new ReferenceConflicts(store, base, beaconRewardParent, false);
        conflicts.useState(ancestry);
        return evaluateWithConflicts(beaconChainlength, references, store, base, ancestryAnchor,
                beaconRewardParent, conflicts);
    }

    private static Result evaluateWithConflicts(long beaconChainlength,
            Collection<Sha256Hash> references, BlockStoreInterface store, ServiceBase base,
            Sha256Hash ancestryAnchor, Sha256Hash beaconRewardParent, ReferenceConflicts conflicts)
            throws BlockStoreException {
        List<Sha256Hash> requested = new ArrayList<>(new LinkedHashSet<>(references));
        requested.removeIf(java.util.Objects::isNull);
        Effects effects = new Effects(beaconChainlength);
        if (conflicts.ancestryState != null && conflicts.ancestryState.cumulativeEffects != null) {
            effects.mergeFrom(conflicts.ancestryState.cumulativeEffects);
        }
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Set<Sha256Hash> inSet = new LinkedHashSet<>();
        List<Sha256Hash> input = new ArrayList<>();
        Map<Sha256Hash, Boolean> state = new HashMap<>();
        Set<Sha256Hash> accepted = new LinkedHashSet<>();
        Set<Sha256Hash> vetoed = new LinkedHashSet<>();
        Set<Sha256Hash> vetoedSoFar = new HashSet<>();
        List<Sha256Hash> evaluationOrder = new ArrayList<>();
        for (Sha256Hash hash : requested) {
            if (conflicts.branchVetoed.contains(hash)) {
                state.put(hash, false);
                vetoed.add(hash);
                vetoedSoFar.add(hash);
                evaluationOrder.add(hash);
                conflicts.recordOutcome(null, hash, false);
                continue;
            }
            if (conflicts.acceptedOnAncestry.contains(hash)) {
                // The branch summary is the authoritative verdict for a fact
                // already accepted on this ancestry. Return it before loading
                // or revalidating the old body, so a pruned node and a node
                // retaining the bytes reach the same answer.
                state.put(hash, true);
                accepted.add(hash);
                evaluationOrder.add(hash);
                conflicts.recordOutcome(null, hash, true);
                continue;
            }
            Block block = loadBlock(hash, store);
            if (block == null) {
                throw new VerificationException.MissingDependencyException(
                        "referenced block " + hash + " is not stored");
            }
            blocks.put(hash, block);
            inSet.add(hash);
            input.add(hash);
        }
        input.sort((a, b) -> {
            Block left = blocks.get(a);
            Block right = blocks.get(b);
            // Handler dependency ordering is PRIMARY: action sequence order and
            // action-before-claim must not be defeated by an unrelated DAG
            // height. Generic height/hash only breaks ties with the same key.
            String leftKey = orderKey(base, left);
            String rightKey = orderKey(base, right);
            int c = leftKey.compareTo(rightKey);
            if (c != 0) {
                return c;
            }
            c = Long.compare(left.getHeight(), right.getHeight());
            return c != 0 ? c : a.toString().compareTo(b.toString());
        });

        Sha256Hash branchAnchor = beaconRewardParent != null ? beaconRewardParent : ancestryAnchor;
        for (Sha256Hash hash : input) {
            evaluateRecursive(hash, beaconChainlength, branchAnchor, store, base, blocks, inSet, state,
                    vetoedSoFar, accepted, vetoed, evaluationOrder, effects, conflicts, new HashSet<>());
        }
        Set<Sha256Hash> branchVetoed = new LinkedHashSet<>(conflicts.branchVetoed);
        branchVetoed.addAll(vetoedSoFar);
        Map<Sha256Hash, java.math.BigInteger> fees = new LinkedHashMap<>(conflicts.onAncestryFees);
        for (Map.Entry<Sha256Hash, Block> e : blocks.entrySet()) {
            if (accepted.contains(e.getKey()) && e.getValue() != null) {
                java.math.BigInteger fee = feeSurplusOf(e.getValue(), store, beaconChainlength);
                if (fee != null) {
                    fees.put(e.getKey(), fee);
                }
            }
        }
        return new Result(beaconChainlength, evaluationOrder, accepted, vetoed,
                effects.effects, conflicts.outcomes, branchVetoed, fees,
                Collections.emptySet(), effects);
    }

    /**
     * Legacy callers passed either the confirming beacon itself or its reward
     * parent. If the block being evaluated names the candidate references it is
     * the confirming beacon, so its own reward parent is the scan start; an
     * ancestor context is scanned inclusively. A non-beacon block is kept as
     * the start marker so the scan rejects it deterministically.
     */
    private static Sha256Hash deriveAnchorParent(Sha256Hash ancestryAnchor,
            Collection<Sha256Hash> references, BlockStoreInterface store) throws BlockStoreException {
        if (ancestryAnchor == null || store == null) {
            return null;
        }
        Block anchor = store.get(ancestryAnchor);
        if (anchor == null) {
            // Missing ancestry is handled as a deferral only when an anchor
            // reference actually needs the ancestry query.
            return ancestryAnchor;
        }
        if (anchor.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
            return null;
        }
        if (anchor.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
            return ancestryAnchor;
        }
        try {
            net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                    .parseChecked(anchor.getTransactions().get(0).getData());
            if (ri != null && ri.getBlocks() != null && references != null) {
                for (Sha256Hash ref : references) {
                    if (ref != null && ri.getBlocks().contains(ref)) {
                        return ri.getPrevRewardHash();
                    }
                }
            }
        } catch (Exception ignore) {
            // Leave the beacon as the context; normal verification reports a
            // malformed reward header separately.
        }
        return ancestryAnchor;
    }

    /**
     * Deterministic conflict resolution for references with a handler-defined
     * conflict key (today: LayerAnchor (chainId, L1 height)). The accepted set
     * is built in reference order; an earlier accepted reference or an anchor
     * already referenced on the confirming beacon's reward ancestry wins, and
     * a later copy is vetoed. No local anchor table is consulted.
     */
    private static final class ReferenceConflicts {
        private final BlockStoreInterface store;
        private final ServiceBase base;
        private final Sha256Hash rewardParent;
        private final boolean allowUnconfirmedParent;
        private final Map<String, Sha256Hash> acceptedHere = new LinkedHashMap<>();
        /** M1: one accepted lifecycle transition per validator in THIS beacon. */
        private final Map<String, Sha256Hash> acceptedLifecycleHere = new LinkedHashMap<>();
        private final Map<String, Sha256Hash> onAncestry = new LinkedHashMap<>();
        private final Set<Sha256Hash> branchVetoed = new LinkedHashSet<>();
        private final Set<Sha256Hash> acceptedOnAncestry = new LinkedHashSet<>();
        private final Set<Sha256Hash> deferredOnAncestry = new LinkedHashSet<>();
        private final Map<Sha256Hash, java.math.BigInteger> onAncestryFees = new LinkedHashMap<>();
        private final List<Outcome> outcomes = new ArrayList<>();
        private boolean ancestryLoaded;
        private RuntimeException deferredFailure;

        ReferenceConflicts(BlockStoreInterface store, ServiceBase base, Sha256Hash rewardParent,
                boolean allowUnconfirmedParent) {
            this.store = store;
            this.base = base;
            this.rewardParent = rewardParent;
            this.allowUnconfirmedParent = allowUnconfirmedParent;
        }

        List<String> keysOf(Block block) {
            List<String> keys = new ArrayList<>();
            if (block == null || base == null) {
                return keys;
            }
            try {
                Optional<BlockTypeHandler> handler = base.handlerFor(block.getBlockType());
                if (handler.isPresent()) {
                    BlockTypeHandler h = handler.get();
                    String primary = h.referenceConflictKey(block);
                    if (primary != null && !primary.isEmpty()) {
                        keys.add(primary);
                    }
                    List<String> all = h.referenceConflictKeys(block);
                    if (all != null) {
                        for (String key : all) {
                            if (key != null && !key.isEmpty() && !keys.contains(key)) {
                                keys.add(key);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                // A malformed block's own checks report the failure; no key.
            }
            return keys;
        }

        String lifecycleKeyOf(Block block) {
            try {
                return net.bigtai.server.service.StakeService.lifecycleConflictKey(block, store);
            } catch (Exception e) {
                return null;
            }
        }

        boolean lifecycleConflicts(String key, Sha256Hash blockHash) {
            if (key == null) {
                return false;
            }
            Sha256Hash prior = acceptedLifecycleHere.get(key);
            return prior != null && !prior.equals(blockHash);
        }

        void acceptLifecycle(String key, Sha256Hash blockHash) {
            if (key != null) {
                acceptedLifecycleHere.putIfAbsent(key, blockHash);
            }
        }

        boolean conflicts(String key, Sha256Hash blockHash) throws BlockStoreException {
            if (key == null) {
                return false;
            }
            return conflicts(List.of(key), blockHash);
        }

        boolean conflicts(List<String> keys, Sha256Hash blockHash) throws BlockStoreException {
            if (keys == null || keys.isEmpty() || blockHash == null) {
                return false;
            }
            for (String key : keys) {
                if (key == null) {
                    continue;
                }
                Sha256Hash prior = acceptedHere.get(key);
                if (prior != null && !prior.equals(blockHash)) {
                    return true;
                }
            }
            if (deferredFailure != null) {
                throw deferredFailure;
            }
            ensureAncestryLoaded();
            if (branchVetoed.contains(blockHash)) {
                return true;
            }
            for (String key : keys) {
                if (key == null) {
                    continue;
                }
                Sha256Hash ancestor = onAncestry.get(keyHash(key));
                if (ancestor != null && !ancestor.equals(blockHash)) {
                    return true;
                }
            }
            return false;
        }

        void accept(String key, Sha256Hash blockHash) {
            if (key != null) {
                accept(List.of(key), blockHash);
            }
        }

        void accept(List<String> keys, Sha256Hash blockHash) {
            if (keys == null || blockHash == null) {
                return;
            }
            for (String key : keys) {
                if (key != null && !key.isEmpty()) {
                    acceptedHere.putIfAbsent(key, blockHash);
                }
            }
        }

        void recordOutcome(String key, Sha256Hash blockHash, boolean accepted) {
            recordOutcomeKeys(key == null ? List.of() : List.of(key), blockHash, accepted);
        }

        void recordOutcomeKeys(List<String> keys, Sha256Hash blockHash, boolean accepted) {
            List<String> normalized = new ArrayList<>();
            if (keys != null) {
                for (String key : keys) {
                    if (key != null && !key.isEmpty() && !normalized.contains(key)) {
                        normalized.add(key);
                    }
                }
            }
            outcomes.add(new Outcome(normalized.isEmpty() ? null : normalized.get(0),
                    normalized, blockHash, accepted));
        }

        void preload() throws BlockStoreException {
            ensureAncestryLoaded();
        }

        private BranchState ancestryState;

        void useState(BranchState state) {
            if (state == null) {
                ancestryLoaded = true;
                return;
            }
            this.ancestryState = state;
            onAncestry.putAll(state.winners);
            acceptedOnAncestry.addAll(state.accepted);
            branchVetoed.addAll(state.losing);
            onAncestryFees.putAll(state.fees);
            deferredOnAncestry.addAll(state.deferred);
            ancestryLoaded = true;
        }

        private void ensureAncestryLoaded() throws BlockStoreException {
            if (ancestryLoaded) {
                return;
            }
            if (rewardParent == null || store == null) {
                ancestryLoaded = true;
                return;
            }
            BranchState state = new BranchState();
            loadBranchSummary(store, rewardParent, state, base, allowUnconfirmedParent);
            useState(state);
        }
    }

    private static String orderKey(ServiceBase base, Block block) {
        if (base == null || block == null) {
            return "";
        }
        try {
            return base.handlerFor(block.getBlockType())
                    .map(handler -> handler.preConfirmOrderKey(block))
                    .orElse("");
        } catch (Exception ignore) {
            return "";
        }
    }

    private static java.math.BigInteger feeSurplusOf(Block block, BlockStoreInterface store,
            long beaconChainlength) {
        if (block == null || store == null) {
            return null;
        }
        try {
            net.bigtai.params.NetworkParameters params = store.getParams();
            if (params == null) {
                return null;
            }
            return net.bigtai.server.service.SlotService.computeFeeSurplus(block, store, params,
                    beaconChainlength);
        } catch (Exception ignore) {
            // The consumer still computes it when the body is available and
            // defers when not; an unrecorded fee is never treated as zero.
            return null;
        }
    }

    private static Block loadBlock(Sha256Hash hash, BlockStoreInterface store)
            throws BlockStoreException {
        Block block = store.get(hash);
        if (block == null) {
            try {
                BlockWrap wrap = store.getBlockWrap(hash);
                block = wrap == null ? null : wrap.getBlock();
            } catch (Exception ignore) {
                block = null;
            }
        }
        return block;
    }

    private static boolean evaluateRecursive(Sha256Hash hash, long beaconChainlength,
            Sha256Hash ancestryAnchor, BlockStoreInterface store, ServiceBase base,
            Map<Sha256Hash, Block> blocks, Set<Sha256Hash> inSet,
            Map<Sha256Hash, Boolean> state, Set<Sha256Hash> vetoedSoFar,
            Set<Sha256Hash> accepted, Set<Sha256Hash> vetoed, List<Sha256Hash> evaluationOrder,
            Effects effects, ReferenceConflicts conflicts, Set<Sha256Hash> visiting)
            throws BlockStoreException {
        Boolean done = state.get(hash);
        if (done != null) {
            return done;
        }
        if (!visiting.add(hash)) {
            return true; // defensive cycle guard
        }
        Block block = blocks.get(hash);
        if (block == null) {
            block = loadBlock(hash, store);
            if (block == null) {
                throw new VerificationException.MissingDependencyException(
                        "referenced block " + hash + " is not stored");
            }
            blocks.put(hash, block);
        }
        boolean rejected = false;
        // Funding dependencies in this same beacon are applied first, so their
        // accepted effects are visible to this reference.
        if (block.getTransactions() != null) {
            for (Transaction tx : block.getTransactions()) {
                if (tx.isCoinBase() || tx.getInputs() == null) {
                    continue;
                }
                for (TransactionInput input : tx.getInputs()) {
                    if (input.getOutpoint() == null) {
                        continue;
                    }
                    Sha256Hash source = input.getOutpoint().getBlockHash();
                    if (source != null && inSet.contains(source) && !source.equals(hash)) {
                        boolean sourceAccepted = evaluateRecursive(source, beaconChainlength,
                                ancestryAnchor, store, base, blocks, inSet, state, vetoedSoFar,
                                accepted, vetoed, evaluationOrder, effects, conflicts, visiting);
                        if (!sourceAccepted) {
                            rejected = true;
                        }
                    }
                }
            }
        }
        List<String> conflictKeys = conflicts.keysOf(block);
        String lifecycleKey = conflicts.lifecycleKeyOf(block);
        if (!rejected && (conflicts.conflicts(conflictKeys, hash)
                || conflicts.lifecycleConflicts(lifecycleKey, hash))) {
            // M1: two different STAKE/EXIT/SLASHING wrappers for the same
            // validator in one beacon are mutually exclusive. Reject the
            // later one deterministically instead of applying both and
            // letting per-validator ledger generation diverge.
            rejected = true;
        }
        if (!rejected) {
            Set<Sha256Hash> alreadyRejected = new HashSet<>(vetoedSoFar);
            alreadyRejected.addAll(conflicts.branchVetoed);
            BlockStoreInterface effective = effectiveStore(store, effects, alreadyRejected,
                    conflicts.acceptedOnAncestry, ancestryAnchor);
            rejected = !preConfirmAllows(block, beaconChainlength, ancestryAnchor, alreadyRejected,
                    effective, base);
        }
        visiting.remove(hash);
        state.put(hash, !rejected);
        evaluationOrder.add(hash);
        conflicts.recordOutcomeKeys(conflictKeys, hash, !rejected);
        if (rejected) {
            vetoed.add(hash);
            vetoedSoFar.add(hash);
            conflicts.branchVetoed.add(hash);
            effects.veto(block);
        } else {
            conflicts.accept(conflictKeys, hash);
            conflicts.acceptLifecycle(lifecycleKey, hash);
            accepted.add(hash);
            effects.accept(block);
        }
        return !rejected;
    }

    /** Branch-anchored pre-confirm predicate. */
    public static boolean preConfirmAllows(Block referenced, long beaconChainlength,
            Sha256Hash ancestryAnchor, Set<Sha256Hash> rejectedReferences,
            BlockStoreInterface store, ServiceBase base) throws BlockStoreException {
        if (referenced == null) {
            return false;
        }
        if (store != null && !(store instanceof EffectsOverlay)) {
            requireBranchAnchor(store, ancestryAnchor, "pre-confirm verdict");
        }
        if (referenced.getBlockType() == BlockType.BLOCKTYPE_SLASHING && ancestryAnchor != null) {
            // Verification applicability and confirmation apply must use the
            // confirming beacon's branch, not the container's chosen parent.
            if (!net.bigtai.server.service.StakeService.slashingAppliesOnBranch(
                    referenced, ancestryAnchor, store)) {
                return false;
            }
        }
        Optional<BlockTypeHandler> handler = base == null
                ? Optional.empty() : base.handlerFor(referenced.getBlockType());
        if (handler.isEmpty()) {
            return true;
        }
        BlockStoreInterface branchRead = store;
        if (store != null && !(store instanceof EffectsOverlay)) {
            Set<Sha256Hash> accepted = Collections.emptySet();
            Set<Sha256Hash> losing = Collections.emptySet();
            if (ancestryAnchor != null) {
                ReferenceConflicts conflicts = new ReferenceConflicts(store, base, ancestryAnchor,
                        isValidationView(store));
                conflicts.preload();
                accepted = conflicts.acceptedOnAncestry;
                losing = conflicts.branchVetoed;
            }
            branchRead = effectiveStore(store, new Effects(beaconChainlength), losing, accepted,
                    ancestryAnchor);
        }
        SolidityContext ctx = SolidityContext.builder()
                .block(referenced).store(branchRead).blockHash(referenced.getHash())
                .height(referenced.getHeight()).chainlength(beaconChainlength)
                .confirmation(false).rejectedReferences(rejectedReferences)
                .branchAnchor(ancestryAnchor).base(base).build();
        try {
            return handler.get().checkPreConfirm(ctx);
        } catch (TransientCheckException e) {
            throw e;
        } catch (BlockStoreException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "pre-confirm veto is not derivable for " + referenced.getHashAsString(), e);
        }
    }

    /**
     * Branch-scoped store view for consensus validation of one block on the
     * branch ending at {@code ancestryAnchor}. Local confirmation flags,
     * rejected-block parking and accepted-reference effects are normalized to
     * the branch summary instead of this node's local columns. A caller that
     * has no branch anchor keeps its plain store.
     */
    public static BlockStoreInterface branchView(BlockStoreInterface store, long beaconChainlength,
            Sha256Hash ancestryAnchor, ServiceBase base) throws BlockStoreException {
        if (store == null || store instanceof EffectsOverlay || ancestryAnchor == null) {
            return store;
        }
        ReferenceConflicts conflicts = new ReferenceConflicts(store, base, ancestryAnchor,
                isValidationView(store));
        conflicts.preload();
        return effectiveStore(store, new Effects(beaconChainlength),
                conflicts.branchVetoed, conflicts.acceptedOnAncestry, ancestryAnchor);
    }

    /**
     * Branch-scoped store view carrying one evaluated verdict's effects. Used
     * by connect/lazy repair so an order record derived while confirming a
     * beacon reads the same branch token truth as the confirmation overlay
     * instead of this node's local confirmation flags.
     */
    public static BlockStoreInterface branchViewForVerdict(BlockStoreInterface store, Result verdict,
            Sha256Hash branchAnchor) {
        if (store == null) {
            return null;
        }
        if (store instanceof EffectsOverlay || verdict == null || verdict.branchEffects() == null) {
            return store;
        }
        return effectiveStore(store, verdict.branchEffects(), verdict.branchVetoed(),
                verdict.accepted(), branchAnchor);
    }

    /**
     * Consensus confirmation reads must be a function of the confirming
     * branch, never a node's local {@code confirmed}/Invalid column. Every
     * consensus entry point either supplies an ancestry anchor (so the
     * effects overlay derives confirmation from branch summaries) or already
     * passes the effects overlay itself. A raw store without an anchor is a
     * programming error: fail closed rather than leak node-local state.
     */
    private static void requireBranchAnchor(BlockStoreInterface store, Sha256Hash ancestryAnchor,
            String operation) {
        if (store == null || store instanceof EffectsOverlay) {
            return;
        }
        if (ancestryAnchor == null) {
            throw new IllegalStateException(
                    operation + " requires a branch ancestry anchor for consensus reads");
        }
    }

    /**
     * Overlay view of the store carrying the earlier accepted references'
     * effects. Branch-derived prior vetoes (real {@code solid < 0} rows) are
     * preserved untouched; only the explicit branch verdicts from this beacon
     * are layered on top.
     */
    static BlockStoreInterface effectiveStore(BlockStoreInterface delegate, Effects effects) {
        return effectiveStore(delegate, effects, Collections.emptySet(),
                Collections.emptySet(), null);
    }

    static BlockStoreInterface effectiveStore(BlockStoreInterface delegate, Effects effects,
            Set<Sha256Hash> branchVetoed) {
        return effectiveStore(delegate, effects, branchVetoed, Collections.emptySet(), null);
    }

    static BlockStoreInterface effectiveStore(BlockStoreInterface delegate, Effects effects,
            Set<Sha256Hash> branchVetoed, Set<Sha256Hash> branchAccepted, Sha256Hash branchAnchor) {
        if (delegate == null || effects == null) {
            return delegate;
        }
        final Set<Sha256Hash> acceptedOnBranch = branchAccepted == null
                ? Collections.emptySet() : branchAccepted;
        final Map<Sha256Hash, Long> derivedPositions = new HashMap<>();
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BlockStoreInterface.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class, ValidationView.class, EffectsOverlay.class,
                        BranchScoped.class, WritableDelegate.class },
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == ValidationView.class) {
                        if ("validationBase".equals(method.getName())) {
                            return delegate instanceof ValidationView view
                                    ? view.validationBase() : null;
                        }
                        if ("rawStore".equals(method.getName())) {
                            // Preserve the effects overlay if a caller rewraps
                            // this proxy for validation-mode reads.
                            return proxy;
                        }
                    }
                    if (method.getDeclaringClass() == WritableDelegate.class) {
                        if ("writableDelegate".equals(method.getName())) {
                            return delegate;
                        }
                    }
                    if (method.getDeclaringClass() == BranchScoped.class) {
                        if ("branchAnchor".equals(method.getName())) {
                            return branchAnchor;
                        }
                        if ("effectChainlength".equals(method.getName())) {
                            Sha256Hash hash = (Sha256Hash) args[0];
                            Boolean verdict = effects.verdict(hash);
                            return verdict != null && verdict ? effects.beaconChainlength : -1L;
                        }
                    }
                    String name = method.getName();
                    try {
                        switch (name) {
                            case "toString":
                                return "ReferenceEffects[" + delegate + "]";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            case "getBlockEvaluationsByhashs": {
                                Sha256Hash h = (Sha256Hash) args[0];
                                Boolean verdict = effects.verdict(h);
                                if (verdict != null) {
                                    Block b = effects.blocks.get(h);
                                    long height = b == null ? 0L : b.getHeight();
                                    if (verdict) {
                                        return BlockEvaluation.build(h, height, effects.beaconChainlength,
                                                0L, 0L, 2L, true);
                                    }
                                    return BlockEvaluation.build(h, height, -1L, 0L, 0L, -1L, false);
                                }
                                Object real = invoke(delegate, method, args);
                                if (branchVetoed != null && branchVetoed.contains(h)) {
                                    long height = 0L;
                                    if (real instanceof BlockEvaluation e) {
                                        height = e.getHeight();
                                    }
                                    return BlockEvaluation.build(h, height, -1L, 0L, 0L, -1L, false);
                                }
                                if (acceptedOnBranch.contains(h)) {
                                    if (real instanceof BlockEvaluation e && e.isConfirmed()) {
                                        return e;
                                    }
                                    long height = real instanceof BlockEvaluation e ? e.getHeight()
                                            : blockHeightOf(delegate, h);
                                    long cl = derivedPositions.computeIfAbsent(h,
                                            k -> branchConfirmationChainlength(delegate, branchAnchor, k));
                                    if (cl < 0) {
                                        cl = effects.beaconChainlength;
                                    }
                                    return BlockEvaluation.build(h, height, cl, 0L, 0L, 2L, true);
                                }
                                if (real instanceof BlockEvaluation e) {
                                    // A local confirmed/Invalid flag for a block that is
                                    // NOT accepted on this branch is not a branch fact.
                                    if (e.isConfirmed() || e.getSolid() < 0) {
                                        return BlockEvaluation.build(h, e.getHeight(), -1L,
                                                0L, 0L, -1L, false);
                                    }
                                }
                                // Local solid<0 parking is NOT a branch fact:
                                // normalize it away for the branch evaluation.
                                if (real instanceof BlockEvaluation e && e.getSolid() < 0) {
                                    return BlockEvaluation.build(h, e.getHeight(), e.getChainlength() < 0 ? 0L
                                            : e.getChainlength(), 0L, 0L, 0L, false);
                                }
                                return real;
                            }
                            case "isBlockConfirmed": {
                                Sha256Hash h = (Sha256Hash) args[0];
                                Boolean verdict = effects.verdict(h);
                                if (verdict != null) {
                                    return verdict;
                                }
                                if (branchVetoed != null && branchVetoed.contains(h)) {
                                    return false;
                                }
                                return acceptedOnBranch.contains(h);
                            }
                            case "getBlockWrap": {
                                Sha256Hash h = (Sha256Hash) args[0];
                                Boolean verdict = effects.verdict(h);
                                if (verdict != null) {
                                    Block b = effects.blocks.get(h);
                                    if (b == null) {
                                        b = (Block) invoke(delegate, net.bigtai.store.BlockStoreInterface.class
                                                .getMethod("get", Sha256Hash.class), new Object[] { h });
                                    }
                                    BlockEvaluation eval = verdict
                                            ? BlockEvaluation.build(h, b == null ? 0 : b.getHeight(),
                                                    effects.beaconChainlength, 0L, 0L, 2L, true)
                                            : BlockEvaluation.build(h, b == null ? 0 : b.getHeight(),
                                                    -1L, 0L, 0L, -1L, false);
                                    return b == null ? null : new BlockWrap(b, eval, b.getParams());
                                }
                                Object real = invoke(delegate, method, args);
                                BlockWrap wrap = real instanceof BlockWrap w ? w : null;
                                Block b = wrap != null ? wrap.getBlock()
                                        : (Block) invoke(delegate, net.bigtai.store.BlockStoreInterface.class
                                                .getMethod("get", Sha256Hash.class), new Object[] { h });
                                if (b == null) {
                                    return null;
                                }
                                if (branchVetoed != null && branchVetoed.contains(h)) {
                                    return new BlockWrap(b, BlockEvaluation.build(h, b.getHeight(),
                                            -1L, 0L, 0L, -1L, false), b.getParams());
                                }
                                if (acceptedOnBranch.contains(h)) {
                                    if (wrap != null && wrap.getBlockEvaluation() != null
                                            && wrap.getBlockEvaluation().isConfirmed()) {
                                        return wrap;
                                    }
                                    long cl = derivedPositions.computeIfAbsent(h,
                                            k -> branchConfirmationChainlength(delegate, branchAnchor, k));
                                    if (cl < 0) {
                                        cl = effects.beaconChainlength;
                                    }
                                    return new BlockWrap(b, BlockEvaluation.build(h, b.getHeight(), cl,
                                            0L, 0L, 2L, true), b.getParams());
                                }
                                if (wrap != null && wrap.getBlockEvaluation() != null
                                        && (wrap.getBlockEvaluation().isConfirmed()
                                                || wrap.getBlockEvaluation().getSolid() < 0)) {
                                    return new BlockWrap(b, BlockEvaluation.build(h, b.getHeight(),
                                            -1L, 0L, 0L, -1L, false), b.getParams());
                                }
                                return wrap != null ? wrap : real;
                            }
                            case "getUserDataListByBlocktype": {
                                int blocktype = (Integer) args[0];
                                List<UserData> merged = new ArrayList<>();
                                Object real = invoke(delegate, method, args);
                                if (real instanceof List<?> list) {
                                    for (Object row : list) {
                                        merged.add((UserData) row);
                                    }
                                }
                                for (UserData added : effects.userData) {
                                    if (added.getBlocktype() == blocktype && !containsRow(merged, added)) {
                                        merged.add(added);
                                    }
                                }
                                return merged;
                            }
                            case "getUserDataListWithBlocktypePubKeyList": {
                                int blocktype = (Integer) args[0];
                                @SuppressWarnings("unchecked")
                                List<String> keys = (List<String>) args[1];
                                List<UserData> merged = new ArrayList<>();
                                Object real = invoke(delegate, method, args);
                                if (real instanceof List<?> list) {
                                    for (Object row : list) {
                                        merged.add((UserData) row);
                                    }
                                }
                                for (UserData added : effects.userData) {
                                    if (added.getBlocktype() == blocktype && added.getPubKey() != null
                                            && keys != null && keys.contains(added.getPubKey())
                                            && !containsRow(merged, added)) {
                                        merged.add(added);
                                    }
                                }
                                return merged;
                            }
                            case "getTransactionOutput": {
                                Sha256Hash blockHash = (Sha256Hash) args[0];
                                Sha256Hash txHash = (Sha256Hash) args[1];
                                long index = ((Number) args[2]).longValue();
                                UTXO utxo = (UTXO) invoke(delegate, method, args);
                                return applySpend(utxo, new OutpointKey(blockHash, txHash, index), effects);
                            }
                            case "getTransactionOutputs": {
                                Sha256Hash blockHash = (Sha256Hash) args[0];
                                Sha256Hash txHash = (Sha256Hash) args[1];
                                @SuppressWarnings("unchecked")
                                Collection<Long> indices = (Collection<Long>) args[2];
                                Map<Long, UTXO> real = new LinkedHashMap<>();
                                Object value = invoke(delegate, method, args);
                                if (value instanceof Map<?, ?> map) {
                                    for (Map.Entry<?, ?> e : map.entrySet()) {
                                        real.put(((Number) e.getKey()).longValue(), (UTXO) e.getValue());
                                    }
                                }
                                if (indices != null) {
                                    for (Long idx : indices) {
                                        if (idx != null && real.containsKey(idx)) {
                                            real.put(idx, applySpend(real.get(idx),
                                                    new OutpointKey(blockHash, txHash, idx), effects));
                                        }
                                    }
                                }
                                return real;
                            }
                            case "getOutputSpentStatus": {
                                @SuppressWarnings("unchecked")
                                Collection<TransactionOutPoint> outpoints =
                                        (Collection<TransactionOutPoint>) args[0];
                                Map<TransactionOutPoint, OutputSpentStatus> real = new LinkedHashMap<>();
                                Object value = invoke(delegate, method, args);
                                if (value instanceof Map<?, ?> map) {
                                    for (Map.Entry<?, ?> e : map.entrySet()) {
                                        real.put((TransactionOutPoint) e.getKey(),
                                                (OutputSpentStatus) e.getValue());
                                    }
                                }
                                if (outpoints != null) {
                                    for (TransactionOutPoint op : outpoints) {
                                        if (op == null) {
                                            continue;
                                        }
                                        Sha256Hash spender = effects.spentOutputs.get(OutpointKey.of(op));
                                        if (spender != null) {
                                            real.put(op, new OutputSpentStatus(true, spender,
                                                    effects.beaconChainlength));
                                        }
                                    }
                                }
                                return real;
                            }
                            case "getTokenID": {
                                String tokenid = (String) args[0];
                                List<Token> merged = new ArrayList<>();
                                Object real = invoke(delegate, method, args);
                                if (real instanceof List<?> list) {
                                    for (Object row : list) {
                                        Token token = (Token) row;
                                        Sha256Hash tokenBlock = token.getBlockHash();
                                        boolean branchConfirmed = tokenBlock != null
                                                && (effects.confirmedTokensByBlock.containsKey(tokenBlock)
                                                    || acceptedOnBranch.contains(tokenBlock)
                                                    || branchAcceptsBlock(delegate, branchAnchor, tokenBlock));
                                        // A node-local confirmed flag on a token row is not a
                                        // branch fact. Clear it for EVERY row whose issuance
                                        // block is not confirmed on this branch, even when the
                                        // issuance block bytes are absent (pruned/queue-only).
                                        token.setConfirmed(branchConfirmed);
                                        merged.add(token);
                                    }
                                }
                                List<Token> added = effects.confirmedTokensById.get(tokenid);
                                if (added != null) {
                                    for (Token token : added) {
                                        boolean present = false;
                                        for (Token existing : merged) {
                                            if (token.getBlockHash() != null
                                                    && token.getBlockHash().equals(existing.getBlockHash())) {
                                                present = true;
                                                break;
                                            }
                                        }
                                        if (!present) {
                                            merged.add(token);
                                        }
                                    }
                                }
                                return merged;
                            }
                            case "getTokenByBlockHash": {
                                Sha256Hash hash = (Sha256Hash) args[0];
                                Token token = (Token) invoke(delegate, method, args);
                                Token added = effects.confirmedTokensByBlock.get(hash);
                                if (added != null) {
                                    if (token == null) {
                                        return added;
                                    }
                                    token.setConfirmed(true);
                                } else if (token != null) {
                                    token.setConfirmed(acceptedOnBranch.contains(hash)
                                            || branchAcceptsBlock(delegate, branchAnchor, hash));
                                }
                                return token;
                            }
                            case "getTokenAnyConfirmed": {
                                String tokenid = (String) args[0];
                                long tokenIndex = ((Number) args[1]).longValue();
                                List<Token> added = effects.confirmedTokensById.get(tokenid);
                                if (added != null) {
                                    for (Token token : added) {
                                        if (token.getTokenindex() == tokenIndex) {
                                            return true;
                                        }
                                    }
                                }
                                Object real = invoke(delegate, net.bigtai.store.BlockStoreInterface.class
                                        .getMethod("getTokenID", String.class), new Object[] { tokenid });
                                if (real instanceof List<?> tokens) {
                                    for (Object row : tokens) {
                                        Token token = (Token) row;
                                        if (token == null || token.getTokenindex() != tokenIndex) {
                                            continue;
                                        }
                                        Sha256Hash tokenBlock = token.getBlockHash();
                                        if (tokenBlock != null
                                                && (effects.confirmedTokensByBlock.containsKey(tokenBlock)
                                                    || acceptedOnBranch.contains(tokenBlock)
                                                    || branchAcceptsBlock(delegate, branchAnchor, tokenBlock))) {
                                            return true;
                                        }
                                    }
                                }
                                return false;
                            }
                            case "getTokenIssuingConfirmedBlock": {
                                String tokenid = (String) args[0];
                                long tokenIndex = ((Number) args[1]).longValue();
                                List<Token> added = effects.confirmedTokensById.get(tokenid);
                                if (added != null) {
                                    for (Token token : added) {
                                        if (token.getTokenindex() == tokenIndex
                                                && effects.blocks.containsKey(token.getBlockHash())) {
                                            Block b = effects.blocks.get(token.getBlockHash());
                                            return new BlockWrap(b, BlockEvaluation.build(
                                                    b.getHash(), b.getHeight(),
                                                    effects.beaconChainlength, 0L, 0L, 2L, true),
                                                    b.getParams());
                                        }
                                    }
                                }
                                break;
                            }
                            case "getOrder": {
                                Sha256Hash orderHash = (Sha256Hash) args[0];
                                OrderRecord order = (OrderRecord) invoke(delegate, method, args);
                                if (order == null && effects.confirmedOrders.contains(orderHash)) {
                                    order = confirmOrderRecord(effects.blocks.get(orderHash),
                                            (BlockStoreInterface) proxy);
                                }
                                if (order != null && effects.confirmedOrders.contains(order.getBlockHash())) {
                                    order.setConfirmed(true);
                                }
                                return order;
                            }
                            default:
                                break;
                        }
                        return invoke(delegate, method, args);
                    } catch (InvocationTargetException e) {
                        Throwable cause = e.getCause();
                        if (cause instanceof RuntimeException re) {
                            throw re;
                        }
                        if (cause instanceof Error er) {
                            throw er;
                        }
                        throw cause;
                    }
                });
    }

    private static long blockHeightOf(BlockStoreInterface store, Sha256Hash hash) {
        try {
            Block block = store == null ? null : store.get(hash);
            return block == null ? 0L : block.getHeight();
        } catch (Exception e) {
            return 0L;
        }
    }

    /**
     * True when {@code target} is confirmed on the branch ending at
     * {@code branchAnchor} by reward ancestry (the target itself is an
     * ancestor beacon/genesis, or an ancestor beacon references it). The
     * overlay effects cover references accepted in this evaluation; this
     * ancestry check keeps token truth consistent with the raw branch-anchor
     * path for rows whose issuing block is itself a confirmed ancestry block.
     */
    private static boolean branchAcceptsBlock(BlockStoreInterface store, Sha256Hash branchAnchor,
            Sha256Hash target) {
        if (store == null || branchAnchor == null || target == null) {
            return false;
        }
        try {
            return SettlementReferences.confirmationChainlengthOnAncestry(target, branchAnchor, store) >= 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * The chainlength of the confirming beacon that accepted {@code target} on
     * the branch ending at {@code branchAnchor}, or -1 when it cannot be
     * derived from the branch summaries. Branch summaries are cumulative, so
     * the OLDEST beacon present on this branch whose summary accepts the target
     * is its confirming position.
     */
    private static long branchConfirmationChainlength(BlockStoreInterface store, Sha256Hash branchAnchor,
            Sha256Hash target) {
        if (store == null || branchAnchor == null || target == null) {
            return -1L;
        }
        Set<Sha256Hash> visited = new HashSet<>();
        Sha256Hash cursor = branchAnchor;
        long found = -1L;
        while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor) && visited.add(cursor)) {
            Block block;
            try {
                block = store.get(cursor);
            } catch (Exception e) {
                return found;
            }
            if (block == null || block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                break;
            }
            byte[] summary;
            try {
                summary = store.getPosState(OUTCOME_SERVICE, summaryKey(cursor));
            } catch (Exception e) {
                return found;
            }
            if (summary == null) {
                break;
            }
            Set<Sha256Hash> accepted = new HashSet<>();
            try {
                parseSummary(new String(summary, java.nio.charset.StandardCharsets.UTF_8),
                        new HashMap<>(), accepted, new HashSet<>());
            } catch (Exception e) {
                return found;
            }
            if (!accepted.contains(target)) {
                break;
            }
            try {
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(block.getTransactions().get(0).getData());
                if (ri != null) {
                    found = ri.getChainlength();
                }
            } catch (Exception ignore) {
                // leave the last derived position
            }
            cursor = rewardParentOf(cursor, store);
        }
        return found;
    }

    private static boolean containsRow(List<UserData> rows, UserData candidate) {
        for (UserData row : rows) {
            if (java.util.Objects.equals(row.getBlockhash(), candidate.getBlockhash())
                    && java.util.Objects.equals(row.getBlocktype(), candidate.getBlocktype())
                    && java.util.Objects.equals(row.getDataclassname(), candidate.getDataclassname())
                    && java.util.Objects.equals(row.getPubKey(), candidate.getPubKey())) {
                return true;
            }
        }
        return false;
    }

    private static UTXO applySpend(UTXO utxo, OutpointKey key, Effects effects) {
        if (utxo == null) {
            return null;
        }
        Sha256Hash spender = effects.spentOutputs.get(key);
        if (spender != null) {
            utxo.setSpent(true);
            utxo.setSpenderBlockHash(spender);
            utxo.setConfirmed(true);
        }
        return utxo;
    }

    private static OrderRecord confirmOrderRecord(Block block, BlockStoreInterface store) {
        if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_ORDER_OPEN
                || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return null;
        }
        try {
            return OrderRecordDerivation.derive(block, block.getParams(), store, true);
        } catch (Exception ignore) {
            return null;
        }
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            method.setAccessible(true);
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e;
        }
    }
}
