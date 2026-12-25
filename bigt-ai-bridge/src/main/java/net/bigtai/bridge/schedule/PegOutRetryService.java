package net.bigtai.bridge.schedule;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import net.bigtai.bridge.BridgeConfiguration;
import net.bigtai.bridge.BridgeService;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * Scheduled retry for failed peg-outs (F7): a peg-out is only attempted when an
 * anchor confirms on L0, and a transient failure there is swallowed. This task
 * periodically re-attempts every confirmed anchor with an embedded burn;
 * {@link BridgeService#processPegOut} is idempotent (already-spent vaults are
 * skipped), so a retry can never double-release. Runs on L0 nodes that hold a
 * vault key (one operator key or the legacy full local threshold) or that are
 * configured to collect C4 operator partial signatures.
 */
@Component
@EnableAsync
public class PegOutRetryService {

    private static final Logger logger = LoggerFactory.getLogger(PegOutRetryService.class);

    @Autowired
    private BridgeService bridgeService;

    @Autowired
    private BridgeConfiguration bridgeConfiguration;

    @Autowired
    private StoreService storeService;

    @Autowired
    private ScheduleConfiguration scheduleConfiguration;

    @Autowired
    private ServerConfiguration serverConfiguration;

    @Scheduled(fixedDelayString = "${bridge.pegOutRetryMs:30000}")
    public void retryPendingPegOuts() {
        if (!bridgeConfiguration.isActive() || !scheduleConfiguration.isChainlength_active()
                || !serverConfiguration.checkService()) {
            return;
        }
        // A single-key/full-threshold node signs locally; a C4 operator node
        // holds one key; a coordinator may hold only the public vault config
        // and collect partials from configured operator endpoints.
        if (!bridgeService.canAttemptVaultRelease()) {
            return;
        }
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            for (AnchorRecord anchor : store.getAllAnchors()) {
                if (anchor == null || !anchor.isConfirmed()
                        || anchor.getBurnJson() == null || anchor.getBurnJson().isEmpty()) {
                    continue;
                }
                // H1 (2026-12-23 review): one malformed burn must not abort the
                // whole retry pass and starve every later peg-out. Isolate each
                // anchor and log its identity so the bad row is actionable.
                try {
                    bridgeService.processPegOut(anchor, store);
                } catch (Exception e) {
                    logger.warn("Peg-out retry failed for anchor {} on chain {} height {}: {}",
                            anchor.getBlockHash(), anchor.getChainId(), anchor.getL1Height(),
                            e.getMessage(), e);
                }
            }
        } catch (Exception e) {
            logger.warn("Peg-out retry failed", e);
        } finally {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception e) {
                    logger.warn("Failed to close store", e);
                }
            }
        }
    }
}
