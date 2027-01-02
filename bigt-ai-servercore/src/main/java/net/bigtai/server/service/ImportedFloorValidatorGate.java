package net.bigtai.server.service;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Block;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorCoreJournal;
import net.bigtai.store.SnapfloorState;

/**
 * CR-1/CR-4/CR-5/CR-6/CR-7/CR-8 (2026-12-31 consensus reset review), their
 * follow-ups F-1/F-2 (plan §16.30 - §16.33) and the M-series/V-series fixes
 * (plan §16.34, 2027-01-01 review): imported-floor validator exclusion gate.
 *
 * <p>A node whose verified floor is {@link SnapshotFloor#FLOOR_SOURCE_SNAPSHOT}
 * (an imported snapshot) has no live stake history below the floor's
 * {@code W_confirmed} window, while the consensus lookback it must answer is
 * the maximum of the withdrawal delay and the seat lease
 * ({@link #requiredLookbackEpochs(long)}). It therefore must not propose,
 * attest or build blocks. This gate decides validator eligibility only: it
 * changes no block acceptance rule, no fold format, no genesis/activation
 * epoch, and it never refuses a node without a persisted floor.</p>
 *
 * <p>CR-6: every persisted floor is loaded and verified through the centralized
 * fail-closed {@link net.bigtai.store.VerifiedFloorBaseline} (via
 * {@link AncestryCheckpointIndex#loadCurrentFloorBaseline}) before its
 * {@code floorSource} is used. A raw persisted flag is never trusted, any
 * verification failure refuses, and a source other than
 * {@link SnapshotFloor#FLOOR_SOURCE_SNAPSHOT} or
 * {@link SnapshotFloor#FLOOR_SOURCE_LOCAL} refuses. A store with no persisted
 * floor, or one exposing no snapshot floor capability, is allowed unchanged.
 * M-6/V-6: the verified baseline is memoised per (floor/evidence/membership/
 * terminator/anchor row digests plus a digest over the sorted membership-image
 * rows, slotsPerEpoch, era), so repeated evaluations in one slot verify once
 * while a replaced or tampered floor (including a tampered membership image)
 * re-verifies.</p>
 *
 * <p>CR-5/M-2/M-3/V-1/V-3/V-8: epoch arithmetic alone never opens the gate. The
 * gate proves the live reads the duty path enforces actually work, read-only,
 * in enforcement order: the live fold from the confirmed reward tip (resolved
 * through the duty path's own tip accessor, M-6), the live fold from the
 * selection boundary beacon the gated read resolves with
 * {@link RandaoService#boundaryHashForSnapshot} at the <em>current slot</em>
 * (M-2, never a chain-epoch walk), a dry run of
 * {@link SlotService#selectionValidators} (including its active-set ancestry
 * fallback) and the {@link ValidatorDutyReadProbe} seam installed by
 * {@code ValidatorDutyService}. The probe is split by {@link DutyRole}:
 * {@code BUILD} and {@code PROPOSE} check selection and proposer reads,
 * {@code ATTEST} adds the schedule, stake and Casper reads, and the ghost reads
 * are never probed because both callers already handle a GHOST failure per slot
 * (V-3). Every deferral names the failing call. A snapshot-imported floor whose
 * live reads still defer is refused with a deterministic
 * {@code live-history-deferral} reason instead of allowing duty and throwing on
 * the first read.</p>
 *
 * <p>V-1/V-8: probe successes are cached per (floor checkpoint, chain epoch, slot
 * epoch, slotsPerEpoch, era, confirmed tip hash) and per role; W-4 reuses the
 * proven tip's proof while a new tip strictly extends it in the same epoch,
 * slot epoch, floor and era, and re-probes fully on a reorg or epoch change.
 * W-1 bounds live-read failures to three attempts per slot per role, with the
 * third consuming the slot. One thread
 * probes while the other waits for its result.</p>
 *
 * <p>M-4: a verified {@link SnapshotFloor#FLOOR_SOURCE_LOCAL} floor runs the
 * same live-read proof and refuses with {@code local-floor-deferral} when it
 * cannot be proven; a local floor store can legitimately lack lower history
 * (its pruner drops pre-floor rows), so its source flag alone never opens the
 * gate.</p>
 *
 * <p>CR-8/M-5/V-7: the gate is a per-node instance. Counters,
 * {@link #lastDecision()}, the state-change log and both memos belong to one
 * chain, so two stores/chains in one JVM never share a verdict. {@link #evaluate}
 * is the enforcing entry point; {@link #peek} returns the same {@link Decision}
 * without counting, publishing, logging or populating a memo.</p>
 *
 * <p>The refusal is observable: {@link #refusalCount()},
 * {@link #allowanceCount()}, {@link #lastDecision()} and
 * {@link #lastRefusalReason()} expose the deterministic reason string, and a
 * state change (first refusal, a different floor, or the gate opening) logs
 * once at WARN/INFO. F-1: every refusal is announced whatever floor source it
 * names; only an allowed node without an imported floor stays out of the log,
 * while its state is still recorded so a later refusal logs again.</p>
 */
public final class ImportedFloorValidatorGate {

    private static final Logger log = LoggerFactory.getLogger(ImportedFloorValidatorGate.class);

    /** Floor source reported when the store has no persisted floor at all. */
    public static final int FLOOR_SOURCE_NONE = -1;

    /** Slot value meaning "the slot is not available to this evaluation". */
    private static final long UNKNOWN_SLOT = -1L;

    private static final LongSupplier NO_SLOT = () -> UNKNOWN_SLOT;

    /** Gate verdict. */
    public enum Verdict {
        ALLOW,
        REFUSE
    }

    /**
     * V-3: the duty role whose live reads are proven. {@code BUILD} and
     * {@code PROPOSE} probe selection and proposer reads; {@code ATTEST} adds
     * the schedule, stake and Casper reads and is only evaluated in this
     * validator's assigned attestation slot.
     */
    public enum DutyRole {
        BUILD,
        PROPOSE,
        ATTEST
    }

    /** Immutable outcome of one gate evaluation. */
    public static final class Decision {
        private final Verdict verdict;
        private final String reason;
        private final int floorSource;
        private final long floorCheckpointEpoch;
        private final long chainEpoch;
        private final long requiredEpoch;
        private final String logKey;
        private final long slot;
        private final DutyRole role;
        private final boolean retryable;

        Decision(Verdict verdict, String reason, int floorSource, long floorCheckpointEpoch,
                long chainEpoch, long requiredEpoch, String logKey, long slot, DutyRole role,
                boolean retryable) {
            this.verdict = verdict;
            this.reason = reason == null ? "" : reason;
            this.floorSource = floorSource;
            this.floorCheckpointEpoch = floorCheckpointEpoch;
            this.chainEpoch = chainEpoch;
            this.requiredEpoch = requiredEpoch;
            this.logKey = logKey == null ? this.reason : logKey;
            this.slot = slot;
            this.role = role;
            this.retryable = retryable;
        }

        public Verdict verdict() {
            return verdict;
        }

        public boolean refused() {
            return verdict == Verdict.REFUSE;
        }

        public boolean allowed() {
            return verdict == Verdict.ALLOW;
        }

        /** Deterministic operator-readable reason for this outcome. */
        public String reason() {
            return reason;
        }

        public int floorSource() {
            return floorSource;
        }

        public long floorCheckpointEpoch() {
            return floorCheckpointEpoch;
        }

        public long chainEpoch() {
            return chainEpoch;
        }

