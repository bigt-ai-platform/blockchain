package net.bigtai.bridge;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.core.Address;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;

@Service
public class AnchorService {

    private static final Logger logger = LoggerFactory.getLogger(AnchorService.class);
    /** N3: bound the number of distinct L0-state anchor plans built per post. */
    private static final int MAX_L0_ANCHOR_PLANS = 8;
    /** Review fix: cap decoded states accepted from one untrusted endpoint. */
    private static final int MAX_L0_STATES_PER_ENDPOINT = 8;
    /** Review fix: bound untrusted L0 burn-claim verification work per pass. */
    private static final int MAX_L0_BURN_ROWS_VERIFIED = 8;
    private static final long L0_BURN_VERIFY_BUDGET_MS =
            Long.getLong("bridge.l0BurnVerifyBudgetMs", 5_000L);
    private static final long L0_RECORD_VERIFY_BUDGET_MS =
            Long.getLong("bridge.l0RecordVerifyBudgetMs", 5_000L);
    /** Per-endpoint proof request budget so a slow first endpoint cannot starve the honest one. */
    private static final long L0_PROOF_ENDPOINT_TIMEOUT_MS =
            Long.getLong("bridge.l0ProofEndpointTimeoutMs", BridgeHttp.BOUNDED_ATTEMPT_TIMEOUT_MS);
    /**
     * After this many UNKNOWN decisions a burn is no longer held back forever:
     * it is offered alone in a later anchor so a repeated-burn veto can only
     * cost that isolated anchor, never the other burns carried by this chain.
     */
    private static final int MAX_UNKNOWN_BURN_HOLD_BACKS =
            Integer.getInteger("bridge.maxUnknownBurnRetries", 3);
    /** Bounded per-endpoint anchor post so a hanging L0 endpoint cannot stall the poll. */
    private static final long L0_POST_TIMEOUT_MS =
            Long.getLong("bridge.l0PostTimeoutMs", BridgeHttp.BOUNDED_ATTEMPT_TIMEOUT_MS);

    /** Verified/disproved L0 anchor claims keyed by the L0 anchor block hash. */
    private final java.util.Map<Sha256Hash, CachedL0Verdict> l0RecordVerdicts =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Retry count for burns whose settled status is UNKNOWN. */
    private final java.util.Map<String, Integer> unknownBurnAttempts =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Item 6 (2026-12-26 review): a durable, reorg-safe index of confirmed
     * burns with a cursor over the chainlength range already scanned. Each
     * post scans only confirmed blocks above the verified cursor instead of
     * every block since genesis, while the index keeps earlier uncommitted
     * burns eligible until an anchor commits them.
     */
    private static final String BURN_INDEX_SERVICE = "anchor_burn_index";
    private static final String BURN_INDEX_CURSOR_PREFIX = "cursor:";
    private static final String BURN_INDEX_ENTRY_PREFIX = "burn:";
    private final Object burnIndexLock = new Object();
    private final java.util.Map<String, BurnIndexState> burnIndexStates =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Finding 5 (2026-12-26 review): committed burns used to be rebuilt from
     * {@code getAllAnchors()} on every post. This durable index scans anchor
     * rows once and then incrementally from its cursor, tracking only anchors
     * that actually carry burns. Confirmed anchors exclude their burns;
     * unconfirmed anchors are tracked (not excluded) and re-checked for a
     * confirmation/downgrade without rescanning history.
     */
    private static final String COMMITTED_BURN_SERVICE = "anchor_burn_committed";
    private static final String COMMITTED_BURN_CURSOR_PREFIX = "cursor:";
    private static final String COMMITTED_BURN_ENTRY_PREFIX = "anchor:";
    private static final int COMMITTED_BURN_PAGE_SIZE = 256;
    private final Object committedBurnLock = new Object();
    private final java.util.Map<String, CommittedBurnState> committedBurnStates =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Finding 1 (2026-12-26 review): a self-anchor is saved on L1 before it is
     * posted to L0. Remember the saved block hash until at least one L0
     * endpoint accepts it, so a retry reposts the already accepted anchor
     * instead of building a duplicate that L1 branch replay rejects.
     */
    private static final String PENDING_ANCHOR_SERVICE = "anchor_post_pending";

    private static final class CommittedBurnState {
        boolean loaded;
        boolean dirty;
        long scannedHeight = -1L;
        String scannedBlockHash = "";
        String scannedFirstAnchorHash = "";
        final java.util.Map<String, java.util.Set<String>> confirmedAnchors =
                new java.util.LinkedHashMap<>();
        final java.util.Map<String, java.util.Set<String>> pendingAnchors =
                new java.util.LinkedHashMap<>();
        final java.util.Set<String> dirtyAnchors = new java.util.LinkedHashSet<>();
        final java.util.Set<String> removedAnchors = new java.util.LinkedHashSet<>();
    }

    private static final class IndexedBurn {
        final Sha256Hash sourceBlockHash;
        final Sha256Hash txHash;
        final long sourceChainlength;
        final LayerAnchor.AnchorBurn burn;
        final int txIndex;

        IndexedBurn(Sha256Hash sourceBlockHash, Sha256Hash txHash, long sourceChainlength,
                LayerAnchor.AnchorBurn burn, int txIndex) {
            this.sourceBlockHash = sourceBlockHash;
            this.txHash = txHash;
            this.sourceChainlength = sourceChainlength;
            this.burn = burn;
            this.txIndex = txIndex;
        }
    }

    private static final class BurnIndexState {
        long scannedHeight = -1L;
        Sha256Hash scannedBlockHash;
        boolean loaded;
        final java.util.Map<String, IndexedBurn> burns = new java.util.LinkedHashMap<>();
    }

    private record CachedL0Verdict(String rowKey, L0AnchorVerdict verdict) {
    }

