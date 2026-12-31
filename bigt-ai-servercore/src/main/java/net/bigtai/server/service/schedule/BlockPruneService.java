package net.bigtai.server.service.schedule;

import java.nio.ByteBuffer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.SnapshotRuntimeSettings;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * In {@code server.servermode=fullpruned}, blanks the bytes of confirmed
 * TRANSFER/BEACON blocks that lie more than {@code server.pruneKeepChainLength}
 * below the finalized checkpoint. Block rows (hash, chainlength, confirmed)
 * stay, so UTXO confirmation and reward-chain lookups are unaffected. The
 * pruned-below chain length is advertised to peers so syncing nodes fetch
 * older history from archive (fullnode) peers.
 */
@Component
public class BlockPruneService {

    private static final Logger log = LoggerFactory.getLogger(BlockPruneService.class);

    static final String STATE_SERVICE = "prune";
    static final String STATE_KEY = "blocks";

    /** Floor for the keep margin: covers the reward cutoff walk, Casper lookback and sync restarts. */
    public static final long MIN_KEEP_CHAINLENGTH = 1000;

    /**
     * FIN-N2 (2026-12-11 review): the inactivity-leak / finality history walk
     * can descend up to {@code EVER_FINALIZED_MAX_STEPS} reward blocks. Pruning
     * inside that window makes the walk stop early on a {@code fullpruned} node,
     * so the leak never applies there and its stake weights drift from the full
     * nodes. The keep window must therefore cover the walk cap, the vote
     * lookback, and a restart margin.
     */
    public static final long FINALITY_WALK_STEPS = 4096;
    public static final long PRUNE_KEEP_MARGIN = 512;

    /** Chain lengths pruned per pass, so one pass stays a short write. */
    static final long STEP = 100;

    @Autowired
    private ServerConfiguration serverConfiguration;

    @Autowired
    private StoreService storeService;

    @Autowired(required = false)
    private NetworkParameters networkParameters;

    @Autowired
    private ObjectProvider<CasperService> casperServiceProvider;

    /**
     * Optional configured snapshot runtime settings. Its configured era is
     * threaded into the window cleanup so an era-N verified floor covers the
     * brfact window; absent settings keep the era-0 baseline.
     */
    @Autowired(required = false)
    private SnapshotRuntimeSettings snapshotRuntimeSettings;

    /**
     * The smallest safe keep window for this chain. R15: the value is a
     * protocol constant derived from {@code slotsPerEpoch} so every node
     * computes the same root window predicate.
     */
    public static long requiredKeepChainLength(NetworkParameters params) {
        long slotsPerEpoch = params != null ? params.getSlotsPerEpoch() : 32L;
        return net.bigtai.state.SnapshotConstants.wConfirmed(slotsPerEpoch);
    }

    /**
     * Refuse to start {@code fullpruned} with a keep window that would prune the
     * history the leak/finality walk needs. A silently under-pruned node applies
     * a different set of inactivity leaks than its peers and forks.
     */
    @PostConstruct
    void validatePruneConfiguration() {
        if (serverConfiguration == null || !serverConfiguration.isPrunedServermode()) {
            return;
        }
        long required = requiredKeepChainLength(networkParameters);
        long configured = serverConfiguration.getPruneKeepChainLength();
        if (configured < required) {
            throw new IllegalStateException("fullpruned requires server.pruneKeepChainLength >= "
                    + required + " (finality walk " + FINALITY_WALK_STEPS + " + vote lookback + margin) but was "
                    + configured + "; raise it before starting, or the inactivity leak cannot be applied");
        }
    }

