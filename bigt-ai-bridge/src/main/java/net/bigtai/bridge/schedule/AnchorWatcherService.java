package net.bigtai.bridge.schedule;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.bridge.AnchorConfiguration;
import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.StoreService;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;
import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;

/**
 * Scheduled service on the L1 node that watches L0 for confirmed anchors
 * targeting this chain. When a newer anchored L1 tip is found, the L1 node
 * reorgs to follow the L0-finalized branch (Phase 2 fork resolution).
 *
 * This implements the canonical-chain rule from LAYERING-PLAN.md §3.3:
 * "Once an anchor is L0-confirmed, the anchored branch is canonical — all
 * L1 nodes MUST switch to it."
 */
@Component
@EnableAsync
public class AnchorWatcherService {

    private static final Logger logger = LoggerFactory.getLogger(AnchorWatcherService.class);

    @Autowired
    private AnchorConfiguration anchorConfiguration;

    @Autowired
    private StoreService storeService;

    @Autowired
    private ServerConfiguration serverConfiguration;

    @Autowired
    private ScheduleConfiguration scheduleConfiguration;

    @Autowired
    private CacheBlockService cacheBlockService;

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private BlockSaveService blockSaveService;

    @Autowired
    private ObjectMapper jsonmapper;

    @Autowired
    private net.bigtai.bridge.AnchorService anchorService;

    @Autowired
    private net.bigtai.server.service.CasperService casperService;

