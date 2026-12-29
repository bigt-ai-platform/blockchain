package net.bigtai.server.service.schedule;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StoreService;
import net.bigtai.server.service.ValidatorDutyService;

@Component
@EnableAsync
public class SlotTickService {

    private static final Logger log = LoggerFactory.getLogger(SlotTickService.class);

    /** Consecutive failures before backing off (skip ticks for a while). */
    private static final int FAILURE_BACKOFF_LIMIT = 5;
    /** Backoff: skip this many ticks after repeated failures. */
    private static final long FAILURE_BACKOFF_TICKS = 10;

    /**
     * F-11: how many completed epochs are re-evaluated on each new chain epoch
     * (behind the strict-finality gate) so a vote included after its epoch's
     * first tick can still justify it.
     *
     * <p>
     * This MUST match the window {@code CasperService.finalizeCheckpoint} counts
     * attestations over ({@link net.bigtai.server.service.CasperService#ATTESTATION_LOOKBACK_EPOCHS}).
     * A shorter retry window cannot reach a vote included at the far end of the
     * lookback, which is the defect F-11 describes. Re-evaluation is cheap: it
     * skips pruning and the inclusion walk is memoized per confirmed tip.
     */
    static final long FINALITY_RETRY_EPOCHS =
            net.bigtai.server.service.CasperService.ATTESTATION_LOOKBACK_EPOCHS;

    /**
     * The older epochs re-evaluated when the chain reaches {@code chainEpoch}:
     * the just-completed epoch is processed directly, so these are the
     * {@link #FINALITY_RETRY_EPOCHS} epochs before it, returned OLDEST FIRST.
     *
     * <p>M2 (2026-12-04 review): finality must be evaluated in ascending epoch
     * order. Processing newest first justifies E before E-1, and the
     * justification gate requires the source to be strictly OLDER than the
     * target; an already-justified E then makes E-1 permanently ineligible, so
     * E-1 can never justify and therefore never finalize.</p>
     */
    static List<Long> finalityRetryEpochs(long chainEpoch) {
        List<Long> epochs = new ArrayList<>();
        long oldest = Math.max(0L, chainEpoch - 1 - FINALITY_RETRY_EPOCHS);
        for (long e = oldest; e <= chainEpoch - 2; e++) {
            epochs.add(e);
        }
        return epochs;
    }

    /**
     * Finality step of {@link #epochTick}, extracted so the retry path can be
     * exercised without a live scheduler/store. The just-completed epoch is
     * evaluated once, then the previous lookback window is re-evaluated
     * (finality-only) so a late vote still justifies its epoch.
     */
    void evaluateFinalityForTick(SlotService slotService, long chainEpoch,
            net.bigtai.store.BlockStoreInterface store) throws Exception {
        evaluateFinalityForTick(slotService, chainEpoch, store, -1L);
    }

    /**
     * As above, but skip retries for epochs at or below the chain-derived
     * finalized checkpoint. Finality is monotonic: an epoch at/below the
     * finalized anchor can no longer change verdict, yet re-evaluating the
     * whole lookback window walks every epoch boundary while holding the
     * global chain-state lock. On long chains that starved block connects for
     * 3-5 minutes per epoch tick (production 2026-12-27). The newest completed
     * epoch is still processed unconditionally so its prune sweep runs.
     */
    void evaluateFinalityForTick(SlotService slotService, long chainEpoch,
            net.bigtai.store.BlockStoreInterface store, long finalizedEpoch) throws Exception {
        if (chainEpoch <= 0) {
            return;
        }
        // H-a: evaluate the retry window and the just-completed epoch as ONE
        // ascending range. The old code processed chainEpoch-1 first, so an
        // older epoch could still become permanently ineligible when E-1
        // justified in the same tick.
        long oldest = Math.max(0L, chainEpoch - 1 - FINALITY_RETRY_EPOCHS);
        if (log.isDebugEnabled()) {
            log.debug("Finality tick evaluate: chainEpoch={} oldestEpoch={} newestEpoch={} "
                            + "finalizedEpoch={} retryEpochs={}",
                    chainEpoch, oldest, chainEpoch - 1, finalizedEpoch,
                    finalityRetryEpochs(chainEpoch));
        }
        for (long e = oldest; e <= chainEpoch - 1; e++) {
            if (e == chainEpoch - 1) {
                slotService.processEpoch(e, store);
            } else if (e > finalizedEpoch) {
                slotService.reevaluateFinality(e, store);
            }
        }
    }