        /** Chain epoch at which an imported-floor node qualifies (or -1 when unknown). */
        public long requiredEpoch() {
            return requiredEpoch;
        }

        /** Duty slot this decision applies to, or -1 when the slot was unavailable. */
        public long slot() {
            return slot;
        }

        /** Duty role this decision applies to. */
        public DutyRole role() {
            return role;
        }

        /**
         * W-1: a live-read refusal that may recover in the same slot, so the
         * duty path must not consume the slot yet. Young-floor, baseline and
         * unknown-source refusals stay final for the slot.
         */
        public boolean retryable() {
            return retryable;
        }

        /** X-1: true when this decision applies a verified persisted floor. */
        public boolean hasVerifiedFloor() {
            return floorSource == SnapshotFloor.FLOOR_SOURCE_SNAPSHOT
                    || floorSource == SnapshotFloor.FLOOR_SOURCE_LOCAL;
        }

        @Override
        public String toString() {
            return "ImportedFloorValidatorGate[" + verdict + " role=" + role + " slot=" + slot
                    + " floorSource=" + floorSource
                    + " floorEpoch=" + floorCheckpointEpoch + " chainEpoch=" + chainEpoch
                    + " requiredEpoch=" + requiredEpoch + " retryable=" + retryable + "] "
                    + reason;
        }
    }

    /** Evaluations that refused validator duty on this node. */
    private final AtomicLong refusalCount = new AtomicLong();
    /** Evaluations that allowed validator duty on this node. */
    private final AtomicLong allowanceCount = new AtomicLong();
    /** W-2: last outcome and log state per role, so one role never hides another. */
    private record RoleState(Decision decision, long sequence) {
    }

    private final Map<DutyRole, AtomicReference<RoleState>> roleStates =
            new EnumMap<>(DutyRole.class);
    private final Map<DutyRole, AtomicReference<String>> roleLoggedStates =
            new EnumMap<>(DutyRole.class);
    private final AtomicLong decisionSequence = new AtomicLong();
    /** Last state line logged overall, for tests and operator tooling. */
    private final AtomicReference<String> lastLoggedState = new AtomicReference<>("");

    /**
     * W-1: at most this many live-read probe attempts per slot per role. The
     * third failure is final for the slot, so a node that can never pass is
     * bounded instead of probing on every tick forever.
     */
    static final int MAX_PROBES_PER_SLOT = 3;
    /** W-4: bounded ancestry walk when checking that a new tip extends a proven one. */
    private static final int MAX_EXTENSION_WALK = 256;

    /** X-3/Y-2: shared per-role attempt budget, slot and quarter-slot spacing. */
    private final RetryBudget probeBudgets = new RetryBudget(MAX_PROBES_PER_SLOT);

    /**
     * V-1/V-8: live-read probe memo. Fold proofs are shared by every role; the
     * enforced duty-read probe is cached per role. Successes are cached for the
     * key; failures are cached for the current slot only.
     */
    private final ProbeMemo<FoldKey> foldMemo = new ProbeMemo<>();
    /** One read-probe memo per role, so roles never evict each other. */
    private final ProbeMemo<ReadKey> buildReadMemo = new ProbeMemo<>();
    private final ProbeMemo<ReadKey> proposeReadMemo = new ProbeMemo<>();
    private final ProbeMemo<ReadKey> attestReadMemo = new ProbeMemo<>();
    /** V-8: lets one thread probe while the other waits for its result. */
    private final Object probeLock = new Object();

    /** M-6 verified-floor-baseline memo, keyed by the persisted floor row digests. */
    private final AtomicReference<BaselineMemo> baselineMemo = new AtomicReference<>();

    /** W-4: last confirmed tip whose live folds were proven complete. */
    private final AtomicReference<ProvenFold> provenFold = new AtomicReference<>();
    /** Y-5: the last tip whose reads THIS role proved, independent of other roles. */
    private final Map<DutyRole, AtomicReference<ProvenFold>> roleProvenFolds =
            new EnumMap<>(DutyRole.class);
    /**
     * Y-4: an enforced read refusal is kept apart from the role's gate
     * decision, so clearing the former restores the latter.
     */
    private final Map<DutyRole, AtomicReference<RoleState>> enforcedRoleStates =
            new EnumMap<>(DutyRole.class);

    /** M-2/M-6: the duty path's own confirmed-tip accessor, when installed. */
    private volatile Function<BlockStoreInterface, Block> confirmedTipReader;
    /** M-3: read-only probe of the enforced duty reads, installed by the duty service. */
    private volatile ValidatorDutyReadProbe readProbe;

    private record FoldKey(Sha256Hash floorCheckpoint, long chainEpoch, long slotEpoch,
            long slotsPerEpoch, Long expectedEraId, Sha256Hash tipHash) {
    }

    private record ReadKey(FoldKey foldKey, DutyRole role) {
    }

    /** W-4: the proven tip and its chain position, used only for extension reuse. */
    private record ProvenFold(FoldKey key, long tipChainlength) {
    }

    /** {@code deferral} is {@code null} when the probe succeeded. */
    private record MemoEntry<K>(K key, long slot, String deferral) {
    }

    /** W-1: a probe deferral and whether the duty path may retry it in this slot. */
    private record ProbeOutcome(String deferral, boolean retryable) {
    }

    /**
     * One memo slot with V-1 semantics: a success is reused until the key
     * changes, while a failure is reused only within the slot that produced it.
     */
    private static final class ProbeMemo<K> {
        private final AtomicReference<MemoEntry<K>> ref = new AtomicReference<>();

        boolean success(K key) {
            MemoEntry<K> entry = ref.get();
            return entry != null && entry.key().equals(key) && entry.deferral() == null;
        }

        String failure(K key, long slot) {
            MemoEntry<K> entry = ref.get();
            if (entry != null && entry.key().equals(key) && entry.deferral() != null
                    && entry.slot() == slot) {
                return entry.deferral();
            }
            return null;
        }

        void storeSuccess(K key) {
            ref.set(new MemoEntry<>(key, UNKNOWN_SLOT, null));
        }

        void storeFailure(K key, long slot, String deferral) {
            ref.set(new MemoEntry<>(key, slot, deferral));
        }

        void clear() {
            ref.set(null);
        }
    }

    private record BaselineKey(Sha256Hash floorRow, Sha256Hash evidenceRow,
            Sha256Hash membershipRow, Sha256Hash imagesRow, Sha256Hash terminatorRow,
            Sha256Hash anchorRow, long slotsPerEpoch, Long expectedEraId) {
    }

    private record BaselineMemo(BaselineKey key, SnapshotFloor verified) {
    }

    /** One baseline verification attempt: exactly one of the three fields is set. */
    private record BaselineOutcome(SnapshotFloor verified, boolean missing, Exception failure) {
    }

    public ImportedFloorValidatorGate() {
        // W-2: populate every role once so status readers never mutate the map
        // while duty/builder threads record decisions.
        for (DutyRole role : DutyRole.values()) {
            roleStates.put(role, new AtomicReference<>());
            roleLoggedStates.put(role, new AtomicReference<>(""));
            roleProvenFolds.put(role, new AtomicReference<>());
            enforcedRoleStates.put(role, new AtomicReference<>());
        }
    }

    /** X-3: test hook for deterministic retry spacing. */
    void setClockMillis(LongSupplier clock) {
        probeBudgets.setClockMillis(clock);
    }

