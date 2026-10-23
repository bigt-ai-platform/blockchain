package net.bigtangle.server.service.schedule;

import java.nio.ByteBuffer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.server.config.ServerConfiguration;
import net.bigtangle.server.service.CasperService;
import net.bigtangle.server.service.StoreService;
import net.bigtangle.store.BlockStoreInterface;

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

    /** Chain lengths pruned per pass, so one pass stays a short write. */
    static final long STEP = 100;

    @Autowired
    private ServerConfiguration serverConfiguration;

    @Autowired
    private StoreService storeService;

    @Autowired
    private ObjectProvider<CasperService> casperServiceProvider;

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
            CasperService.Checkpoint finalized = casper.getLastFinalizedCheckpoint(store);
            if (finalized == null) {
                return;
            }
            long finalizedChainLength = store.getRewardChainLength(finalized.getBlockHash());
            pruneStep(store, finalizedChainLength,
                    Math.max(MIN_KEEP_CHAINLENGTH, serverConfiguration.getPruneKeepChainLength()));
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

    /** Prunes at most {@link #STEP} chain lengths; returns the new pruned-below chain length. */
    public static long pruneStep(BlockStoreInterface store, long finalizedChainLength, long keep)
            throws BlockStoreException {
        long target = finalizedChainLength - keep;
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

    /** Chain length below which block bytes may be pruned; 1 when nothing was pruned (genesis is kept). */
    public static long prunedChainLength(BlockStoreInterface store) throws BlockStoreException {
        byte[] v = store.getPosState(STATE_SERVICE, STATE_KEY);
        return v == null || v.length != 8 ? 1 : ByteBuffer.wrap(v).getLong();
    }
}