    /**
     * Failure backoff gate. Returns false while skipping ticks; the counter is
     * advanced on every skipped tick so the retry window is actually reachable.
     * The old version returned without advancing, making {@code >= LIMIT} a
     * permanent disable (a transient store error could stop proposing for good).
     */
    static boolean shouldRunAfterFailures(AtomicLong failures) {
        long n = failures.get();
        if (n < FAILURE_BACKOFF_LIMIT) {
            return true;
        }
        if (n >= FAILURE_BACKOFF_LIMIT + FAILURE_BACKOFF_TICKS) {
            failures.set(0); // retry after the backoff window
            return true;
        }
        failures.incrementAndGet();
        return false;
    }

    @Autowired
    private SlotService slotService;

    @Autowired
    private StoreService storeService;

    @Autowired
    private ScheduleConfiguration scheduleConfiguration;

    @Autowired
    private ServerConfiguration serverConfiguration;

    @Autowired
    private ValidatorDutyService validatorDutyService;

    // Resolved lazily to avoid bean-init cycles (CasperService and
    // SyncBlockService are heavy, mutually interconnected services).
    @Autowired
    private org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.CasperService> casperServiceProvider;
    @Autowired
    private org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.SyncBlockService> syncBlockServiceProvider;

    /**
     * Optional, opt-in local-floor advancement hook (Phase 3b/R24). Disabled
     * unless {@code snapshot.localFloorAdvanceEnabled=true}; never runs per
     * block and only at completed-epoch boundaries after finality evaluation.
     */
    @Autowired(required = false)
    net.bigtai.server.service.LocalFloorAdvanceHook localFloorAdvanceHook;

    private long lastProcessedEpoch = -1;

    /** Guards against concurrent ticks (the scheduled task can overlap). */
    private final AtomicBoolean running = new AtomicBoolean(false);
    /** Guards against concurrent epoch ticks. */
    private final AtomicBoolean epochRunning = new AtomicBoolean(false);
    private final AtomicLong consecutiveFailures = new AtomicLong(0);
    private final AtomicLong epochConsecutiveFailures = new AtomicLong(0);

    // Duty tick and epoch tick are SEPARATE schedules on separate executors:
    // epoch finality (Casper vote evaluation over the whole attestation
    // lookback, pruning) can run for seconds at an epoch boundary, and while it
    // hogs the duty thread the next slot's proposal is lost (observed as 20-33s
    // beacon gaps under load). Proposing/attesting is wall-clock bound and must
    // never wait behind chain bookkeeping.
    //
    // The duty tick runs FASTER than the slot interval and relies on
    // ValidatorDutyService.performDuty's once-per-slot guard (lastDutySlot) for
    // dedup, so a tick that overruns or is rejected cannot skip a whole slot —
    // the next wakeup retries within the same slot. The guard exits before any
    // DB access, so the extra wakeups are nearly free.
    @Async("posExecutor")
    @Scheduled(fixedDelayString = "${pos.slotTickRateMs:1000}")
    public void tick() {
        if (!running.compareAndSet(false, true)) {
            log.trace("Slot tick already running; skipping");
            return;
        }
        StoreService.enterPosContext();
        try {
            if (!scheduleConfiguration.isChainlength_active() || !serverConfiguration.checkService()) {
                return;
            }

            // Backoff after repeated failures: skip ticks so a stuck store does
            // not spin an error hot-loop. The counter ADVANCES while backing
            // off — otherwise >= LIMIT is a permanent stop (2026-11-17: the
            // column-missing errors reached 5 and the duty tick never ran
            // again, freezing all beacon production mesh-wide even after the
            // schema was repaired).
            if (!shouldRunAfterFailures(consecutiveFailures)) {
                return;
            }

            try {
                validatorDutyService.performDuty();
                consecutiveFailures.set(0);
            } catch (Throwable t) {
                // Never let a tick exception kill the scheduler thread; back off
                // on repeated failures.
                long failures = consecutiveFailures.incrementAndGet();
                if (log.isDebugEnabled() || failures == 1) {
                    log.warn("Slot tick error (consecutive failures={})", failures, t);
                } else {
                    log.debug("Slot tick error (consecutive failures={})", failures, t);
                }
            }
        } finally {
            StoreService.exitPosContext();
            running.set(false);
        }
    }