    /**
     * Y-2: pre-store retry check for a role's gate probe budget. Returns
     * {@link RetryBudget.Admission#ATTEMPT} without touching the slot when no
     * probe has failed, so the caller can answer DELAYED/EXHAUSTED before
     * opening a store or hashing membership images.
     */
    RetryBudget.Admission preStoreAdmission(DutyRole role, LongSupplier slotSupplier,
            long minGapMillis) {
        return probeBudgets.admit(role, slotSupplier, minGapMillis);
    }

    /**
     * Installs the confirmed-tip accessor the duty path uses, so the probe
     * walks the same anchor the enforced read walks (M-6).
     */
    public ImportedFloorValidatorGate setConfirmedTipReader(
            Function<BlockStoreInterface, Block> reader) {
        this.confirmedTipReader = reader;
        return this;
    }

    /**
     * Installs the read-only probe of the enforced duty reads (M-3).
     *
     * @param probe probe bound to the duty service's own instances, or {@code null}
     */
    public ImportedFloorValidatorGate setReadProbe(ValidatorDutyReadProbe probe) {
        this.readProbe = probe;
        return this;
    }

    /**
     * Last gate state announced through the WARN/INFO state-change log, for
     * tests and operator tooling. Empty before the first decision.
     */
    String lastLoggedState() {
        return lastLoggedState.get();
    }

    /** W-2: last state announced for one role. */
    String lastLoggedState(DutyRole role) {
        AtomicReference<String> state = roleLoggedStates.get(role);
        return state == null ? "" : state.get();
    }

    /** Number of evaluations that refused validator duty on this node since start. */
    public long refusalCount() {
        return refusalCount.get();
    }

    /** Number of evaluations that allowed validator duty on this node since start. */
    public long allowanceCount() {
        return allowanceCount.get();
    }

    /**
     * W-2: the status decision. If ANY role's latest decision is a refusal, the
     * most recent such refusal is returned so a proposer "allow" cannot hide an
     * attestation refusal; otherwise the most recent decision is returned.
     * {@code null} before the first call.
     */
    public Decision lastDecision() {
        Decision latest = null;
        long latestSeq = Long.MIN_VALUE;
        Decision latestRefusal = null;
        long refusalSeq = Long.MIN_VALUE;
        for (Map<DutyRole, AtomicReference<RoleState>> states
                : List.of(roleStates, enforcedRoleStates)) {
            for (AtomicReference<RoleState> ref : states.values()) {
                RoleState state = ref.get();
                if (state == null || state.decision() == null) {
                    continue;
                }
                if (state.sequence() > latestSeq) {
                    latestSeq = state.sequence();
                    latest = state.decision();
                }
                if (state.decision().refused() && state.sequence() > refusalSeq) {
                    refusalSeq = state.sequence();
                    latestRefusal = state.decision();
                }
            }
        }
        return latestRefusal != null ? latestRefusal : latest;
    }

    /** W-2: the latest decision for one duty role, or {@code null}. */
    public Decision lastDecision(DutyRole role) {
        AtomicReference<RoleState> ref = roleStates.get(role);
        RoleState state = ref == null ? null : ref.get();
        AtomicReference<RoleState> enforcedRef = enforcedRoleStates.get(role);
        RoleState enforced = enforcedRef == null ? null : enforcedRef.get();
        if (enforced != null && (state == null || enforced.sequence() > state.sequence())) {
            state = enforced;
        }
        return state == null ? null : state.decision();
    }

    /** Deterministic reason of the most recent refusal, or empty when the last outcome allowed. */
    public String lastRefusalReason() {
        Decision last = lastDecision();
        return last != null && last.refused() ? last.reason() : "";
    }

    /**
     * CR-7: the deepest live consensus lookback, in epochs, for a network with
     * {@code slotsPerEpoch}. It is the maximum of the withdrawal delay
     * ({@link StakeService#withdrawalDelayEpochs} = {@code ceil(8192 /
     * slotsPerEpoch)}, 256 epochs at 32 slots, which also bounds the slashing
     * correlation window) and the fixed-epoch seat lease
     * ({@link net.bigtai.core.StakeWeights#SEAT_LEASE_EPOCHS} = 256). The other
     * epoch-based horizons stay below that maximum:
     * {@code ATTESTATION_LOOKBACK_EPOCHS = 10},
     * {@code INACTIVITY_WINDOW_EPOCHS = 8},
     * {@code SLASHING_LOOKBACK_EPOCHS = 8} and
     * {@code PRUNE_LOOKBACK_EPOCHS = 20}.
     */
    public static long requiredLookbackEpochs(long slotsPerEpoch) {
        if (slotsPerEpoch <= 0L) {
            return 0L;
        }
        return Math.max(StakeService.withdrawalDelayEpochs(slotsPerEpoch),
                net.bigtai.core.StakeWeights.SEAT_LEASE_EPOCHS);
    }

    /**
     * Evaluates for a store whose current slot is not known to the caller. The
     * live-read probe needs the slot the duty would act on (M-2), so a floor
     * that reaches the probe refuses fail-closed.
     */
    public Decision evaluate(BlockStoreInterface store, long slotsPerEpoch) {
        return record(decide(store, slotsPerEpoch, null, NO_SLOT, DutyRole.ATTEST, true, null));
    }

    /** Slot-less, era-aware evaluation; see {@link #evaluate(BlockStoreInterface, long)}. */
    public Decision evaluate(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId) {
        return record(decide(store, slotsPerEpoch, expectedEraId, NO_SLOT, DutyRole.ATTEST, true,
                null));
    }

    /** Enforcing evaluation for a known duty slot. */
    public Decision evaluate(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId,
            long slot) {
        return record(decide(store, slotsPerEpoch, expectedEraId, () -> slot, DutyRole.ATTEST, true,
                slot));
    }

    /** Enforcing evaluation for a known duty slot and role. */
    public Decision evaluate(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId,
            long slot, DutyRole role) {
        return record(decide(store, slotsPerEpoch, expectedEraId, () -> slot, role, true, slot));
    }

    /**
     * Enforcing entry point: decides whether this node may perform {@code role}
     * right now, counts the outcome, publishes {@link #lastDecision()} and logs
     * a state change once.
     *
     * <p>Never throws: every unreadable or unverified floor is a REFUSE.
     *
     * @param store          live store; {@code null} refuses
     * @param slotsPerEpoch  local slots per epoch; non-positive refuses
     * @param expectedEraId  explicit snapshot era, or {@code null} for the store's configured one
     * @param slotSupplier   the duty slot, resolved LAZILY so a refusal that
     *                       does not need it never reads it; a negative value
     *                       means "unavailable" and refuses at the live probe
     */
    public Decision evaluate(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId,
            LongSupplier slotSupplier) {
        return record(decide(store, slotsPerEpoch, expectedEraId, slotSupplier, DutyRole.ATTEST,
                true, null));
    }

    /** Enforcing entry point with an explicit duty role. */
    public Decision evaluate(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId,
            LongSupplier slotSupplier, DutyRole role) {
        return record(decide(store, slotsPerEpoch, expectedEraId, slotSupplier, role, true, null));
    }

    /**
     * CR-8: pure diagnostic read of the same decision as {@link #evaluate}
     * without incrementing the counters, replacing {@link #lastDecision()},
     * emitting a state-change log or POPULATING a memo (M-5). Safe to call from
     * a read-only HTTP poll.
     */
    public Decision peek(BlockStoreInterface store, long slotsPerEpoch) {
        return decide(store, slotsPerEpoch, null, NO_SLOT, DutyRole.ATTEST, false, null);
    }

