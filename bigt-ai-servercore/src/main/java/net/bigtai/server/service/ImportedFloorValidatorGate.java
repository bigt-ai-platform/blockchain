package net.bigtai.server.service;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;

/**
 * CR-1/CR-4/CR-5/CR-6/CR-7/CR-8 (2026-12-31 consensus reset review, plan
 * §16.30, §16.31, §16.32): imported-floor validator exclusion gate.
 *
 * <p>A node whose verified floor is {@link SnapshotFloor#FLOOR_SOURCE_SNAPSHOT}
 * (an imported snapshot) has no live stake history below the floor's
 * {@code W_confirmed} window, while the consensus lookback it must answer is
 * the maximum of the withdrawal delay and the seat lease
 * ({@link #requiredLookbackEpochs(long)}). It therefore must not propose,
 * attest or build blocks. This gate decides validator eligibility only: it
 * changes no block acceptance rule, no fold format, no genesis/activation
 * epoch, and it never refuses a node without an imported floor.
 *
 * <p>CR-6: every persisted floor is loaded and verified through the centralized
 * fail-closed {@link net.bigtai.store.VerifiedFloorBaseline} (via
 * {@link AncestryCheckpointIndex#loadCurrentFloorBaseline}) before its
 * {@code floorSource} is used. A raw persisted flag is never trusted, any
 * verification failure refuses, and a source other than
 * {@link SnapshotFloor#FLOOR_SOURCE_SNAPSHOT} or
 * {@link SnapshotFloor#FLOOR_SOURCE_LOCAL} refuses. A store with no persisted
 * floor, or one exposing no snapshot floor capability, is allowed unchanged.
 *
 * <p>CR-5: once an imported floor is old enough ({@code chainEpoch >=
 * floor.checkpointEpoch + requiredLookbackEpochs(slotsPerEpoch)}) the gate
 * proves the gated live read actually works by running the same live
 * {@link AncestryFold#walk} the duty path uses and requiring a complete,
 * cumulative fold ({@code isComplete() && completeHistory() &&
 * historyStart() == 0}). Epoch arithmetic alone never opens the gate: a
 * snapshot-imported floor whose live fold still defers is refused with a
 * deterministic {@code live-history-deferral} reason instead of allowing duty
 * and throwing on the first read.
 *
 * <p>CR-8: {@link #evaluate} is the enforcing entry point (counters,
 * {@link #lastDecision()} and the one-time state-change log); {@link #peek}
 * returns the same {@link Decision} without any of those side effects, for a
 * read-only diagnostic.
 *
 * <p>The refusal is observable: {@link #refusalCount()},
 * {@link #allowanceCount()}, {@link #lastDecision()} and
 * {@link #lastRefusalReason()} expose the deterministic reason string, and a
 * state change (first refusal, a different floor, or the gate opening) logs
 * once at WARN/INFO.
 */
public final class ImportedFloorValidatorGate {

    private static final Logger log = LoggerFactory.getLogger(ImportedFloorValidatorGate.class);

    /** Floor source reported when the store has no persisted floor at all. */
    public static final int FLOOR_SOURCE_NONE = -1;

    /** Gate verdict. */
    public enum Verdict {
        ALLOW,
        REFUSE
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

        Decision(Verdict verdict, String reason, int floorSource, long floorCheckpointEpoch,
                long chainEpoch, long requiredEpoch, String logKey) {
            this.verdict = verdict;
            this.reason = reason == null ? "" : reason;
            this.floorSource = floorSource;
            this.floorCheckpointEpoch = floorCheckpointEpoch;
            this.chainEpoch = chainEpoch;
            this.requiredEpoch = requiredEpoch;
            this.logKey = logKey == null ? this.reason : logKey;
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

        @Override
        public String toString() {
            return "ImportedFloorValidatorGate[" + verdict + " floorSource=" + floorSource
                    + " floorEpoch=" + floorCheckpointEpoch + " chainEpoch=" + chainEpoch
                    + " requiredEpoch=" + requiredEpoch + "] " + reason;
        }
    }