    @Scheduled(fixedDelayString = "${server.pruneIntervalMs:10000}")
    public void prune() {
        if (!serverConfiguration.isPrunedServermode() || !serverConfiguration.checkService()) {
            return;
        }
        CasperService casper = casperServiceProvider.getIfAvailable();
        if (casper == null) {
            return;
        }
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            NetworkParameters params = networkParameters != null ? networkParameters : store.getParams();
            long slotsPerEpoch = params != null ? params.getSlotsPerEpoch() : 0L;
            long snapshotEraId = snapshotEraId();
            CasperService.Checkpoint finalized = casper.getLastFinalizedCheckpoint(store,
                    params, slotsPerEpoch, snapshotEraId);
            if (finalized == null) {
                return;
            }
            long finalizedChainLength = store.getRewardChainLength(finalized.getBlockHash());
            pruneStep(store, finalizedChainLength,
                    Math.max(requiredKeepChainLength(networkParameters),
                            serverConfiguration.getPruneKeepChainLength()));
            if (slotsPerEpoch > 0) {
                net.bigtai.server.service.HistoryWindowPruner.Result windowResult =
                        pruneFinalizedWindow(store, finalized.getBlockHash(), finalizedChainLength,
                                slotsPerEpoch, snapshotEraId);
                if (windowResult.deferred()) {
                    log.info("R20 window cleanup deferred: {}", windowResult.reason());
                }
            }
        } catch (Exception e) {
            log.warn("block prune pass failed: {}", e.toString());
        } finally {
            if (store != null) {
                try {
                    store.close();
                } catch (BlockStoreException e) {
                    log.debug("store close: {}", e.toString());
                }
            }
        }
    }

    /**
     * Runs one bounded history-window cleanup pass with the locally configured
     * snapshot era (era 0 when snapshot runtime settings are absent), so an
     * era-N verified floor terminator covers the brfact window.
     */
    net.bigtai.server.service.HistoryWindowPruner.Result pruneFinalizedWindow(
            BlockStoreInterface store, Sha256Hash checkpoint, long finalizedChainLength,
            long slotsPerEpoch) throws BlockStoreException {
        return pruneFinalizedWindow(store, checkpoint, finalizedChainLength, slotsPerEpoch,
                snapshotEraId());
    }

    /** Locally configured snapshot era, defaulting to era 0 when unset. */
    long snapshotEraId() {
        return snapshotRuntimeSettings != null ? snapshotRuntimeSettings.getEraId() : 0L;
    }

    private net.bigtai.server.service.HistoryWindowPruner.Result pruneFinalizedWindow(
            BlockStoreInterface store, Sha256Hash checkpoint, long finalizedChainLength,
            long slotsPerEpoch, long snapshotEraId) throws BlockStoreException {
        return net.bigtai.server.service.HistoryWindowPruner.pruneFinalizedWindow(store,
                checkpoint, finalizedChainLength, slotsPerEpoch, snapshotEraId);
    }

    /** Prunes at most {@link #STEP} chain lengths; returns the new pruned-below chain length. */
    public static long pruneStep(BlockStoreInterface store, long finalizedChainLength, long keep)
            throws BlockStoreException {
        long target = finalizedChainLength - keep;
        // FIN-N2: never prune a pending inactivity leak's boundary. The leak is
        // re-read and re-applied from that block's ancestry; pruning its bytes
        // makes the epoch permanently "incomplete" on this node only.
        long pendingLeakBoundary = oldestPendingLeakChainlength(store);
        if (pendingLeakBoundary >= 0) {
            // FC-N15/LK-N8: keep the FINALITY_WALK_STEPS ancestry below the
            // pending boundary too. Stopping AT the boundary still pruned the
            // blocks the leak/finality walk descends through, so a fullpruned
            // node deferred forever while full nodes applied the leak.
            target = Math.min(target, pendingLeakBoundary - FINALITY_WALK_STEPS);
        }
        long from = prunedChainLength(store);
        if (finalizedChainLength <= 0 || target <= from) {
            return from;
        }
        long to = Math.min(target, from + STEP);
        int rows = store.pruneBlockBytes(from, to);
        store.savePosState(STATE_SERVICE, STATE_KEY, ByteBuffer.allocate(8).putLong(to).array());
        log.info("pruned block bytes of {} blocks with chainlength in [{}, {})", rows, from, to);
        return to;
    }

    /**
     * Reward chainlength of the OLDEST boundary named by a {@code leak/pending_}
     * row, or {@code -1} when there is none (or it cannot be resolved).
     */
    static long oldestPendingLeakChainlength(BlockStoreInterface store) {
        try {
            java.util.Map<String, byte[]> rows = store.getPosStateByServicePrefix(
                    CasperService.LEAK_SERVICE, "pending_");
            if (rows == null || rows.isEmpty()) {
                return -1L;
            }
            long oldest = Long.MAX_VALUE;
            for (java.util.Map.Entry<String, byte[]> entry : rows.entrySet()) {
                byte[] hash = entry.getValue();
                if (hash == null || hash.length != 32) {
                    continue;
                }
                long cl = store.getRewardChainLength(Sha256Hash.wrap(hash));
                if (cl >= 0 && cl < oldest) {
                    oldest = cl;
                }
            }
            return oldest == Long.MAX_VALUE ? -1L : oldest;
        } catch (UnsupportedOperationException notSupported) {
            return -1L;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // FC-N15/LK-N8 (2026-12-13 review): ignoring a pending leak boundary
            // because its read failed pruned bytes the leak walk still needs.
            // Skip the pass (the caller logs and retries) instead.
            throw new net.bigtai.server.data.TransientCheckException(
                    "pending leak boundary read failed", e);
        }
    }

    /** Chain length below which block bytes may be pruned; 1 when nothing was pruned (genesis is kept). */
    public static long prunedChainLength(BlockStoreInterface store) throws BlockStoreException {
        byte[] v = store.getPosState(STATE_SERVICE, STATE_KEY);
        return v == null || v.length != 8 ? 1 : ByteBuffer.wrap(v).getLong();
    }
}