    /** Era-aware pure diagnostic read; see {@link #peek(BlockStoreInterface, long)}. */
    public Decision peek(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId) {
        return decide(store, slotsPerEpoch, expectedEraId, NO_SLOT, DutyRole.ATTEST, false, null);
    }

    /** Diagnostic read for a known slot. */
    public Decision peek(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId,
            long slot) {
        return decide(store, slotsPerEpoch, expectedEraId, () -> slot, DutyRole.ATTEST, false,
                slot);
    }

    /** Diagnostic read for a known slot and role. */
    public Decision peek(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId,
            long slot, DutyRole role) {
        return decide(store, slotsPerEpoch, expectedEraId, () -> slot, role, false, slot);
    }

    /** Slot-aware pure diagnostic read; see {@link #peek(BlockStoreInterface, long)}. */
    public Decision peek(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId,
            LongSupplier slotSupplier) {
        return decide(store, slotsPerEpoch, expectedEraId, slotSupplier, DutyRole.ATTEST, false,
                null);
    }

    /** Role-aware pure diagnostic read; see {@link #peek(BlockStoreInterface, long)}. */
    public Decision peek(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId,
            LongSupplier slotSupplier, DutyRole role) {
        return decide(store, slotsPerEpoch, expectedEraId, slotSupplier, role, false, null);
    }

    /**
     * M-3 (minimum reduction), V-2: a read inside {@code performDuty} /
     * {@code isCurrentBlockBuilder} deferred AFTER this gate allowed duty. That
     * would otherwise be only a debug line while the gate still reported an
     * ALLOW; publish a refusal state (counted, {@link #lastDecision()}, one WARN
     * per state) and drop the probe memo so the next evaluation re-probes the
     * read.
     *
     * <p>V-2: only a {@link TransientCheckException} raised by a read, and only
     * when the caller's own {@code decision} has a verified persisted floor, is
     * published. The decision is passed in rather than read from the shared
     * {@link #lastDecision()}, so a builder-thread decision can never attribute
     * a duty-thread failure. Any other cause leaves the gate state unchanged.
     *
     * @return the published refusal, or the caller's decision unchanged when
     *         nothing was published
     */
    public Decision recordEnforcedReadDeferral(String call, Decision decision, Throwable cause) {
        return recordEnforcedReadDeferral(call, decision, null, cause);
    }

    /**
     * W-3: same as {@link #recordEnforcedReadDeferral(String, Decision, Throwable)}
     * but attributes the refusal to {@code role} when the failing read happened
     * before that role's own gate evaluation (the attestation schedule read).
     */
    public Decision recordEnforcedReadDeferral(String call, Decision decision, DutyRole role,
            Throwable cause) {
        return recordEnforcedReadDeferral(call, decision, role, true, cause);
    }

    /**
     * W-1: same as {@link #recordEnforcedReadDeferral(String, Decision, DutyRole,
     * Throwable)} but with an explicit retryability, so the final bounded retry
     * publishes a terminal refusal that matches the consumed slot.
     */
    public Decision recordEnforcedReadDeferral(String call, Decision decision, DutyRole role,
            boolean retryable, Throwable cause) {
        if (decision == null || !decision.allowed()) {
            return decision == null ? lastDecision() : decision;
        }
        int source = decision.floorSource();
        if (source != SnapshotFloor.FLOOR_SOURCE_SNAPSHOT
                && source != SnapshotFloor.FLOOR_SOURCE_LOCAL) {
            return decision;
        }
        if (!(cause instanceof TransientCheckException)) {
            return decision;
        }
        foldMemo.clear();
        buildReadMemo.clear();
        proposeReadMemo.clear();
        attestReadMemo.clear();
        clearProvenFolds();
        String causeMessage = message(cause);
        return recordEnforced(refuse(
                "the gate allowed validator duty but the enforced duty read " + call
                        + " deferred: " + causeMessage,
                "live-history-deferral|" + call, source, decision.floorCheckpointEpoch(),
                decision.chainEpoch(), decision.requiredEpoch(), decision.slot(),
                role == null ? decision.role() : role, retryable));
    }

    /**
     * X-4: clears a role's published refusal when the enforced read named by
     * {@code call} has recovered. Only a refusal published by
     * {@link #recordEnforcedReadDeferral(String, Decision, DutyRole, Throwable)}
     * for the same call is cleared, so a refusal from the gate's own ATTEST
     * decision stays visible (W-2).
     */
    public void clearEnforcedReadDeferral(DutyRole role, String call) {
        if (role == null || call == null) {
            return;
        }
        AtomicReference<RoleState> ref = enforcedRoleStates.get(role);
        RoleState state = ref == null ? null : ref.get();
        if (state == null || state.decision() == null || !state.decision().refused()) {
            return;
        }
        if (!("live-history-deferral|" + call).equals(state.decision().logKey)) {
            return;
        }
        ref.set(null);
        AtomicReference<String> logged = roleLoggedStates.get(role);
        if (logged != null) {
            Decision restored = lastDecision(role);
            logged.set(restored == null ? ""
                    : restored.verdict().name() + "|" + restored.logKey);
        }
    }