    /** Evaluations that refused validator duty. */
    private static final AtomicLong REFUSAL_COUNT = new AtomicLong();
    /** Evaluations that allowed validator duty. */
    private static final AtomicLong ALLOWANCE_COUNT = new AtomicLong();
    /** Last outcome, for an operator/status read. */
    private static final AtomicReference<Decision> LAST_DECISION = new AtomicReference<>();
    /** Last state line logged, so a lasting refusal logs once, not every slot. */
    private static final AtomicReference<String> LAST_LOGGED_STATE = new AtomicReference<>("");

    /** CR-5 live-history probe memo: at most one probe per floor and chain epoch. */
    private static final AtomicReference<ProbeMemo> LIVE_PROBE = new AtomicReference<>();

    private record ProbeKey(Sha256Hash floorCheckpoint, long chainEpoch, long slotsPerEpoch,
            Long expectedEraId) {
    }

    /** {@code deferral} is {@code null} when the live fold proved complete. */
    private record ProbeMemo(ProbeKey key, String deferral) {
    }

    private ImportedFloorValidatorGate() {
    }

    /** Number of evaluations that refused validator duty since start. */
    public static long refusalCount() {
        return REFUSAL_COUNT.get();
    }

    /** Number of evaluations that allowed validator duty since start. */
    public static long allowanceCount() {
        return ALLOWANCE_COUNT.get();
    }

    /** Most recent evaluation outcome, or {@code null} before the first call. */
    public static Decision lastDecision() {
        return LAST_DECISION.get();
    }

