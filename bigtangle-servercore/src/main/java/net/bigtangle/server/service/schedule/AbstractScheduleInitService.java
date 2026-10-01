/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtangle.server.service.schedule;

import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;

import jakarta.annotation.PostConstruct;

import net.bigtangle.server.config.ScheduleConfiguration;
import net.bigtangle.server.config.ServerConfiguration;
import net.bigtangle.server.service.SyncBlockService;
import net.bigtangle.store.BlockStoreInterface;

/**
 * Base class providing common initialization logic for all modules:
 * cryptographic context setup, blockchain sync, and service readiness.
 */
public abstract class AbstractScheduleInitService {

    @Autowired
    protected ScheduleConfiguration scheduleConfiguration;

    @Autowired
    protected ServerConfiguration serverConfiguration;

    @Autowired
    protected SyncBlockService syncBlockService;

    protected abstract Logger getLogger();

    /**
     * Open the init-sync window at context startup, before any Kafka consumer
     * can start.
     *
     * <p>The stream handlers start on {@code ApplicationReadyEvent}, i.e. once
     * every bean's {@code @PostConstruct} has run, so this flag is already set
     * when they make their first start attempt: the consumer cannot slip in
     * during the window. Only nodes configured to run the init sync set it —
     * modules with no init service never do, so their consumers still start
     * normally.
     *
     * <p>{@link #initializeService()} re-asserts it and clears it in a
     * {@code finally} when the window closes.
     */
    @PostConstruct
    public void openInitSyncWindow() {
        if (scheduleConfiguration.isInitSync()) {
            scheduleConfiguration.setInitSyncRunning(true);
            getLogger().debug("init sync window opened; stream consumers held off until it completes");
        }
    }