    private Decision decide(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId,
            LongSupplier slotSupplier, DutyRole role, boolean memoize, Long knownSlot) {
        DutyRole dutyRole = role == null ? DutyRole.ATTEST : role;
        long earlySlot = knownSlot == null ? UNKNOWN_SLOT : knownSlot;
        if (store == null) {
            return refuse("validator duty store is unavailable",
                    "store-unavailable", FLOOR_SOURCE_NONE, -1L, -1L, -1L, earlySlot,
                    dutyRole);
        }
        if (slotsPerEpoch <= 0L) {
            return refuse("slotsPerEpoch must be positive to judge an imported floor",
                    "bad-slots", FLOOR_SOURCE_NONE, -1L, -1L, -1L, earlySlot, dutyRole);
        }

        SnapshotFloor floor;
        try {
            floor = PrunedHistoryContract.snapshotFloor(store);
        } catch (UnsupportedOperationException noCapability) {
            return allow("store exposes no snapshot floor state",
                    "no-capability", FLOOR_SOURCE_NONE, -1L, -1L, -1L, earlySlot, dutyRole);
        } catch (Exception unreadable) {
            return refuse("snapfloor floor is unreadable: " + message(unreadable),
                    "floor-unreadable", FLOOR_SOURCE_NONE, -1L, -1L, -1L, earlySlot, dutyRole);
        }
        if (floor == null) {
            return allow("no persisted floor", "no-floor", FLOOR_SOURCE_NONE,
                    -1L, -1L, -1L, earlySlot, dutyRole);
        }

        // CR-6: any persisted floor is trusted only through the centralized
        // fail-closed baseline (chain identity, parameters, schema/rule, era,
        // genesis, membership/images, anchor, terminator, lookback and
        // completion evidence). The raw persisted floorSource is never used to
        // decide eligibility. M-6/V-6: a verified baseline is memoised while the
        // floor rows and membership images are unchanged; a failure clears the
        // memo.
        BaselineOutcome outcome = verifyFloorBaseline(store, slotsPerEpoch, expectedEraId, floor,
                memoize);
        if (outcome.failure() != null) {
            return refuse("persisted floor failed verification: " + message(outcome.failure()),
                    "baseline-unverified|" + floor.checkpointEpoch, floor.floorSource,
                    floor.checkpointEpoch, -1L, -1L, earlySlot, dutyRole);
        }
        if (outcome.missing() || outcome.verified() == null) {
            return refuse("persisted floor baseline is unavailable",
                    "baseline-missing|" + floor.checkpointEpoch, floor.floorSource,
                    floor.checkpointEpoch, -1L, -1L, earlySlot, dutyRole);
        }
        SnapshotFloor verified = outcome.verified();
        boolean local = verified.floorSource == SnapshotFloor.FLOOR_SOURCE_LOCAL;
        if (!local && verified.floorSource != SnapshotFloor.FLOOR_SOURCE_SNAPSHOT) {
            return refuse("persisted floor has an unknown floorSource " + verified.floorSource,
                    "unknown-floor-source", verified.floorSource, verified.checkpointEpoch,
                    -1L, -1L, earlySlot, dutyRole);
        }

        long floorEpoch = verified.checkpointEpoch;
        long lookbackEpochs = requiredLookbackEpochs(slotsPerEpoch);
        long requiredEpoch = floorEpoch + lookbackEpochs;
        long chainEpoch;
        try {
            chainEpoch = SlotService.currentChainEpoch(store, slotsPerEpoch);
        } catch (Exception unreadable) {
            return refuse("current chain epoch is unreadable for the imported-floor gate: "
                    + message(unreadable), "epoch-unreadable|" + floorEpoch + "|" + requiredEpoch,
                    verified.floorSource, floorEpoch, -1L, local ? -1L : requiredEpoch,
                    earlySlot, dutyRole);
        }
        if (!local && chainEpoch < requiredEpoch) {
            return refuse("snapshot-imported floor epoch " + floorEpoch
                    + " requires " + lookbackEpochs
                    + " epochs of local history before validator duty; chain epoch " + chainEpoch
                    + " is " + (requiredEpoch - chainEpoch) + " epochs short (required epoch "
                    + requiredEpoch + ")",
                    "young-floor|" + floorEpoch + "|" + requiredEpoch, verified.floorSource,
                    floorEpoch, chainEpoch, requiredEpoch, earlySlot, dutyRole);
        }

        // CR-5/M-2/M-3: epoch arithmetic alone never opens the gate. Prove the
        // live reads the duty path enforces succeed first, anchored on the slot
        // the duty would act on.
        long slot;
        if (knownSlot != null) {
            slot = knownSlot;
        } else {
            try {
                slot = slotSupplier == null ? UNKNOWN_SLOT : slotSupplier.getAsLong();
            } catch (Exception unreadable) {
                slot = UNKNOWN_SLOT;
            }
        }
        if (slot < 0L) {
            return refuse("the current slot is unavailable, so the "
                    + (local ? "local floor" : "imported floor") + " live history cannot be proven"
                    + (local ? " (local-floor-deferral)" : ""),
                    local ? "local-floor-deferral|" + floorEpoch
                            : "live-history-deferral|" + floorEpoch + "|" + requiredEpoch,
                    verified.floorSource, floorEpoch, chainEpoch,
                    local ? -1L : requiredEpoch, UNKNOWN_SLOT, dutyRole);
        }
        ProbeOutcome probeOutcome = liveHistoryDeferral(store, slotsPerEpoch, expectedEraId, verified,
                chainEpoch, slot, dutyRole, memoize);
        String deferral = probeOutcome == null ? null : probeOutcome.deferral();
        boolean retryable = probeOutcome != null && probeOutcome.retryable();
        if (local) {
            // M-4: a locally sourced floor is verified, not trusted on its
            // source flag alone: its store can lack lower history too.
            if (deferral != null) {
                return refuse("verified local floor epoch " + floorEpoch
                        + " cannot be proven live (local-floor-deferral): " + deferral,
                        "local-floor-deferral|" + floorEpoch, verified.floorSource, floorEpoch,
                        chainEpoch, -1L, slot, dutyRole, retryable);
            }
            return allow("persisted floor is a verified local floor with complete local history",
                    "local-floor", verified.floorSource, verified.checkpointEpoch, -1L, -1L,
                    slot, dutyRole);
        }
        if (deferral != null) {
            return refuse("snapshot-imported floor epoch " + floorEpoch
                    + " is " + lookbackEpochs + " epochs old at chain epoch " + chainEpoch
                    + ", but the live history the duty path reads is not usable: " + deferral,
                    "live-history-deferral|" + floorEpoch + "|" + requiredEpoch,
                    verified.floorSource, floorEpoch, chainEpoch, requiredEpoch, slot, dutyRole,
                    retryable);
        }
        return allow("snapshot-imported floor epoch " + floorEpoch
                + " is " + lookbackEpochs + " epochs old at chain epoch " + chainEpoch
                + "; the live history folds are proven complete and cover every consensus lookback",
                "open|" + floorEpoch + "|" + requiredEpoch, verified.floorSource, floorEpoch,
                chainEpoch, requiredEpoch, slot, dutyRole);
    }

    /**
     * M-6/V-6: verifies the persisted floor through the fail-closed baseline,
     * and memoises the verified result while the floor's persisted records and
     * membership images are byte-identical. The memo key covers the floor,
     * completion evidence, membership, sorted membership-image rows, terminator
     * and header-chain anchor rows, so a replaced or tampered floor never reuses
     * a verified entry. A failure clears the memo.
     */
    private BaselineOutcome verifyFloorBaseline(BlockStoreInterface store, long slotsPerEpoch,
            Long expectedEraId, SnapshotFloor persisted, boolean memoize) {
        BaselineKey key = baselineKey(store, slotsPerEpoch, expectedEraId, persisted);
        if (key != null) {
            BaselineMemo memo = baselineMemo.get();
            if (memo != null && key.equals(memo.key())) {
                return new BaselineOutcome(memo.verified(), false, null);
            }
        }
        try {
            AncestryCheckpointIndex.FloorBaseline baseline =
                    AncestryCheckpointIndex.loadCurrentFloorBaseline(store, slotsPerEpoch,
                            expectedEraId);
            if (baseline == null || baseline.baseline() == null
                    || baseline.baseline().floor == null) {
                if (memoize) {
                    baselineMemo.set(null);
                    clearProvenFolds();
                }
                return new BaselineOutcome(null, true, null);
            }
            SnapshotFloor verified = baseline.baseline().floor;
            if (memoize && key != null) {
                baselineMemo.set(new BaselineMemo(key, verified));
            }
            return new BaselineOutcome(verified, false, null);
        } catch (Exception unreadable) {
            if (memoize) {
                baselineMemo.set(null);
                clearProvenFolds();
            }
            return new BaselineOutcome(null, false, unreadable);
        }
    }

    private static BaselineKey baselineKey(BlockStoreInterface store, long slotsPerEpoch,
            Long expectedEraId, SnapshotFloor floor) {
        if (floor == null || floor.checkpointHash == null || floor.checkpointHash.length != 32) {
            return null;
        }
        Sha256Hash floorRow = rowDigest(store, SnapfloorState.SERVICE, SnapfloorState.FLOOR_KEY);
        Sha256Hash evidenceRow = rowDigest(store, SnapfloorState.SERVICE,
                SnapfloorState.FLOOR_EVIDENCE_KEY);
        Sha256Hash membershipRow = rowDigest(store, SnapfloorState.SERVICE,
                SnapfloorState.MEMBERSHIP_KEY);
        Sha256Hash imagesRow = membershipImagesDigest(store);
        Sha256Hash terminatorRow = rowDigest(store, SnapfloorCoreJournal.ANCCKPT_SERVICE,
                AncestryCheckpointIndex.floorKey(Sha256Hash.wrap(floor.checkpointHash)));
        Sha256Hash anchorRow = rowDigest(store, SnapfloorState.SERVICE,
                HeaderChainAnchor.stateKey(floor.headerAnchorChainlength));
        if (floorRow == null || evidenceRow == null || membershipRow == null
                || imagesRow == null || terminatorRow == null || anchorRow == null) {
            return null;
        }
        return new BaselineKey(floorRow, evidenceRow, membershipRow, imagesRow, terminatorRow,
                anchorRow, slotsPerEpoch, expectedEraId);
    }