    /**
     * Epoch finality tick: drives Casper checkpoint justification/finalization
     * and pos_state pruning from the CONFIRMED chain. Chain-derived and
     * idempotent, so a slow cycle costs nothing but latency — it must simply
     * never run on the duty thread.
     *
     * <p>Runs on its OWN executor: when it shared posChainExecutor, a backed-up
     * connect queue rejected the submission outright (TaskRejectedException in
     * the scheduler) and finality evaluation silently stopped —
     * finalizedChainLength pinned at 0 while blocks kept confirming.
     */
    @Async("posEpochExecutor")
    @Scheduled(fixedDelayString = "${pos.epochTickRateMs:5000}")
    public void epochTick() {
        if (!epochRunning.compareAndSet(false, true)) {
            return;
        }
        StoreService.enterPosContext();
        try {
            if (!scheduleConfiguration.isChainlength_active() || !serverConfiguration.checkService()) {
                return;
            }
            if (!shouldRunAfterFailures(epochConsecutiveFailures)) {
                return;
            }
            var store = storeService.getStore();
            try {
                // Finality is driven by the CHAIN epoch (confirmed
                // chainlength / slotsPerEpoch), NOT the wall-clock epoch. On a young
                // chain the wall-clock epoch runs far ahead of the chain
                // (the beacon chain confirms ~1 block per proposer slot), so
                // finalizeCheckpoint(wallEpoch) targets an epoch boundary
                // that does not exist on-chain and can never justify.
                // Driving it from the confirmed chain makes every node
                // evaluate the SAME chain epoch and converge on the same
                // checkpoint.
                long chainEpoch = SlotService.currentChainEpoch(store, slotService.slotsPerEpoch());
                // Cold-start finality bootstrap: a node whose Casper state
                // begins empty (fresh rejoin) can never justify from genesis —
                // the mesh's votes for past epochs are gone (embedded votes
                // live only ATTESTATION_LOOKBACK_EPOCHS deep). Adopt the
                // peers' finalized checkpoint as the anchor once; live
                // justification resumes from it (~2 epochs). The anchor hash
                // is verified against our own chain-derived boundary inside
                // adoptFinalizedAnchor, and a node already at/near the peers'
                // finality (or a young chain) skips the query entirely.
                long finalizedEpochForTick = -1L;
                if (chainEpoch > 2) {
                    net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
                    net.bigtai.server.service.CasperService.Checkpoint fin =
                            casper == null ? null : casper.getLastFinalizedCheckpoint(store);
                    long finEpoch = fin == null ? -1 : fin.getEpoch();
                    if (finEpoch < chainEpoch - 2 && casper != null) {
                        net.bigtai.server.service.SyncBlockService sync =
                                syncBlockServiceProvider.getIfAvailable();
                        // C4: a QUORUM of peers, never the single highest claim.
                        net.bigtai.server.service.SyncBlockService.AnchorVote quorum =
                                sync == null ? null : sync.getFinalizedCheckpointQuorum();
                        if (quorum != null && quorum.epoch() > finEpoch) {
                            casper.adoptFinalizedAnchor(quorum.epoch(), quorum.hash(), store);
                            fin = casper.getLastFinalizedCheckpoint(store);
                            finEpoch = fin == null ? -1 : fin.getEpoch();
                        }
                    }
                    finalizedEpochForTick = finEpoch;
                }
                if (chainEpoch != lastProcessedEpoch) {
                    if (log.isDebugEnabled()) {
                        net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
                        if (casper != null) {
                            net.bigtai.server.service.CasperService.Checkpoint beforeJ =
                                    casper.getJustifiedCheckpoint(store);
                            net.bigtai.server.service.CasperService.Checkpoint beforeF =
                                    casper.getLastFinalizedCheckpoint(store);
                            log.debug("Epoch tick finality start: chainEpoch={} lastProcessedEpoch={} "
                                    + "justifiedEpoch={} finalizedEpoch={}",
                                    chainEpoch, lastProcessedEpoch,
                                    beforeJ == null ? null : beforeJ.getEpoch(),
                                    beforeF == null ? null : beforeF.getEpoch());
                        }
                    }
                    // Evaluate the just-COMPLETED chain epoch: only its
                    // attestations are complete. Evaluating the current
                    // epoch (which has no votes yet at its first tick) would
                    // never justify anything — finality would never advance.
                    // F-11 (2026-11-29 review): attestations may be INCLUDED
                    // after the tick that evaluated their epoch (late block
                    // confirmation / a delayed confirm batch). Re-evaluate the
                    // core lookback window under the strict-finality gate so a
                    // late vote can still justify its epoch.
                    evaluateFinalityForTick(slotService, chainEpoch, store, finalizedEpochForTick);
                    maybeAdvanceLocalFloor(
                            casperServiceProvider.getIfAvailable(), store);
                    if (log.isDebugEnabled()) {
                        net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
                        if (casper != null) {
                            net.bigtai.server.service.CasperService.Checkpoint afterJ =
                                    casper.getJustifiedCheckpoint(store);
                            net.bigtai.server.service.CasperService.Checkpoint afterF =
                                    casper.getLastFinalizedCheckpoint(store);
                            log.debug("Epoch tick finality end: chainEpoch={} justifiedEpoch={} finalizedEpoch={}",
                                    chainEpoch,
                                    afterJ == null ? null : afterJ.getEpoch(),
                                    afterF == null ? null : afterF.getEpoch());
                        }
                    }
                    lastProcessedEpoch = chainEpoch;
                }
                epochConsecutiveFailures.set(0);
            } catch (Throwable t) {
                long failures = epochConsecutiveFailures.incrementAndGet();
                log.warn("Epoch tick error (consecutive failures={})", failures, t);
            } finally {
                store.close();
            }
        } catch (Throwable t) {
            log.warn("Epoch tick setup error", t);
        } finally {
            StoreService.exitPosContext();
            epochRunning.set(false);
        }
    }

