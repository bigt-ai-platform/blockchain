package net.bigtai.bridge.schedule;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import net.bigtai.bridge.AnchorConfiguration;
import net.bigtai.bridge.AnchorService;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

@Component
@EnableAsync
public class AnchorPostService {

    private static final Logger logger = LoggerFactory.getLogger(AnchorPostService.class);

    @Autowired
    private AnchorService anchorService;

    @Autowired
    private AnchorConfiguration anchorConfiguration;

    @Autowired
    private StoreService storeService;

    @Autowired
    private ScheduleConfiguration scheduleConfiguration;

    @Autowired
    private ServerConfiguration serverConfiguration;

    @Autowired
    private CacheBlockService cacheBlockService;

    @Autowired
    private NetworkParameters networkParameters;

    @Async("bridgePollExecutor")
    @Scheduled(fixedDelayString = "${anchor.postIntervalMs:30000}")
    public void postAnchor() {
        if (!scheduleConfiguration.isChainlength_active()
                || !serverConfiguration.checkService()) {
            return;
        }
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            if (networkParameters != null && networkParameters.isBridgeLightClientEnabled()) {
                // C2 (latest review): capture every link that reached supermajority
                // before the vote log (10-epoch lookback) is pruned, on EVERY
                // light-client chain and independent of anchor posting. The
                // default anchor.active=false otherwise left links uncaptured.
                try {
                    net.bigtai.bridge.lightclient.BridgeProofService.captureLinkCertificates(
                            networkParameters.getChainId(), networkParameters, store);
                } catch (Exception e) {
                    logger.warn("Bridge link certificate capture failed", e);
                }
            }
            if (!anchorConfiguration.isActive()) {
                return;
            }
            TXReward latestReward = cacheBlockService.getMaxConfirmedReward(store);
            Sha256Hash latestRewardHash = latestReward.getBlockHash();
            long latestRewardHeight = latestReward.getChainLength();

            AnchorRecord latestAnchor = store.getLatestAnchorByChainId(networkParameters.getChainId());
            if (latestAnchor != null) {
                long rewardHeightDiff = latestRewardHeight - latestAnchor.getL1Height();
                if (rewardHeightDiff < anchorConfiguration.getPostInterval()) {
                    return;
                }
            }
            anchorService.postAnchor(store);
        } catch (Exception e) {
            logger.warn("Anchor posting failed", e);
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