    private static Sha256Hash rowDigest(BlockStoreInterface store, String service, String key) {
        try {
            byte[] raw = store.getPosState(service, key);
            return raw == null ? null : Sha256Hash.of(raw);
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * V-6: digest over every {@code snapfloor/mtree_<module>} row, sorted by
     * key, so a tampered membership image invalidates the memoised baseline
     * verification. Returns {@code null} when the rows cannot be read (the
     * memo is then simply not used and the floor re-verifies).
     */
    private static Sha256Hash membershipImagesDigest(BlockStoreInterface store) {
        try {
            Set<String> keys = store.getPosStateKeysByServicePrefix(SnapfloorState.SERVICE,
                    SnapfloorState.MODULE_TREE_PREFIX);
            if (keys == null) {
                return null;
            }
            List<String> sorted = new ArrayList<>(keys);
            Collections.sort(sorted);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            for (String key : sorted) {
                if (key == null || !key.startsWith(SnapfloorState.MODULE_TREE_PREFIX)) {
                    continue;
                }
                byte[] value = store.getPosState(SnapfloorState.SERVICE, key);
                byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
                out.writeInt(keyBytes.length);
                out.write(keyBytes);
                if (value == null) {
                    out.writeInt(-1);
                } else {
                    out.writeInt(value.length);
                    out.write(value);
                }
            }
            out.flush();
            return Sha256Hash.of(bytes.toByteArray());
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * CR-5/M-2/M-3/V-1/V-3/V-8: proves the live reads the duty path uses
     * actually succeed. Returns {@code null} when the fold from the confirmed
     * tip and the fold from the slot-resolved selection boundary are complete,
     * carry the completeness proof and start at genesis, and the role's enforced
     * reads ({@code selectionValidators} plus the installed probe) succeed;
     * otherwise a deterministic cause naming the failing call.
     *
     * <p>V-1: the key carries the confirmed tip hash, successes are cached until
     * the key changes and a failure is reused only within the slot that produced
     * it. V-8: the probe runs under one lock so a concurrent builder/duty thread
     * waits for the result instead of probing again.</p>
     */
    private ProbeOutcome liveHistoryDeferral(BlockStoreInterface store, long slotsPerEpoch,
            Long expectedEraId, SnapshotFloor verifiedFloor, long chainEpoch, long slot,
            DutyRole role, boolean memoize) {
        Sha256Hash floorCheckpoint = verifiedFloor.checkpointHash != null
                && verifiedFloor.checkpointHash.length == 32
                        ? Sha256Hash.wrap(verifiedFloor.checkpointHash) : null;
        Block tipBlock = null;
        String tipDeferral = null;
        try {
            tipBlock = resolveConfirmedTip(store);
        } catch (Exception unreadable) {
            tipDeferral = "confirmed reward tip is unreadable: " + describe(unreadable);
        }
        if (tipBlock == null && tipDeferral == null) {
            tipDeferral = "no confirmed reward tip is available through the duty path's tip accessor";
        }
        Sha256Hash tipHash = tipBlock == null ? null : tipBlock.getHash();
        if (tipBlock != null && tipHash == null) {
            tipDeferral = "confirmed reward tip has no readable hash";
            tipBlock = null;
        }
        FoldKey foldKey = new FoldKey(floorCheckpoint, chainEpoch, slot / slotsPerEpoch,
                slotsPerEpoch, expectedEraId, tipHash);
        ReadKey readKey = new ReadKey(foldKey, role);
        ProbeMemo<ReadKey> readMemo = readMemo(role);
        if (foldMemo.success(foldKey) && readMemo.success(readKey)) {
            if (memoize) {
                probeBudgets.recordSuccess(role, slot);
            }
            return null;
        }
        if (!memoize) {
            String foldCached = foldMemo.failure(foldKey, slot);
            if (foldCached != null) {
                return new ProbeOutcome(foldCached, false);
            }
            String foldDeferral = probeFolds(store, slotsPerEpoch, expectedEraId, tipBlock,
                    tipDeferral, slot);
            if (foldDeferral != null) {
                return new ProbeOutcome(foldDeferral, false);
            }
            String readCached = readMemo.failure(readKey, slot);
            if (readCached != null) {
                return new ProbeOutcome(readCached, false);
            }
            String readDeferral = probeReads(store, slotsPerEpoch, expectedEraId, slot, tipBlock,
                    role);
            return readDeferral == null ? null : new ProbeOutcome(readDeferral, false);
        }
        synchronized (probeLock) {
            if (foldMemo.success(foldKey) && readMemo.success(readKey)) {
                probeBudgets.recordSuccess(role, slot);
                return null;
            }
            if (!foldMemo.success(foldKey)) {
                ProvenFold proven = provenFold.get();
                long extensionChainlength = extensionChainlength(store, proven, foldKey);
                if (extensionChainlength >= 0L) {
                    // X-2: reuse the fold proof on a strict extension, but reuse
                    // this role's read proof only when this role's own memo
                    // proved the previous tip. A reorg or epoch change fails
                    // the ancestry check and re-probes fully.
                    boolean readsProven = proven != null
                            && readMemo.success(new ReadKey(proven.key(), role));
                    if (!readsProven) {
                        // Z-5: another role may have advanced the SHARED proven
                        // tip past this role's own last read proof. The role's
                        // own proven tip is still an ancestor of the new tip in
                        // the same floor/epoch context, so reuse that proof.
                        ProvenFold roleProven = roleProvenFold(role).get();
                        readsProven = extensionChainlength(store, roleProven, foldKey) >= 0L;
                    }
                    foldMemo.storeSuccess(foldKey);
                    provenFold.set(new ProvenFold(foldKey, extensionChainlength));
                    if (readsProven) {
                        readMemo.storeSuccess(readKey);
                        roleProvenFold(role).set(new ProvenFold(foldKey, extensionChainlength));
                        probeBudgets.recordSuccess(role, slot);
                        return null;
                    }
                }
            } else if (!readMemo.success(readKey)) {
                // Y-5: the shared fold proof was already moved by another role.
                // Reuse THIS role's read proof when its own proven tip is an
                // ancestor of the current tip in the same floor/epoch context.
                ProvenFold roleProven = roleProvenFold(role).get();
                long roleExtension = extensionChainlength(store, roleProven, foldKey);
                if (roleExtension >= 0L) {
                    readMemo.storeSuccess(readKey);
                    roleProvenFold(role).set(new ProvenFold(foldKey, roleExtension));
                    probeBudgets.recordSuccess(role, slot);
                    return null;
                }
            }
            long minGap = RetryBudget.retryGapMillis(store == null ? null : store.getParams());
            RetryBudget.Admission admission = probeBudgets.admit(role, slot, minGap);
            if (admission == RetryBudget.Admission.EXHAUSTED) {
                String cached = foldMemo.failure(foldKey, slot);
                if (cached == null) {
                    cached = readMemo.failure(readKey, slot);
                }
                if (cached == null) {
                    String last = probeBudgets.lastDeferral(role, slot);
                    cached = last != null ? last
                            : "live-read probe attempt limit reached for slot " + slot;
                }
                return new ProbeOutcome(cached, false);
            }
            if (admission == RetryBudget.Admission.DELAYED) {
                String cached = foldMemo.failure(foldKey, slot);
                if (cached == null) {
                    cached = readMemo.failure(readKey, slot);
                }
                if (cached == null) {
                    String last = probeBudgets.lastDeferral(role, slot);
                    cached = last != null ? last
                            : "live-read probe retry delayed for slot " + slot;
                }
                return new ProbeOutcome(cached, true);
            }
            String deferral = null;
            if (!foldMemo.success(foldKey)) {
                deferral = probeFolds(store, slotsPerEpoch, expectedEraId, tipBlock, tipDeferral,
                        slot);
                if (deferral == null) {
                    foldMemo.storeSuccess(foldKey);
                    long tipChainlength = chainlengthOf(store, tipHash);
                    if (tipChainlength >= 0L) {
                        provenFold.set(new ProvenFold(foldKey, tipChainlength));
                    }
                } else {
                    foldMemo.storeFailure(foldKey, slot, deferral);
                }
            }
            if (deferral == null && !readMemo.success(readKey)) {
                deferral = probeReads(store, slotsPerEpoch, expectedEraId, slot, tipBlock, role);
                if (deferral == null) {
                    readMemo.storeSuccess(readKey);
                    long tipChainlength = chainlengthOf(store, tipHash);
                    if (tipChainlength >= 0L) {
                        roleProvenFold(role).set(new ProvenFold(foldKey, tipChainlength));
                    }
                } else {
                    readMemo.storeFailure(readKey, slot, deferral);
                }
            }
            if (deferral == null) {
                probeBudgets.recordSuccess(role, slot);
                return null;
            }
            boolean retryable = probeBudgets.recordFailure(role, slot, deferral);
            return new ProbeOutcome(deferral, retryable);
        }
    }

    /**
     * W-4: returns the new tip's chainlength when it descends from the proven
     * tip in the same floor/epoch/slot-epoch/era, otherwise {@code -1}.
     */
    private long extensionChainlength(BlockStoreInterface store, ProvenFold proven,
            FoldKey foldKey) {
        if (proven == null || foldKey.tipHash() == null) {
            return -1L;
        }
        FoldKey prev = proven.key();
        if (!Objects.equals(prev.floorCheckpoint(), foldKey.floorCheckpoint())
                || prev.chainEpoch() != foldKey.chainEpoch()
                || prev.slotEpoch() != foldKey.slotEpoch()
                || prev.slotsPerEpoch() != foldKey.slotsPerEpoch()
                || !Objects.equals(prev.expectedEraId(), foldKey.expectedEraId())
                || prev.tipHash() == null
                || prev.tipHash().equals(foldKey.tipHash())) {
            return -1L;
        }
        long tipChainlength = chainlengthOf(store, foldKey.tipHash());
        if (tipChainlength <= proven.tipChainlength()) {
            return -1L;
        }
        Sha256Hash cursor = foldKey.tipHash();
        for (int steps = 0; steps < MAX_EXTENSION_WALK; steps++) {
            if (cursor == null) {
                return -1L;
            }
            BranchFacts.BeaconFact fact;
            try {
                fact = BranchFacts.read(cursor, store);
            } catch (Exception unreadable) {
                return -1L;
            }
            if (fact == null) {
                return -1L;
            }
            if (fact.chainlength() == proven.tipChainlength()) {
                return cursor.equals(prev.tipHash()) ? tipChainlength : -1L;
            }
            if (fact.chainlength() < proven.tipChainlength()) {
                return -1L;
            }
            cursor = fact.prevReward();
        }
        return -1L;
    }

    private AtomicReference<ProvenFold> roleProvenFold(DutyRole role) {
        AtomicReference<ProvenFold> ref = roleProvenFolds.get(role);
        if (ref == null) {
            ref = new AtomicReference<>();
            roleProvenFolds.put(role, ref);
        }
        return ref;
    }

    private void clearProvenFolds() {
        provenFold.set(null);
        for (AtomicReference<ProvenFold> ref : roleProvenFolds.values()) {
            if (ref != null) {
                ref.set(null);
            }
        }
    }

    private ProbeMemo<ReadKey> readMemo(DutyRole role) {
        DutyRole dutyRole = role == null ? DutyRole.ATTEST : role;
        switch (dutyRole) {
            case BUILD:
                return buildReadMemo;
            case PROPOSE:
                return proposeReadMemo;
            case ATTEST:
            default:
                return attestReadMemo;
        }
    }

    /**
     * M-2/M-3/V-3: the mandatory fold proof: the live fold from the confirmed
     * reward tip and the live fold from the selection boundary beacon the gated
     * read resolves with {@link RandaoService#boundaryHashForSnapshot} at the
     * duty slot. Both must be complete, completeness-proven and genesis
     * anchored. GHOST reads are not probed (V-3).
     */
    private String probeFolds(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId,
            Block tipBlock, String tipDeferral, long slot) {
        if (tipDeferral != null) {
            return tipDeferral;
        }
        if (tipBlock == null || tipBlock.getHash() == null) {
            return "no confirmed reward tip is available through the duty path's tip accessor";
        }
        NetworkParameters params;
        try {
            params = store.getParams();
        } catch (Exception unreadable) {
            return "chain parameters are unreadable: " + describe(unreadable);
        }
        if (params == null) {
            return "chain parameters are unavailable for the live fold";
        }
        Sha256Hash tipHash = tipBlock.getHash();
        long tipChainlength = chainlengthOf(store, tipHash);
        if (tipChainlength < 0L) {
            return "confirmed reward tip " + tipHash + " has no readable chain position";
        }
        String tipFoldDeferral = foldDeferral(store, params, expectedEraId, tipHash, tipChainlength,
                "live fold from " + tipHash);
        if (tipFoldDeferral != null) {
            return tipFoldDeferral;
        }

        long boundarySlotEpoch = RandaoService.boundaryEpochForSlot(slot, slotsPerEpoch) + 1L;
        Sha256Hash boundary;
        try {
            boundary = RandaoService.boundaryHashForSnapshot(tipBlock, slot, slotsPerEpoch,
                    store);
        } catch (Exception unreadable) {
            return "selection boundary beacon for slot epoch " + boundarySlotEpoch
                    + " is unreadable: " + describe(unreadable);
        }
        if (boundary == null) {
            return "selection boundary beacon at slot epoch " + boundarySlotEpoch
                    + " is not resolvable from the confirmed tip " + tipHash;
        }
        long boundaryChainlength = chainlengthOf(store, boundary);
        if (boundaryChainlength < 0L) {
            return "selection boundary beacon " + boundary
                    + " has no readable chain position";
        }
        // CR-6 / M-2: the boundary fold uses the configured snapshot era too.
        return foldDeferral(store, params, expectedEraId, boundary, boundaryChainlength,
                "live fold from the selection boundary " + boundary);
    }

    /**
     * V-8: the gated {@code selectionValidators} read is dry-run here (the
     * installed probe no longer repeats it) and the service-bound probe covers
     * the role's remaining enforced reads.
     */
    private String probeReads(BlockStoreInterface store, long slotsPerEpoch, Long expectedEraId,
            long slot, Block tipBlock, DutyRole role) {
        try {
            SlotService.selectionValidators(slot, () -> tipBlock, store, slotsPerEpoch);
        } catch (Exception e) {
            return "selectionValidators deferred: " + describe(e);
        }
        if (readProbe != null) {
            try {
                String readDeferral = readProbe.deferral(store, slot, slotsPerEpoch, expectedEraId,
                        role);
                if (readDeferral != null) {
                    return readDeferral;
                }
            } catch (Exception e) {
                return "enforced duty read probe deferred: " + describe(e);
            }
        }
        return null;
    }

    /** The duty path's own confirmed-tip accessor when installed, else the store's. */
    private Block resolveConfirmedTip(BlockStoreInterface store) throws Exception {
        Function<BlockStoreInterface, Block> reader = confirmedTipReader;
        if (reader != null) {
            return reader.apply(store);
        }
        if (readProbe != null) {
            return readProbe.confirmedTip(store);
        }
        TXReward tip = store.getMaxConfirmedReward();
        return tip == null || tip.getBlockHash() == null ? null : store.get(tip.getBlockHash());
    }

    /** One anchor's live fold: complete, completeness-proven and genesis-anchored. */
    private static String foldDeferral(BlockStoreInterface store, NetworkParameters params,
            Long expectedEraId, Sha256Hash anchor, long chainlength, String label) {
        try {
            AncestryFold fold = AncestryFold.walk(anchor, chainlength, store, params,
                    expectedEraId);
            if (fold == null) {
                return label + " is unavailable";
            }
            if (!fold.isComplete()) {
                return label + " is incomplete";
            }
            if (!fold.completeHistory()) {
                return label + " carries no completeness proof";
            }
            if (fold.historyStart() != 0L) {
                return label + " is windowed (historyStart " + fold.historyStart() + ")";
            }
            return null;
        } catch (Exception e) {
            return label + " deferred: " + describe(e);
        }
    }

    /**
     * Reward position of {@code beaconHash}: the store's reward index first, then
     * the beacon's own reward header when the index has no row (the same in-order
     * resolution {@code canonicalSeatCopies} uses). {@code -1} when unknown.
     */
    private static long chainlengthOf(BlockStoreInterface store, Sha256Hash beaconHash) {
        try {
            long chainlength = store.getRewardChainLength(beaconHash);
            if (chainlength >= 0L) {
                return chainlength;
            }
        } catch (UnsupportedOperationException unsupported) {
            // Lightweight fixture/proxy stores expose no reward index.
        } catch (Exception unreadable) {
            return -1L;
        }
        try {
            Block block = store.get(beaconHash);
            if (block == null || block.getTransactions() == null
                    || block.getTransactions().isEmpty()
                    || block.getTransactions().get(0).getData() == null) {
                return -1L;
            }
            RewardInfo reward = new RewardInfo()
                    .parseChecked(block.getTransactions().get(0).getData());
            return reward == null ? -1L : reward.getChainlength();
        } catch (Exception unreadable) {
            return -1L;
        }
    }

    private static Decision allow(String reason, String logKey, int floorSource,
            long floorCheckpointEpoch, long chainEpoch, long requiredEpoch, long slot,
            DutyRole role) {
        return new Decision(Verdict.ALLOW, reason, floorSource, floorCheckpointEpoch, chainEpoch,
                requiredEpoch, logKey, slot, role, false);
    }

    private static Decision refuse(String reason, String logKey, int floorSource,
            long floorCheckpointEpoch, long chainEpoch, long requiredEpoch, long slot,
            DutyRole role) {
        return refuse(reason, logKey, floorSource, floorCheckpointEpoch, chainEpoch, requiredEpoch,
                slot, role, false);
    }

    private static Decision refuse(String reason, String logKey, int floorSource,
            long floorCheckpointEpoch, long chainEpoch, long requiredEpoch, long slot,
            DutyRole role, boolean retryable) {
        return new Decision(Verdict.REFUSE, reason, floorSource, floorCheckpointEpoch, chainEpoch,
                requiredEpoch, logKey, slot, role, retryable);
    }

    /**
     * Publishes the outcome, counts it, and logs a state change once.
     *
     * <p>F-1: every refusal is announced, whatever floor source it names. Only an
     * <em>allowed</em> node without an imported floor stays out of the log (every
     * full node would otherwise announce on its first slot); its state is still
     * recorded so that a later refusal logs again.
     */
    private Decision record(Decision decision) {
        return publish(decision, false);
    }

    private Decision recordEnforced(Decision decision) {
        return publish(decision, true);
    }

    private Decision publish(Decision decision, boolean enforced) {
        if (decision.allowed()) {
            allowanceCount.incrementAndGet();
        } else {
            refusalCount.incrementAndGet();
        }
        long sequence = decisionSequence.incrementAndGet();
        Map<DutyRole, AtomicReference<RoleState>> target =
                enforced ? enforcedRoleStates : roleStates;
        AtomicReference<RoleState> roleRef = target.get(decision.role());
        if (roleRef == null) {
            roleRef = new AtomicReference<>();
            target.put(decision.role(), roleRef);
        }
        roleRef.set(new RoleState(decision, sequence));
        if (!enforced) {
            // A current gate decision supersedes an earlier enforced refusal for
            // this role; Y-4 keeps the gate decision itself in roleStates.
            AtomicReference<RoleState> enforcedRef = enforcedRoleStates.get(decision.role());
            if (enforcedRef != null) {
                enforcedRef.set(null);
            }
        }
        String state = decision.verdict().name() + "|" + decision.logKey;
        AtomicReference<String> roleState = roleLoggedStates.get(decision.role());
        if (roleState == null) {
            roleState = new AtomicReference<>("");
            roleLoggedStates.put(decision.role(), roleState);
        }
        if (state.equals(roleState.getAndSet(state))) {
            return decision;
        }
        lastLoggedState.set(state);
        if (decision.allowed() && decision.floorSource() != SnapshotFloor.FLOOR_SOURCE_SNAPSHOT) {
            return decision;
        }
        if (decision.refused()) {
            if (decision.floorSource() == SnapshotFloor.FLOOR_SOURCE_SNAPSHOT) {
                log.warn("IMPORTED-FLOOR VALIDATOR GATE REFUSED: {}. This node holds a "
                        + "snapshot-imported floor and must not propose, attest or build "
                        + "blocks; the configured validator key stays loaded but idle and "
                        + "missed slots are expected. Duty resumes only when {}.",
                        decision.reason(),
                        decision.requiredEpoch() >= 0L
                                ? "the floor is past required epoch " + decision.requiredEpoch()
                                        + " and a complete live history fold is proven"
                                : "its persisted floor verifies and a complete live history "
                                        + "fold is proven");
            } else {
                log.warn("VALIDATOR GATE REFUSED: {}. The node's persisted floor state "
                        + "(floorSource {}) is not usable, so this node must not propose, "
                        + "attest or build blocks; the configured validator key stays loaded "
                        + "but idle and missed slots are expected until the gate allows again.",
                        decision.reason(), decision.floorSource());
            }
        } else {
            log.info("IMPORTED-FLOOR VALIDATOR GATE OPEN: {} Validator duty is permitted.",
                    decision.reason());
        }
        return decision;
    }

    private static String message(Throwable error) {
        if (error == null) {
            return "unknown error";
        }
        String msg = error.getMessage();
        return msg == null || msg.isEmpty() ? error.getClass().getSimpleName() : msg;
    }

    /** V-1: keep the failing exception's class and message in the probe cause. */
    private static String describe(Throwable error) {
        if (error == null) {
            return "unknown error";
        }
        String msg = error.getMessage();
        String name = error.getClass().getSimpleName();
        return msg == null || msg.isEmpty() ? name : name + ": " + msg;
    }
}
