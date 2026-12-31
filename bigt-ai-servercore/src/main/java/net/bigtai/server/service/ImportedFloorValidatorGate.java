package net.bigtai.server.service;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;

/**
 * CR-1/CR-4 (2026-12-31 consensus reset review, plan §16.30, Option B):
 * imported-floor validator exclusion gate.
 *
 * <p>A node whose verified floor is {@link SnapshotFloor#FLOOR_SOURCE_SNAPSHOT}
 * (an imported snapshot) has no live stake history below the floor's
 * {@code W_confirmed} window, while the consensus lookback it must answer is
 * the withdrawal/lease horizon ({@link StakeService#withdrawalDelayEpochs}).
 * Until the node's own chain is at least that horizon above the imported floor
 * it can decide differently from a full-history node, so it must not propose,
 * attest or build blocks. Once the floor is that old every lookback the node
 * needs is covered by blocks it has itself, and duty resumes without a restart.
 *
 * <p>This gate only decides validator eligibility. It changes no block
 * acceptance rule, no fold format, no genesis/activation epoch, and it never
 * refuses a node without an imported floor: a store with no persisted floor, a
 * store exposing no snapshot floor capability, and a
 * {@link SnapshotFloor#FLOOR_SOURCE_LOCAL} floor (complete local history) are
 * all allowed unchanged. A snapshot-imported floor is trusted only through the
 * centralized fail-closed {@link net.bigtai.store.VerifiedFloorBaseline}
 * (loaded via {@link AncestryCheckpointIndex#loadCurrentFloorBaseline}), and
 * every unreadable/unverified floor refuses rather than allows.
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

    /** Evaluates with the store's configured snapshot era. */
    public static Decision evaluate(BlockStoreInterface store, long slotsPerEpoch) {
        return evaluate(store, slotsPerEpoch, null);
    }

    /**
     * Decides whether this node may propose, attest and build blocks right now.
     *
     * <p>Never throws: every unreadable or unverified floor is a REFUSE.
     *
     * @param store          live store; {@code null} refuses
     * @param slotsPerEpoch  local slots per epoch; non-positive refuses
     * @param expectedEraId  explicit snapshot era, or {@code null} for the store's configured one
     */
    public static Decision evaluate(BlockStoreInterface store, long slotsPerEpoch,
            Long expectedEraId) {
        if (store == null) {
            return record(refuse("validator duty store is unavailable",
                    "store-unavailable", FLOOR_SOURCE_NONE, -1L, -1L, -1L));
        }
        if (slotsPerEpoch <= 0L) {
            return record(refuse("slotsPerEpoch must be positive to judge an imported floor",
                    "bad-slots", FLOOR_SOURCE_NONE, -1L, -1L, -1L));
        }

        SnapshotFloor floor;
        try {
            floor = PrunedHistoryContract.snapshotFloor(store);
        } catch (UnsupportedOperationException noCapability) {
            return record(allow("store exposes no snapshot floor state",
                    "no-capability", FLOOR_SOURCE_NONE, -1L, -1L, -1L));
        } catch (Exception unreadable) {
            return record(refuse("snapfloor floor is unreadable: " + message(unreadable),
                    "floor-unreadable", FLOOR_SOURCE_NONE, -1L, -1L, -1L));
        }
        if (floor == null) {
            return record(allow("no persisted floor", "no-floor", FLOOR_SOURCE_NONE,
                    -1L, -1L, -1L));
        }
        if (floor.floorSource != SnapshotFloor.FLOOR_SOURCE_SNAPSHOT) {
            return record(allow("persisted floor is a local floor with complete local history",
                    "local-floor", floor.floorSource, floor.checkpointEpoch, -1L, -1L));
        }

        // Snapshot-imported floor: trust it only through the centralized
        // fail-closed baseline, including its completion evidence and the
        // current floor terminator.
        SnapshotFloor verified;
        try {
            AncestryCheckpointIndex.FloorBaseline baseline =
                    AncestryCheckpointIndex.loadCurrentFloorBaseline(store, slotsPerEpoch,
                            expectedEraId);
            if (baseline == null || baseline.baseline() == null
                    || baseline.baseline().floor == null) {
                return record(refuse("snapshot-imported floor baseline is unavailable",
                        "baseline-missing", floor.floorSource, floor.checkpointEpoch, -1L, -1L));
            }
            verified = baseline.baseline().floor;
        } catch (Exception unreadable) {
            return record(refuse("snapshot-imported floor failed verification: "
                    + message(unreadable), "baseline-unverified", floor.floorSource,
                    floor.checkpointEpoch, -1L, -1L));
        }
        if (verified.floorSource != SnapshotFloor.FLOOR_SOURCE_SNAPSHOT) {
            return record(allow("persisted floor is a local floor with complete local history",
                    "local-floor", verified.floorSource, verified.checkpointEpoch, -1L, -1L));
        }

        long floorEpoch = verified.checkpointEpoch;
        long requiredEpoch = floorEpoch + StakeService.withdrawalDelayEpochs(slotsPerEpoch);
        long chainEpoch;
        try {
            chainEpoch = SlotService.currentChainEpoch(store, slotsPerEpoch);
        } catch (Exception unreadable) {
            return record(refuse("current chain epoch is unreadable for the imported-floor gate: "
                    + message(unreadable), "epoch-unreadable|" + floorEpoch + "|" + requiredEpoch,
                    verified.floorSource, floorEpoch, -1L, requiredEpoch));
        }
        if (chainEpoch < requiredEpoch) {
            return record(refuse("snapshot-imported floor epoch " + floorEpoch
                    + " requires " + StakeService.withdrawalDelayEpochs(slotsPerEpoch)
                    + " epochs of local history before validator duty; chain epoch " + chainEpoch
                    + " is " + (requiredEpoch - chainEpoch) + " epochs short (required epoch "
                    + requiredEpoch + ")",
                    "young-floor|" + floorEpoch + "|" + requiredEpoch, verified.floorSource,
                    floorEpoch, chainEpoch, requiredEpoch));
        }
        return record(allow("snapshot-imported floor epoch " + floorEpoch
                + " is " + StakeService.withdrawalDelayEpochs(slotsPerEpoch)
                + " epochs old at chain epoch " + chainEpoch
                + "; local history covers every consensus lookback",
                "open|" + floorEpoch + "|" + requiredEpoch, verified.floorSource, floorEpoch,
                chainEpoch, requiredEpoch));
    }

    private static Decision allow(String reason, String logKey, int floorSource,
            long floorCheckpointEpoch, long chainEpoch, long requiredEpoch) {
        ALLOWANCE_COUNT.incrementAndGet();
        return new Decision(Verdict.ALLOW, reason, floorSource, floorCheckpointEpoch, chainEpoch,
                requiredEpoch, logKey);
    }

    private static Decision refuse(String reason, String logKey, int floorSource,
            long floorCheckpointEpoch, long chainEpoch, long requiredEpoch) {
        REFUSAL_COUNT.incrementAndGet();
        return new Decision(Verdict.REFUSE, reason, floorSource, floorCheckpointEpoch, chainEpoch,
                requiredEpoch, logKey);
    }

    /** Publishes the outcome and logs a snapshot-floor state change once. */
    private static Decision record(Decision decision) {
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
                    + "the configured validator key stays loaded but idle and duty resumes "
                    + "automatically at chain epoch {} (missed slots until then are expected, "
                    + "no operator action required).", decision.reason(),
                    decision.requiredEpoch());
        } else {
            log.info("IMPORTED-FLOOR VALIDATOR GATE OPEN: {}. Validator duty is permitted.",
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