    protected void initializeService() {
        // Mark the init-sync window OPEN before any sync work and close it in
        // the finally below. Kafka stream consumers wait on this signal: run
        // concurrently, they ingest blocks into chainblockqueue while
        // requestMissingReferenced is walking it, so the walk's queuedLocal
        // snapshot counts the not-yet-stored references as present and fetches
        // nothing — every connect pass then defers and the cold node wedges at
        // its starting chainlength (socialeu2, 2026-09-30).
        scheduleConfiguration.setInitSyncRunning(true);
        try {
            getLogger().debug("AbstractScheduleInitService starting: " + scheduleConfiguration.toString());

            // Arm the readiness budget FIRST. The deadline below used to be
            // computed only after startInit() returned, and startInit() is an
            // unbounded bulk pre-sync, so on a node thousands of blocks behind the
            // deadline was never reached and setServiceReady(true) never ran. This
            // method runs exactly once (fixedDelay=MAX_VALUE), so the node then
            // answered every command with 103 "service is not ready" for as long as
            // the pre-sync took (observed: 7h40m inside startInit()'s chain pass).
            long timeoutMs = 1000L * 60 * Long.getLong("bigtangle.readinessTimeoutMinutes", 30);
            long deadline = System.currentTimeMillis() + timeoutMs;
            armReadinessWatchdog(deadline);

            // Probe the peers' finalized checkpoint BEFORE the (unbounded)
            // startInit() below. During history replay the election bootstrap
            // guard needs to know this node has not yet reached mesh finality, so
            // it keeps deposit authentication on instead of enforcing the
            // finalized-selection seed this node has not converged to (the
            // frozen-at-tip wedge: a lagging node's seed elects a different
            // proposer than the mesh and rejects every honest beacon).
            try {
                syncBlockService.getMaxPeerFinalizedChainLength();
            } catch (Exception e) {
                getLogger().debug("peer finalized length probe failed", e);
            }

            if (scheduleConfiguration.isChainlength_active()) {
                try {
                    getLogger().debug("syncBlockService startInit");
                    syncBlockService.startInit();
                } catch (Exception e) {
                    getLogger().error("startInit failed", e);
                }
                // Readiness = executed through the peers' latest FINALIZED
                // checkpoint, not through the moving head. At the finalized
                // height the UTXO state is provably identical on every node
                // (deterministic replay of an irreversible prefix), so serving
                // reads from there is correct; chasing the head tip may never
                // terminate under load. Bounded by a timeout: availability
                // beats an eternal 'service is not ready' — a timeout emits a
                // WARN and goes ready anyway, duties stay vote-gated as usual.
                long target = -1;
                try {
                    target = syncBlockService.getMaxPeerFinalizedChainLength();
                    if (target <= 0) {
                        // No peer advertises a finalized checkpoint yet (fresh mesh,
                        // or the probe ran before requester discovery populated):
                        // fall back to the peers' confirmed head so the sync/retry
                        // loop below still runs. Previously target<=0 skipped the
                        // loop entirely, leaving a one-shot init sync that cannot
                        // finish a cold/lagging node's catch-up.
                        target = syncBlockService.getMaxPeerChainLength();
                    }
                } catch (Exception e) {
                    getLogger().debug("peer finalized length probe failed", e);
                }
                if (target > 0) {
                    long lastLog = 0;
                    while (System.currentTimeMillis() < deadline) {
                        long local = -1;
                        BlockStoreInterface store = null;
                        try {
                            store = syncBlockService.getStore();
                            local = syncBlockService.getLocalConfirmedChainLength(store);
                        } catch (Exception e) {
                            getLogger().debug("local confirmed length: {}", e.getMessage());
                        } finally {
                            if (store != null) try { store.close(); } catch (Exception ignore) {}
                        }
                        if (local >= target) {
                            getLogger().info("readiness: confirmed tip " + local
                                    + " reached peers' finalized checkpoint " + target);
                            break;
                        }
                        if (System.currentTimeMillis() - lastLog > 30000) {
                            getLogger().info("readiness: executing to finalized checkpoint, local="
                                    + local + " target=" + target);
                            lastLog = System.currentTimeMillis();
                        }
                        // keep pulling while waiting (async, lock-guarded)
                        try {
                            syncBlockService.startSingleProcess(-1L, false);
                        } catch (Exception e) {
                            getLogger().debug("sync tick during readiness wait", e);
                        }
                        try {
                            Thread.sleep(5000);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    long remaining = -1;
                    BlockStoreInterface store = null;
                    try {
                        store = syncBlockService.getStore();
                        remaining = syncBlockService.getLocalConfirmedChainLength(store);
                    } catch (Exception e) {
                        getLogger().debug("final local length: {}", e.getMessage());
                    } finally {
                        if (store != null) try { store.close(); } catch (Exception ignore) {}
                    }
                    if (remaining < target) {
                        getLogger().warn("readiness timeout: going ready at local=" + remaining
                                + " < finalized " + target + "; reads may be stale until catch-up completes");
                    }
                }
            }

            serverConfiguration.setServiceReady(true);
            // The one-time initial sync has run; let the periodic
            // ScheduleSyncBlockService take over so new blocks are
            // continuously pulled from the requester.
            scheduleConfiguration.setInitSync(false);
            getLogger().debug("serviceReady = true, initSync -> false");

        } catch (Exception e) {
            getLogger().error("AbstractScheduleInitService failed", e);
        } finally {
            // Init-sync window CLOSED: the Kafka stream starter/watchdog can now
            // bring the consumers up (it polls this flag).
            scheduleConfiguration.setInitSyncRunning(false);
        }
    }

    /**
     * Enforces {@code bigtangle.readinessTimeoutMinutes} independently of the init
     * thread, so the documented policy — "availability beats an eternal 'service is
     * not ready'; a timeout emits a WARN and goes ready anyway" — is reached even
     * when the init thread never returns from the bulk pre-sync.
     *
     * <p>{@link SyncBlockService#startInit()} is unbounded: it pulls the whole chain
     * plus non-chain data and only then connects it. A node that restarts thousands of
     * blocks behind is inside that call for hours. Because it ran BEFORE the readiness
     * loop, the loop's own deadline was dead code and the node refused every command
     * with errorcode 103 for the whole catch-up (social-eu2, 2026-09-30).
     *
     * <p>The watchdog only flips readiness. The init thread stays the sole sync
     * driver, so this changes what the node answers while catching up, not how it
     * catches up.
     */
    private void armReadinessWatchdog(final long deadline) {
        long budget = deadline - System.currentTimeMillis();
        if (budget <= 0) {
            getLogger().warn("readiness budget already spent before init began: going ready immediately");
            serverConfiguration.setServiceReady(true);
            return;
        }
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(budget);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!Boolean.TRUE.equals(serverConfiguration.getServiceReady())) {
                getLogger().warn("readiness timeout: init still blocked after " + budget
                        + " ms — going ready anyway so the node stays readable; "
                        + "reads may be stale until the pre-sync completes");
                serverConfiguration.setServiceReady(true);
            }
        }, "readiness-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }
}
