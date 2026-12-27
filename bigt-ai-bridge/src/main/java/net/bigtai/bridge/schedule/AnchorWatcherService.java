package net.bigtai.bridge.schedule;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.bridge.AnchorConfiguration;
import net.bigtai.bridge.BridgeConfiguration;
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

    @Autowired(required = false)
    protected net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry handlerRegistry;

    private static final Logger logger = LoggerFactory.getLogger(AnchorWatcherService.class);

    /**
     * C1 (latest review): in light-client mode the endpoint's "confirmed" flag
     * is only an availability hint, never proof, so ALL rows (confirmed and
     * unconfirmed) share ONE bounded, rotated verification budget per pass.
     * A hostile endpoint flooding fabricated confirmed rows can no longer
     * consume the pass deadline before an honest unconfirmed row is checked.
     */
    static final int MAX_LIGHT_CLIENT_ANCHOR_CHECKS = 16;

    /**
     * C1 (latest review): per-candidate scheduling state for the bounded
     * light-client verification budget. The endpoint controls l1Height and can
     * reorder or replace rows every pass, so the rotation must not depend on
     * endpoint ordering or on a hash lookup that the endpoint can move to the
     * front. Each candidate identity (a hash of all row fields) remembers when
     * it first appeared and when it was last attempted:
     *
     * <ul>
     *   <li>Rows seen in an earlier pass are established; brand-new identities
     *       only consume budget after established rows, so a changing-hash
     *       flood cannot displace a persistent honest row.</li>
     *   <li>Established rows rotate by last-attempted pass then first-seen
     *       pass; a stable set reaches every member in bounded passes and a
     *       row promoted to the front of the response gets no special turn.</li>
     * </ul>
     */
    private static final int MAX_LIGHT_CLIENT_ROW_STATES = 131_072;
    private final java.util.Map<String, LightClientRowState> lightClientRowStates =
            new java.util.LinkedHashMap<String, LightClientRowState>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, LightClientRowState> eldest) {
                    return size() > MAX_LIGHT_CLIENT_ROW_STATES;
                }
            };
    private volatile long lightClientOrderPass;

    private static final class LightClientRowState {
        long firstSeenPass;
        long lastCheckedPass;
    }

    private static final class ScoredLightClientRow {
        final AnchorRecord row;
        final String key;
        final boolean established;
        final long firstSeenPass;
        final long lastCheckedPass;

        ScoredLightClientRow(AnchorRecord row, String key, boolean established,
                long firstSeenPass, long lastCheckedPass) {
            this.row = row;
            this.key = key;
            this.established = established;
            this.firstSeenPass = firstSeenPass;
            this.lastCheckedPass = lastCheckedPass;
        }
    }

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

    @Autowired(required = false)
    private BridgeConfiguration bridgeConfiguration;

    @Async("bridgePollExecutor")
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
        // H2 (2026-12-23 review): L1 cannot independently verify the L0
        // endpoint's "confirmed" flag. Minting already requires an explicit
        // trust opt-in; anchor adoption/unwind must too, or a compromised L0
        // endpoint can move the L1 head and rewrite local anchor rows. Fail
        // closed when the trust setting is absent.
        boolean lightClientMode = networkParameters != null
                && networkParameters.isBridgeLightClientEnabled();
        if (!lightClientMode
                && (bridgeConfiguration == null || !bridgeConfiguration.isTrustedL0Source())) {
            logger.warn("Refusing to watch L0 anchors: bridge.trustedL0Source=true is required "
                    + "because L1 cannot verify L0 confirmation independently");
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

            List<AnchorRecord> l0Anchors = fetchAnchorsFromL0Pages(l0Urls, fetchFromHeight);
            // Latest review: rows for another chain must not enter the shared
            // verification budget or influence the ordering.
            l0Anchors = filterAnchorsForThisChain(l0Anchors);
            boolean downgradedLocalAnchor = false;
            java.util.Set<String> fetchedHashes = new java.util.HashSet<>();
            for (AnchorRecord row : l0Anchors) {
                if (row != null && row.getBlockHash() != null) {
                    fetchedHashes.add(row.getBlockHash().toString());
                }
            }
            // C1 (latest review): the endpoint's "confirmed" flag is a relay
            // hint, never proof. In light-client mode every candidate shares one
            // bounded, rotated verification budget so a flood of fabricated
            // confirmed rows cannot starve an honest unconfirmed row.
            LightClientVerificationOrder verifyPlan = lightClientMode
                    ? lightClientVerificationOrder(l0Anchors)
                    : null;
            java.util.List<AnchorRecord> verifyOrder = lightClientMode
                    ? verifyPlan.rows : l0Anchors;
            long verifyDeadlineNanos = System.nanoTime()
                    + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(5_000L);
            int lightClientChecks = 0;
            for (AnchorRecord l0Anchor : verifyOrder) {
                if (l0Anchor == null) {
                    continue;
                }
                if (!l0Anchor.isConfirmed() && !lightClientMode) {
                    // C-3: L0 confirmation is optimistic and reversible. When
                    // L0 unconfirms an anchor, propagate it to the local row
                    // instead of leaving L1 permanently marked confirmed.
                    // In light-client mode an unconfirmed claim carries no
                    // proof of absence, so never let an untrusted endpoint
                    // rewrite locally adopted confirmation state.
                    if (l0Anchor.getBlockHash() != null) {
                        AnchorRecord local = store.getAnchorByBlockHash(l0Anchor.getBlockHash());
                        if (local != null && local.isConfirmed()) {
                            store.updateAnchorConfirmedByBlockHash(l0Anchor.getBlockHash(), false);
                            downgradedLocalAnchor = true;
                            logger.warn("Local anchor {} for chain {} at height {} was unconfirmed on L0; "
                                    + "downgraded local confirmation",
                                    l0Anchor.getBlockHash(), l0Anchor.getChainId(), l0Anchor.getL1Height());
                        }
                    }
                    continue;
                }
                if (lightClientMode) {
                    if (lightClientChecks >= MAX_LIGHT_CLIENT_ANCHOR_CHECKS) {
                        logger.debug("Deferring remaining L0 anchor rows to the next watch pass "
                                + "(light-client verification budget reached)");
                        break;
                    }
                    lightClientChecks++;
                    markLightClientRowChecked(l0Anchor, verifyPlan.pass);
                }
                // Re-check even the fetch-floor height: a legacy confirmed row
                // may not have been adopted, and a sibling at that height can
                // still be the canonical L0 anchor.
                // Do not trust remote records blindly: revalidate the
                // signature, SPV proof and burn before persisting.
                if (lightClientMode) {
                    net.bigtai.bridge.L0AnchorVerdict verdict;
                    try {
                        verdict = anchorService.verifyL0AnchorRecord(l0Anchor, l0Urls, store,
                                verifyDeadlineNanos);
                    } catch (RuntimeException budget) {
                        logger.warn("L0 anchor verification budget exhausted; deferring remaining "
                                + "rows to the next watch pass: {}", budget.getMessage());
                        break;
                    }
                    if (verdict == net.bigtai.bridge.L0AnchorVerdict.UNKNOWN) {
                        logger.warn("Deferring L0 anchor for chain {} at height {}: "
                                + "L0 finality/inclusion proof unavailable",
                                l0Anchor.getChainId(), l0Anchor.getL1Height());
                        continue;
                    }
                    if (verdict != net.bigtai.bridge.L0AnchorVerdict.VERIFIED) {
                        logger.warn("Rejected L0 anchor for chain {} at height {}: "
                                + "L0 finality/inclusion proof failed",
                                l0Anchor.getChainId(), l0Anchor.getL1Height());
                        continue;
                    }
                    // The verified L0 inclusion proof IS the finality evidence.
                    // Persist the locally adopted row as confirmed regardless of
                    // the endpoint's hint, so the fetch floor advances and the
                    // row participates in local confirmation state.
                    l0Anchor.setConfirmed(true);
                } else if (!anchorService.revalidateAnchorRecord(l0Anchor)) {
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
            // C-3 (F4): a locally confirmed anchor BELOW the fetch floor is not
            // returned by the paged scan. If L0 later unconfirms it, it would
            // stay confirmed forever locally and could keep the floor high.
            // Re-check those rows by block hash independently of the floor.
            for (AnchorRecord local : store.getAllAnchors()) {
                if (local == null || !local.isConfirmed() || local.getBlockHash() == null
                        || !networkParameters.getChainId().equals(local.getChainId())) {
                    continue;
                }
                if (lightClientMode) {
                    continue;
                }
                if (local.getL1Height() >= fetchFromHeight
                        || fetchedHashes.contains(local.getBlockHash().toString())) {
                    continue;
                }
                List<AnchorRecord> remoteRows = fetchAnchorsByBlockHash(l0Urls,
                        local.getBlockHash());
                boolean anyReported = !remoteRows.isEmpty();
                boolean anyConfirmed = remoteRows.stream()
                        .anyMatch(row -> row != null && local.getBlockHash().equals(row.getBlockHash())
                                && row.isConfirmed());
                if (anyReported && !anyConfirmed) {
                    store.updateAnchorConfirmedByBlockHash(local.getBlockHash(), false);
                    downgradedLocalAnchor = true;
                    logger.warn("Local anchor {} for chain {} at height {} was unconfirmed on L0 "
                            + "(below fetch floor {}); downgraded local confirmation",
                            local.getBlockHash(), local.getChainId(), local.getL1Height(), fetchFromHeight);
                }
            }
            if (downgradedLocalAnchor) {
                // Re-run the anchored fork-choice adoption for the highest
                // still-confirmed local anchor. If the unconfirmed anchor was
                // the one that moved L1 onto its branch, this switches back to
                // the previous confirmed anchor; if no earlier anchor exists the
                // local row is still cleared so it is not permanently trusted.
                AnchorRecord previous = store.getLatestConfirmedAnchorByChainId(networkParameters.getChainId());
                if (previous != null && !anchorIsCanonical(previous, store)) {
                    if (!reorgToAnchoredTip(previous, store)) {
                        logger.warn("Could not re-adopt previous confirmed anchor at height {} yet; will retry",
                                previous.getL1Height());
                    }
                }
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
     * Fetch ALL L0 anchors (confirmed and unconfirmed) across pages using a
     * deterministic {@code (l1Height, blockHash)} cursor. The L0 query applies
     * its limit before confirmation is known, so a page boundary inside one
     * height must not skip the remaining same-height rows (C-5), and an
     * unconfirmed row must remain visible to unwind a previously adopted
     * anchor (C-3).
     */
    List<AnchorRecord> fetchAnchorsFromL0Pages(java.util.List<String> l0Urls, long sinceHeight)
            throws Exception {
        // R2: every endpoint is queried and paged independently; results are
        // merged by anchor block hash with conflicting copies retained.
        return net.bigtai.bridge.L0AnchorFetcher.fetchAllPages(l0Urls,
                networkParameters.getChainId(), sinceHeight, jsonmapper);
    }

    /** One rotated light-client verification order plus its pass number. */
    private static final class LightClientVerificationOrder {
        final List<AnchorRecord> rows;
        final long pass;

        LightClientVerificationOrder(List<AnchorRecord> rows, long pass) {
            this.rows = rows;
            this.pass = pass;
        }
    }

    /**
     * C1 (latest review): one deterministic order over ALL rows regardless of
     * the endpoint's confirmed flag, l1Height or position in the response.
     *
     * <p>Rows that were already present in an earlier pass are established and
     * share the budget before brand-new identities. Inside each group the
     * least-recently-attempted row goes first (never attempted first), then
     * the oldest first-seen identity, then the stable identity key. A hostile
     * endpoint therefore cannot starve an honest row by promoting the last
     * checked hash to the front: the resume position comes from our own
     * attempt state, not from sorting the endpoint's reply.</p>
     */
    private LightClientVerificationOrder lightClientVerificationOrder(
            List<AnchorRecord> rows) {
        long pass = ++lightClientOrderPass;
        List<ScoredLightClientRow> scored = new java.util.ArrayList<>();
        synchronized (lightClientRowStates) {
            if (rows != null) {
                for (AnchorRecord row : rows) {
                    if (row == null) {
                        continue;
                    }
                    String key = lightClientRowKey(row);
                    LightClientRowState state = lightClientRowStates.get(key);
                    boolean established = state != null;
                    if (state == null) {
                        state = new LightClientRowState();
                        state.firstSeenPass = pass;
                        lightClientRowStates.put(key, state);
                    }
                    scored.add(new ScoredLightClientRow(row, key, established,
                            state.firstSeenPass, state.lastCheckedPass));
                }
            }
        }
        if (scored.isEmpty()) {
            return new LightClientVerificationOrder(List.of(), pass);
        }
        scored.sort(java.util.Comparator
                .comparingInt((ScoredLightClientRow row) -> row.established ? 0 : 1)
                .thenComparingLong(row -> row.lastCheckedPass)
                .thenComparingLong(row -> row.firstSeenPass)
                .thenComparing(row -> row.key));
        List<AnchorRecord> ordered = new java.util.ArrayList<>(scored.size());
        for (ScoredLightClientRow row : scored) {
            ordered.add(row.row);
        }
        return new LightClientVerificationOrder(ordered, pass);
    }

    /** Records that one light-client candidate consumed verification budget. */
    private void markLightClientRowChecked(AnchorRecord row, long pass) {
        if (row == null) {
            return;
        }
        String key = lightClientRowKey(row);
        synchronized (lightClientRowStates) {
            LightClientRowState state = lightClientRowStates.get(key);
            if (state == null) {
                state = new LightClientRowState();
                state.firstSeenPass = pass;
                lightClientRowStates.put(key, state);
            }
            state.lastCheckedPass = pass;
        }
    }

    /**
     * Stable per-candidate identity. All row fields are included so conflicting
     * copies of one block hash rotate separately, and a row whose endpoint
     * fields change is a new identity (behind established rows) instead of an
     * old one that could be promoted past the budget.
     */
    private static String lightClientRowKey(AnchorRecord row) {
        String raw = String.valueOf(row.getChainId())
                + "|" + row.getBlockHash()
                + "|" + row.getL1Height()
                + "|" + row.getL1RewardHeadHash()
                + "|" + row.getConfirmedRoot()
                + "|" + row.getSignatureHex()
                + "|" + row.getSignatureHexList()
                + "|" + row.getSpvProofHex()
                + "|" + row.getBurnJson()
                + "|" + row.isConfirmed()
                + "|" + row.getEventId();
        return Sha256Hash.of(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    /** Drops rows that do not target this chain before budgeting/ordering. */
    private List<AnchorRecord> filterAnchorsForThisChain(List<AnchorRecord> rows) {
        String chainId = networkParameters == null ? null : networkParameters.getChainId();
        if (chainId == null || rows == null) {
            return rows == null ? List.of() : rows;
        }
        List<AnchorRecord> filtered = new java.util.ArrayList<>(rows.size());
        for (AnchorRecord row : rows) {
            if (row != null && chainId.equals(row.getChainId())) {
                filtered.add(row);
            }
        }
        return filtered;
    }

    /**
     * Compatibility helper: confirmed rows from the paged cursor scan. Kept
     * for callers/tests that only need confirmed anchors.
     */
    private List<AnchorRecord> fetchConfirmedAnchorsFromL0(java.util.List<String> l0Urls, long sinceHeight)
            throws Exception {
        List<AnchorRecord> confirmed = new java.util.ArrayList<>();
        for (AnchorRecord row : fetchAnchorsFromL0Pages(l0Urls, sinceHeight)) {
            if (row.isConfirmed()) {
                confirmed.add(row);
            }
        }
        return confirmed;
    }

    /**
     * Targeted L0 lookup for one anchor block, used for rows below the fetch
     * floor. R2: every endpoint is queried and conflicting copies are kept.
     */
    private List<AnchorRecord> fetchAnchorsByBlockHash(java.util.List<String> l0Urls,
            Sha256Hash blockHash)
            throws Exception {
        List<AnchorRecord> all = new java.util.ArrayList<>();
        for (String base : l0Urls) {
            if (base == null || base.isBlank()) {
                continue;
            }
            try {
                java.util.HashMap<String, Object> params = new java.util.HashMap<>();
                params.put("chainId", networkParameters.getChainId());
                params.put("blockHash", blockHash.toString());
                params.put("limit", 1);
                String normalized = base.trim().replaceAll("/+$", "");
                String url = net.bigtai.bridge.AnchorConfiguration
                        .paths(List.of(normalized), ReqCmd.getAnchors.name())[0];
                byte[] resp = OkHttp3Util.post(url,
                        jsonmapper.writeValueAsString(params).getBytes(),
                        net.bigtai.bridge.BridgeHttp.BOUNDED_ATTEMPT_TIMEOUT_MS);
                List<AnchorRecord> rows = jsonmapper.readValue(resp,
                        new TypeReference<List<AnchorRecord>>() {});
                if (rows != null) {
                    for (AnchorRecord row : rows) {
                        if (row != null && blockHash.equals(row.getBlockHash())) {
                            all.add(row);
                        }
                    }
                }
            } catch (Exception e) {
                logger.debug("Targeted L0 anchor lookup failed from {}: {}", base, e.getMessage());
            }
        }
        return net.bigtai.bridge.L0AnchorFetcher.mergeRows(all);
    }

    /**
     * Verifies that an L0 anchor record was included in a finalized L0
     * checkpoint, using only the L1's trusted L0 light-client state and a
     * self-contained proof fetched from the (untrusted) L0 endpoint. Also
     * checks that the record's anchored data matches the LayerAnchor payload
     * actually present in the proven L0 block.
     */
    private net.bigtai.bridge.L0AnchorVerdict verifyL0AnchorRecord(AnchorRecord record,
            java.util.List<String> l0Urls, BlockStoreInterface store) {
        return anchorService.verifyL0AnchorRecord(record, l0Urls, store);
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
                cacheBlockService, jsonmapper, handlerRegistry);
        ServiceVerifyReward verifyReward = new ServiceVerifyReward(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper, null, handlerRegistry);

        Block anchoredHead = store.get(anchor.getL1RewardHeadHash());
        if (anchoredHead == null) {
            logger.warn("Anchored head block {} not found locally, need to sync from peers",
                    anchor.getL1RewardHeadHash());
            return false;
        }
        if (anchorIsCanonical(anchor, store)) {
            return true;
        }

        // FINALITY (M2, 2026-12-23 review): the L0-anchored branch may only
        // replace the L1 head if it descends from the CHAIN-DERIVED finalized
        // anchor on this tip's ancestry — the same rule ServiceVerifyReward
        // enforces. The in-memory checkpoint table is node-local and can name a
        // dead branch; defer when the ancestry cannot be read.
        if (!passesFinalityGuard(anchoredHead, store)) {
            return false;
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
     * Chain-derived finalized checkpoint for {@code tip}. Overridable so tests
     * can pin the empty / stale / current cases without a live vote history.
     */
    protected net.bigtai.server.service.CasperService.ChainFinalityAnchor finalizedAnchorFor(
            Block tip, BlockStoreInterface store) {
        long slotsPerEpoch = networkParameters != null ? networkParameters.getSlotsPerEpoch() : 0L;
        return net.bigtai.server.service.CasperService.finalizedAnchorOnAncestry(tip, store, slotsPerEpoch);
    }

    /** Chain-derived ancestry test, separated for tests. */
    protected boolean descendsFromFinalized(Sha256Hash anchoredTip, Sha256Hash finalizedBlock,
            BlockStoreInterface store) {
        return net.bigtai.server.service.CasperService.descendsFrom(anchoredTip, finalizedBlock, store);
    }

    /**
     * M2: adopt the anchored branch only when it descends from the finalized
     * checkpoint derived from the current local confirmed tip's ancestry. No
     * in-memory checkpoint is consulted. A failed/unreadable finality read is a
     * deferral, never an implicit "allowed".
     */
    boolean passesFinalityGuard(Block anchoredHead, BlockStoreInterface store) {
        Block localHead = null;
        try {
            net.bigtai.core.TXReward tip = store.getMaxConfirmedReward();
            if (tip != null && tip.getBlockHash() != null) {
                localHead = store.get(tip.getBlockHash());
            }
        } catch (Exception e) {
            logger.warn("Reorg deferred: local confirmed head is unreadable: {}", e.getMessage());
            return false;
        }
        if (localHead == null) {
            return true; // no local confirmed history to protect
        }
        net.bigtai.server.service.CasperService.ChainFinalityAnchor finalized;
        try {
            finalized = finalizedAnchorFor(localHead, store);
        } catch (Exception e) {
            logger.warn("Reorg deferred: finalized anchor is unreadable for local head {}: {}",
                    localHead.getHash(), e.getMessage());
            return false;
        }
        if (finalized == null || finalized.blockHash() == null) {
            return true;
        }
        try {
            if (!descendsFromFinalized(anchoredHead.getHash(), finalized.blockHash(), store)) {
                logger.warn("Reorg refused: anchored tip {} does not descend from finalized checkpoint epoch {}",
                        anchoredHead.getHash(), finalized.epoch());
                return false;
            }
        } catch (Exception e) {
            logger.warn("Reorg deferred: finalized checkpoint descent is unreadable: {}", e.getMessage());
            return false;
        }
        return true;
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