    /** Deterministic reason of the most recent refusal, or empty when the last outcome allowed. */
    public static String lastRefusalReason() {
        Decision last = LAST_DECISION.get();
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

    /** Evaluates with the store's configured snapshot era. */
    public static Decision evaluate(BlockStoreInterface store, long slotsPerEpoch) {
        return evaluate(store, slotsPerEpoch, null);
    }

    /**
     * Enforcing entry point: decides whether this node may propose, attest and
     * build blocks right now, counts the outcome, publishes
     * {@link #lastDecision()} and logs a state change once.
     *
     * <p>Never throws: every unreadable or unverified floor is a REFUSE.
     *
     * @param store          live store; {@code null} refuses
     * @param slotsPerEpoch  local slots per epoch; non-positive refuses
     * @param expectedEraId  explicit snapshot era, or {@code null} for the store's configured one
     */
    public static Decision evaluate(BlockStoreInterface store, long slotsPerEpoch,
            Long expectedEraId) {
        return record(decide(store, slotsPerEpoch, expectedEraId));
    }

    /**
     * CR-8: pure diagnostic read of the same decision as {@link #evaluate}
     * without incrementing the counters, replacing {@link #lastDecision()} or
     * emitting a state-change log. Safe to call from a read-only HTTP poll.
     */
    public static Decision peek(BlockStoreInterface store, long slotsPerEpoch) {
        return peek(store, slotsPerEpoch, null);
    }

    /** Era-aware pure diagnostic read; see {@link #peek(BlockStoreInterface, long)}. */
    public static Decision peek(BlockStoreInterface store, long slotsPerEpoch,
            Long expectedEraId) {
        return decide(store, slotsPerEpoch, expectedEraId);
    }

    private static Decision decide(BlockStoreInterface store, long slotsPerEpoch,
            Long expectedEraId) {
        if (store == null) {
            return refuse("validator duty store is unavailable",
                    "store-unavailable", FLOOR_SOURCE_NONE, -1L, -1L, -1L);
        }
        if (slotsPerEpoch <= 0L) {
            return refuse("slotsPerEpoch must be positive to judge an imported floor",
                    "bad-slots", FLOOR_SOURCE_NONE, -1L, -1L, -1L);
        }

        SnapshotFloor floor;
        try {
            floor = PrunedHistoryContract.snapshotFloor(store);
        } catch (UnsupportedOperationException noCapability) {
            return allow("store exposes no snapshot floor state",
                    "no-capability", FLOOR_SOURCE_NONE, -1L, -1L, -1L);
        } catch (Exception unreadable) {
            return refuse("snapfloor floor is unreadable: " + message(unreadable),
                    "floor-unreadable", FLOOR_SOURCE_NONE, -1L, -1L, -1L);
        }
        if (floor == null) {
            return allow("no persisted floor", "no-floor", FLOOR_SOURCE_NONE,
                    -1L, -1L, -1L);
        }

        // CR-6: any persisted floor is trusted only through the centralized
        // fail-closed baseline (chain identity, parameters, schema/rule, era,
        // genesis, membership/images, anchor, terminator, lookback and
        // completion evidence). The raw persisted floorSource is never used to
        // decide eligibility.
        SnapshotFloor verified;
        try {
            AncestryCheckpointIndex.FloorBaseline baseline =
                    AncestryCheckpointIndex.loadCurrentFloorBaseline(store, slotsPerEpoch,
                            expectedEraId);
            if (baseline == null || baseline.baseline() == null
                    || baseline.baseline().floor == null) {
                return refuse("persisted floor baseline is unavailable",
                        "baseline-missing", floor.floorSource, floor.checkpointEpoch, -1L, -1L);
            }
            verified = baseline.baseline().floor;
        } catch (Exception unreadable) {
            return refuse("persisted floor failed verification: " + message(unreadable),
                    "baseline-unverified", floor.floorSource, floor.checkpointEpoch, -1L, -1L);
        }
        if (verified.floorSource == SnapshotFloor.FLOOR_SOURCE_LOCAL) {
            return allow("persisted floor is a verified local floor with complete local history",
                    "local-floor", verified.floorSource, verified.checkpointEpoch, -1L, -1L);
        }
        if (verified.floorSource != SnapshotFloor.FLOOR_SOURCE_SNAPSHOT) {
            return refuse("persisted floor has an unknown floorSource " + verified.floorSource,
                    "unknown-floor-source", verified.floorSource, verified.checkpointEpoch,
                    -1L, -1L);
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
                    verified.floorSource, floorEpoch, -1L, requiredEpoch);
        }
        if (chainEpoch < requiredEpoch) {
            return refuse("snapshot-imported floor epoch " + floorEpoch
                    + " requires " + lookbackEpochs
                    + " epochs of local history before validator duty; chain epoch " + chainEpoch
                    + " is " + (requiredEpoch - chainEpoch) + " epochs short (required epoch "
                    + requiredEpoch + ")",
                    "young-floor|" + floorEpoch + "|" + requiredEpoch, verified.floorSource,
                    floorEpoch, chainEpoch, requiredEpoch);
        }

        // CR-5: epoch arithmetic alone never opens the gate. Prove the live
        // fold the duty path reads is complete and cumulative first.
        String deferral = liveHistoryDeferral(store, slotsPerEpoch, expectedEraId, verified,
                chainEpoch);
        if (deferral != null) {
            return refuse("snapshot-imported floor epoch " + floorEpoch
                    + " is " + lookbackEpochs + " epochs old at chain epoch " + chainEpoch
                    + ", but the live history the duty path reads is not usable: " + deferral,
                    "live-history-deferral|" + floorEpoch + "|" + requiredEpoch,
                    verified.floorSource, floorEpoch, chainEpoch, requiredEpoch);
        }
        return allow("snapshot-imported floor epoch " + floorEpoch
                + " is " + lookbackEpochs + " epochs old at chain epoch " + chainEpoch
                + "; the live history fold is proven complete and covers every consensus lookback",
                "open|" + floorEpoch + "|" + requiredEpoch, verified.floorSource, floorEpoch,
                chainEpoch, requiredEpoch);
    }