    /**
     * Explicit epoch-boundary call point for the opt-in local-floor hook. The
     * hook itself is disabled by default and idempotent per finalized
     * checkpoint, so calling it once per evaluated epoch is cheap and safe;
     * any deferral/failure is logged by the hook and never affects finality.
     * When the snapshot runtime is also enabled, a successful advance registers
     * the serving source built from the same computation; registration failure
     * is logged and never rolls back the committed floor.
     */
    public net.bigtai.server.service.LocalFloorAdvanceHook.Result maybeAdvanceLocalFloor(
            net.bigtai.server.service.CasperService casper,
            net.bigtai.store.BlockStoreInterface store) {
        net.bigtai.server.service.LocalFloorAdvanceHook hook = localFloorAdvanceHook;
        if (hook == null || !hook.isEnabled() || casper == null || store == null) {
            return null;
        }
        try {
            net.bigtai.server.service.CasperService.Checkpoint fin =
                    casper.getLastFinalizedCheckpoint(store);
            if (fin == null || fin.getEpoch() <= 0L || fin.getBlockHash() == null) {
                return null;
            }
            return hook.onFinalizedCheckpoint(fin.getEpoch(), fin.getBlockHash(), store);
        } catch (Throwable t) {
            log.debug("local floor advance hook skipped: {}", t.toString());
            return null;
        }
    }
}
