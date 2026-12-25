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

        Sha256Hash l1RewardHeadHash;
        long l1Height;
        long targetEpoch = -1L;
        Sha256Hash lightClientConfirmedRoot = null;
        java.util.List<net.bigtai.bridge.lightclient.BridgeCheckpointCertificate> certificates =
                new ArrayList<>();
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
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> l0States =
                    fetchL0LightClientStates(l0UrlsForState, networkParameters.getChainId());
            if (l0States.isEmpty()) {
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
            // posting by advertising an unusable epoch/checkpoint.
            L0AnchorPlan plan = selectL0AnchorPlan(l0States, fin.epoch(), finCheckpoint, store);
            if (plan == null) {
                logger.debug("Cannot build any bridge certificate update from L0 state candidates "
                        + "up to finalized epoch {}", fin.epoch());
                return;
            }
            certificates = plan.furthest.getCertificates();
            targetEpoch = plan.fields.getEpoch();
            l1RewardHeadHash = plan.fields.getCheckpointBlock();
            lightClientConfirmedRoot = plan.fields.getConfirmedBlocksRoot();
            try {
                l1Height = Math.multiplyExact(targetEpoch, networkParameters.getSlotsPerEpoch());
            } catch (ArithmeticException overflow) {
                logger.warn("Finalized checkpoint chainlength overflows, skipping anchor post");
                return;
            }
        } else {
            l1RewardHeadHash = maxConfirmedReward.getBlockHash();
            l1Height = maxConfirmedReward.getChainLength();
        }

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
                return;
            }
            confirmedRoot = lightClientConfirmedRoot != null
                    ? lightClientConfirmedRoot : computedRoot;
        } else {
            confirmedHashes = collectConfirmedBlockHashes(l1Height, store);
            confirmedRoot = MerkleProof.computeRoot(confirmedHashes);
        }
        MerkleProof spvProof = MerkleProof.buildProofFor(confirmedHashes, l1RewardHeadHash);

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
        java.util.List<ConfirmedBurn> confirmedBurns =
                collectConfirmedBurns(store, l1Height, confirmedHashes);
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
        // Sign with every configured key: the first becomes the primary
        // signature (legacy single-key format), the rest are appended as the
        // M-of-N quorum set (LayerAnchor.signatures).
        if (!signerKeys.isEmpty()) {
            anchor.setSignature(signerKeys.get(0).sign(anchor.canonicalDigest()).serialize());
            for (int i = 1; i < signerKeys.size(); i++) {
                anchor.addSignature(signerKeys.get(i));
            }
        }

        Block b = cacheBlockPrototypeService.getBlockPrototype(store);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);

        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        b.addTransaction(tx);

        // Permissive save: CROSSTANGLE blocks are signed cross-chain messages,
        // not fee-bearing value transfers; the strict saveBlock path (which
        // enforces input/output conservation and a fee) would reject them.
        blockSaveService.saveBlockPermissive(b, store);
        logger.info("Anchor block saved locally: {} for chain {} at height {}", b.getHashAsString(),
                anchor.getChainId(), l1Height);

        java.util.List<String> l0Urls = anchorConfiguration.getEffectiveL0Urls();
        if (!l0Urls.isEmpty()) {
            try {
                OkHttp3Util.post(AnchorConfiguration.paths(l0Urls, ReqCmd.batchBlock.name()), b.bitcoinSerialize());
                logger.info("Anchor block posted to L0: {}", b.getHashAsString());
            } catch (Exception e) {
                logger.warn("Failed to post anchor to L0 at {}: {}", l0Urls, e.getMessage());
            }
        }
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
        if (anchor.getCheckpointEpoch() < current.getEpoch()
                || (anchor.getCheckpointEpoch() == current.getEpoch()
                        && !anchor.getL1RewardHeadHash().equals(current.getCheckpointHash()))) {
            throw new BlockInvalidException(
                    "Anchor checkpoint " + anchor.getCheckpointEpoch()
                            + " must advance or confirm the L0 light-client state (current epoch "
                            + current.getEpoch() + ")");
        }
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
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states =
                net.bigtai.bridge.lightclient.BridgeLightClientStore.branchStates(
                        anchor.getChainId(), branchAnchor, networkParameters, store);
        validateNewAnchorFromStates(anchor, states, store);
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
        if (anchor.getCheckpointEpoch() < branchLatest.getEpoch()
                || (anchor.getCheckpointEpoch() == branchLatest.getEpoch()
                        && !anchor.getL1RewardHeadHash().equals(
                                branchLatest.getCheckpointHash()))) {
            throw new BlockInvalidException(
                    "Anchor checkpoint " + anchor.getCheckpointEpoch()
                            + " is behind or forks the branch light-client state (epoch "
                            + branchLatest.getEpoch() + ")");
        }
        validateAnchorInternal(anchor, store, states, true);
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
                // C1: the ONE shared verifier (recent-start window + conflict
                // rejection) used by mint, update, anchor and confirmation.
                if (enforceRecentStart) {
                    net.bigtai.bridge.lightclient.BridgeLightClientStore
                            .verifyFinalizedFromStates(anchor.getChainId(), branchStates,
                                    anchor.getCertificates(), anchor.getCheckpointEpoch(),
                                    anchor.getL1RewardHeadHash(), anchor.getConfirmedRoot(),
                                    networkParameters);
                } else {
                    net.bigtai.bridge.lightclient.BridgeLightClientStore
                            .verifyConfirmedFromStates(anchor.getChainId(), branchStates,
                                    anchor.getCertificates(), anchor.getCheckpointEpoch(),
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
        if (burn.getTokenIdHex() == null || burn.getTokenIdHex().isEmpty()) {
            throw new BlockInvalidException("Anchor burn token id is missing");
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
            net.bigtai.bridge.lightclient.BridgeBlockProof proof) {
    }

    private List<LayerAnchor.AnchorBurn> collectConfirmedBurns(BlockStoreInterface store,
            long upToHeight) throws Exception {
        List<LayerAnchor.AnchorBurn> out = new ArrayList<>();
        for (ConfirmedBurn burn : collectConfirmedBurns(store, upToHeight, null)) {
            out.add(burn.burn());
        }
        return out;
    }

    private static String burnIdentity(String vaultRef, String recipient, long amount,
            String tokenIdHex) {
        return vaultRef + "\u0000" + recipient + "\u0000" + amount + "\u0000" + tokenIdHex;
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
        if (upToHeight <= 0) {
            return new ArrayList<>();
        }
        List<Sha256Hash> hashes = store.getBlocksInChainlengthInterval(0L, upToHeight);
        if (hashes == null || hashes.isEmpty()) {
            return new ArrayList<>();
        }
        java.util.Set<String> committed = new java.util.HashSet<>();
        List<AnchorRecord> existingAnchors = store.getAllAnchors();
        if (existingAnchors != null) {
            String chainId = networkParameters.getChainId();
            for (AnchorRecord record : existingAnchors) {
                if (record == null || chainId == null || !chainId.equals(record.getChainId())) {
                    continue;
                }
                // F7: an unconfirmed local anchor row (for example a self-anchor
                // whose L0 post failed or was reorged out) must never exclude a
                // burn from later anchors.
                if (!record.isConfirmed()) {
                    continue;
                }
                try {
                    for (LayerAnchor.AnchorBurn committedBurn
                            : AnchorBurnList.parse(record.getBurnJson())) {
                        if (committedBurn != null) {
                            committed.add(burnIdentity(committedBurn));
                        }
                    }
                } catch (Exception e) {
                    logger.warn("Cannot parse burnJson for anchor record {}: {}",
                            record.getBlockHash(), e.getMessage());
                }
            }
        }
        // C1 regression: an anchor this node never stored locally (for example
        // because an earlier large anchor was rejected) may already be
        // confirmed on L0. Re-embedding its burns makes L0 veto every later
        // anchor on the repeated anchor-burn key, including new burns they
        // carry, so exclude burns from L0's confirmed anchor records too.
        committed.addAll(fetchConfirmedL0BurnIdentities(store));
        List<Sha256Hash> sorted = new ArrayList<>(hashes);
        sorted.sort(java.util.Comparator.comparing(Sha256Hash::toString));
        java.util.List<ConfirmedBurn> burns = new ArrayList<>();
        java.util.Set<String> seenTx = new java.util.HashSet<>();
        for (Sha256Hash hash : sorted) {
            if (hash == null || !store.isBlockConfirmed(hash)) {
                continue;
            }
            Block block = store.get(hash);
            if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_CROSSTANGLE
                    || block.getTransactions() == null) {
                continue;
            }
            for (Transaction tx : block.getTransactions()) {
                if (tx == null || !BridgeBurnInfo.DATA_CLASS.equals(tx.getDataClassName())) {
                    continue;
                }
                if (!seenTx.add(tx.getHash().toString())) {
                    continue;
                }
                try {
                    BridgeBurnInfo info = BridgeBurnInfo.fromBytes(tx.getData());
                    info.validate(networkParameters);
                    LayerAnchor.AnchorBurn anchorBurn = info.toAnchorBurn();
                    if (committed.contains(burnIdentity(anchorBurn))) {
                        continue;
                    }
                    net.bigtai.bridge.lightclient.BridgeBlockProof proof = null;
                    if (confirmedHashes != null && !confirmedHashes.isEmpty()) {
                        int txIndex = block.getTransactions().indexOf(tx);
                        List<Sha256Hash> leaves = new ArrayList<>(block.getTransactions().size());
                        for (Transaction leafTx : block.getTransactions()) {
                            leaves.add(leafTx.getWitnessHash());
                        }
                        net.bigtai.core.BlockMerkleProof txProof =
                                net.bigtai.core.BlockMerkleProof.build(leaves, txIndex);
                        MerkleProof blockProof = MerkleProof.buildProofFor(confirmedHashes,
                                block.getHash());
                        proof = new net.bigtai.bridge.lightclient.BridgeBlockProof(
                                block.bitcoinSerialize(), txIndex, txProof, blockProof);
                    }
                    burns.add(new ConfirmedBurn(anchorBurn, proof));
                } catch (Exception invalidBurn) {
                    logger.warn("Skipping invalid confirmed BridgeBurnInfo tx {} in block {}: {}",
                            tx.getHash(), hash, invalidBurn.getMessage());
                }
            }
        }
        return burns;
    }

    /**
     * Burns already committed by L0-confirmed anchors for this chain. The L0
     * endpoint is untrusted for acceptance, but using its confirmed anchor
     * records only to avoid repeating a burn is safe: L0 independently vetoes
     * a repeated burn anyway, so a missing/excluded burn never becomes a
     * consensus fact here.
     */
    java.util.Set<String> fetchConfirmedL0BurnIdentities(BlockStoreInterface store) {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (anchorConfiguration == null || networkParameters == null) {
            return out;
        }
        java.util.List<String> l0Urls = anchorConfiguration.getEffectiveL0Urls();
        if (l0Urls == null || l0Urls.isEmpty()) {
            return out;
        }
        String chainId = networkParameters.getChainId();
        long fromHeight = 0L;
        String fromBlockHash = null;
        java.util.Set<String> seenRows = new java.util.HashSet<>();
        try {
            for (int page = 0; page < 20; page++) {
                java.util.HashMap<String, Object> params = new java.util.HashMap<>();
                params.put("chainId", chainId);
                params.put("sinceHeight", fromHeight);
                params.put("limit", 100);
                if (fromBlockHash != null) {
                    params.put("sinceBlockHash", fromBlockHash);
                }
                byte[] resp = OkHttp3Util.post(
                        AnchorConfiguration.paths(l0Urls, ReqCmd.getAnchors.name()),
                        Json.jsonmapper().writeValueAsString(params).getBytes());
                List<AnchorRecord> rows = Json.jsonmapper().readValue(resp,
                        new com.fasterxml.jackson.core.type.TypeReference<List<AnchorRecord>>() {});
                if (rows == null || rows.isEmpty()) {
                    break;
                }
                long maxHeight = fromHeight;
                int added = 0;
                for (AnchorRecord record : rows) {
                    if (record == null || record.getBlockHash() == null
                            || !chainId.equals(record.getChainId())) {
                        continue;
                    }
                    if (record.getL1Height() > maxHeight) {
                        maxHeight = record.getL1Height();
                    }
                    String identity = record.getBlockHash().toString() + ":" + record.getL1Height();
                    if (!seenRows.add(identity)) {
                        continue;
                    }
                    added++;
                    if (!record.isConfirmed()) {
                        continue;
                    }
                    // F7: the L0 endpoint's "confirmed" claim is untrusted.
                    // Exclude a burn only when the anchor record's inclusion in
                    // a finalized L0 checkpoint is verified. On legacy
                    // (light-client disabled) chains the endpoint remains the
                    // explicit trust anchor.
                    boolean lightClientMode = networkParameters != null
                            && networkParameters.isBridgeLightClientEnabled();
                    String burnJson = record.getBurnJson();
                    boolean hasBurns = burnJson != null && !burnJson.trim().isEmpty()
                            && !"[]".equals(burnJson.trim());
                    if (lightClientMode && hasBurns
                            && !verifyL0AnchorRecord(record, l0Urls, store)) {
                        logger.warn("Ignoring unverified L0 confirmed-anchor burn claim for "
                                + "chain {} block {} at height {}", record.getChainId(),
                                record.getBlockHash(), record.getL1Height());
                        continue;
                    }
                    try {
                        for (LayerAnchor.AnchorBurn burn : AnchorBurnList.parse(record.getBurnJson())) {
                            if (burn != null) {
                                out.add(burnIdentity(burn));
                            }
                        }
                    } catch (Exception parseFailure) {
                        logger.debug("Cannot parse L0 anchor burnJson for {}: {}",
                                record.getBlockHash(), parseFailure.getMessage());
                    }
                }
                if (rows.size() < 100 || added == 0) {
                    break;
                }
                AnchorRecord last = rows.get(rows.size() - 1);
                if (last.getBlockHash() == null) {
                    break;
                }
                long nextHeight = last.getL1Height();
                String nextHash = last.getBlockHash().toString();
                if (nextHeight == fromHeight && java.util.Objects.equals(nextHash, fromBlockHash)) {
                    break;
                }
                fromHeight = nextHeight;
                fromBlockHash = nextHash;
                if (maxHeight < fromHeight) {
                    break;
                }
            }
        } catch (Exception e) {
            logger.debug("Cannot read confirmed L0 anchors for burn exclusion: {}", e.getMessage());
        }
        return out;
    }

    /** Fetches every decodable L0 light-client state for this source chain. */
    java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> fetchL0LightClientStates(
            java.util.List<String> l0Urls, String sourceChainId) {
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states =
                new ArrayList<>();
        if (l0Urls == null || l0Urls.isEmpty() || sourceChainId == null) {
            return states;
        }
        Map<String, Object> request = new HashMap<>();
        request.put("sourceChainId", sourceChainId);
        for (String base : l0Urls) {
            try {
                // getBridgeState answers with the dataHex binary envelope; query
                // each endpoint independently so one lying reply cannot stop
                // failover to an honest one.
                net.bigtai.bridge.lightclient.BridgeLightClientState[] holder =
                        new net.bigtai.bridge.lightclient.BridgeLightClientState[1];
                BridgeHttp.postBinary(java.util.List.of(base),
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
                        });
                if (holder[0] != null && !states.contains(holder[0])) {
                    states.add(holder[0]);
                }
            } catch (Exception e) {
                logger.debug("L0 bridge state fetch failed from {}: {}", base, e.getMessage());
            }
        }
        return states;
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
        if (candidates == null || candidates.isEmpty() || networkParameters == null) {
            return null;
        }
        for (net.bigtai.bridge.lightclient.BridgeLightClientState candidate : candidates) {
            if (candidate == null) {
                continue;
            }
            if (finalizedEpoch < candidate.getEpoch()
                    || (finalizedEpoch == candidate.getEpoch() && finalizedCheckpoint != null
                            && !finalizedCheckpoint.equals(candidate.getCheckpointHash()))) {
                logger.debug("Skipping unusable L0 state candidate at epoch {} "
                        + "(local finalized epoch {})", candidate.getEpoch(), finalizedEpoch);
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
                        net.bigtai.server.service.BridgeLightClientCommitments.fieldsForBoundary(
                                store, networkParameters, furthest.getFinalizedEpoch(),
                                furthest.getFinalizedCheckpoint());
                if (fields == null) {
                    continue;
                }
                return new L0AnchorPlan(candidate, furthest, fields);
            } catch (Exception unusable) {
                logger.debug("L0 state candidate epoch {} is unusable: {}",
                        candidate.getEpoch(), unusable.getMessage());
            }
        }
        return null;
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
     */
    public boolean verifyL0AnchorRecord(AnchorRecord record, java.util.List<String> l0Urls,
            BlockStoreInterface store) {
        if (record == null || record.getBlockHash() == null || l0Urls == null || l0Urls.isEmpty()) {
            return false;
        }
        try {
            net.bigtai.bridge.lightclient.BridgeLightClientState trusted =
                    net.bigtai.bridge.lightclient.BridgeLightClientStore.current(
                            "L0", networkParameters, store);
            java.util.Map<String, Object> request = new java.util.HashMap<>();
            request.put("fromEpoch", trusted.getEpoch());
            request.put("fromCheckpoint", trusted.getCheckpointHash().toString());
            request.put("targetEpoch", "latest");
            request.put("lockBlockHash", record.getBlockHash().toString());
            request.put("txIndex", 0);
            net.bigtai.bridge.lightclient.BridgeProofBundle.VerifiedLock[] verifiedHolder =
                    new net.bigtai.bridge.lightclient.BridgeProofBundle.VerifiedLock[1];
            try {
                // getBridgeProof answers with the dataHex binary envelope; the
                // shared client verifies each endpoint reply (finalized source
                // checkpoint and inclusion of this exact record block) and
                // fails over to the next endpoint otherwise.
                net.bigtai.bridge.BridgeHttp.postBinary(l0Urls,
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
                        });
            } catch (Exception e) {
                logger.debug("L0 anchor proof fetch failed: {}", e.getMessage());
                return false;
            }
            net.bigtai.bridge.lightclient.BridgeProofBundle.VerifiedLock verified =
                    verifiedHolder[0];
            if (verified == null) {
                return false;
            }
            Block block = verified.getBlock();
            if (block == null || block.getTransactions() == null) {
                return false;
            }
            net.bigtai.bridge.LayerAnchor anchor = null;
            for (Transaction tx : block.getTransactions()) {
                if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
                    anchor = net.bigtai.bridge.LayerAnchor.parseCanonical(tx.getData());
                    break;
                }
            }
            if (anchor == null) {
                return false;
            }
            if (!java.util.Objects.equals(anchor.getChainId(), record.getChainId())
                    || !java.util.Objects.equals(anchor.getL1RewardHeadHash(),
                            record.getL1RewardHeadHash())
                    || anchor.getL1Height() != record.getL1Height()
                    || !java.util.Objects.equals(anchor.getConfirmedRoot(),
                            record.getConfirmedRoot())
                    || anchor.getCheckpointEpoch() <= 0) {
                return false;
            }
            java.util.List<LayerAnchor.AnchorBurn> anchorBurns = anchor.getBurns();
            java.util.List<LayerAnchor.AnchorBurn> recordBurns =
                    AnchorBurnList.parse(record.getBurnJson());
            if (!anchorBurns.equals(recordBurns)) {
                return false;
            }
            return true;
        } catch (Exception e) {
            logger.debug("L0 anchor record verification failed: {}", e.getMessage());
            return false;
        }
    }
}