    /**
     * CR-5: proves the live ancestry fold the duty path uses actually succeeds.
     * Returns {@code null} when the live fold from the confirmed tip is
     * complete, carries the completeness proof and starts at genesis; otherwise
     * a deterministic deferral cause. Read-only; memoised per (floor checkpoint,
     * chain epoch, slotsPerEpoch, era) so a slot tick does not repeat the walk.
     */
    private static String liveHistoryDeferral(BlockStoreInterface store, long slotsPerEpoch,
            Long expectedEraId, SnapshotFloor verifiedFloor, long chainEpoch) {
        Sha256Hash floorCheckpoint = verifiedFloor.checkpointHash != null
                && verifiedFloor.checkpointHash.length == 32
                        ? Sha256Hash.wrap(verifiedFloor.checkpointHash) : null;
        ProbeKey key = new ProbeKey(floorCheckpoint, chainEpoch, slotsPerEpoch, expectedEraId);
        ProbeMemo memo = LIVE_PROBE.get();
        if (memo != null && key.equals(memo.key())) {
            return memo.deferral();
        }
        String deferral = probeLiveHistory(store, expectedEraId);
        LIVE_PROBE.set(new ProbeMemo(key, deferral));
        return deferral;
    }

    private static String probeLiveHistory(BlockStoreInterface store, Long expectedEraId) {
        TXReward tip;
        try {
            tip = store.getMaxConfirmedReward();
        } catch (Exception unreadable) {
            return "confirmed reward tip is unreadable: " + message(unreadable);
        }
        if (tip == null || tip.getBlockHash() == null) {
            return "no confirmed reward tip is available";
        }
        long tipChainlength = tip.getChainLength();
        if (tipChainlength < 0L) {
            return "confirmed reward tip chainlength is unknown";
        }
        NetworkParameters params;
        try {
            params = store.getParams();
        } catch (Exception unreadable) {
            return "chain parameters are unreadable: " + message(unreadable);
        }
        if (params == null) {
            return "chain parameters are unavailable for the live fold";
        }
        Sha256Hash anchor = tip.getBlockHash();
        try {
            AncestryFold fold = AncestryFold.walk(anchor, tipChainlength, store, params,
                    expectedEraId);
            if (fold == null) {
                return "live fold from " + anchor + " is unavailable";
            }
            if (!fold.isComplete()) {
                return "live fold from " + anchor + " is incomplete";
            }
            if (!fold.completeHistory()) {
                return "live fold from " + anchor + " carries no completeness proof";
            }
            if (fold.historyStart() != 0L) {
                return "live fold from " + anchor + " is windowed (historyStart "
                        + fold.historyStart() + ")";
            }
            return null;
        } catch (Exception e) {
            return "live fold from " + anchor + " deferred: " + message(e);
        }
    }

    private static Decision allow(String reason, String logKey, int floorSource,
            long floorCheckpointEpoch, long chainEpoch, long requiredEpoch) {
        return new Decision(Verdict.ALLOW, reason, floorSource, floorCheckpointEpoch, chainEpoch,
                requiredEpoch, logKey);
    }

    private static Decision refuse(String reason, String logKey, int floorSource,
            long floorCheckpointEpoch, long chainEpoch, long requiredEpoch) {
        return new Decision(Verdict.REFUSE, reason, floorSource, floorCheckpointEpoch, chainEpoch,
                requiredEpoch, logKey);
    }

    /** Publishes the outcome, counts it, and logs a snapshot-floor state change once. */
    private static Decision record(Decision decision) {
        if (decision.allowed()) {
            ALLOWANCE_COUNT.incrementAndGet();
        } else {
            REFUSAL_COUNT.incrementAndGet();
        }
        LAST_DECISION.set(decision);
        if (decision.floorSource() != SnapshotFloor.FLOOR_SOURCE_SNAPSHOT) {
            return decision;
        }
        String state = decision.verdict().name() + "|" + decision.logKey;
        if (state.equals(LAST_LOGGED_STATE.getAndSet(state))) {
            return decision;
        }
        if (decision.refused()) {
            log.warn("IMPORTED-FLOOR VALIDATOR GATE REFUSED: {}. This node holds a "
                    + "snapshot-imported floor and must not propose, attest or build blocks; "
                    + "the configured validator key stays loaded but idle and missed slots "
                    + "are expected. Duty resumes only when the floor is past required epoch {} "
                    + "and a complete live history fold is proven.",
                    decision.reason(), decision.requiredEpoch());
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
}