    /** Raised when the bounded L0 verification budget is exhausted. */
    static final class L0VerifyBudgetExceededException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        L0VerifyBudgetExceededException(String message) {
            super(message);
        }
    }

    @Autowired
    private AnchorConfiguration anchorConfiguration;

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private BlockSaveService blockSaveService;

    @Autowired
    private CacheBlockService cacheBlockService;

    @Autowired
    private CacheBlockPrototypeService cacheBlockPrototypeService;

    /**
     * Builds and locally saves an anchor for this chain's latest confirmed
     * reward, then posts it to L0 for finalisation. The anchor is signed with
     * the configured {@code anchor.priKeyHex} key (never a fresh random key),
     * and the signature covers the full canonical digest (chain id, event id,
     * height, head hash, Merkle root and SPV proof).
     */
    public void postAnchor(BlockStoreInterface store) throws Exception {
        if (!anchorConfiguration.isActive()) {
            logger.debug("Anchor service is not active");
            return;
        }
        boolean lightClientMode = networkParameters != null
                && networkParameters.isBridgeLightClientEnabled();
        if (lightClientMode) {
            // C2 (latest review): light-client anchors are posted straight to
            // L0 and rebuilt from fresh L0 state on every pass. Retire a
            // pending self-anchor marker left by an older build; reposting a
            // previously saved L1 self-anchor would let a hostile or stale
            // anchor keep occupying the burn conflict key.
            retirePendingAnchor(store);
        }
        // Finding 1: a previous attempt may have saved this self-anchor on L1
        // and failed to reach L0. Repost it before planning a new anchor. In
        // light-client mode no L1 self-anchor is saved, so this legacy path is
        // skipped and the anchor is rebuilt from fresh L0 state instead.
        else if (repostPendingAnchor(store)) {
            return;
        }
        String priKeyHex = anchorConfiguration.getPriKeyHex();
        java.util.List<PQKey> signerKeys = new ArrayList<>();
        java.util.List<String> priKeyHexList = anchorConfiguration.getPriKeyHexList();
        if (priKeyHexList != null && !priKeyHexList.isEmpty()) {
            for (String hex : priKeyHexList) {
                if (hex != null && !hex.isEmpty()) {
                    signerKeys.add(PQKey.fromPrivateKeyHex(hex));
                }
            }
        } else if (priKeyHex != null && !priKeyHex.isEmpty()) {
            signerKeys.add(PQKey.fromPrivateKeyHex(priKeyHex));
        }
        if (!lightClientMode && signerKeys.isEmpty()) {
            logger.warn("anchor.priKeyHex (or anchor.priKeyHexList) not configured; cannot sign anchors");
            return;
        }

        // Single-key mode: the primary key must match the configured public key.
        if (signerKeys.size() == 1) {
            String pubKeyHex = anchorConfiguration.getPubKeyHex();
            if (pubKeyHex != null && !pubKeyHex.isEmpty()
                    && !Utils.HEX.encode(signerKeys.get(0).getPublicKeyBytes()).equals(pubKeyHex)) {
                logger.warn("anchor.priKeyHex does not match anchor.pubKeyHex; refusing to sign");
                return;
            }
        }

        TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
        if (maxConfirmedReward == null) {
            logger.warn("No max confirmed reward available, skipping anchor post");
            return;
        }

        if (lightClientMode) {
            Block tip = store.get(maxConfirmedReward.getBlockHash());
            net.bigtai.server.service.CasperService.ChainFinalityAnchor fin =
                    net.bigtai.server.service.CasperService.finalizedAnchorOnAncestry(
                            tip, store, networkParameters.getSlotsPerEpoch());
            if (fin == null || fin.epoch() <= 0) {
                logger.debug("No finalized L0-compatible checkpoint yet, skipping anchor post");
                return;
            }
            java.util.List<String> l0UrlsForState = anchorConfiguration.getEffectiveL0Urls();
            java.util.List<java.util.List<
                    net.bigtai.bridge.lightclient.BridgeLightClientState>> l0StateBatches =
                    fetchL0LightClientStateBatches(l0UrlsForState, networkParameters.getChainId());
            boolean anyL0State = false;
            for (java.util.List<
                    net.bigtai.bridge.lightclient.BridgeLightClientState> batch : l0StateBatches) {
                if (batch != null && !batch.isEmpty()) {
                    anyL0State = true;
                    break;
                }
            }
            if (!anyL0State) {
                logger.debug("L0 trusted light-client state unavailable, skipping anchor post");
                return;
            }
            Sha256Hash finCheckpoint = net.bigtai.bridge.lightclient.BridgeProofService
                    .checkpointHashAtEpoch(store, networkParameters, fin.epoch());
            // C2: persist every link that reached supermajority before the
            // vote log is pruned, so a long gap cannot lose its certificates.
            net.bigtai.bridge.lightclient.BridgeProofService.captureLinkCertificates(
                    networkParameters.getChainId(), networkParameters, store);
            // C2/C3 (latest review): choose the furthest finalized checkpoint
            // reachable from the trusted state within the proof budget. Searching
            // from the trusted epoch (not only the newest 64) lets a long idle
            // gap advance in budget-sized anchors instead of stalling forever.
            // N3: L0 endpoints are untrusted availability relays. Try every
            // decoded candidate state; a lying endpoint cannot stop anchor
            // posting by advertising an unusable epoch/checkpoint. Build and
            // submit an anchor for each distinct usable state (within a bound),
            // because a stale state can still build a locally valid plan that
            // L0 rejects, and a too-new real checkpoint can be locally valid
            // while not yet accepted by L0; the honest state must still be sent.
            java.util.List<L0AnchorPlan> plans =
                    selectL0AnchorPlansByEndpoint(l0StateBatches, fin.epoch(), finCheckpoint,
                            store);
            if (plans.isEmpty()) {
                logger.debug("Cannot build any bridge certificate update from L0 state candidates "
                        + "up to finalized epoch {}", fin.epoch());
                return;
            }
            for (L0AnchorPlan plan : plans) {
                long targetEpoch = plan.fields.getEpoch();
                long l1Height;
                try {
                    l1Height = Math.multiplyExact(targetEpoch,
                            networkParameters.getSlotsPerEpoch());
                } catch (ArithmeticException overflow) {
                    logger.warn("Finalized checkpoint chainlength overflows, skipping anchor plan");
                    continue;
                }
                if (!buildAndPostAnchor(store, signerKeys, true,
                        plan.fields.getCheckpointBlock(), l1Height, targetEpoch,
                        plan.fields.getConfirmedBlocksRoot(), plan.furthest.getCertificates())) {
                    // A delivery is outstanding; stop emitting more anchors so
                    // the pending record stays the single accepted block.
                    return;
                }
            }
            return;
        }
        buildAndPostAnchor(store, signerKeys, false, maxConfirmedReward.getBlockHash(),
                maxConfirmedReward.getChainLength(), -1L, null, List.of());
    }

    private boolean buildAndPostAnchor(BlockStoreInterface store, java.util.List<PQKey> signerKeys,
            boolean lightClientMode, Sha256Hash l1RewardHeadHash, long l1Height, long targetEpoch,
            Sha256Hash lightClientConfirmedRoot,
            java.util.List<net.bigtai.bridge.lightclient.BridgeCheckpointCertificate> certificates)
            throws Exception {
        List<Sha256Hash> confirmedHashes;
        Sha256Hash confirmedRoot;
        if (lightClientMode) {
            confirmedHashes = net.bigtai.server.service.BridgeLightClientCommitments
                    .confirmedBlocksAt(store, l1RewardHeadHash, l1Height);
            Sha256Hash computedRoot = MerkleProof.computeRoot(confirmedHashes);
            if (lightClientConfirmedRoot != null
                    && !lightClientConfirmedRoot.equals(computedRoot)) {
                logger.warn("Confirmed-block list for checkpoint {} does not match its "
                        + "committed root; skipping anchor post", l1RewardHeadHash);
                return true;
            }
            confirmedRoot = lightClientConfirmedRoot != null
                    ? lightClientConfirmedRoot : computedRoot;
        } else {
            confirmedHashes = collectConfirmedBlockHashes(l1Height, store);
            confirmedRoot = MerkleProof.computeRoot(confirmedHashes);
        }
        MerkleProof spvProof = MerkleProof.buildProofFor(confirmedHashes, l1RewardHeadHash);

        // Review fix (finding 3): a burn whose L0 settled status is UNKNOWN is
        // held back while the regular anchor still posts. After bounded retries
        // it is offered ALONE, so any repeated-burn veto can only affect that
        // isolated anchor and never the other burns carried here.
        BurnPlan burnPlan = collectBurnPlan(store, l1Height, confirmedHashes);
        if (!burnPlan.regular().isEmpty() || burnPlan.solo().isEmpty()) {
            if (!emitAnchorBlock(store, signerKeys, lightClientMode, l1RewardHeadHash, l1Height,
                    targetEpoch, confirmedRoot, spvProof, certificates, burnPlan.regular())) {
                return false;
            }
        }
        for (ConfirmedBurn soloBurn : burnPlan.solo()) {
            if (!emitAnchorBlock(store, signerKeys, lightClientMode, l1RewardHeadHash, l1Height,
                    targetEpoch, confirmedRoot, spvProof, certificates,
                    java.util.List.of(soloBurn))) {
                return false;
            }
        }
        return true;
    }

    private boolean emitAnchorBlock(BlockStoreInterface store, java.util.List<PQKey> signerKeys,
            boolean lightClientMode, Sha256Hash l1RewardHeadHash, long l1Height, long targetEpoch,
            Sha256Hash confirmedRoot, MerkleProof spvProof,
            java.util.List<net.bigtai.bridge.lightclient.BridgeCheckpointCertificate> certificates,
            java.util.List<ConfirmedBurn> confirmedBurns) throws Exception {
        LayerAnchor anchor = new LayerAnchor(networkParameters.getChainId(),
                networkParameters.getChainId() + ":" + l1Height,
                l1RewardHeadHash, l1Height, confirmedRoot, null, spvProof, null);
        if (lightClientMode) {
            anchor.setCheckpointEpoch(targetEpoch);
            anchor.setCertificates(certificates);
        }
        // C1/H3: embed every confirmed L1 burn transaction since the last
        // L0-confirmed anchor. Multiple burns share this anchor's (chainId,
        // height) conflict identity instead of requiring a colliding separate
        // burn anchor; an anchor with no burns stays a pure periodic anchor.
        //
        // C3 (latest review): batch burns by BOTH count and the final serialized
        // transaction size. Each burn proof embeds its whole source block, so
        // an unbounded batch (or a 64-burn batch of large blocks) made every
        // anchor exceed the 1 MiB transaction cap and the backlog never shrank.
        int signatureBudget = 0;
        for (int i = 0; i < signerKeys.size(); i++) {
            signatureBudget += 8 * 1024;
        }
        long anchorBudget = (long) NetworkParameters.MAX_TX_BYTES - 4096L - signatureBudget;
        java.util.List<LayerAnchor.AnchorBurn> acceptedBurns = new ArrayList<>();
        java.util.List<net.bigtai.bridge.lightclient.BridgeBlockProof> acceptedProofs =
                new ArrayList<>();
        for (ConfirmedBurn burn : confirmedBurns) {
            if (acceptedBurns.size() >= LayerAnchor.MAX_BURNS) {
                break;
            }
            if (lightClientMode && burn.proof() == null) {
                continue;
            }
            java.util.List<LayerAnchor.AnchorBurn> tryBurns =
                    new ArrayList<>(acceptedBurns);
            tryBurns.add(burn.burn());
            java.util.List<net.bigtai.bridge.lightclient.BridgeBlockProof> tryProofs =
                    new ArrayList<>(acceptedProofs);
            if (lightClientMode) {
                tryProofs.add(burn.proof());
            }
            anchor.setBurns(tryBurns);
            if (lightClientMode) {
                anchor.setBurnProofs(tryProofs);
            }
            if (anchor.toByteArray().length > anchorBudget) {
                anchor.setBurns(acceptedBurns);
                if (lightClientMode) {
                    anchor.setBurnProofs(acceptedProofs);
                }
                logger.warn("Skipping confirmed burn {} in anchor: proof exceeds the "
                        + "transaction budget", burn.burn().getVaultRef());
                continue;
            }
            acceptedBurns = tryBurns;
            acceptedProofs = tryProofs;
        }
        java.util.List<String> l0Urls = anchorConfiguration.getEffectiveL0Urls();
        Block prototype = cacheBlockPrototypeService.getBlockPrototype(store);
        // Finding 1 (2026-12-26 review): a previous attempt may already have
        // accepted this self-anchor on L1 before its L0 post failed. The retry
        // must repost that accepted block to L0; building a second anchor with
        // the same burn key would be rejected by L1 branch replay *before* any
        // L0 post. Filter out already-accepted burns (reposting their accepted
        // blocks) so new burns can still be batched in a fresh anchor. The
        // branch anchor used by replay validation is the nearest stored reward
        // beacon of the new block (or the explicit branch view anchor), so try
        // those plus the light-client reward head.
        // C2 (latest review): on light-client chains an attacker can post a
        // fee-free L1 self-anchor whose certificate chain starts at a
        // checkpoint L0 does not trust. L1 accepts it (it describes L1's own
        // chain) and it consumes the burn's branch conflict key, while L0
        // rejects it. Consulting L1 branch winners here would make the honest
        // producer keep reposting that rejected anchor forever. Light-client
        // anchors are never saved on L1 and are always rebuilt from fresh L0
        // state, so this legacy replay precheck is skipped.
        if (!lightClientMode && l1RewardHeadHash != null && networkParameters != null
                && networkParameters.getChainId() != null) {
            try {
                java.util.List<Sha256Hash> branchAnchors = new ArrayList<>(
                        branchAnchorCandidates(store, prototype, l1RewardHeadHash));
                java.util.Set<Sha256Hash> reposted = new java.util.HashSet<>();
                if (acceptedBurns.isEmpty()) {
                    Sha256Hash winner = findBranchWinner(store, branchAnchors,
                            L1CrosstangleHandler.emptyAnchorConflictKey(
                                    networkParameters.getChainId(), l1Height));
                    if (winner != null) {
                        return repostAcceptedAnchorToL0(store, winner, l0Urls, reposted);
                    }
                } else {
                    java.util.List<LayerAnchor.AnchorBurn> newBurns = new ArrayList<>();
                    java.util.List<net.bigtai.bridge.lightclient.BridgeBlockProof> newProofs =
                            new ArrayList<>();
                    boolean anyAccepted = false;
                    boolean repostOk = true;
                    for (int i = 0; i < acceptedBurns.size(); i++) {
                        String key = L1CrosstangleHandler.burnAnchorConflictKey(
                                networkParameters.getChainId(), acceptedBurns.get(i));
                        Sha256Hash winner = findBranchWinner(store, branchAnchors, key);
                        if (winner != null) {
                            anyAccepted = true;
                            repostOk &= repostAcceptedAnchorToL0(store, winner, l0Urls, reposted);
                            continue;
                        }
                        newBurns.add(acceptedBurns.get(i));
                        if (lightClientMode) {
                            newProofs.add(acceptedProofs.get(i));
                        }
                    }
                    if (anyAccepted) {
                        if (!repostOk) {
                            return false;
                        }
                        if (newBurns.isEmpty()) {
                            return true;
                        }
                        acceptedBurns = newBurns;
                        acceptedProofs = newProofs;
                        anchor.setBurns(acceptedBurns);
                        if (lightClientMode) {
                            anchor.setBurnProofs(acceptedProofs);
                        }
                    }
                }
            } catch (Exception branchUnavailable) {
                // The branch summary may not be readable on a fixture or a
                // fresh store. Fall through to the normal save, which applies
                // the same replay rule and defers when the branch is missing.
                logger.debug("Self-anchor replay precheck unavailable: {}",
                        branchUnavailable.getMessage());
            }
        }
        // Sign with every configured key: the first becomes the primary
        // signature (legacy single-key format), the rest are appended as the
        // M-of-N quorum set (LayerAnchor.signatures).
        if (!signerKeys.isEmpty()) {
            anchor.setSignature(signerKeys.get(0).sign(anchor.canonicalDigest()).serialize());
            for (int i = 1; i < signerKeys.size(); i++) {
                anchor.addSignature(signerKeys.get(i));
            }
        }

        Block b = prototype;
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);

        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        b.addTransaction(tx);

        boolean hasL0Urls = l0Urls != null && !l0Urls.isEmpty();
        if (lightClientMode) {
            // C2: submit the anchor straight to L0 without saving it on L1.
            // An HTTP 200 only means an endpoint accepted the request, not
            // that the anchor was queued or confirmed, so it is never used as
            // a settlement proof or recorded as a pending self-anchor. The
            // next pass rebuilds from fresh L0 state until L0 proves the burn
            // VERIFIED.
            postAnchorToL0Endpoints(b, l0Urls);
            return true;
        }

        // Permissive save: CROSSTANGLE blocks are signed cross-chain messages,
        // not fee-bearing value transfers; the strict saveBlock path (which
        // enforces input/output conservation and a fee) would reject them.
        blockSaveService.saveBlockPermissive(b, store);
        logger.info("Anchor block saved locally: {} for chain {} at height {}", b.getHashAsString(),
                anchor.getChainId(), l1Height);

        if (hasL0Urls) {
            savePendingAnchor(store, b.getHash());
        }
        boolean posted = postAnchorToL0Endpoints(b, l0Urls);
        if (!hasL0Urls || posted) {
            clearPendingAnchor(store);
        }
        return !hasL0Urls || posted;
    }

    /**
     * C2: retires an {@code anchor_post_pending} row written by an older build.
     * Light-client anchors are rebuilt from fresh L0 state on each pass, so a
     * saved self-anchor must never be reposted from local state.
     */
    private void retirePendingAnchor(BlockStoreInterface store) {
        if (networkParameters == null || networkParameters.getChainId() == null) {
            return;
        }
        String chainId = networkParameters.getChainId();
        try {
            byte[] raw = store.getPosState(PENDING_ANCHOR_SERVICE, chainId);
            if (raw == null || raw.length == 0) {
                return;
            }
            logger.info("Retiring legacy pending self-anchor state for chain {}; "
                    + "light-client anchors are rebuilt from L0 state", chainId);
            store.deletePosState(PENDING_ANCHOR_SERVICE, chainId);
        } catch (Exception e) {
            logger.debug("Cannot retire pending self-anchor state: {}", e.getMessage());
        }
    }

    private boolean repostAcceptedAnchorToL0(BlockStoreInterface store, Sha256Hash winner,
            java.util.List<String> l0Urls, java.util.Set<Sha256Hash> reposted) {
        if (winner == null || !reposted.add(winner)) {
            return true;
        }
        try {
            Block prior = store.get(winner);
            if (prior == null) {
                logger.warn("Already accepted self-anchor {} is unavailable for L0 repost", winner);
                return false;
            }
            logger.info("Reposting already accepted self-anchor {} to L0 on retry", winner);
            if (postAnchorToL0Endpoints(prior, l0Urls)) {
                clearPendingAnchor(store);
                return true;
            }
            return false;
        } catch (Exception e) {
            logger.warn("Failed to repost accepted self-anchor {} to L0: {}",
                    winner, e.getMessage());
            return false;
        }
    }

    /**
     * Finding 1: repost a self-anchor accepted on L1 whose L0 post failed.
     * Returns true when a pending record was handled (whether the repost
     * succeeded or is still failing), so the caller does not build a duplicate
     * anchor while delivery is outstanding.
     */
    private boolean repostPendingAnchor(BlockStoreInterface store) throws Exception {
        if (networkParameters == null || networkParameters.getChainId() == null) {
            return false;
        }
        String chainId = networkParameters.getChainId();
        byte[] raw = null;
        try {
            raw = store.getPosState(PENDING_ANCHOR_SERVICE, chainId);
        } catch (Exception e) {
            logger.debug("Cannot read pending self-anchor state: {}", e.getMessage());
            return false;
        }
        if (raw == null || raw.length == 0) {
            return false;
        }
        Sha256Hash hash = null;
        try {
            hash = Sha256Hash.wrap(new String(raw, StandardCharsets.UTF_8).trim());
        } catch (Exception ignored) {
            // corrupt marker: clear it and let the normal post run
        }
        if (hash == null) {
            clearPendingAnchor(store);
            return false;
        }
        Block prior = store.get(hash);
        if (prior == null) {
            clearPendingAnchor(store);
            return false;
        }
        java.util.List<String> l0Urls = anchorConfiguration.getEffectiveL0Urls();
        if (l0Urls == null || l0Urls.isEmpty()) {
            return false;
        }
        if (pendingAnchorReplaced(store, prior)) {
            logger.info("Pending self-anchor {} is no longer the branch winner; dropping it",
                    hash);
            clearPendingAnchor(store);
            return false;
        }
        logger.info("Reposting pending self-anchor {} to L0", hash);
        if (postAnchorToL0Endpoints(prior, l0Urls)) {
            clearPendingAnchor(store);
        } else {
            logger.warn("Pending self-anchor {} was not accepted by any L0 endpoint; will retry",
                    hash);
        }
        return true;
    }

    private boolean pendingAnchorReplaced(BlockStoreInterface store, Block prior) {
        try {
            if (prior.getTransactions() == null || prior.getTransactions().isEmpty()) {
                return false;
            }
            LayerAnchor anchor = LayerAnchor.parseCanonical(
                    prior.getTransactions().get(0).getData());
            java.util.List<String> keys =
                    L1CrosstangleHandler.layerAnchorConflictKeys(anchor.toByteArray());
            if (keys.isEmpty()) {
                return false;
            }
            java.util.List<Sha256Hash> branchAnchors =
                    branchAnchorCandidates(store, null, anchor.getL1RewardHeadHash());
            for (String key : keys) {
                Sha256Hash winner = findBranchWinner(store, branchAnchors, key);
                if (winner != null && !winner.equals(prior.getHash())) {
                    return true;
                }
            }
        } catch (Exception e) {
            logger.debug("Pending self-anchor branch check unavailable: {}", e.getMessage());
        }
        return false;
    }

    private void savePendingAnchor(BlockStoreInterface store, Sha256Hash hash) {
        if (hash == null || networkParameters == null
                || networkParameters.getChainId() == null) {
            return;
        }
        try {
            store.savePosState(PENDING_ANCHOR_SERVICE, networkParameters.getChainId(),
                    hash.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            logger.warn("Cannot record pending self-anchor {}: {}", hash, e.getMessage());
        }
    }

    private void clearPendingAnchor(BlockStoreInterface store) {
        if (networkParameters == null || networkParameters.getChainId() == null) {
            return;
        }
        try {
            store.deletePosState(PENDING_ANCHOR_SERVICE, networkParameters.getChainId());
        } catch (Exception e) {
            logger.debug("Cannot clear pending self-anchor state: {}", e.getMessage());
        }
    }

    private java.util.List<Sha256Hash> branchAnchorCandidates(BlockStoreInterface store,
            Block prototype, Sha256Hash l1RewardHeadHash) {
        java.util.LinkedHashSet<Sha256Hash> candidates = new java.util.LinkedHashSet<>();
        Sha256Hash scoped = net.bigtai.server.service.base.ReferenceVerdicts
                .branchAnchorOf(store);
        if (scoped != null) {
            candidates.add(scoped);
        }
        if (prototype != null) {
            try {
                Sha256Hash nearest = nearestStoredRewardAnchor(prototype, store);
                if (nearest != null) {
                    candidates.add(nearest);
                }
            } catch (Exception e) {
                logger.debug("Nearest reward anchor unavailable: {}", e.getMessage());
            }
        }
        if (l1RewardHeadHash != null) {
            candidates.add(l1RewardHeadHash);
        }
        return new ArrayList<>(candidates);
    }

    private static Sha256Hash nearestStoredRewardAnchor(Block block, BlockStoreInterface store)
            throws BlockStoreException {
        if (block == null) {
            return null;
        }
        java.util.ArrayDeque<Sha256Hash> queue = new java.util.ArrayDeque<>();
        java.util.Set<Sha256Hash> seen = new java.util.HashSet<>();
        if (block.getPrevBlockHash() != null) {
            queue.addLast(block.getPrevBlockHash());
        }
        if (block.getPrevBranchBlockHash() != null) {
            queue.addLast(block.getPrevBranchBlockHash());
        }
        int budget = 2 * NetworkParameters.CHAINLENGTH_CUTOFF;
        while (!queue.isEmpty() && budget-- > 0) {
            Sha256Hash hash = queue.removeFirst();
            if (hash == null || !seen.add(hash)) {
                continue;
            }
            Block parent = store.get(hash);
            if (parent == null) {
                continue;
            }
            if (parent.getBlockType() == BlockType.BLOCKTYPE_BEACON
                    || parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return parent.getHash();
            }
            if (parent.getPrevBlockHash() != null) {
                queue.addLast(parent.getPrevBlockHash());
            }
            if (parent.getPrevBranchBlockHash() != null) {
                queue.addLast(parent.getPrevBranchBlockHash());
            }
        }
        return null;
    }

    private Sha256Hash findBranchWinner(BlockStoreInterface store,
            java.util.List<Sha256Hash> branchAnchors, String key) {
        for (Sha256Hash anchor : branchAnchors) {
            try {
                Sha256Hash winner = net.bigtai.server.service.base.ReferenceVerdicts
                        .branchConflictWinner(store, anchor, key);
                if (winner != null) {
                    return winner;
                }
            } catch (Exception e) {
                logger.debug("Branch conflict lookup at {} unavailable: {}",
                        anchor, e.getMessage());
            }
        }
        return null;
    }

    /**
     * N3: L0 endpoints are independent untrusted relays. Post the anchor to
     * EVERY configured endpoint on its own; a lying first endpoint that answers
     * 200 {} and drops the block must not prevent the honest endpoint from
     * receiving it.
     */
    private boolean postAnchorToL0Endpoints(Block block, java.util.List<String> l0Urls) {
        if (l0Urls == null || l0Urls.isEmpty()) {
            return false;
        }
        int posted = 0;
        for (String base : l0Urls) {
            if (base == null || base.isBlank()) {
                continue;
            }
            try {
                String url = AnchorConfiguration.paths(java.util.List.of(base),
                        ReqCmd.batchBlock.name())[0];
                OkHttp3Util.post(url, block.bitcoinSerialize(), L0_POST_TIMEOUT_MS);
                posted++;
            } catch (Exception e) {
                logger.warn("Failed to post anchor {} to L0 endpoint {}: {}",
                        block.getHashAsString(), base, e.getMessage());
            }
        }
        if (posted > 0) {
            logger.info("Anchor block {} posted to {}/{} L0 endpoint(s)",
                    block.getHashAsString(), posted, l0Urls.size());
        } else {
            logger.warn("Failed to post anchor {} to any L0 endpoint at {}",
                    block.getHashAsString(), l0Urls);
        }
        return posted > 0;
    }

    /**
     * Called after an anchor's CROSSTANGLE block is confirmed or unconfirmed on L0.
     * Marks the anchor record as confirmed (or unconfirmed on rollback) and
     * credits the anchor reward to the L1 chainlength node on initial confirmation.
     *
     * @param confirmed true if confirming, false if rolling back (reorg)
     */
    public void confirmAnchor(Block block, boolean confirmed, BlockStoreInterface store) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_CROSSTANGLE) {
            return;
        }
        AnchorRecord anchor = store.getAnchorByBlockHash(block.getHash());
        if (anchor == null) {
            logger.warn("No anchor record found for confirmed CROSSTANGLE block {}", block.getHashAsString());
            return;
        }
        if (anchor.isConfirmed() == confirmed) {
            return;
        }
        // 2026-12-19 review: key on the CONTAINING block, not (chainId, height).
        // A copied anchor at the same height otherwise flips this record.
        store.updateAnchorConfirmedByBlockHash(block.getHash(), confirmed);
        if (confirmed) {
            logger.info("Anchor confirmed for chain {} at height {}", anchor.getChainId(), anchor.getL1Height());
            creditAnchorReward(anchor, store);
        } else {
            logger.info("Anchor unconfirmed (reorg) for chain {} at height {}", anchor.getChainId(), anchor.getL1Height());
        }
    }

    /**
     * Credits the anchor reward to the L1 chainlength node. DISABLED: the
     * previous implementation minted an output-only transaction with no input
     * (free inflation) — the configured fee-pool key was never used to actually
     * spend pooled funds. Until the reward is backed by a real spend of
     * fee-pool UTXOs (signed by the fee pool key), no unbacked value is created.
     */
    private void creditAnchorReward(AnchorRecord anchor, BlockStoreInterface store) throws Exception {
        long rewardAmount = anchorConfiguration.getRewardAmount();
        String feePoolPriKeyHex = anchorConfiguration.getFeePoolPriKeyHex();
        if (rewardAmount <= 0 || feePoolPriKeyHex == null || feePoolPriKeyHex.isEmpty()) {
            return;
        }
        logger.warn("Anchor reward of {} for chain {} is NOT credited: no backed fee-pool spend is implemented",
                rewardAmount, anchor.getChainId());
    }

    /**
     * Validates an anchor's signature, SPV proof and embedded burn, then records
     * it. Rejects anchors whose signature is invalid, whose SPV proof does not
     * bind the anchored head hash to the committed Merkle root, or whose burn is
     * malformed.
     */
    public void validateAndSaveAnchor(LayerAnchor anchor, Sha256Hash l0BlockHash, BlockStoreInterface store)
            throws Exception {
        validateAnchor(anchor, store);
        saveAnchorRecord(anchor, l0BlockHash, store);
    }

    /**
     * N1: confirmation verifies an anchor against the branch light-client
     * states derived from the confirming beacon's reward parent, never against
     * node-local current/history rows, and then records it.
     */
    public void validateAndSaveAnchor(LayerAnchor anchor, Sha256Hash l0BlockHash,
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> branchStates,
            BlockStoreInterface store) throws Exception {
        if (branchStates == null || branchStates.isEmpty()) {
            throw new net.bigtai.bridge.lightclient.BridgeLightClientException(
                    "Cannot read branch light-client state for " + anchor.getChainId());
        }
        validateNewAnchorFromStates(anchor, branchStates, store);
        saveAnchorRecord(anchor, l0BlockHash, store);
    }

    private void saveAnchorRecord(LayerAnchor anchor, Sha256Hash l0BlockHash,
            BlockStoreInterface store) throws Exception {

        AnchorRecord record = new AnchorRecord(anchor.getChainId(), anchor.getL1RewardHeadHash(),
                anchor.getL1Height(), anchor.getConfirmedRoot(),
                anchor.getSignature() == null ? "" : Utils.HEX.encode(anchor.getSignature()),
                l0BlockHash, false);
        record.setEventId(anchor.getEventId() != null ? anchor.getEventId()
                : anchor.getChainId() + ":" + anchor.getL1Height());
        record.setSpvProofHex(anchor.getSpvProof().toHex());
        // F6: persist the FULL M-of-N signature set so a remote AnchorRecord can
        // be revalidated as a quorum (not just the primary signature).
        java.util.List<String> sigHex = new ArrayList<>();
        for (byte[] sig : anchor.getSignatures()) {
            if (sig != null && sig.length > 0) {
                sigHex.add(Utils.HEX.encode(sig));
            }
        }
        if (!sigHex.isEmpty()) {
            record.setSignatureHexList(Json.jsonmapper().writeValueAsString(sigHex));
        }
        record.setBurnJson(AnchorBurnList.toJson(anchor.getBurns()));

        store.saveAnchor(record);
        logger.info("Saved anchor record for chain {} at height {}", anchor.getChainId(), anchor.getL1Height());
    }

    /**
     * Structural + cryptographic validation of an anchor: signature over the
     * canonical digest, SPV proof binding the head hash to the root, and burn
     * well-formedness. Throws on the first failure.
     */
    public void validateAnchor(LayerAnchor anchor) throws Exception {
        validateAnchor(anchor, (BlockStoreInterface) null);
    }

    public void validateAnchor(LayerAnchor anchor, BlockStoreInterface store) throws Exception {
        validateAnchorInternal(anchor, store, null, true);
    }

    /**
     * C5: consensus validation of an anchor on a branch. The trusted state is
     * replayed deterministically from the branch's own confirmed anchor blocks
     * (no mutable local current/history rows), so two nodes with different
     * local bridge state reach the same verdict. Missing branch data throws a
     * deferrable exception instead of an Invalid verdict.
     */
    public void validateAnchor(LayerAnchor anchor, Sha256Hash branchAnchor,
            BlockStoreInterface store) throws Exception {
        if (!(networkParameters != null && networkParameters.isBridgeLightClientEnabled())) {
            validateAnchorInternal(anchor, store, null, true);
            return;
        }
        requireKnownBridgeSourceChain(anchor);
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states =
                net.bigtai.bridge.lightclient.BridgeLightClientStore.branchStates(
                        anchor.getChainId(), branchAnchor, networkParameters, store);
        // F1: this path re-validates an ALREADY CONFIRMED anchor when a vault
        // release spends its burned vault. The branch may have advanced far
        // beyond the anchor since confirmation, so do not re-apply the
        // recent-start window here (that would strand a delayed release).
        validateAnchorInternal(anchor, store, states, false);
    }

    private void validateAnchorInternal(LayerAnchor anchor, BlockStoreInterface store,
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> branchStates,
            boolean enforceRecentStart)
            throws Exception {
        if (anchor.getL1RewardHeadHash() == null) {
            throw new BlockInvalidException("Anchor l1RewardHeadHash is null");
        }
        if (anchor.getChainId() == null || anchor.getChainId().isEmpty()) {
            throw new BlockInvalidException("Anchor chainId is null or empty");
        }
        requireKnownBridgeSourceChain(anchor);
        // L0-side freeze: anchors from a disabled chain are handled at
        // SETTLEMENT time ({@code processPegOut}), not at anchor validation.
        // V1 (2026-12-17 review): the freeze list is node-local config; using it
        // to reject the anchor BLOCK made two nodes disagree about CROSSTANGLE
        // validity. The block is valid on-chain; the local policy only stops
        // releasing funds.
        if (anchor.getL1Height() < 0) {
            throw new BlockInvalidException("Anchor l1Height must be non-negative");
        }
        // eventId is signature-covered, but it must ALSO match the committed
        // chain position — otherwise a signer could tag an anchor with a
        // misleading event id while keeping a valid signature.
        if (anchor.getEventId() != null
                && !(anchor.getChainId() + ":" + anchor.getL1Height()).equals(anchor.getEventId())) {
            throw new BlockInvalidException("Anchor eventId '" + anchor.getEventId()
                    + "' does not match " + anchor.getChainId() + ":" + anchor.getL1Height());
        }
        if (anchor.getConfirmedRoot() == null) {
            throw new BlockInvalidException("Anchor confirmedRoot is null");
        }
        if (anchor.getSpvProof() == null) {
            throw new BlockInvalidException("Anchor SPV proof is missing");
        }
        boolean lightClientMode = networkParameters != null
                && networkParameters.isBridgeLightClientEnabled();
        if (lightClientMode) {
            validateLightClientAnchor(anchor, store, branchStates, enforceRecentStart);
        } else {
            if (anchor.getSignature() == null || anchor.getSignature().length == 0) {
                throw new BlockInvalidException("Anchor signature is missing");
            }

            SignerPolicy policy = signerPolicy(anchor.getChainId());
            java.util.List<String> authorized = policy.keys();
            int requiredSigners = policy.required();
            if (authorized.isEmpty()) {
                throw new BlockInvalidException("No authorized anchor signer for chain " + anchor.getChainId());
            }
            java.util.List<PQKey> signerKeys = new ArrayList<>();
            for (String keyHex : authorized) {
                signerKeys.add(PQKey.fromPublicOnly(Utils.HEX.decode(keyHex)));
            }
            if (!anchor.verifyQuorum(signerKeys, requiredSigners)) {
                throw new BlockInvalidException(
                        "Anchor signature quorum verification failed for chain " + anchor.getChainId());
            }
        }

        boolean spvValid = anchor.getSpvProof().verify(anchor.getL1RewardHeadHash(), anchor.getConfirmedRoot());
        if (!spvValid) {
            throw new BlockInvalidException(
                    "SPV proof verification failed for chain " + anchor.getChainId()
                            + " at height " + anchor.getL1Height());
        }

        for (LayerAnchor.AnchorBurn burn : anchor.getBurns()) {
            validateBurn(burn);
        }
        if (lightClientMode) {
            validateBurnProofs(anchor);
        }
    }

    /**
     * Validates an anchor that is being included as a new block transaction.
     * On light-client chains it must also advance (or confirm) the L0
     * light-client state rather than replaying an older trusted checkpoint;
     * historical anchors referenced by existing vault releases are validated
     * with {@link #validateAnchor(LayerAnchor, BlockStoreInterface)} instead.
     */
    public void validateNewAnchor(LayerAnchor anchor, BlockStoreInterface store)
            throws Exception {
        validateAnchor(anchor, store);
        if (networkParameters == null || !networkParameters.isBridgeLightClientEnabled()) {
            return;
        }
        net.bigtai.bridge.lightclient.BridgeLightClientState current;
        try {
            current = net.bigtai.bridge.lightclient.BridgeLightClientStore.current(
                    anchor.getChainId(), networkParameters, store);
        } catch (Exception e) {
            throw new BlockInvalidException(
                    "Cannot read L0 bridge light-client state for " + anchor.getChainId(), e);
        }
        validateNewAnchorPosition(anchor, current.getEpoch(), current.getCheckpointHash());
    }

    /**
     * C5: consensus validation of a new anchor against the branch-derived
     * light-client states, never node-local current/history. A stale checkpoint
     * is deterministically invalid; unreadable/missing branch data propagates
     * as a deferrable exception.
     */
    public void validateNewAnchor(LayerAnchor anchor, Sha256Hash branchAnchor,
            BlockStoreInterface store) throws Exception {
        if (networkParameters == null || !networkParameters.isBridgeLightClientEnabled()) {
            validateNewAnchor(anchor, store);
            return;
        }
        requireKnownBridgeSourceChain(anchor);
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states =
                net.bigtai.bridge.lightclient.BridgeLightClientStore.branchStates(
                        anchor.getChainId(), branchAnchor, networkParameters, store);
        validateNewAnchorFromStates(anchor, states, store);
    }

    /**
     * The genesis-fixed vault script map is the chain registry on L0. An
     * anchor naming a chain that is not in it is deterministically invalid, not
     * a missing-dependency deferral: only a KNOWN chain whose configured
     * bootstrap is missing may defer (a missing bootstrap is local/readable
     * state, never a verdict about an invented chain).
     */
    private void requireKnownBridgeSourceChain(LayerAnchor anchor)
            throws BlockInvalidException {
        if (anchor == null || anchor.getChainId() == null || anchor.getChainId().isEmpty()) {
            throw new BlockInvalidException("Anchor chainId is null or empty");
        }
        if (networkParameters == null || !networkParameters.isBridgeLightClientEnabled()) {
            return;
        }
        Map<String, String> vaults = networkParameters.getBridgeVaultScripts();
        if (vaults == null || vaults.isEmpty()) {
            return;
        }
        if (!vaults.containsKey(anchor.getChainId())) {
            throw new BlockInvalidException(
                    "Anchor names a chain with no genesis-fixed vault: " + anchor.getChainId());
        }
    }

    private void validateNewAnchorFromStates(LayerAnchor anchor,
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states,
            BlockStoreInterface store) throws Exception {
        if (states == null || states.isEmpty()) {
            throw new net.bigtai.bridge.lightclient.BridgeLightClientException(
                    "Cannot read branch light-client state for " + anchor.getChainId());
        }
        net.bigtai.bridge.lightclient.BridgeLightClientState branchLatest =
                states.get(states.size() - 1);
        validateNewAnchorPosition(anchor, branchLatest.getEpoch(),
                branchLatest.getCheckpointHash());
        validateAnchorInternal(anchor, store, states, true);
    }

    /**
     * R1 (2026-12-25 review): an empty anchor for epoch E confirming first used
     * to advance the L0 state to E+1 and invalidate the honest anchor for E that
     * carries the burns, starving withdrawals for free. A checkpoint behind the
     * latest state is now allowed ONLY when the anchor carries at least one
     * burn, and the shared verifier still enforces the recent-start window,
     * branch conflict rejection and finality linkage. An empty anchor behind the
     * latest state remains invalid, and a same-epoch fork is always invalid.
     * Shared by validation and confirmation.
     */
    private static void validateNewAnchorPosition(LayerAnchor anchor, long latestEpoch,
            Sha256Hash latestCheckpoint) throws BlockInvalidException {
        long anchorEpoch = anchor.getCheckpointEpoch();
        if (anchorEpoch > latestEpoch) {
            return;
        }
        if (anchorEpoch == latestEpoch) {
            if (latestCheckpoint == null
                    || !latestCheckpoint.equals(anchor.getL1RewardHeadHash())) {
                throw new BlockInvalidException(
                        "Anchor checkpoint " + anchorEpoch
                                + " forks the branch light-client state at the same epoch");
            }
            return;
        }
        if (anchor.getBurns() == null || anchor.getBurns().isEmpty()) {
            throw new BlockInvalidException(
                    "Anchor checkpoint " + anchorEpoch + " is behind the branch light-client "
                            + "state (epoch " + latestEpoch
                            + "); an empty anchor cannot lag the state");
        }
    }

    private void validateLightClientAnchor(LayerAnchor anchor, BlockStoreInterface store,
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> branchStates,
            boolean enforceRecentStart)
            throws BlockStoreException {
        if (store == null && branchStates == null) {
            throw new BlockInvalidException(
                    "anchor light-client verification requires chain state");
        }
        if (anchor.getCheckpointEpoch() <= 0) {
            throw new BlockInvalidException("Anchor is missing a bridge checkpoint epoch");
        }
        // C3 (latest review): l1Height is the anchor conflict key, so it must
        // be a pure function of the proven checkpoint epoch. Otherwise a
        // fee-free anchor can claim a future height and veto the real anchor.
        long slots = networkParameters == null ? 0L : networkParameters.getSlotsPerEpoch();
        if (slots <= 0) {
            throw new BlockInvalidException("Anchor cannot bind height without slotsPerEpoch");
        }
        long expectedHeight;
        try {
            expectedHeight = Math.multiplyExact(anchor.getCheckpointEpoch(), slots);
        } catch (ArithmeticException overflow) {
            throw new BlockInvalidException("Anchor checkpoint height overflows", overflow);
        }
        if (anchor.getL1Height() != expectedHeight) {
            throw new BlockInvalidException(
                    "Anchor height " + anchor.getL1Height() + " does not match checkpoint epoch "
                            + anchor.getCheckpointEpoch() + " * " + slots + " = "
                            + expectedHeight);
        }
        try {
            if (branchStates != null) {
                java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState>
                        trustedStarts = store == null || networkParameters == null ? null
                                : net.bigtai.bridge.lightclient.BridgeLightClientStore
                                        .trustedBootstraps(anchor.getChainId(),
                                                networkParameters, store);
                // C1: the ONE shared verifier (recent-start window + conflict
                // rejection) used by mint, update, anchor and confirmation.
                if (enforceRecentStart) {
                    net.bigtai.bridge.lightclient.BridgeLightClientStore
                            .verifyFinalizedFromStates(anchor.getChainId(), branchStates,
                                    trustedStarts, anchor.getCertificates(),
                                    anchor.getCheckpointEpoch(),
                                    anchor.getL1RewardHeadHash(), anchor.getConfirmedRoot(),
                                    networkParameters);
                } else {
                    net.bigtai.bridge.lightclient.BridgeLightClientStore
                            .verifyConfirmedFromStates(anchor.getChainId(), branchStates,
                                    trustedStarts, anchor.getCertificates(),
                                    anchor.getCheckpointEpoch(),
                                    anchor.getL1RewardHeadHash(), anchor.getConfirmedRoot(),
                                    networkParameters);
                }
            } else {
                net.bigtai.bridge.lightclient.BridgeLightClientStore.verifyFinalizedChain(
                        anchor.getChainId(), anchor.getCertificates(),
                        anchor.getCheckpointEpoch(), anchor.getL1RewardHeadHash(),
                        anchor.getConfirmedRoot(), networkParameters, store);
            }
        } catch (Exception e) {
            if (e instanceof net.bigtai.exception.VerificationException.MissingDependencyException) {
                throw (net.bigtai.exception.VerificationException.MissingDependencyException) e;
            }
            throw new BlockInvalidException(
                    "Anchor light-client certificate chain is invalid: " + e.getMessage(), e);
        }
    }

    private void validateBurnProofs(LayerAnchor anchor) throws BlockStoreException {
        validateBurnProofs(anchor, networkParameters);
    }

    /** Shared burn-inclusion proof check for L0 anchors and L1 self-anchors. */
    static void validateBurnProofs(LayerAnchor anchor, NetworkParameters params)
            throws BlockStoreException {
        List<LayerAnchor.AnchorBurn> burns = anchor.getBurns();
        List<net.bigtai.bridge.lightclient.BridgeBlockProof> proofs = anchor.getBurnProofs();
        if (proofs == null) {
            proofs = List.of();
        }
        if (burns.size() != proofs.size()) {
            throw new BlockInvalidException(
                    "Anchor burn count does not match its inclusion proofs");
        }
        java.util.Set<String> seenTx = new java.util.HashSet<>();
        for (int i = 0; i < burns.size(); i++) {
            net.bigtai.bridge.lightclient.BridgeBlockProof proof = proofs.get(i);
            if (proof == null) {
                throw new BlockInvalidException("Anchor burn proof is missing");
            }
            net.bigtai.bridge.lightclient.BridgeBlockProof.VerifiedBlock verified =
                    proof.verify(params, anchor.getConfirmedRoot());
            if (verified == null) {
                throw new BlockInvalidException(
                        "Anchor burn transaction inclusion proof is invalid");
            }
            Transaction tx = verified.getTransaction();
            if (tx == null || tx.getInputs() == null || tx.getInputs().isEmpty()
                    || !BridgeBurnInfo.DATA_CLASS.equals(tx.getDataClassName())) {
                throw new BlockInvalidException(
                        "Anchor burn proof does not reference a BridgeBurnInfo transaction");
            }
            if (!seenTx.add(tx.getHash().toString())) {
                throw new BlockInvalidException("Anchor references the same burn transaction twice");
            }
            BridgeBurnInfo info;
            try {
                info = BridgeBurnInfo.fromBytes(tx.getData());
            } catch (Exception e) {
                throw new BlockInvalidException("Anchor burn transaction payload is malformed", e);
            }
            if (info.getChainId() == null || !info.getChainId().equals(anchor.getChainId())) {
                throw new BlockInvalidException(
                        "Anchor burn transaction belongs to another chain");
            }
            if (!BridgeBurnInfo.isCanonicalVaultRef(info.getVaultRef())
                    || !vaultRefMatches(info.getVaultRef(), burns.get(i).getVaultRef())) {
                throw new BlockInvalidException(
                        "Anchor burn transaction vault reference does not match");
            }
            LayerAnchor.AnchorBurn burn = burns.get(i);
            if (info.getAmount() != burn.getAmount()
                    || !java.util.Objects.equals(info.getRecipient(), burn.getRecipient())
                    || info.getTokenIdHex() == null
                    || !info.getTokenIdHex().equalsIgnoreCase(burn.getTokenIdHex())) {
                throw new BlockInvalidException(
                        "Anchor burn transaction does not match the committed burn");
            }
        }
    }

    private static boolean vaultRefMatches(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    /**
     * VX-5 (2026-12-17 review): the signer set and quorum used to validate an
     * anchor, plus whether it came from the genesis parameters.
     */
    record SignerPolicy(java.util.List<String> keys, int required, boolean genesisFixed) {
    }

    /**
     * VX-5: genesis parameters win when they define a signer set for
     * {@code chainId}. Only when they do not does the node-local {@code anchor.*}
     * configuration apply (legacy chains). A node can no longer disagree with a
     * peer about a genesis-fixed chain's authorized signers.
     */
    SignerPolicy signerPolicy(String chainId) throws BlockStoreException {
        // V1 (2026-12-17 review): on a genesis-fixed chain the node-local
        // anchor.* config is NEVER consulted. An empty set authorizes nobody
        // (fail closed), so two nodes cannot disagree about an anchor.
        if (networkParameters != null && networkParameters.anchorSignersGenesisFixed()) {
            return new SignerPolicy(networkParameters.getAnchorChainPubKeys(chainId),
                    networkParameters.getAnchorChainSignersRequired(), true);
        }
        java.util.List<String> genesis = networkParameters != null
                ? networkParameters.getAnchorChainPubKeys(chainId)
                : java.util.Collections.emptyList();
        if (!genesis.isEmpty()) {
            return new SignerPolicy(genesis, networkParameters.getAnchorChainSignersRequired(), true);
        }
        String pubKeyHex = anchorConfiguration.getPubKeyHex();
        if (pubKeyHex == null || pubKeyHex.isEmpty()) {
            throw new BlockInvalidException("anchor.pubKeyHex not configured; cannot verify anchor");
        }
        return new SignerPolicy(anchorConfiguration.getChainPubKeys(chainId),
                anchorConfiguration.getChainSignersRequired(), false);
    }

    private void validateBurn(LayerAnchor.AnchorBurn burn) throws BlockStoreException {
        if (burn.getAmount() <= 0) {
            throw new BlockInvalidException("Anchor burn amount must be positive");
        }
        if (burn.getRecipient() == null || burn.getRecipient().isEmpty()) {
            throw new BlockInvalidException("Anchor burn recipient is missing");
        }
        if (!BridgeBurnInfo.isCanonicalTokenId(burn.getTokenIdHex())) {
            throw new BlockInvalidException(
                    "Anchor burn token id must be a canonical lowercase-hex token id");
        }
        String vaultRef = burn.getVaultRef();
        // M1 (2026-12-23 connect review): consensus requires the exact
        // canonical vault output reference <64-lowercase-hex-blockhash>:0.
        // Accepting a legacy source outpoint or alternate spelling let an
        // anchor pass validation while every L0 release block built for it was
        // rejected by consensus, stranding the burn.
        if (vaultRef == null || vaultRef.length() != 66 || vaultRef.charAt(64) != ':'
                || vaultRef.charAt(65) != '0'
                || !vaultRef.substring(0, 64).equals(
                        vaultRef.substring(0, 64).toLowerCase(java.util.Locale.ROOT))) {
            throw new BlockInvalidException("Anchor burn vault reference is missing or malformed");
        }
        Sha256Hash vaultBlockHash;
        try {
            vaultBlockHash = Sha256Hash.wrap(vaultRef.substring(0, 64));
        } catch (Exception e) {
            throw new BlockInvalidException("Anchor burn vault reference is not a canonical block hash");
        }
        if (!vaultRef.equals(VaultReleaseInfo.canonicalVaultRef(vaultBlockHash, 0L))) {
            throw new BlockInvalidException(
                    "Anchor burn vault reference must be the canonical peg-in outpoint <blockHash>:0");
        }
        try {
            Address.fromBase58(networkParameters, burn.getRecipient());
        } catch (Exception e) {
            throw new BlockInvalidException("Anchor burn recipient is not a valid address");
        }
    }

    /**
     * Incremental cache of the confirmed-block set committed by the last anchor,
     * so an anchor post walks only the newly confirmed blocks (O(delta)) instead
     * of the whole reward chain back to genesis (O(chain length)).
     */
    private volatile AnchorHistoryCache historyCache;

    private static final class AnchorHistoryCache {
        final long height;             // last anchored chainlength
        final Sha256Hash anchorHash;   // confirmed reward block at chainlength == height
        final List<Sha256Hash> hashes; // sorted confirmed block hashes with chainlength <= height

        AnchorHistoryCache(long height, Sha256Hash anchorHash, List<Sha256Hash> hashes) {
            this.height = height;
            this.anchorHash = anchorHash;
            this.hashes = hashes;
        }
    }

    /**
     * Collects the hashes of all CONFIRMED reward blocks up to {@code upToHeight}
     * (the anchored chainlength) by walking the confirmed reward chain back to
     * genesis. The Merkle root over this set commits the anchor to the actual
     * anchored chain state — not a 2-leaf stub of {head, genesis} — so the
     * embedded "SPV proof" is a genuine inclusion proof over the anchored chain.
     *
     * <p>Incremental: after the first walk the cache is reused and only the
     * newly confirmed blocks are collected, unless a reorg moved the anchor
     * point (detected by comparing the reward block at the cached chainlength),
     * in which case the set is rebuilt from scratch.
     */
    private List<Sha256Hash> collectConfirmedBlockHashes(long upToHeight, BlockStoreInterface store) throws Exception {
        AnchorHistoryCache cache = historyCache;
        if (cache != null && cache.height < upToHeight) {
            List<Sha256Hash> fresh = collectNewSince(cache.height, cache.anchorHash, upToHeight, store);
            if (fresh != null) {
                List<Sha256Hash> merged = new ArrayList<>(cache.hashes);
                merged.addAll(fresh);
                Collections.sort(merged);
                TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
                historyCache = new AnchorHistoryCache(upToHeight,
                        tip != null ? tip.getBlockHash() : cache.anchorHash, merged);
                return merged;
            }
            // Reorg or the cached anchor point is no longer reachable: rebuild.
        }
        List<Sha256Hash> hashes = new ArrayList<>();
        TXReward reward = cacheBlockService.getMaxConfirmedReward(store);
        Sha256Hash anchorHash = null;
        if (reward != null) {
            Sha256Hash cursor = reward.getBlockHash();
            java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
            while (cursor != null && visited.add(cursor)) {
                Block b = store.get(cursor);
                if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    break;
                }
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                if (ri == null) {
                    break;
                }
                if (ri.getChainlength() > upToHeight) {
                    cursor = ri.getPrevRewardHash(); // still above the anchored height
                    continue;
                }
                if (anchorHash == null && ri.getChainlength() == upToHeight) {
                    anchorHash = cursor;
                }
                hashes.add(cursor);
                if (ri.getChainlength() <= 1) {
                    break; // reached genesis
                }
                cursor = ri.getPrevRewardHash();
            }
            Collections.sort(hashes);
        }
        if (anchorHash == null && reward != null) {
            anchorHash = reward.getBlockHash();
        }
        historyCache = new AnchorHistoryCache(upToHeight, anchorHash, hashes);
        return hashes;
    }

    /**
     * C1/H3: scans confirmed blocks at chainlengths (last L0-confirmed anchor
     * height, current head] for {@link BridgeBurnInfo} transactions. Only a
     * burn carried by a CONFIRMED block on this branch is eligible to be
     * embedded in an anchor; ordering is deterministic (block hash, tx order).
     */
    private record ConfirmedBurn(LayerAnchor.AnchorBurn burn,
            net.bigtai.bridge.lightclient.BridgeBlockProof proof,
            Sha256Hash sourceBlockHash, Sha256Hash txHash, long sourceChainlength) {
    }

    /** Burns selected for one anchor pass: batched regular burns plus isolated retries. */
    private record BurnPlan(List<ConfirmedBurn> regular, List<ConfirmedBurn> solo) {
        List<ConfirmedBurn> combined() {
            List<ConfirmedBurn> all = new ArrayList<>(regular);
            all.addAll(solo);
            return all;
        }
    }

    private List<LayerAnchor.AnchorBurn> collectConfirmedBurns(BlockStoreInterface store,
            long upToHeight) throws Exception {
        List<LayerAnchor.AnchorBurn> out = new ArrayList<>();
        for (ConfirmedBurn burn : collectBurnPlan(store, upToHeight, null).combined()) {
            out.add(burn.burn());
        }
        return out;
    }

    private static String burnIdentity(String vaultRef, String recipient, long amount,
            String tokenIdHex) {
        return (vaultRef == null ? "" : vaultRef.toLowerCase(java.util.Locale.ROOT))
                + "\u0000" + recipient + "\u0000" + amount + "\u0000"
                + BridgeBurnInfo.normalizeTokenId(tokenIdHex);
    }

    private static String burnIdentity(LayerAnchor.AnchorBurn burn) {
        return burnIdentity(burn.getVaultRef(), burn.getRecipient(), burn.getAmount(),
                burn.getTokenIdHex());
    }

    /**
     * Scans every confirmed CROSSTANGLE block up to {@code upToHeight} for burn
     * transactions, excluding burns already committed by any existing
     * {@link AnchorRecord} for this chain (matched by burn identity, not by the
     * height of the latest anchor). This keeps an empty anchor at a later height
     * from permanently hiding earlier confirmed burns.
     */
    private List<ConfirmedBurn> collectConfirmedBurns(BlockStoreInterface store, long upToHeight,
            List<Sha256Hash> confirmedHashes) throws Exception {
        return collectBurnPlan(store, upToHeight, confirmedHashes).combined();
    }

    /**
     * Latest review (finding 1): burn exclusion must not verify every historical
     * L0 confirmed anchor row on every post (it threw after the ninth row with a
     * burn) and must not turn an inconclusive proof fetch into "not settled".
     * Resolve only burns actually waiting to be anchored, skip rows already
     * settled locally, cache non-UNKNOWN verdicts by L0 block hash, and isolate
     * burns whose status remains UNKNOWN until a bounded retry hands them to a
     * solo anchor.
     */
    private BurnPlan collectBurnPlan(BlockStoreInterface store, long upToHeight,
            List<Sha256Hash> confirmedHashes) throws Exception {
        if (upToHeight <= 0) {
            return new BurnPlan(new ArrayList<>(), new ArrayList<>());
        }
        java.util.Set<Sha256Hash> locallySettledBlocks = new java.util.HashSet<>();
        java.util.Set<String> committed = collectLocallyCommittedBurns(store, locallySettledBlocks);
        List<ConfirmedBurn> candidates = collectIndexedBurnCandidates(store, upToHeight,
                confirmedHashes, committed);
        if (candidates.isEmpty()) {
            return new BurnPlan(new ArrayList<>(), new ArrayList<>());
        }
        boolean lightClientMode = networkParameters != null
                && networkParameters.isBridgeLightClientEnabled();
        if (!lightClientMode) {
            return new BurnPlan(candidates, new ArrayList<>());
        }
        java.util.Map<String, L0AnchorVerdict> verdicts = resolvePendingBurnVerdicts(store,
                candidates, locallySettledBlocks);
        List<ConfirmedBurn> regular = new ArrayList<>();
        List<ConfirmedBurn> solo = new ArrayList<>();
        for (ConfirmedBurn candidate : candidates) {
            String identity = burnIdentity(candidate.burn());
            L0AnchorVerdict verdict = verdicts.get(identity);
            if (verdict == L0AnchorVerdict.VERIFIED) {
                unknownBurnAttempts.remove(identity);
                continue;
            }
            if (verdict == L0AnchorVerdict.UNKNOWN) {
                int attempts = unknownBurnAttempts.merge(identity, 1, Integer::sum);
                if (attempts > MAX_UNKNOWN_BURN_HOLD_BACKS) {
                    logger.warn("L0 settled status for burn {} stayed UNKNOWN after {} attempts; "
                            + "offering it alone in a later anchor", identity, attempts);
                    solo.add(candidate);
                } else {
                    logger.warn("Holding back burn {} because its L0 settled status is UNKNOWN "
                            + "({}); other burns still anchor", identity, attempts);
                }
                continue;
            }
            unknownBurnAttempts.remove(identity);
            regular.add(candidate);
        }
        return new BurnPlan(regular, solo);
    }

    /**
     * Item 6: read the durable burn index, advance it over only the confirmed
     * blocks above its verified cursor, and return every uncommitted indexed
     * burn up to {@code upToHeight} with a fresh proof. A cursor whose block is
     * no longer confirmed (reorg) or whose reward row changed resets the index
     * so reorged burns are re-derived from the canonical branch. If a caller
     * asks for a height below the current cursor (for example a stale L0 state
     * candidate), fall back to the bounded full scan for that call without
     * moving the cursor backwards.
     */
    private List<ConfirmedBurn> collectIndexedBurnCandidates(BlockStoreInterface store,
            long upToHeight, List<Sha256Hash> confirmedHashes,
            java.util.Set<String> committed) throws Exception {
        List<IndexedBurn> indexed;
        synchronized (burnIndexLock) {
            String chainId = networkParameters == null ? "" : networkParameters.getChainId();
            BurnIndexState state = burnIndexStates.computeIfAbsent(chainId,
                    k -> new BurnIndexState());
            loadBurnIndexState(store, chainId, state);
            if (!burnCursorStillOnBranch(store, state)) {
                resetBurnIndexState(store, chainId, state);
            }
            if (state.scannedHeight < upToHeight) {
                long fromHeight = Math.max(0L, state.scannedHeight + 1L);
                List<Sha256Hash> hashes =
                        store.getBlocksInChainlengthInterval(fromHeight, upToHeight);
                scanIntoBurnIndex(store, chainId, state, hashes);
                state.scannedHeight = upToHeight;
                TXReward reward = null;
                try {
                    reward = store.getRewardConfirmedAtHeight(upToHeight);
                } catch (Exception ignoredReward) {
                    reward = null;
                }
                if (reward != null && reward.getBlockHash() != null) {
                    state.scannedBlockHash = reward.getBlockHash();
                } else if (hashes != null && !hashes.isEmpty()) {
                    List<Sha256Hash> sorted = new ArrayList<>(hashes);
                    sorted.removeIf(java.util.Objects::isNull);
                    sorted.sort(java.util.Comparator.comparing(Sha256Hash::toString));
                    state.scannedBlockHash = sorted.isEmpty() ? null
                            : sorted.get(sorted.size() - 1);
                }
                saveBurnIndexCursor(store, chainId, state);
            }
            indexed = new ArrayList<>(state.burns.values());
        }
        indexed.sort(java.util.Comparator
                .comparing((IndexedBurn b) -> b.sourceBlockHash == null ? ""
                        : b.sourceBlockHash.toString())
                .thenComparingInt(b -> b.txIndex)
                .thenComparing(b -> b.txHash == null ? "" : b.txHash.toString()));
        List<ConfirmedBurn> out = new ArrayList<>();
        for (IndexedBurn entry : indexed) {
            if (entry == null || entry.burn == null || entry.sourceBlockHash == null) {
                continue;
            }
            if (entry.sourceChainlength > 0 && entry.sourceChainlength > upToHeight) {
                continue;
            }
            boolean confirmed;
            try {
                confirmed = store.isBlockConfirmed(entry.sourceBlockHash);
            } catch (BlockStoreException unreadable) {
                // Finding 4 (2026-12-26 review): a temporary read error must
                // not look like an unconfirmed block and delete the indexed
                // burn; defer instead so the whole post retries.
                throw unreadable;
            } catch (Exception unreadable) {
                throw new BlockStoreException(
                        "burn index source block confirmation is unreadable: "
                                + entry.sourceBlockHash, unreadable);
            }
            if (!confirmed) {
                removeIndexedBurn(store, chainIdOrEmpty(), entry.txHash);
                continue;
            }
            if (committed.contains(burnIdentity(entry.burn))) {
                continue;
            }
            net.bigtai.bridge.lightclient.BridgeBlockProof proof = null;
            if (confirmedHashes != null && !confirmedHashes.isEmpty()) {
                proof = buildBurnProof(store, confirmedHashes, entry.sourceBlockHash,
                        entry.txHash, entry.txIndex);
                if (proof == null) {
                    continue;
                }
            }
            out.add(new ConfirmedBurn(entry.burn, proof, entry.sourceBlockHash, entry.txHash,
                    entry.sourceChainlength));
        }
        return out;
    }

    private String chainIdOrEmpty() {
        return networkParameters == null ? "" : networkParameters.getChainId();
    }

    private void loadBurnIndexState(BlockStoreInterface store, String chainId,
            BurnIndexState state) {
        if (state.loaded) {
            return;
        }
        state.loaded = true;
        try {
            byte[] raw = store.getPosState(BURN_INDEX_SERVICE,
                    BURN_INDEX_CURSOR_PREFIX + chainId);
            if (raw != null && raw.length > 0) {
                String[] parts = new String(raw, StandardCharsets.UTF_8).split("\\|", 2);
                state.scannedHeight = Long.parseLong(parts[0]);
                state.scannedBlockHash = parts.length > 1 && !parts[1].isEmpty()
                        ? Sha256Hash.wrap(parts[1]) : null;
            }
            java.util.Map<String, byte[]> rows = store.getPosStateByServicePrefix(
                    BURN_INDEX_SERVICE, BURN_INDEX_ENTRY_PREFIX + chainId + ":");
            if (rows != null) {
                for (byte[] value : rows.values()) {
                    IndexedBurn entry = parseIndexedBurn(value);
                    if (entry != null && entry.txHash != null) {
                        state.burns.putIfAbsent(entry.txHash.toString(), entry);
                    }
                }
            }
        } catch (Exception ignored) {
            // Minimal fixture stores may not implement durable pos_state; the
            // in-memory cursor still bounds repeated work within this service.
        }
    }

    private boolean burnCursorStillOnBranch(BlockStoreInterface store,
            BurnIndexState state) {
        if (state.scannedHeight < 0) {
            return true;
        }
        if (state.scannedHeight == 0) {
            return true;
        }
        if (state.scannedBlockHash == null) {
            return false;
        }
        try {
            TXReward reward = store.getRewardConfirmedAtHeight(state.scannedHeight);
            if (reward != null && reward.getBlockHash() != null) {
                return state.scannedBlockHash.equals(reward.getBlockHash());
            }
            return store.isBlockConfirmed(state.scannedBlockHash);
        } catch (Exception unreadable) {
            return false;
        }
    }

    private void resetBurnIndexState(BlockStoreInterface store, String chainId,
            BurnIndexState state) {
        state.scannedHeight = -1L;
        state.scannedBlockHash = null;
        state.burns.clear();
        try {
            store.deletePosState(BURN_INDEX_SERVICE, BURN_INDEX_CURSOR_PREFIX + chainId);
            java.util.Map<String, byte[]> rows = store.getPosStateByServicePrefix(
                    BURN_INDEX_SERVICE, BURN_INDEX_ENTRY_PREFIX + chainId + ":");
            if (rows != null) {
                for (String key : rows.keySet()) {
                    store.deletePosState(BURN_INDEX_SERVICE, key);
                }
            }
        } catch (Exception ignored) {
            // best effort: entries are revalidated against the branch on read
        }
    }

    private void scanIntoBurnIndex(BlockStoreInterface store, String chainId,
            BurnIndexState state, List<Sha256Hash> hashes) throws BlockStoreException {
        if (hashes == null || hashes.isEmpty()) {
            return;
        }
        List<Sha256Hash> sorted = new ArrayList<>(hashes);
        sorted.removeIf(java.util.Objects::isNull);
        sorted.sort(java.util.Comparator.comparing(Sha256Hash::toString));
        for (Sha256Hash hash : sorted) {
            if (!store.isBlockConfirmed(hash)) {
                continue;
            }
            Block block;
            try {
                block = store.get(hash);
            } catch (BlockStoreException unreadable) {
                throw unreadable;
            } catch (Exception unreadable) {
                throw new BlockStoreException(
                        "burn index block body is unreadable: " + hash, unreadable);
            }
            if (block == null) {
                // Finding 4: a missing body is missing state, not an empty
                // block. Do not advance the cursor past a height we could not
                // inspect; the next post retries from the previous cursor.
                throw new BlockStoreException(
                        "burn index block body is unavailable: " + hash);
            }
            if (block.getBlockType() != BlockType.BLOCKTYPE_CROSSTANGLE
                    || block.getTransactions() == null) {
                continue;
            }
            long sourceChainlength = chainlengthOfConfirmedBlock(store, hash, block);
            for (int txIndex = 0; txIndex < block.getTransactions().size(); txIndex++) {
                Transaction tx = block.getTransactions().get(txIndex);
                if (tx == null || !BridgeBurnInfo.DATA_CLASS.equals(tx.getDataClassName())) {
                    continue;
                }
                String key = tx.getHash() == null ? null : tx.getHash().toString();
                if (key == null || state.burns.containsKey(key)) {
                    continue;
                }
                try {
                    BridgeBurnInfo info = BridgeBurnInfo.fromBytes(tx.getData());
                    info.validate(networkParameters);
                    IndexedBurn entry = new IndexedBurn(hash, tx.getHash(), sourceChainlength,
                            info.toAnchorBurn(), txIndex);
                    state.burns.put(key, entry);
                    saveIndexedBurn(store, chainId, entry);
                } catch (Exception invalidBurn) {
                    logger.warn("Skipping invalid confirmed BridgeBurnInfo tx {} in block {}: {}",
                            tx.getHash(), hash, invalidBurn.getMessage());
                }
            }
        }
    }

    private long chainlengthOfConfirmedBlock(BlockStoreInterface store, Sha256Hash hash,
            Block block) {
        try {
            net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(hash);
            if (evaluation != null && evaluation.getChainlength() > 0) {
                return evaluation.getChainlength();
            }
        } catch (Exception ignoredEvaluation) {
            // fall through to the header height
        }
        return block == null || block.getHeight() <= 0 ? -1L : block.getHeight();
    }

    private void saveBurnIndexCursor(BlockStoreInterface store, String chainId,
            BurnIndexState state) {
        try {
            String value = state.scannedHeight + "|"
                    + (state.scannedBlockHash == null ? "" : state.scannedBlockHash.toString());
            store.savePosState(BURN_INDEX_SERVICE, BURN_INDEX_CURSOR_PREFIX + chainId,
                    value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // best effort; the in-memory cursor still bounds work in-process
        }
    }

    private void saveIndexedBurn(BlockStoreInterface store, String chainId, IndexedBurn entry) {
        try {
            String value = entry.sourceBlockHash + "|" + entry.txHash + "|"
                    + entry.sourceChainlength + "|" + entry.txIndex + "|"
                    + entry.burn.getVaultRef() + "|" + entry.burn.getRecipient() + "|"
                    + entry.burn.getAmount() + "|" + entry.burn.getTokenIdHex();
            store.savePosState(BURN_INDEX_SERVICE,
                    BURN_INDEX_ENTRY_PREFIX + chainId + ":" + entry.txHash,
                    value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // best effort
        }
    }

    private IndexedBurn parseIndexedBurn(byte[] value) {
        if (value == null || value.length == 0) {
            return null;
        }
        try {
            String[] parts = new String(value, StandardCharsets.UTF_8).split("\\|", 8);
            if (parts.length != 8) {
                return null;
            }
            LayerAnchor.AnchorBurn burn = new LayerAnchor.AnchorBurn(parts[4], parts[5],
                    Long.parseLong(parts[6]), parts[7]);
            return new IndexedBurn(Sha256Hash.wrap(parts[0]), Sha256Hash.wrap(parts[1]),
                    Long.parseLong(parts[2]), burn, Integer.parseInt(parts[3]));
        } catch (Exception malformed) {
            return null;
        }
    }

    private void removeIndexedBurn(BlockStoreInterface store, String chainId,
            Sha256Hash txHash) {
        if (txHash == null) {
            return;
        }
        try {
            synchronized (burnIndexLock) {
                BurnIndexState state = burnIndexStates.get(chainId);
                if (state != null) {
                    state.burns.remove(txHash.toString());
                }
            }
            store.deletePosState(BURN_INDEX_SERVICE,
                    BURN_INDEX_ENTRY_PREFIX + chainId + ":" + txHash);
        } catch (Exception ignored) {
            // best effort
        }
    }

    private net.bigtai.bridge.lightclient.BridgeBlockProof buildBurnProof(
            BlockStoreInterface store, List<Sha256Hash> confirmedHashes,
            Sha256Hash blockHash, Sha256Hash txHash, int txIndex) throws BlockStoreException {
        Block block = store.get(blockHash);
        if (block == null || block.getTransactions() == null
                || txIndex < 0 || txIndex >= block.getTransactions().size()
                || (txHash != null && !txHash.equals(block.getTransactions().get(txIndex).getHash()))) {
            return null;
        }
        try {
            List<Sha256Hash> leaves = new ArrayList<>(block.getTransactions().size());
            for (Transaction leafTx : block.getTransactions()) {
                leaves.add(leafTx.getWitnessHash());
            }
            net.bigtai.core.BlockMerkleProof txProof =
                    net.bigtai.core.BlockMerkleProof.build(leaves, txIndex);
            MerkleProof blockProof = MerkleProof.buildProofFor(confirmedHashes, blockHash);
            return new net.bigtai.bridge.lightclient.BridgeBlockProof(
                    block.bitcoinSerialize(), txIndex, txProof, blockProof);
        } catch (Exception missingProof) {
            return null;
        }
    }

    private java.util.Set<String> collectLocallyCommittedBurns(BlockStoreInterface store,
            java.util.Set<Sha256Hash> settledAnchorBlocks) throws BlockStoreException {
        java.util.Set<String> committed = new java.util.HashSet<>();
        String chainId = networkParameters == null ? null : networkParameters.getChainId();
        if (store == null || chainId == null || chainId.isEmpty()) {
            return committed;
        }
        synchronized (committedBurnLock) {
            CommittedBurnState state = committedBurnStates.computeIfAbsent(chainId,
                    k -> new CommittedBurnState());
            loadCommittedBurnState(store, chainId, state);
            scanCommittedAnchorRows(store, chainId, state);
            refreshTrackedBurnAnchors(store, state);
            persistCommittedBurnState(store, chainId, state);
            // F7: only CONFIRMED anchors exclude a burn. An unconfirmed local
            // anchor row (a self-anchor whose L0 post failed or was reorged)
            // stays tracked but never removes its burns from later anchors.
            for (java.util.Map.Entry<String, java.util.Set<String>> entry
                    : state.confirmedAnchors.entrySet()) {
                if (entry.getKey() != null) {
                    try {
                        settledAnchorBlocks.add(Sha256Hash.wrap(entry.getKey()));
                    } catch (Exception ignoredHash) {
                        // malformed persisted key: identity still excludes the burns
                    }
                }
                if (entry.getValue() != null) {
                    committed.addAll(entry.getValue());
                }
            }
        }
        return committed;
    }

    private static String committedBurnCursorKey(String chainId) {
        return COMMITTED_BURN_CURSOR_PREFIX + chainId;
    }

    private static String committedBurnEntryKey(String chainId, String anchorHash) {
        return COMMITTED_BURN_ENTRY_PREFIX + chainId + ":" + anchorHash;
    }

    private void loadCommittedBurnState(BlockStoreInterface store, String chainId,
            CommittedBurnState state) {
        if (state.loaded) {
            return;
        }
        state.loaded = true;
        boolean loadedFromStore = false;
        try {
            byte[] raw = store.getPosState(COMMITTED_BURN_SERVICE,
                    committedBurnCursorKey(chainId));
            if (raw != null && raw.length > 0) {
                String[] parts = new String(raw, StandardCharsets.UTF_8).split("\\|", 3);
                state.scannedHeight = Long.parseLong(parts[0]);
                state.scannedBlockHash = parts.length > 1 ? parts[1] : "";
                state.scannedFirstAnchorHash = parts.length > 2 ? parts[2] : "";
                java.util.Map<String, byte[]> rows = store.getPosStateByServicePrefix(
                        COMMITTED_BURN_SERVICE,
                        COMMITTED_BURN_ENTRY_PREFIX + chainId + ":");
                if (rows != null) {
                    String prefix = COMMITTED_BURN_ENTRY_PREFIX + chainId + ":";
                    for (java.util.Map.Entry<String, byte[]> row : rows.entrySet()) {
                        String key = row.getKey();
                        if (key == null || !key.startsWith(prefix) || row.getValue() == null) {
                            continue;
                        }
                        String anchorHash = key.substring(prefix.length());
                        String value = new String(row.getValue(), StandardCharsets.UTF_8);
                        boolean confirmed = value.startsWith("c|");
                        java.util.Set<String> identities =
                                parseCommittedIdentities(value.substring(2));
                        if (identities.isEmpty()) {
                            continue;
                        }
                        if (confirmed) {
                            state.confirmedAnchors.put(anchorHash, identities);
                        } else {
                            state.pendingAnchors.put(anchorHash, identities);
                        }
                    }
                    loadedFromStore = true;
                }
            }
        } catch (Exception unreadable) {
            logger.debug("Cannot read committed-burn index, rebuilding from anchors: {}",
                    unreadable.getMessage());
        }
        if (!loadedFromStore) {
            // First use: one bounded pagination over existing anchor rows. The
            // cursor is then persisted so later posts read only new rows.
            state.scannedHeight = -1L;
            state.scannedBlockHash = "";
        }
    }

    private static java.util.Set<String> parseCommittedIdentities(String json) {
        java.util.Set<String> identities = new java.util.LinkedHashSet<>();
        if (json == null || json.isEmpty()) {
            return identities;
        }
        try {
            List<String> parsed = Json.jsonmapper().readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {
                    });
            if (parsed != null) {
                for (String identity : parsed) {
                    if (identity != null && !identity.isEmpty()) {
                        identities.add(identity);
                    }
                }
            }
        } catch (Exception malformed) {
            // A malformed row is skipped and rebuilt from the anchor record.
        }
        return identities;
    }

    private void scanCommittedAnchorRows(BlockStoreInterface store, String chainId,
            CommittedBurnState state) throws BlockStoreException {
        // One-row probe detects a newly arrived anchor below the current
        // cursor (source-chain anchors can be persisted out of height order,
        // e.g. a late lower-height anchor after a third-party empty anchor).
        // In that case the incremental index is rebuilt once from the rows.
        String firstAnchorHash = "";
        try {
            List<AnchorRecord> firstPage =
                    store.getAnchorsByChainId(chainId, -1L, 1);
            if (firstPage != null && !firstPage.isEmpty()
                    && firstPage.get(0) != null && firstPage.get(0).getBlockHash() != null) {
                firstAnchorHash = firstPage.get(0).getBlockHash().toString();
            } else if (firstPage == null) {
                // Minimal fixture without anchor paging: keep scanning as a no-op.
                return;
            }
        } catch (Exception unreadable) {
            throw new BlockStoreException(
                    "committed-burn anchor floor is unreadable for chain " + chainId,
                    unreadable);
        }
        if (!firstAnchorHash.equals(state.scannedFirstAnchorHash)
                && (state.scannedHeight >= 0 || !state.scannedFirstAnchorHash.isEmpty())) {
            resetCommittedBurnState(state);
        }
        if (!firstAnchorHash.equals(state.scannedFirstAnchorHash)) {
            state.scannedFirstAnchorHash = firstAnchorHash;
            state.dirty = true;
        }
        long height = state.scannedHeight;
        String hash = state.scannedBlockHash == null ? "" : state.scannedBlockHash;
        java.util.Set<String> seen = new java.util.HashSet<>();
        int pages = 0;
        while (pages < 100_000) {
            List<AnchorRecord> page;
            try {
                if (height < 0) {
                    page = store.getAnchorsByChainId(chainId, -1L, COMMITTED_BURN_PAGE_SIZE);
                } else {
                    page = store.getAnchorsByChainId(chainId, height,
                            hash.isEmpty() ? null : hash, COMMITTED_BURN_PAGE_SIZE);
                }
            } catch (Exception unreadable) {
                throw new BlockStoreException(
                        "committed-burn anchor rows are unreadable for chain " + chainId,
                        unreadable);
            }
            if (page == null || page.isEmpty()) {
                break;
            }
            boolean progressed = false;
            for (AnchorRecord record : page) {
                if (record == null) {
                    continue;
                }
                String recordHash = record.getBlockHash() == null ? null
                        : record.getBlockHash().toString();
                if (recordHash != null && !seen.add(recordHash)) {
                    continue;
                }
                applyCommittedAnchorRecord(state, record);
                long recordHeight = record.getL1Height();
                if (recordHeight > height || (recordHeight == height && recordHash != null
                        && recordHash.compareTo(hash) > 0)) {
                    height = recordHeight;
                    hash = recordHash;
                    progressed = true;
                }
            }
            pages++;
            if (page.size() < COMMITTED_BURN_PAGE_SIZE || !progressed) {
                break;
            }
        }
        if (height != state.scannedHeight || !hash.equals(state.scannedBlockHash)) {
            state.scannedHeight = height;
            state.scannedBlockHash = hash;
            state.dirty = true;
        }
    }

    private void refreshTrackedBurnAnchors(BlockStoreInterface store,
            CommittedBurnState state) throws BlockStoreException {
        java.util.Set<String> tracked = new java.util.LinkedHashSet<>();
        tracked.addAll(state.confirmedAnchors.keySet());
        tracked.addAll(state.pendingAnchors.keySet());
        for (String anchorHash : tracked) {
            AnchorRecord current;
            try {
                current = store.getAnchorByBlockHash(Sha256Hash.wrap(anchorHash));
            } catch (Exception unreadable) {
                throw new BlockStoreException(
                        "anchor confirmation state is unreadable for " + anchorHash,
                        unreadable);
            }
            if (current == null) {
                removeTrackedCommittedAnchor(state, anchorHash);
            } else {
                applyCommittedAnchorRecord(state, current);
            }
        }
    }

    private void resetCommittedBurnState(CommittedBurnState state) {
        for (String anchorHash : state.confirmedAnchors.keySet()) {
            state.removedAnchors.add(anchorHash);
        }
        for (String anchorHash : state.pendingAnchors.keySet()) {
            state.removedAnchors.add(anchorHash);
        }
        state.confirmedAnchors.clear();
        state.pendingAnchors.clear();
        state.scannedHeight = -1L;
        state.scannedBlockHash = "";
        state.dirty = true;
    }

    private void applyCommittedAnchorRecord(CommittedBurnState state, AnchorRecord record) {
        if (record == null || record.getBlockHash() == null) {
            return;
        }
        String anchorHash = record.getBlockHash().toString();
        java.util.Set<String> identities = new java.util.LinkedHashSet<>();
        List<LayerAnchor.AnchorBurn> burns;
        try {
            burns = AnchorBurnList.parse(record.getBurnJson());
        } catch (Exception unparseable) {
            logger.warn("Cannot parse burnJson for anchor record {}: {}",
                    anchorHash, unparseable.getMessage());
            return;
        }
        if (burns != null) {
            for (LayerAnchor.AnchorBurn burn : burns) {
                if (burn != null) {
                    identities.add(burnIdentity(burn));
                }
            }
        }
        java.util.Set<String> previousConfirmed = state.confirmedAnchors.remove(anchorHash);
        java.util.Set<String> previousPending = state.pendingAnchors.remove(anchorHash);
        if (identities.isEmpty()) {
            if (previousConfirmed != null || previousPending != null) {
                state.dirtyAnchors.remove(anchorHash);
                state.removedAnchors.add(anchorHash);
                state.dirty = true;
            }
            return;
        }
        boolean changed;
        if (record.isConfirmed()) {
            state.confirmedAnchors.put(anchorHash, identities);
            changed = previousConfirmed == null || !identities.equals(previousConfirmed);
        } else {
            state.pendingAnchors.put(anchorHash, identities);
            changed = previousPending == null || !identities.equals(previousPending);
        }
        state.removedAnchors.remove(anchorHash);
        if (changed) {
            state.dirtyAnchors.add(anchorHash);
            state.dirty = true;
        }
    }

    private void removeTrackedCommittedAnchor(CommittedBurnState state, String anchorHash) {
        boolean removed = state.confirmedAnchors.remove(anchorHash) != null;
        removed |= state.pendingAnchors.remove(anchorHash) != null;
        if (removed) {
            state.dirtyAnchors.remove(anchorHash);
            state.removedAnchors.add(anchorHash);
            state.dirty = true;
        }
    }

    private void persistCommittedBurnState(BlockStoreInterface store, String chainId,
            CommittedBurnState state) {
        if (!state.dirty) {
            return;
        }
        try {
            String cursor = state.scannedHeight + "|"
                    + (state.scannedBlockHash == null ? "" : state.scannedBlockHash)
                    + "|" + state.scannedFirstAnchorHash;
            store.savePosState(COMMITTED_BURN_SERVICE, committedBurnCursorKey(chainId),
                    cursor.getBytes(StandardCharsets.UTF_8));
            for (String removed : state.removedAnchors) {
                store.deletePosState(COMMITTED_BURN_SERVICE,
                        committedBurnEntryKey(chainId, removed));
            }
            state.removedAnchors.clear();
            for (String anchorHash : state.dirtyAnchors) {
                java.util.Set<String> identities = state.confirmedAnchors.get(anchorHash);
                String flag = "c|";
                if (identities == null) {
                    identities = state.pendingAnchors.get(anchorHash);
                    flag = "p|";
                }
                if (identities == null) {
                    continue;
                }
                String value = flag + Json.jsonmapper().writeValueAsString(
                        new ArrayList<>(identities));
                store.savePosState(COMMITTED_BURN_SERVICE,
                        committedBurnEntryKey(chainId, anchorHash),
                        value.getBytes(StandardCharsets.UTF_8));
            }
            state.dirtyAnchors.clear();
            state.dirty = false;
        } catch (Exception ignored) {
            // best effort; the in-memory index still serves this process
        }
    }

    /**
     * Resolves the settled-on-L0 verdict per waiting burn identity. Only L0
     * confirmed rows that actually carry a waiting burn are verified; a record
     * already settled locally is skipped; the scan completion flag makes an
     * incomplete endpoint scan UNKNOWN rather than a false "not settled".
     */
    private java.util.Map<String, L0AnchorVerdict> resolvePendingBurnVerdicts(
            BlockStoreInterface store, List<ConfirmedBurn> candidates,
            java.util.Set<Sha256Hash> locallySettledAnchorBlocks) {
        java.util.Map<String, L0AnchorVerdict> verdicts = new java.util.HashMap<>();
        java.util.Set<String> pending = new java.util.HashSet<>();
        for (ConfirmedBurn candidate : candidates) {
            pending.add(burnIdentity(candidate.burn()));
        }
        if (anchorConfiguration == null || networkParameters == null) {
            return verdicts;
        }
        java.util.List<String> l0Urls = anchorConfiguration.getEffectiveL0Urls();
        if (l0Urls == null || l0Urls.isEmpty()) {
            return verdicts;
        }
        String chainId = networkParameters.getChainId();
        // Item 6: resume the L0 anchor scan from a verified local height
        // instead of height 0. A confirmed burn's source chainlength is a
        // branch fact: no anchor below it can carry that burn. When the fixture
        // has no evaluation row, the latest locally confirmed anchor height is
        // a verified floor (rows below it cannot be newer than the burn we are
        // about to anchor). This keeps work per post proportional to the new
        // anchors rather than the entire anchor history.
        long sinceHeight = 0L;
        long minSourceChainlength = Long.MAX_VALUE;
        for (ConfirmedBurn candidate : candidates) {
            if (candidate.sourceChainlength() >= 0
                    && candidate.sourceChainlength() < minSourceChainlength) {
                minSourceChainlength = candidate.sourceChainlength();
            }
        }
        if (minSourceChainlength != Long.MAX_VALUE) {
            sinceHeight = Math.max(0L, minSourceChainlength);
        } else {
            try {
                AnchorRecord latestConfirmed =
                        store.getLatestConfirmedAnchorByChainId(chainId);
                if (latestConfirmed != null) {
                    sinceHeight = Math.max(0L, latestConfirmed.getL1Height());
                }
            } catch (Exception ignoredLatest) {
                sinceHeight = 0L;
            }
        }
        L0AnchorFetcher.FetchResult fetched;
        try {
            fetched = L0AnchorFetcher.fetchAllPagesWithStatus(l0Urls, chainId, sinceHeight,
                    Json.jsonmapper());
        } catch (Exception e) {
            logger.debug("Cannot read L0 anchors for burn resolution: {}", e.getMessage());
            for (String id : pending) {
                verdicts.put(id, L0AnchorVerdict.UNKNOWN);
            }
            return verdicts;
        }
        List<AnchorRecord> rows = fetched.getRows();
        java.util.Set<Sha256Hash> confirmedBlocks = new java.util.HashSet<>();
        for (AnchorRecord row : rows) {
            if (row != null && row.getBlockHash() != null && row.isConfirmed()
                    && chainId.equals(row.getChainId())) {
                confirmedBlocks.add(row.getBlockHash());
            }
        }
        pruneL0RecordVerdictCache(confirmedBlocks, fetched.anyEndpointCompleted());

        long deadlineNanos = System.nanoTime() + L0_BURN_VERIFY_BUDGET_MS * 1_000_000L;
        int verifiedBurnRows = 0;
        java.util.Set<String> verified = new java.util.HashSet<>();
        java.util.Set<String> unknown = new java.util.HashSet<>();
        for (AnchorRecord record : rows) {
            if (record == null || record.getBlockHash() == null
                    || !chainId.equals(record.getChainId()) || !record.isConfirmed()) {
                continue;
            }
            if (locallySettledAnchorBlocks.contains(record.getBlockHash())) {
                continue;
            }
            java.util.List<LayerAnchor.AnchorBurn> rowBurns;
            try {
                rowBurns = AnchorBurnList.parse(record.getBurnJson());
            } catch (Exception parseFailure) {
                logger.debug("Cannot parse L0 anchor burnJson for {}: {}",
                        record.getBlockHash(), parseFailure.getMessage());
                continue;
            }
            java.util.Set<String> matching = new java.util.HashSet<>();
            for (LayerAnchor.AnchorBurn burn : rowBurns) {
                if (burn == null) {
                    continue;
                }
                String identity = burnIdentity(burn);
                if (pending.contains(identity)) {
                    matching.add(identity);
                }
            }
            if (matching.isEmpty()) {
                continue;
            }
            L0AnchorVerdict verdict = cachedL0Verdict(record);
            if (verdict == null) {
                if (verifiedBurnRows >= MAX_L0_BURN_ROWS_VERIFIED
                        || System.nanoTime() >= deadlineNanos) {
                    unknown.addAll(matching);
                    continue;
                }
                verifiedBurnRows++;
                verdict = verifyL0AnchorRecord(record, l0Urls, store, deadlineNanos);
                cacheL0Verdict(record, verdict);
            }
            if (verdict == L0AnchorVerdict.VERIFIED) {
                for (LayerAnchor.AnchorBurn burn : rowBurns) {
                    if (burn != null) {
                        verified.add(burnIdentity(burn));
                    }
                }
            } else if (verdict == L0AnchorVerdict.UNKNOWN) {
                logger.warn("L0 settled-status proof unavailable for chain {} block {} at height {}",
                        record.getChainId(), record.getBlockHash(), record.getL1Height());
                unknown.addAll(matching);
            }
        }
        // An incomplete scan is not a complete read: absence of a matching row
        // from one endpoint while another endpoint timed out/failed is still
        // UNKNOWN for that burn, so it is held back instead of re-embedded.
        // A matching row whose proof fetch failed is separately UNKNOWN above.
        boolean scanComplete = fetched.isComplete();
        for (String id : pending) {
            if (verified.contains(id)) {
                verdicts.put(id, L0AnchorVerdict.VERIFIED);
            } else if (unknown.contains(id) || !scanComplete) {
                verdicts.put(id, L0AnchorVerdict.UNKNOWN);
            } else {
                verdicts.put(id, L0AnchorVerdict.DISPROVED);
            }
        }
        return verdicts;
    }

    private L0AnchorVerdict cachedL0Verdict(AnchorRecord record) {
        if (record == null || record.getBlockHash() == null) {
            return null;
        }
        CachedL0Verdict cached = l0RecordVerdicts.get(record.getBlockHash());
        if (cached != null && L0AnchorFetcher.rowValueKey(record).equals(cached.rowKey())) {
            return cached.verdict();
        }
        return null;
    }

    private void cacheL0Verdict(AnchorRecord record, L0AnchorVerdict verdict) {
        if (record == null || record.getBlockHash() == null
                || verdict == null || verdict == L0AnchorVerdict.UNKNOWN) {
            return;
        }
        l0RecordVerdicts.put(record.getBlockHash(),
                new CachedL0Verdict(L0AnchorFetcher.rowValueKey(record), verdict));
    }

    /**
     * Drops cached verdicts for L0 blocks no longer reported confirmed, so a
     * reorganized-out anchor cannot suppress its burn forever. Only done when
     * at least one endpoint scan finished; an entirely failed scan is not
     * evidence of a reorg.
     */
    private void pruneL0RecordVerdictCache(java.util.Set<Sha256Hash> confirmedBlockHashes,
            boolean anyEndpointCompleted) {
        if (!anyEndpointCompleted) {
            return;
        }
        l0RecordVerdicts.keySet().removeIf(blockHash -> blockHash == null
                || !confirmedBlockHashes.contains(blockHash));
    }

    /** Fetches every decodable L0 light-client state for this source chain. */
    java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> fetchL0LightClientStates(
            java.util.List<String> l0Urls, String sourceChainId) {
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states =
                new ArrayList<>();
        for (java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> batch
                : fetchL0LightClientStateBatches(l0Urls, sourceChainId)) {
            for (net.bigtai.bridge.lightclient.BridgeLightClientState state : batch) {
                if (state != null && !states.contains(state)) {
                    states.add(state);
                }
            }
        }
        return states;
    }

    /**
     * Review fix: fetch states per endpoint, keeping endpoint identity so plan
     * selection can be fair. One endpoint can contribute at most
     * {@link #MAX_L0_STATES_PER_ENDPOINT} decoded states.
     */
    java.util.List<java.util.List<
            net.bigtai.bridge.lightclient.BridgeLightClientState>> fetchL0LightClientStateBatches(
            java.util.List<String> l0Urls, String sourceChainId) {
        java.util.List<java.util.List<
                net.bigtai.bridge.lightclient.BridgeLightClientState>> batches =
                new ArrayList<>();
        if (l0Urls == null || l0Urls.isEmpty() || sourceChainId == null) {
            return batches;
        }
        Map<String, Object> request = new HashMap<>();
        request.put("sourceChainId", sourceChainId);
        for (String base : l0Urls) {
            final java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState>
                    endpointStates = new java.util.ArrayList<>();
            try {
                // R3: prefer the bounded recent-trusted state list so an
                // orphaned checkpoint can fall back to an earlier trusted
                // state. Each endpoint is queried independently.
                BridgeHttp.postBinaryPerEndpoint(java.util.List.of(base),
                        ReqCmd.getBridgeStates.name(), request, raw -> {
                            try {
                                java.util.List<
                                        net.bigtai.bridge.lightclient.BridgeLightClientState> recent =
                                        net.bigtai.bridge.lightclient.BridgeLightClientStore
                                                .decodeStateList(raw);
                                if (recent == null || recent.isEmpty()
                                        || recent.size() > MAX_L0_STATES_PER_ENDPOINT) {
                                    return false;
                                }
                                for (net.bigtai.bridge.lightclient.BridgeLightClientState state
                                        : recent) {
                                    if (state == null
                                            || !sourceChainId.equals(state.getChainId())) {
                                        return false;
                                    }
                                }
                                endpointStates.addAll(recent);
                                return true;
                            } catch (Exception invalid) {
                                return false;
                            }
                        }, L0_PROOF_ENDPOINT_TIMEOUT_MS);
            } catch (Exception recentUnavailable) {
                // Old endpoint: fall back to the single current state format.
                try {
                    // getBridgeState answers with the dataHex binary envelope;
                    // query each endpoint independently so one lying reply
                    // cannot stop failover to an honest one.
                    net.bigtai.bridge.lightclient.BridgeLightClientState[] holder =
                            new net.bigtai.bridge.lightclient.BridgeLightClientState[1];
                    BridgeHttp.postBinaryPerEndpoint(java.util.List.of(base),
                            ReqCmd.getBridgeState.name(), request, raw -> {
                                try {
                                    net.bigtai.bridge.lightclient.BridgeLightClientState state =
                                            net.bigtai.bridge.lightclient.BridgeLightClientStore
                                                    .decode(raw);
                                    if (state == null
                                            || !sourceChainId.equals(state.getChainId())) {
                                        return false;
                                    }
                                    holder[0] = state;
                                    return true;
                                } catch (Exception invalid) {
                                    return false;
                                }
                            }, L0_PROOF_ENDPOINT_TIMEOUT_MS);
                    if (holder[0] != null) {
                        endpointStates.add(holder[0]);
                    }
                } catch (Exception singleUnavailable) {
                    logger.debug("L0 bridge state fetch failed from {}: {}",
                            base, singleUnavailable.getMessage());
                }
            }
            if (endpointStates.size() > MAX_L0_STATES_PER_ENDPOINT) {
                endpointStates.subList(MAX_L0_STATES_PER_ENDPOINT,
                        endpointStates.size()).clear();
            }
            batches.add(endpointStates);
        }
        return batches;
    }

    /** One usable L0-state -> certificate-chain -> checkpoint-fields plan. */
    static final class L0AnchorPlan {
        final net.bigtai.bridge.lightclient.BridgeLightClientState state;
        final net.bigtai.bridge.lightclient.BridgeProofService.FurthestChain furthest;
        final net.bigtai.server.service.BridgeLightClientCommitments.CheckpointFields fields;

        L0AnchorPlan(net.bigtai.bridge.lightclient.BridgeLightClientState state,
                net.bigtai.bridge.lightclient.BridgeProofService.FurthestChain furthest,
                net.bigtai.server.service.BridgeLightClientCommitments.CheckpointFields fields) {
            this.state = state;
            this.furthest = furthest;
            this.fields = fields;
        }
    }

    /**
     * N3: try each candidate L0 state against locally buildable certificates.
     * An unusable candidate (at/after the finalized epoch, unknown checkpoint,
     * over-budget chain, or unreadable boundary) is skipped so an honest later
     * endpoint can still post the anchor.
     */
    L0AnchorPlan selectL0AnchorPlan(
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> candidates,
            long finalizedEpoch, Sha256Hash finalizedCheckpoint, BlockStoreInterface store) {
        java.util.List<L0AnchorPlan> plans =
                selectL0AnchorPlans(candidates, finalizedEpoch, finalizedCheckpoint, store);
        return plans.isEmpty() ? null : plans.get(0);
    }

    /**
     * N3: return one plan for EACH distinct usable L0 state (bounded by
     * {@link #MAX_L0_ANCHOR_PLANS}). Trying only the first plan let a lying
     * endpoint advertise a genuinely built state (stale beyond L0's window, or
     * a real L1 checkpoint L0 has not yet accepted) and have L0 reject the only
     * anchor submitted while the honest state was never tried.
     */
    java.util.List<L0AnchorPlan> selectL0AnchorPlans(
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> candidates,
            long finalizedEpoch, Sha256Hash finalizedCheckpoint, BlockStoreInterface store) {
        java.util.List<java.util.List<
                net.bigtai.bridge.lightclient.BridgeLightClientState>> single = new ArrayList<>();
        single.add(candidates);
        return selectL0AnchorPlansByEndpoint(single, finalizedEpoch, finalizedCheckpoint, store);
    }

    /**
     * Review fix: build at most one plan per target checkpoint per endpoint
     * (an honest endpoint's eight historical states must not create eight
     * anchors for one checkpoint), then select round-robin across endpoints up
     * to {@link #MAX_L0_ANCHOR_PLANS}. Round-robin guarantees the honest
     * endpoint's first plan is tried even when a lying first endpoint returns
     * eight different usable checkpoints.
     */
    java.util.List<L0AnchorPlan> selectL0AnchorPlansByEndpoint(
            java.util.List<java.util.List<
                    net.bigtai.bridge.lightclient.BridgeLightClientState>> endpointCandidates,
            long finalizedEpoch, Sha256Hash finalizedCheckpoint, BlockStoreInterface store) {
        java.util.List<L0AnchorPlan> plans = new ArrayList<>();
        if (endpointCandidates == null || endpointCandidates.isEmpty()
                || networkParameters == null) {
            return plans;
        }
        java.util.List<java.util.List<L0AnchorPlan>> perEndpoint = new ArrayList<>();
        for (java.util.List<
                net.bigtai.bridge.lightclient.BridgeLightClientState> candidates
                : endpointCandidates) {
            java.util.List<L0AnchorPlan> endpointPlans = new ArrayList<>();
            if (candidates == null) {
                perEndpoint.add(endpointPlans);
                continue;
            }
            java.util.Set<String> seenStates = new java.util.HashSet<>();
            java.util.Set<String> seenTargets = new java.util.HashSet<>();
            for (net.bigtai.bridge.lightclient.BridgeLightClientState candidate : candidates) {
                if (candidate == null) {
                    continue;
                }
                String stateKey = candidate.getEpoch() + ":"
                        + (candidate.getCheckpointHash() == null ? ""
                                : candidate.getCheckpointHash().toString());
                if (!seenStates.add(stateKey)) {
                    continue;
                }
                if (finalizedEpoch < candidate.getEpoch()
                        || (finalizedEpoch == candidate.getEpoch()
                                && finalizedCheckpoint != null
                                && !finalizedCheckpoint.equals(candidate.getCheckpointHash()))) {
                    logger.debug("Skipping unusable L0 state candidate at epoch {} "
                            + "(local finalized epoch {})", candidate.getEpoch(),
                            finalizedEpoch);
                    continue;
                }
                try {
                    net.bigtai.bridge.lightclient.BridgeProofService.FurthestChain furthest =
                            net.bigtai.bridge.lightclient.BridgeProofService
                                    .buildFurthestCertificateChain(
                                            networkParameters.getChainId(), candidate.getEpoch(),
                                            candidate.getCheckpointHash(), finalizedEpoch,
                                            networkParameters, store,
                                            net.bigtai.bridge.lightclient.BridgeProofService
                                                    .MAX_CERTIFICATE_CHAIN_BYTES);
                    if (furthest == null) {
                        continue;
                    }
                    net.bigtai.server.service.BridgeLightClientCommitments.CheckpointFields fields =
                            net.bigtai.server.service.BridgeLightClientCommitments
                                    .fieldsForBoundary(store, networkParameters,
                                            furthest.getFinalizedEpoch(),
                                            furthest.getFinalizedCheckpoint());
                    if (fields == null) {
                        continue;
                    }
                    String targetKey = fields.getEpoch() + ":"
                            + fields.getCheckpointBlock() + ":"
                            + fields.getConfirmedBlocksRoot();
                    if (!seenTargets.add(targetKey)) {
                        continue;
                    }
                    endpointPlans.add(new L0AnchorPlan(candidate, furthest, fields));
                    if (endpointPlans.size() >= MAX_L0_ANCHOR_PLANS) {
                        break;
                    }
                } catch (Exception unusable) {
                    logger.debug("L0 state candidate epoch {} is unusable: {}",
                            candidate.getEpoch(), unusable.getMessage());
                }
            }
            perEndpoint.add(endpointPlans);
        }
        int maxPerEndpoint = 0;
        for (java.util.List<L0AnchorPlan> endpointPlans : perEndpoint) {
            maxPerEndpoint = Math.max(maxPerEndpoint, endpointPlans.size());
        }
        for (int round = 0; round < maxPerEndpoint && plans.size() < MAX_L0_ANCHOR_PLANS;
                round++) {
            for (java.util.List<L0AnchorPlan> endpointPlans : perEndpoint) {
                if (round < endpointPlans.size()) {
                    plans.add(endpointPlans.get(round));
                    if (plans.size() >= MAX_L0_ANCHOR_PLANS) {
                        break;
                    }
                }
            }
        }
        return plans;
    }

    /**
     * Walks the confirmed reward chain from the tip back to the cached anchor
     * point, collecting the newly confirmed block hashes (chainlength in
     * (fromHeight, upToHeight]). Returns null when the anchor point no longer
     * matches (reorg) or cannot be reached — the caller then rebuilds.
     */
    private List<Sha256Hash> collectNewSince(long fromHeight, Sha256Hash anchorHash, long upToHeight,
            BlockStoreInterface store) throws Exception {
        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        if (tip == null) {
            return null;
        }
        List<Sha256Hash> fresh = new ArrayList<>();
        Sha256Hash cursor = tip.getBlockHash();
        java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
        boolean reachedAnchor = false;
        while (cursor != null && visited.add(cursor)) {
            Block b = store.get(cursor);
            if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                break;
            }
            net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                    .parseChecked(b.getTransactions().get(0).getData());
            if (ri == null) {
                return null;
            }
            long chainlength = ri.getChainlength();
            if (chainlength > upToHeight) {
                cursor = ri.getPrevRewardHash();
                continue;
            }
            if (chainlength <= fromHeight) {
                // The cached anchor point must be the same confirmed block.
                reachedAnchor = chainlength == fromHeight && cursor.equals(anchorHash);
                break;
            }
            fresh.add(cursor);
            if (chainlength <= 1) {
                break;
            }
            cursor = ri.getPrevRewardHash();
        }
        return reachedAnchor ? fresh : null;
    }

    public void processReceivedAnchor(Block block, BlockStoreInterface store) throws Exception {
        processReceivedAnchor(block, store, null);
    }

    /**
     * N1: confirmation records an anchor against the branch states derived from
     * the confirming beacon's reward parent. A null map keeps the legacy
     * save-time/local path; in light-client confirmation the caller passes the
     * branch states (an empty map fails closed as a missing branch state instead
     * of consulting node-local history).
     */
    public void processReceivedAnchor(Block block, BlockStoreInterface store,
            java.util.Map<String, java.util.List<
                    net.bigtai.bridge.lightclient.BridgeLightClientState>> branchStatesByChain)
            throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_CROSSTANGLE) {
            return;
        }

        List<Transaction> transactions = block.getTransactions();
        if (transactions == null || transactions.isEmpty()) {
            logger.warn("CROSSTANGLE block has no transactions");
            return;
        }

        Transaction tx = transactions.get(0);
        if (!"LayerAnchor".equals(tx.getDataClassName())) {
            logger.debug("Transaction data class is not LayerAnchor, got: {}", tx.getDataClassName());
            return;
        }

        byte[] data = tx.getData();
        if (data == null) {
            logger.warn("Transaction data is null");
            return;
        }

        LayerAnchor anchor;
        try {
            // 2026-12-19 review: consensus validation (checkFull) reads the
            // CANONICAL encoding only. Accepting a legacy/JSON fallback here let
            // two nodes derive different anchors from the same bytes, so the
            // received-anchor path now uses the same decoder.
            anchor = LayerAnchor.parseCanonical(data);
        } catch (Exception e) {
            logger.warn("Ignoring CROSSTANGLE block {}: anchor is not canonical ({})",
                    block.getHashAsString(), e.getMessage());
            return;
        }
        if (branchStatesByChain != null) {
            validateAndSaveAnchor(anchor, block.getHash(),
                    branchStatesByChain.get(anchor.getChainId()), store);
        } else {
            validateAndSaveAnchor(anchor, block.getHash(), store);
        }
    }

    /**
     * Re-validates a remote {@link AnchorRecord} (as fetched from L0) before it
     * is trusted and persisted by an L1 node. Rejects records whose signature,
     * SPV proof or burn are invalid — a compromised anchor endpoint can no
     * longer inject unauthenticated "confirmed" anchors.
     */
    public boolean revalidateAnchorRecord(AnchorRecord record) {
        try {
            LayerAnchor anchor = new LayerAnchor(record.getChainId(),
                    record.getEventId() != null ? record.getEventId() : record.getChainId() + ":" + record.getL1Height(),
                    record.getL1RewardHeadHash(), record.getL1Height(), record.getConfirmedRoot(),
                    record.getSignatureHex() != null ? Utils.HEX.decode(record.getSignatureHex()) : null,
                    record.getSpvProofHex() != null ? MerkleProof.fromHex(record.getSpvProofHex()) : null,
                    null);
            anchor.setBurns(AnchorBurnList.parse(record.getBurnJson()));
            // F6: restore the FULL M-of-N signature set so revalidation checks
            // the quorum, not just the primary signature. The primary signature
            // is always included (legacy records have no signatureHexList).
            if (record.getSignatureHex() != null && !record.getSignatureHex().isEmpty()) {
                anchor.getSignatures().add(Utils.HEX.decode(record.getSignatureHex()));
            }
            if (record.getSignatureHexList() != null && !record.getSignatureHexList().isEmpty()) {
                java.util.List<String> sigHex = Json.jsonmapper().readValue(record.getSignatureHexList(),
                        new com.fasterxml.jackson.core.type.TypeReference<java.util.List<String>>() {});
                if (sigHex != null) {
                    for (String hex : sigHex) {
                        if (hex != null && !hex.isEmpty()) {
                            anchor.getSignatures().add(Utils.HEX.decode(hex));
                        }
                    }
                }
            }
            validateAnchor(anchor);
            return true;
        } catch (Exception e) {
            logger.warn("Rejected invalid remote anchor record for chain {} at height {}: {}",
                    record.getChainId(), record.getL1Height(), e.getMessage());
            return false;
        }
    }

    /**
     * Verifies that an L0 anchor record was included in a finalized L0
     * checkpoint, using only the trusted L0 light-client state and a
     * self-contained proof fetched from the (untrusted) L0 endpoint. Also
     * checks that the record's anchored data and burn list match the
     * LayerAnchor payload actually present in the proven L0 block.
     *
     * <p>F7: burn exclusion must depend on this verified inclusion proof, not
     * on the L0 endpoint's unverified "confirmed" flag.</p>
     *
     * <p>Review fix (finding 3): returns {@link L0AnchorVerdict#UNKNOWN} when
     * the proof could not be fetched/checked in time instead of collapsing a
     * fetch failure into "not settled" (which let a node re-embed an already
     * committed burn and made L0 veto every later anchor). Each endpoint gets
     * its own request timeout so a slow first endpoint cannot starve the
     * honest second one.</p>
     */
    public L0AnchorVerdict verifyL0AnchorRecord(AnchorRecord record, java.util.List<String> l0Urls,
            BlockStoreInterface store) {
        return verifyL0AnchorRecord(record, l0Urls, store,
                System.nanoTime() + L0_RECORD_VERIFY_BUDGET_MS * 1_000_000L);
    }

    /**
     * Bounded verification. {@code deadlineNanos} bounds the trusted-state
     * attempts, while each endpoint proof request has its own timeout. An
     * expired budget or failed fetch is UNKNOWN (defer), never DISPROVED.
     */
    public L0AnchorVerdict verifyL0AnchorRecord(AnchorRecord record, java.util.List<String> l0Urls,
            BlockStoreInterface store, long deadlineNanos) {
        if (record == null || record.getBlockHash() == null || l0Urls == null || l0Urls.isEmpty()) {
            return L0AnchorVerdict.UNKNOWN;
        }
        try {
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> trustedStates =
                    net.bigtai.bridge.lightclient.BridgeLightClientStore.recentTrustedStates(
                            "L0", networkParameters, store,
                            net.bigtai.bridge.lightclient.BridgeLightClientStore
                                    .MAX_RECENT_TRUSTED_STATES);
            if (trustedStates == null || trustedStates.isEmpty()) {
                return L0AnchorVerdict.UNKNOWN;
            }
            net.bigtai.bridge.lightclient.BridgeProofBundle.VerifiedLock[] verifiedHolder =
                    new net.bigtai.bridge.lightclient.BridgeProofBundle.VerifiedLock[1];
            for (net.bigtai.bridge.lightclient.BridgeLightClientState trusted : trustedStates) {
                if (System.nanoTime() >= deadlineNanos) {
                    logger.warn("L0 anchor verification budget exhausted for {}",
                            record.getBlockHash());
                    return L0AnchorVerdict.UNKNOWN;
                }
                if (trusted == null || trusted.getCheckpointHash() == null) {
                    continue;
                }
                java.util.Map<String, Object> request = new java.util.HashMap<>();
                request.put("fromEpoch", trusted.getEpoch());
                request.put("fromCheckpoint", trusted.getCheckpointHash().toString());
                request.put("targetEpoch", "latest");
                request.put("lockBlockHash", record.getBlockHash().toString());
                request.put("txIndex", 0);
                try {
                    // getBridgeProof answers with the dataHex binary envelope; the
                    // shared client verifies each endpoint reply (finalized source
                    // checkpoint and inclusion of this exact record block) and
                    // fails over to the next endpoint otherwise. Each endpoint has
                    // its own timeout (finding 3: a slow first endpoint must not
                    // consume the honest endpoint's budget).
                    net.bigtai.bridge.BridgeHttp.postBinaryPerEndpoint(l0Urls,
                            ReqCmd.getBridgeProof.name(), request, candidate -> {
                                try {
                                    net.bigtai.bridge.lightclient.BridgeProofBundle proof =
                                            net.bigtai.bridge.lightclient.BridgeProofBundle.parse(
                                                    candidate);
                                    if (!"L0".equals(proof.getSourceChainId())) {
                                        return false;
                                    }
                                    net.bigtai.bridge.lightclient.BridgeLightClientStore
                                            .verifyFinalizedChain(proof.getSourceChainId(),
                                                    proof.getCertificates(),
                                                    proof.getCheckpointEpoch(),
                                                    proof.getCheckpointHash(),
                                                    proof.getConfirmedRoot(), networkParameters, store);
                                    net.bigtai.bridge.lightclient.BridgeProofBundle.VerifiedLock verified =
                                            proof.verifyAnchorBlock(networkParameters);
                                    if (verified == null
                                            || !record.getBlockHash().equals(verified.getBlockHash())) {
                                        return false;
                                    }
                                    verifiedHolder[0] = verified;
                                    return true;
                                } catch (Exception invalid) {
                                    return false;
                                }
                            }, L0_PROOF_ENDPOINT_TIMEOUT_MS);
                    if (verifiedHolder[0] != null) {
                        break;
                    }
                } catch (Exception e) {
                    logger.debug("L0 anchor proof fetch failed from trusted epoch {}: {}",
                            trusted.getEpoch(), e.getMessage());
                }
            }
            net.bigtai.bridge.lightclient.BridgeProofBundle.VerifiedLock verified =
                    verifiedHolder[0];
            if (verified == null) {
                return L0AnchorVerdict.UNKNOWN;
            }
            // The L0 proof proves this exact block is finalized. From here a
            // mismatch means the remote record is fabricated, not unavailable.
            Block block = verified.getBlock();
            if (block == null || block.getTransactions() == null) {
                return L0AnchorVerdict.DISPROVED;
            }
            net.bigtai.bridge.LayerAnchor anchor = null;
            try {
                for (Transaction tx : block.getTransactions()) {
                    if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
                        anchor = net.bigtai.bridge.LayerAnchor.parseCanonical(tx.getData());
                        break;
                    }
                }
            } catch (Exception malformed) {
                return L0AnchorVerdict.DISPROVED;
            }
            if (anchor == null) {
                return L0AnchorVerdict.DISPROVED;
            }
            if (!java.util.Objects.equals(anchor.getChainId(), record.getChainId())
                    || !java.util.Objects.equals(anchor.getL1RewardHeadHash(),
                            record.getL1RewardHeadHash())
                    || anchor.getL1Height() != record.getL1Height()
                    || !java.util.Objects.equals(anchor.getConfirmedRoot(),
                            record.getConfirmedRoot())
                    || anchor.getCheckpointEpoch() <= 0) {
                return L0AnchorVerdict.DISPROVED;
            }
            java.util.List<LayerAnchor.AnchorBurn> anchorBurns = anchor.getBurns();
            java.util.List<LayerAnchor.AnchorBurn> recordBurns;
            try {
                recordBurns = AnchorBurnList.parse(record.getBurnJson());
            } catch (Exception malformed) {
                return L0AnchorVerdict.DISPROVED;
            }
            if (!anchorBurns.equals(recordBurns)) {
                return L0AnchorVerdict.DISPROVED;
            }
            return L0AnchorVerdict.VERIFIED;
        } catch (Exception e) {
            logger.debug("L0 anchor record verification unavailable: {}", e.getMessage());
            return L0AnchorVerdict.UNKNOWN;
        }
    }
}