    @Scheduled(fixedDelayString = "${anchor.watchIntervalMs:60000}")
    public void watchAnchors() {
        if (!anchorConfiguration.isActive() || !scheduleConfiguration.isChainlength_active()
                || !serverConfiguration.checkService()) {
            return;
        }
        java.util.List<String> l0Urls = anchorConfiguration.getEffectiveL0Urls();
        if (l0Urls.isEmpty()) {
            return;
        }
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            Sha256Hash latestConfirmedReward = cacheBlockService.getMaxConfirmedReward(store).getBlockHash();
            long localHeight = cacheBlockService.getMaxConfirmedReward(store).getChainLength();

            AnchorRecord latestConfirmedAnchor = store
                    .getLatestConfirmedAnchorByChainId(networkParameters.getChainId());
            // Only L0-confirmed/adopted rows set the remote fetch floor. A
            // locally observed/posted row (confirmed=false) must never hide the
            // L0-confirmed sibling at the same height.
            long fetchFromHeight = latestConfirmedAnchor != null ? latestConfirmedAnchor.getL1Height() : 0L;

            // Do NOT stop when the saved anchor height is at/above the local
            // tip: a node stalled at its last adopted anchor must still see a
            // newer L0 anchor. The canonical-hash check below decides whether
            // each fetched anchor is already covered.

            List<AnchorRecord> l0Anchors = fetchConfirmedAnchorsFromL0(l0Urls, fetchFromHeight);
            for (AnchorRecord l0Anchor : l0Anchors) {
                // Re-check even the fetch-floor height: a legacy confirmed row
                // may not have been adopted, and a sibling at that height can
                // still be the canonical L0 anchor.
                // Do not trust remote records blindly: revalidate the
                // signature, SPV proof and burn before persisting.
                if (!anchorService.revalidateAnchorRecord(l0Anchor)) {
                    logger.warn("Rejected L0 anchor for chain {} at height {}: failed revalidation",
                            l0Anchor.getChainId(), l0Anchor.getL1Height());
                    continue;
                }
                logger.info("Found L0-confirmed anchor for chain {} at height {} (local: {})",
                        l0Anchor.getChainId(), l0Anchor.getL1Height(), localHeight);

                if (!anchorIsCanonical(l0Anchor, store)) {
                    if (!reorgToAnchoredTip(l0Anchor, store)) {
                        // Observed but not adopted. Do NOT save/advance the anchor:
                        // the next pass must retry the same tip.
                        logger.warn("Anchor at height {} observed but not adopted yet; will retry",
                                l0Anchor.getL1Height());
                        continue;
                    }
                }
                store.upsertAnchor(l0Anchor);
            }
        } catch (Exception e) {
            logger.warn("Anchor watcher failed", e);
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

    /**
     * Fetch confirmed L0 anchors across pages. The L0 query applies its limit
     * before confirmation is known, so a page full of unconfirmed rows must not
     * hide a later confirmed anchor forever.
     */
    private List<AnchorRecord> fetchConfirmedAnchorsFromL0(java.util.List<String> l0Urls, long sinceHeight)
            throws Exception {
        final int maxPages = 20;
        List<AnchorRecord> confirmed = new java.util.ArrayList<>();
        long from = sinceHeight;
        for (int page = 0; page < maxPages; page++) {
            List<AnchorRecord> rows = fetchAnchorsFromL0(l0Urls, from);
            if (rows.isEmpty()) {
                break;
            }
            long maxHeight = from;
            for (AnchorRecord row : rows) {
                if (row.getL1Height() > maxHeight) {
                    maxHeight = row.getL1Height();
                }
                if (row.isConfirmed()) {
                    confirmed.add(row);
                }
            }
            if (rows.size() < 100) {
                break;
            }
            from = maxHeight + 1;
        }
        return confirmed;
    }

    private List<AnchorRecord> fetchAnchorsFromL0(java.util.List<String> l0Urls, long sinceHeight) throws Exception {
        java.util.HashMap<String, Object> params = new java.util.HashMap<>();
        params.put("chainId", networkParameters.getChainId());
        params.put("sinceHeight", sinceHeight);
        params.put("limit", 100);
        byte[] resp = OkHttp3Util.post(
                net.bigtai.bridge.AnchorConfiguration.paths(l0Urls, ReqCmd.getAnchors.name()),
                jsonmapper.writeValueAsString(params).getBytes());
        return jsonmapper.readValue(resp, new TypeReference<List<AnchorRecord>>() {});
    }

    boolean reorgToAnchoredTip(AnchorRecord anchor, BlockStoreInterface store) throws Exception {
        // H6 (2026-12-07 review): the anchor reorg mutates the confirmed reward
        // chain. Run it under the persisted chain lock (no competing connect
        // pass) and adopt through the owned-batch helper so an aborted unwind
        // leaves the old head and its txreward rows intact.
        boolean[] result = new boolean[] { false };
        BlockStoreService.runWithChainLock(store, BlockStoreService.CHAIN_LOCK_ID,
                BlockStoreService.CHAIN_LOCK_LEASE_MS,
                BlockStoreService.chainLockHeartbeat(storeService),
                () -> result[0] = reorgToAnchoredTipLocked(anchor, store));
        return result[0];
    }

    boolean reorgToAnchoredTipLocked(AnchorRecord anchor, BlockStoreInterface store) throws Exception {
        logger.info("Reorging L1 to follow L0-anchored tip at height {}", anchor.getL1Height());

        ServiceBaseConnect connect = new ServiceBaseConnect(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper);
        ServiceVerifyReward verifyReward = new ServiceVerifyReward(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper);

        Block anchoredHead = store.get(anchor.getL1RewardHeadHash());
        if (anchoredHead == null) {
            logger.warn("Anchored head block {} not found locally, need to sync from peers",
                    anchor.getL1RewardHeadHash());
            return false;
        }
        if (anchorIsCanonical(anchor, store)) {
            return true;
        }

        // FINALITY: the L0-anchored branch may only replace the L1 head if it
        // descends from the last FINALIZED checkpoint — the same guard
        // connectRewardBlock enforces. An L0-confirmed anchor (signed by the
        // single configured key) must never be able to rewrite finalized L1
        // history. A node that has not yet confirmed the finalized anchor skips
        // the guard (nothing to anchor).
        if (casperService != null) {
            net.bigtai.server.service.CasperService.Checkpoint finalized = casperService.getLastFinalizedCheckpoint();
            if (finalized != null && store.get(finalized.getBlockHash()) != null
                    && !casperService.descendsFrom(anchoredHead.getHash(), finalized.getBlockHash(), store)) {
                logger.warn("Reorg refused: anchored tip {} does not descend from finalized checkpoint epoch {}",
                        anchor.getL1RewardHeadHash(), finalized.getEpoch());
                return false;
            }
        }

        // Both chain kinds adopt through the SAME ordered-batch helper: a
        // reconnect failure then rolls the unwind back instead of leaving a
        // half-applied reorg (H6). ORDER gets a transaction; L0 keeps its
        // historical transaction boundary.
        try {
            ServiceVerifyReward.ReorgOutcome outcome = adoptAnchoredBranch(store, verifyReward, anchoredHead);
            if (outcome == null || !outcome.adopted()) {
                logger.warn("Anchored tip {} was observed but not adopted (deferred); will retry",
                        anchor.getL1RewardHeadHash());
                return false;
            }
        } catch (net.bigtai.store.BlockStoreService.ReorgAbortedException e) {
            // The owned batch already aborted. Do not save/advance the anchor.
            logger.warn("Anchored reorg failed after unwind; will retry: {}", e.getMessage());
            return false;
        }
        if (!anchorIsCanonical(anchor, store)) {
            logger.warn("Adoption did not make anchored tip {} canonical at height {}; will retry",
                    anchor.getL1RewardHeadHash(), anchor.getL1Height());
            return false;
        }
        logger.info("Reorg complete: L1 now following anchored tip at height {}", anchor.getL1Height());
        return true;
    }

    /**
     * Seam for the ordered-batch adoption. Both chain kinds use the same
     * transaction contract (H4/H6, 2026-12-07 review); the test overrides this
     * to prove an L0 anchor reorg takes the adoption path and the chain lock.
     */
    protected ServiceVerifyReward.ReorgOutcome adoptAnchoredBranch(BlockStoreInterface store,
            ServiceVerifyReward verifyReward, Block anchoredHead) throws Exception {
        return BlockStoreService.adoptBranchInOwnedBatch(store, networkParameters, verifyReward,
                anchoredHead, null);
    }

    /**
     * The anchor is only covered when the CONFIRMED reward hash at its reward
     * chainlength equals the anchored L1 head. A DAG-height comparison or a
     * same-height sibling is not proof of branch adoption.
     */
    private boolean anchorIsCanonical(AnchorRecord anchor, BlockStoreInterface store) throws Exception {
        net.bigtai.core.TXReward canonical = store.getRewardConfirmedAtHeight(anchor.getL1Height());
        return canonical != null && anchor.getL1RewardHeadHash().equals(canonical.getBlockHash());
    }
}
