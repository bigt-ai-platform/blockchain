package net.bigtai.bridge;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.server.service.BridgeLightClientCommitments;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;
import net.bigtai.server.service.base.ServiceBaseConfirmation;

/**
 * Layer-1 consensus validation for CROSSTANGLE blocks. On an L1 chain every
 * CROSSTANGLE block carries value (wrapped issuance, peg messages), so the
 * legacy {@code case BLOCKTYPE_CROSSTANGLE: break} no-op would leave an
 * unauthenticated zero-input mint as valid consensus.
 *
 * <p>Rules:
 * <ul>
 * <li>a transaction with inputs must conserve value PER TOKEN (no cross-token
 *     mint), correctly spend its connected UTXOs (ownership proof) and must not
 *     spend a bonded stake output,</li>
 * <li>a zero-input transaction may ONLY mint when it is an AUTHENTICATED bridge
 *     issuance: {@code dataClassName == IssueWrappedToken}, declaring this
 *     chain's id, signed by the chain's configured issuance key
 *     ({@code bridge.issuancePubKeyHex} — a dedicated key, never the L0 vault
 *     key). Data-only messages (e.g. a locally created anchor) carry no outputs
 *     and are not a mint.</li>
 * <li>a lock may only be issued ONCE: the same signed issuance wrapped in a
 *     second block is rejected at CONFIRMATION (chain-derived issued-lock
 *     table), so a replay cannot inflate the wrapped supply.</li>
 * </ul>
 */
public class L1CrosstangleHandler implements BlockTypeHandler {

    public static final String ISSUE_WRAPPED_TOKEN_DATA_CLASS = "IssueWrappedToken";
    /**
     * C2 (latest review): data-only CROSSTANGLE transaction that advances the
     * L1 light-client state of L0 across an idle gap without a mint.
     */
    public static final String BRIDGE_UPDATE_DATA_CLASS = "BridgeLightClientUpdate";

    /** Data keys carried by a wrapped issuance (the mint MUST match them exactly). */
    public static final String LOCK_BLOCK_HASH_KEY = "lockBlockHash";
    public static final String LOCK_INDEX_KEY = "lockIndex";
    public static final String LOCK_AMOUNT_KEY = "lockAmount";
    public static final String LOCK_TOKEN_ID_KEY = "lockTokenId";
    public static final String LOCK_BENEFICIARY_KEY = "lockBeneficiary";
    public static final String BRIDGE_PROOF_KEY = "bridgeProof";

    /** Chain-derived issued-lock table (pos_state): a lock may be issued at most once. */
    public static final String ISSUED_LOCK_SERVICE = "pos";
    public static final String ISSUED_LOCK_PREFIX = "issuedlock_";
    /**
     * H1: the amount/token locked by an issued lock, keyed by the same lock
     * identity, so a burn can be matched to the exact lock it redeems.
     */
    public static final String ISSUED_LOCK_INFO_PREFIX = "issuedlockinfo_";
    /** H1: chain-derived burned-vault table; a lock may be burned at most once. */
    public static final String BURN_PREFIX = "bridgeburn_";

    private static final java.util.regex.Pattern LOCK_BLOCK_HASH_PATTERN =
            java.util.regex.Pattern.compile("[0-9a-fA-F]{64}");

    /**
     * M3 (2026-12-23 review): hard caps on the M-of-N signature container so a
     * malformed payload cannot drive an allocation proportional to an
     * attacker-chosen int. A real issuance quorum is tiny.
     */
    private static final int MAX_SIGNATURES = 64;
    private static final int MAX_SIGNATURE_BYTES = 1 << 16;
    private static final int MAX_SIGNATURE_TOTAL_BYTES = 1 << 20;

    private static final Logger logger = LoggerFactory.getLogger(L1CrosstangleHandler.class);

    private final BridgeConfiguration bridgeConfiguration;
    private final NetworkParameters networkParameters;

    public L1CrosstangleHandler(BridgeConfiguration bridgeConfiguration, NetworkParameters networkParameters) {
        this.bridgeConfiguration = bridgeConfiguration;
        this.networkParameters = networkParameters;
    }

    @Override
    public SolidityState checkFull(SolidityContext ctx) {
        try {
            BlockStoreInterface branchStore = branchStore(ctx);
            validateCrosstangle(ctx.block(), branchStore, ctx.branchAnchor());
            return SolidityState.getSuccessState();
        } catch (BlockInvalidException e) {
            // Deterministic validation verdict: malformed payload, bad
            // ownership proof, value creation, replay inside one block.
            logger.warn("L1 CROSSTANGLE validation rejected for {}: {}", ctx.blockHash(), e.getMessage());
            return SolidityState.getFailState();
        } catch (VerificationException e) {
            if (e instanceof VerificationException.MissingDependencyException) {
                logger.warn("L1 CROSSTANGLE validation deferred for {}: {}", ctx.blockHash(), e.getMessage());
                return SolidityState.fromMissingCalculation(ctx.block() != null
                        ? ctx.block().getPrevBlockHash() : null);
            }
            logger.warn("L1 CROSSTANGLE validation failed for {}: {}", ctx.blockHash(), e.getMessage());
            return SolidityState.getFailState();
        } catch (net.bigtai.server.data.TransientCheckException | BlockStoreException e) {
            // A store read failure is missing chain state, not a verdict on the
            // block. Mapping it to Invalid dropped a valid CROSSTANGLE on one
            // node while peers accepted the beacons that reference it.
            logger.warn("L1 CROSSTANGLE validation deferred for {}: {}", ctx.blockHash(), e.getMessage());
            return SolidityState.fromMissingCalculation(ctx.block() != null
                    ? ctx.block().getPrevBlockHash() : null);
        } catch (Exception e) {
            logger.warn("L1 CROSSTANGLE validation failed for {}: {}", ctx.blockHash(), e.getMessage());
            return SolidityState.getFailState();
        }
    }

    /**
     * Consensus-visible token/bond reads must be branch facts, not local
     * confirmation columns. Referenced-block validation already carries the
     * confirming reward parent; direct connect validation falls back to the
     * nearest stored beacon/genesis on the candidate's DAG ancestry.
     */
    private BlockStoreInterface branchStore(SolidityContext ctx) throws BlockStoreException {
        BlockStoreInterface store = ctx.store();
        if (store == null) {
            return null;
        }
        Sha256Hash anchor = ctx.branchAnchor();
        if (anchor == null) {
            anchor = nearestStoredRewardAnchor(ctx.block(), store);
        }
        return ReferenceVerdicts.branchView(store, ctx.chainlength(), anchor, ctx.base());
    }

    private Sha256Hash nearestStoredRewardAnchor(Block block, BlockStoreInterface store)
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

    @Override
    public SolidityState checkFormal(SolidityContext ctx) {
        if (ctx.block() == null || ctx.block().getTransactions() == null
                || ctx.block().getTransactions().isEmpty()) {
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }

    /**
     * Pre-confirm replay guard (R3): a byte-identical copy of a valid signed
     * issuance wrapped in a new block re-validates in checkFull (signature and
     * chain id still hold), so the SAME L0 lock must be rejected at the
     * consensus level — at CONFIRMATION, from chain-derived state, never in
     * checkFull (a node's local view can legitimately lag the confirmed chain).
     *
     * <p>Reads the issued-lock table written by prior confirmations; if the lock
     * is already recorded by a DIFFERENT block this is a replay and the block is
     * vetoed (marked invalid, outputs never confirm). Deterministic and
     * chain-position-aligned.
     */
    @Override
    public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
        for (Transaction tx : ctx.block().getTransactions()) {
            String lock = issuanceLock(tx);
            if (lock == null) {
                continue;
            }
            byte[] existing = ctx.store().getPosState(ISSUED_LOCK_SERVICE, ISSUED_LOCK_PREFIX + lock);
            if (existing != null && !java.util.Arrays.equals(existing, ctx.blockHash().getBytes())) {
                logger.warn("L1 CROSSTANGLE issuance replay rejected for lock {} already issued by {}",
                        lock, Sha256Hash.wrap(existing));
                return false;
            }
        }
        for (Transaction tx : ctx.block().getTransactions()) {
            String burnKey = burnConflictKey(tx);
            if (burnKey == null) {
                continue;
            }
            byte[] existing = ctx.store().getPosState(ISSUED_LOCK_SERVICE, BURN_PREFIX + burnKey);
            if (existing != null && !java.util.Arrays.equals(existing, ctx.blockHash().getBytes())) {
                logger.warn("L1 CROSSTANGLE burn replay rejected for {} already confirmed by {}",
                        burnKey, Sha256Hash.wrap(existing));
                return false;
            }
        }
        return true;
    }

    /**
     * The deterministic uniqueness identity of a lock-backed issuance: one L0
     * lock may be minted once on the whole chain branch. Without this key two
     * byte-valid issuance blocks for the same lock in the SAME beacon were both
     * accepted (the pre-confirm issued-lock table is only written at confirm),
     * inflating the wrapped supply. The first accepted reference wins and later
     * copies are vetoed deterministically, exactly like a token creation.
     */
    @Override
    public String referenceConflictKey(Block block) {
        java.util.List<String> keys = referenceConflictKeys(block);
        return keys.isEmpty() ? null : keys.get(0);
    }

    @Override
    public java.util.List<String> referenceConflictKeys(Block block) {
        java.util.List<String> keys = new java.util.ArrayList<>();
        if (block == null || block.getTransactions() == null) {
            return keys;
        }
        for (Transaction tx : block.getTransactions()) {
            String lock = issuanceLock(tx);
            if (lock != null) {
                keys.add("crosstangle-lock:" + lock);
            }
            String burnKey = burnConflictKey(tx);
            if (burnKey != null) {
                keys.add(burnKey);
            }
            if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
                keys.addAll(layerAnchorConflictKeys(tx.getData()));
            }
            if (BRIDGE_UPDATE_DATA_CLASS.equals(tx.getDataClassName()) && tx.getData() != null) {
                String updateKey = lightClientUpdateConflictKey(tx.getData());
                if (updateKey != null) {
                    keys.add(updateKey);
                }
            }
        }
        return keys;
    }

    /**
     * Item 3 (2026-12-26 review): L1 self-anchors and light-client updates are
     * data-only and fee-exempt, so without a conflict identity the same valid
     * payload could be wrapped in new blocks forever (each forcing certificate
     * verification and ancestry walks). Empty anchors are unique per
     * (chainId, height); burn-carrying anchors are keyed by each burn identity
     * so distinct burns at the same height still coexist; updates are unique
     * per (source chain, target checkpoint epoch). Parsing is best-effort and
     * never verifies a signature.
     */
    static java.util.List<String> layerAnchorConflictKeys(byte[] data) {
        java.util.List<String> keys = new java.util.ArrayList<>();
        if (data == null) {
            return keys;
        }
        try {
            LayerAnchor anchor = LayerAnchor.parseCanonical(data);
            if (anchor.getChainId() == null || anchor.getChainId().isEmpty()
                    || anchor.getL1Height() < 0) {
                return keys;
            }
            java.util.List<LayerAnchor.AnchorBurn> burns = anchor.getBurns();
            if (burns == null || burns.isEmpty()) {
                keys.add(emptyAnchorConflictKey(anchor.getChainId(), anchor.getL1Height()));
            } else {
                for (LayerAnchor.AnchorBurn burn : burns) {
                    if (burn == null) {
                        continue;
                    }
                    keys.add(burnAnchorConflictKey(anchor.getChainId(), burn));
                }
            }
        } catch (Exception ignored) {
            // A malformed payload is rejected by validateLayerAnchorOnL1.
        }
        return keys;
    }

    /** Conflict key of an empty self-anchor (unique by chain id and height). */
    static String emptyAnchorConflictKey(String chainId, long l1Height) {
        return "crosstangle-anchor-empty:" + chainId + ":" + l1Height;
    }

    /**
     * Conflict key of a burn-carrying self-anchor. The burn fields are
     * normalized (lowercase vault ref and token id) so a case variant cannot
     * obtain a fresh replay key.
     */
    static String burnAnchorConflictKey(String chainId, LayerAnchor.AnchorBurn burn) {
        return "crosstangle-anchor-burn:" + chainId + ":"
                + (burn.getVaultRef() == null ? "" : burn.getVaultRef().toLowerCase(java.util.Locale.ROOT))
                + ":" + burn.getAmount() + ":"
                + BridgeBurnInfo.normalizeTokenId(burn.getTokenIdHex()) + ":"
                + burn.getRecipient();
    }

    static String lightClientUpdateConflictKey(byte[] data) {
        if (data == null) {
            return null;
        }
        try {
            net.bigtai.bridge.lightclient.BridgeLightClientUpdate update =
                    net.bigtai.bridge.lightclient.BridgeLightClientUpdate.parse(data);
            return "crosstangle-update:" + update.getSourceChainId() + ":"
                    + update.getCheckpointEpoch();
        } catch (Exception ignored) {
            // A malformed update is rejected by validateLightClientUpdate.
            return null;
        }
    }

    /**
     * Reject a replayed self-anchor/update from the branch's own accepted
     * reference summary before any certificate signature or ancestry work.
     * The summary is branch-scoped and a missing summary is a deferral, never
     * an invalid verdict.
     */
    private void rejectBranchReplay(Block block, Transaction tx, BlockStoreInterface store,
            Sha256Hash explicitBranchAnchor) throws Exception {
        if (block == null || tx == null || store == null || block.getHash() == null) {
            return;
        }
        Sha256Hash branchAnchor = ReferenceVerdicts.branchAnchorOf(store);
        if (branchAnchor == null) {
            branchAnchor = explicitBranchAnchor;
        }
        if (branchAnchor == null) {
            return;
        }
        java.util.List<String> keys = new java.util.ArrayList<>();
        if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
            keys.addAll(layerAnchorConflictKeys(tx.getData()));
        } else if (BRIDGE_UPDATE_DATA_CLASS.equals(tx.getDataClassName())
                && tx.getData() != null) {
            String updateKey = lightClientUpdateConflictKey(tx.getData());
            if (updateKey != null) {
                keys.add(updateKey);
            }
        }
        for (String key : keys) {
            Sha256Hash winner = ReferenceVerdicts.branchConflictWinner(store, branchAnchor, key);
            if (winner != null && !winner.equals(block.getHash())) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE message was already accepted by block " + winner
                                + " (conflict key " + key + ")");
            }
        }
    }

    /** H1: a burn redeems a specific lock once per branch. */
    private static String burnConflictKey(Transaction tx) {
        if (tx == null || !BridgeBurnInfo.DATA_CLASS.equals(tx.getDataClassName())
                || tx.getData() == null) {
            return null;
        }
        try {
            BridgeBurnInfo burn = BridgeBurnInfo.fromBytes(tx.getData());
            if (!BridgeBurnInfo.isCanonicalVaultRef(burn.getVaultRef())
                    || burn.getChainId() == null) {
                return null;
            }
            return "crosstangle-burn:" + burn.getChainId() + ":"
                    + burn.getVaultRef().toLowerCase(java.util.Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Records the chain-derived issued-lock state at confirmation (a lock is
     * minted at most once) and rolls it back on unconfirm so a reorg that
     * unconfirms an issuance frees the lock consistently.
     */
    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
                ctx.store());
        boolean hasLightClientProof = false;
        for (Transaction tx : ctx.block().getTransactions()) {
            if (networkParameters != null && networkParameters.isBridgeLightClientEnabled()
                    && BRIDGE_UPDATE_DATA_CLASS.equals(tx.getDataClassName())) {
                hasLightClientProof = true;
            }
            String lock = issuanceLock(tx);
            if (lock != null) {
                if (networkParameters != null && networkParameters.isBridgeLightClientEnabled()) {
                    hasLightClientProof = true;
                }
                String key = ISSUED_LOCK_PREFIX + lock;
                String infoKey = ISSUED_LOCK_INFO_PREFIX + lock;
                byte[] infoBytes = encodeIssuedLockInfo(ctx.blockHash(), tx);
                if (ctx.confirmation()) {
                    byte[] existing = ctx.store().getPosState(ISSUED_LOCK_SERVICE, key);
                    if (existing != null && !java.util.Arrays.equals(existing, ctx.blockHash().getBytes())) {
                        // A lock is minted at most once on a branch. The shared
                        // pre-confirm verdict already vetoes a replay; this is the
                        // last-line guard so a legacy/direct confirm can never
                        // overwrite the recorded issuer with a second block.
                        throw new BlockStoreException("L1 CROSSTANGLE issuance lock " + lock
                                + " is already issued by " + Sha256Hash.wrap(existing));
                    }
                    if (existing == null) {
                        ctx.store().savePosState(ISSUED_LOCK_SERVICE, key, ctx.blockHash().getBytes());
                    }
                    if (infoBytes != null) {
                        ctx.store().savePosState(ISSUED_LOCK_SERVICE, infoKey, infoBytes);
                    }
                    recordIssuedVaultMarker(ctx, tx, ctx.store());
                } else {
                    byte[] existing = ctx.store().getPosState(ISSUED_LOCK_SERVICE, key);
                    if (existing != null && java.util.Arrays.equals(existing, ctx.blockHash().getBytes())) {
                        ctx.store().deletePosState(ISSUED_LOCK_SERVICE, key);
                        ctx.store().deletePosState(ISSUED_LOCK_SERVICE, infoKey);
                    }
                    removeIssuedVaultMarker(ctx, tx, ctx.store());
                }
            }
            // H1: burn uniqueness on the branch (a vault can only be burned
            // once). The marker is written at confirmation and removed on
            // reorg so a burn from a discarded branch can be replayed.
            String burnKey = burnConflictKey(tx);
            if (burnKey != null) {
                String markerKey = BURN_PREFIX + burnKey;
                byte[] existing = ctx.store().getPosState(ISSUED_LOCK_SERVICE, markerKey);
                if (ctx.confirmation()) {
                    if (existing != null && !java.util.Arrays.equals(existing, ctx.blockHash().getBytes())) {
                        throw new BlockStoreException("L1 CROSSTANGLE burn "
                                + burnKey + " is already confirmed by "
                                + Sha256Hash.wrap(existing));
                    }
                    if (existing == null) {
                        ctx.store().savePosState(ISSUED_LOCK_SERVICE, markerKey,
                                ctx.blockHash().getBytes());
                    }
                } else if (existing != null
                        && java.util.Arrays.equals(existing, ctx.blockHash().getBytes())) {
                    ctx.store().deletePosState(ISSUED_LOCK_SERVICE, markerKey);
                }
            }
        }
        if (hasLightClientProof) {
            applyLightClientStateForBlock(ctx);
        }
    }

    /**
     * Persists the proof's verified L0 checkpoint when the issuance confirms,
     * and restores the prior state when the issuing block is reorged out.
     */
    private void applyLightClientStateForBlock(SolidityContext ctx) throws BlockStoreException {
        try {
            if (!ctx.confirmation()) {
                java.util.Set<String> rolledBack = new java.util.HashSet<>();
                for (Transaction tx : ctx.block().getTransactions()) {
                    String sourceChainId = null;
                    if (issuanceLock(tx) != null) {
                        Map<String, Object> data = readIssuanceData(tx);
                        Object rawProof = data == null ? null : data.get(BRIDGE_PROOF_KEY);
                        if (rawProof != null) {
                            net.bigtai.bridge.lightclient.BridgeProofBundle proof =
                                    net.bigtai.bridge.lightclient.BridgeProofBundle.parse(
                                            Utils.HEX.decode(rawProof.toString()));
                            sourceChainId = proof == null ? null : proof.getSourceChainId();
                        }
                    } else if (BRIDGE_UPDATE_DATA_CLASS.equals(tx.getDataClassName())
                            && tx.getData() != null) {
                        net.bigtai.bridge.lightclient.BridgeLightClientUpdate update =
                                net.bigtai.bridge.lightclient.BridgeLightClientUpdate.parse(
                                        tx.getData());
                        sourceChainId = update == null ? null : update.getSourceChainId();
                    }
                    if (sourceChainId != null && rolledBack.add(sourceChainId)) {
                        net.bigtai.bridge.lightclient.BridgeLightClientStore.rollback(
                                sourceChainId, ctx.blockHash(), ctx.store());
                    }
                }
                return;
            }
            java.util.List<ApplyCandidate> candidates = new java.util.ArrayList<>();
            for (Transaction tx : ctx.block().getTransactions()) {
                if (issuanceLock(tx) != null) {
                    Map<String, Object> data = readIssuanceData(tx);
                    if (data == null) {
                        continue;
                    }
                    Object rawProof = data.get(BRIDGE_PROOF_KEY);
                    if (rawProof == null) {
                        continue;
                    }
                    net.bigtai.bridge.lightclient.BridgeProofBundle proof =
                            net.bigtai.bridge.lightclient.BridgeProofBundle.parse(
                                    Utils.HEX.decode(rawProof.toString()));
                    if (proof != null) {
                        candidates.add(new ApplyCandidate(proof.getSourceChainId(),
                                proof.getCheckpointEpoch(), proof.getCheckpointHash(),
                                proof.getConfirmedRoot(), proof.getCertificates()));
                    }
                } else if (BRIDGE_UPDATE_DATA_CLASS.equals(tx.getDataClassName())
                        && tx.getData() != null) {
                    net.bigtai.bridge.lightclient.BridgeLightClientUpdate update =
                            net.bigtai.bridge.lightclient.BridgeLightClientUpdate.parse(
                                    tx.getData());
                    if (update != null) {
                        candidates.add(new ApplyCandidate(update.getSourceChainId(),
                                update.getCheckpointEpoch(), update.getCheckpointHash(),
                                update.getConfirmedRoot(), update.getCertificates()));
                    }
                }
            }
            // Apply older targets first so a block carrying both an update and a
            // mint (or two updates) reaches the same maximum state in any order.
            candidates.sort(java.util.Comparator
                    .comparingLong((ApplyCandidate c) -> c.checkpointEpoch)
                    .thenComparing(c -> c.checkpointHash == null ? ""
                            : c.checkpointHash.toString()));
            Sha256Hash confirmingBeacon = null;
            try {
                confirmingBeacon = ctx.confirmingBeacon();
            } catch (RuntimeException connectMode) {
                confirmingBeacon = null;
            }
            for (ApplyCandidate candidate : candidates) {
                net.bigtai.bridge.lightclient.BridgeLightClientState target;
                if (confirmingBeacon != null) {
                    Sha256Hash prev = net.bigtai.bridge.lightclient.BridgeLightClientStore
                            .previousRewardBeacon(confirmingBeacon, ctx.store());
                    java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states;
                    if (prev == null) {
                        states = net.bigtai.bridge.lightclient.BridgeLightClientStore
                                .bootstrapStates(candidate.sourceChainId, networkParameters,
                                        ctx.store());
                    } else {
                        states = net.bigtai.bridge.lightclient.BridgeLightClientStore
                                .branchIssuanceStates(candidate.sourceChainId, prev,
                                        networkParameters, ctx.store());
                    }
                    java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState>
                            trustedStarts = net.bigtai.bridge.lightclient.BridgeLightClientStore
                                    .trustedBootstraps(candidate.sourceChainId,
                                            networkParameters, ctx.store());
                    target = verifyCandidateFromBranchStates(candidate, states, trustedStarts);
                } else {
                    target = net.bigtai.bridge.lightclient.BridgeLightClientStore.verifyFinalizedChain(
                            candidate.sourceChainId, candidate.certificates,
                            candidate.checkpointEpoch, candidate.checkpointHash,
                            candidate.confirmedRoot, networkParameters, ctx.store());
                }
                net.bigtai.bridge.lightclient.BridgeLightClientState current =
                        net.bigtai.bridge.lightclient.BridgeLightClientStore.current(
                                candidate.sourceChainId, networkParameters, ctx.store());
                if (target.getEpoch() < current.getEpoch()
                        || (target.getEpoch() == current.getEpoch()
                                && target.getCheckpointHash().equals(current.getCheckpointHash()))) {
                    continue; // already at this checkpoint
                }
                net.bigtai.bridge.lightclient.BridgeLightClientStore.apply(
                        candidate.sourceChainId, target, ctx.blockHash(), ctx.store());
            }
        } catch (Exception e) {
            throw new BlockStoreException("cannot apply bridge light-client state", e);
        }
    }

    /**
     * C4: verify a mint/update against the branch-derived trusted states at
     * confirmation, exactly as validation did. Local current/history is never
     * needed, so two updates in one beacon confirm in either order.
     */
    private net.bigtai.bridge.lightclient.BridgeLightClientState verifyCandidateFromBranchStates(
            ApplyCandidate candidate,
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states,
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> trustedStarts)
            throws Exception {
        // C1: confirmation uses the exact shared verifier validation used.
        return net.bigtai.bridge.lightclient.BridgeLightClientStore
                .verifyFinalizedFromStates(candidate.sourceChainId, states, trustedStarts,
                        candidate.certificates, candidate.checkpointEpoch,
                        candidate.checkpointHash, candidate.confirmedRoot, networkParameters);
    }

    private static final class ApplyCandidate {
        final String sourceChainId;
        final long checkpointEpoch;
        final Sha256Hash checkpointHash;
        final Sha256Hash confirmedRoot;
        final java.util.List<net.bigtai.bridge.lightclient.BridgeCheckpointCertificate>
                certificates;

        ApplyCandidate(String sourceChainId, long checkpointEpoch, Sha256Hash checkpointHash,
                Sha256Hash confirmedRoot,
                java.util.List<net.bigtai.bridge.lightclient.BridgeCheckpointCertificate>
                        certificates) {
            this.sourceChainId = sourceChainId;
            this.checkpointEpoch = checkpointEpoch;
            this.checkpointHash = checkpointHash;
            this.confirmedRoot = confirmedRoot;
            this.certificates = certificates;
        }
    }

    /**
     * C-2: the node-local "issued" marker is written ONLY when the issuance
     * confirms, and is keyed to the confirming issuance block so a reorg can
     * remove exactly the marker that block wrote. Before confirmation there is
     * no marker; the next poll retries the mint.
     */
    private void recordIssuedVaultMarker(SolidityContext ctx, Transaction tx, BlockStoreInterface store)
            throws BlockStoreException {
        IssuanceRef ref = issuanceRef(tx);
        if (ref == null || ctx.blockHash() == null) {
            return;
        }
        Map<String, Object> data = readIssuanceData(tx);
        Long amount = positiveLong(data != null ? data.get(LOCK_AMOUNT_KEY) : null);
        Object token = data != null ? data.get(LOCK_TOKEN_ID_KEY) : null;
        Object beneficiary = data != null ? data.get(LOCK_BENEFICIARY_KEY) : null;
        if (amount == null || token == null || beneficiary == null) {
            return;
        }
        Sha256Hash lockHash = Sha256Hash.wrap(ref.lockBlockHash());
        net.bigtai.server.data.VaultRecord existing =
                findVaultRecord(store, ref.chainId(), lockHash, ref.lockIndex());
        if (existing != null) {
            if (ctx.blockHash().equals(existing.getPegInBlockHash())) {
                return; // already recorded by this issuance block
            }
            if (existing.getPegInBlockHash() != null) {
                return; // another block owns the marker (pre-confirm guard should precede)
            }
            // Legacy row written before confirmation rollback existed: replace
            // its identity with the confirming block so unconfirm can remove it.
            store.deleteVaultUTXO(ref.chainId(), lockHash, ref.lockIndex());
        }
        net.bigtai.server.data.VaultRecord marker = new net.bigtai.server.data.VaultRecord(
                ref.chainId(), lockHash, ref.lockIndex(), ctx.blockHash(), amount,
                token.toString(), beneficiary.toString(), true);
        store.saveVaultUTXO(marker);
    }

    /**
     * Removes the issued marker only when it was written by this exact
     * unconfirmed block. A marker owned by another (still confirmed) block is
     * never deleted by a reorg of a competing issuance.
     */
    private void removeIssuedVaultMarker(SolidityContext ctx, Transaction tx, BlockStoreInterface store)
            throws BlockStoreException {
        IssuanceRef ref = issuanceRef(tx);
        if (ref == null || ctx.blockHash() == null) {
            return;
        }
        Sha256Hash lockHash = Sha256Hash.wrap(ref.lockBlockHash());
        net.bigtai.server.data.VaultRecord existing =
                findVaultRecord(store, ref.chainId(), lockHash, ref.lockIndex());
        if (existing != null && ctx.blockHash().equals(existing.getPegInBlockHash())) {
            store.deleteVaultUTXO(ref.chainId(), lockHash, ref.lockIndex());
        }
    }

    private static net.bigtai.server.data.VaultRecord findVaultRecord(BlockStoreInterface store,
            String chainId, Sha256Hash utxoBlockHash, long utxoIndex) throws BlockStoreException {
        if (store == null) {
            return null;
        }
        for (boolean spent : new boolean[] { false, true }) {
            java.util.List<net.bigtai.server.data.VaultRecord> rows =
                    store.getVaultUTXOsByChainId(chainId, spent);
            if (rows == null) {
                continue;
            }
            for (net.bigtai.server.data.VaultRecord v : rows) {
                if (v != null && utxoBlockHash.equals(v.getUtxoBlockHash())
                        && v.getUtxoIndex() == utxoIndex) {
                    return v;
                }
            }
        }
        return null;
    }

    private void validateCrosstangle(Block block, BlockStoreInterface store,
            Sha256Hash explicitBranchAnchor) throws Exception {
        // C1/H2: a bridge message is the sole transaction in its block, so a
        // lock/burn/update/mint can never be merged with another message and a
        // proof always targets exactly one message.
        if (block.getTransactions() == null || block.getTransactions().size() != 1) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE block must contain exactly one bridge message (got "
                            + (block.getTransactions() == null ? 0 : block.getTransactions().size())
                            + ")");
        }
        java.util.Set<String> blockLocks = new java.util.HashSet<>();
        for (Transaction tx : block.getTransactions()) {
            // Item 3: reject a replayed self-anchor/update from the branch's
            // accepted conflict summary before any signature or ancestry work.
            rejectBranchReplay(block, tx, store, explicitBranchAnchor);
            // v1 bridge policy: Track B stablecoins are chain-local. Reject
            // both peg-in mints and peg-out spends here, on the L1 chain where
            // the wrapped value would be created or destroyed.
            rejectStablecoinValue(tx, store);
            if (tx.getInputs() == null || tx.getInputs().isEmpty()) {
                if (BRIDGE_UPDATE_DATA_CLASS.equals(tx.getDataClassName())) {
                    validateLightClientUpdate(tx, store);
                    continue;
                }
                if ("LayerAnchor".equals(tx.getDataClassName())) {
                    validateLayerAnchorOnL1(tx, store);
                    continue;
                }
                if (tx.getOutputs() == null || tx.getOutputs().isEmpty()) {
                    // A zero-input, zero-output message must be a KNOWN
                    // data-only bridge message (the two handled above). Any
                    // other data class would otherwise bypass consensus for
                    // free.
                    throw new BlockInvalidException(
                            "L1 CROSSTANGLE zero-input data-only message has unknown data class: "
                                    + tx.getDataClassName());
                }
                validateIssuance(tx, block, store);
                String lock = issuanceLock(tx);
                if (lock != null && !blockLocks.add(lock)) {
                    throw new BlockInvalidException(
                            "L1 CROSSTANGLE block mints the same lock twice: " + lock);
                }
            } else {
                if ("LayerAnchor".equals(tx.getDataClassName())) {
                    throw new BlockInvalidException("LayerAnchor must be a data-only CROSSTANGLE message");
                }
                if (BridgeBurnInfo.DATA_CLASS.equals(tx.getDataClassName())
                        && tx.bitcoinSerialize().length > net.bigtai.bridge.lightclient.BridgeProofService.MAX_SOURCE_MESSAGE_BYTES) {
                    throw new BlockInvalidException(
                            "BridgeBurnInfo transaction exceeds the bridge message size cap: "
                                    + tx.bitcoinSerialize().length);
                }
                validateConservation(tx, block, store);
            }
        }
    }

    /**
     * H3: an L1 LayerAnchor is the self-anchor that the L1 chain also records
     * for L0. Reject junk payloads (malformed canonical data, wrong chain,
     * missing fields, wrong height, no certificates) instead of accepting any
     * data-only message for free.
     */
    private void validateLayerAnchorOnL1(Transaction tx, BlockStoreInterface store)
            throws Exception {
        if (tx.getData() == null) {
            throw new BlockInvalidException("LayerAnchor transaction has no data payload");
        }
        if (tx.getOutputs() != null && !tx.getOutputs().isEmpty()) {
            throw new BlockInvalidException("LayerAnchor must be a data-only CROSSTANGLE message");
        }
        LayerAnchor anchor;
        try {
            anchor = LayerAnchor.parseCanonical(tx.getData());
        } catch (Exception e) {
            throw new BlockInvalidException("L1 CROSSTANGLE LayerAnchor payload is malformed", e);
        }
        if (anchor.getChainId() == null || anchor.getChainId().isEmpty()
                || (networkParameters != null
                        && !networkParameters.getChainId().equals(anchor.getChainId()))) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE LayerAnchor names another chain: " + anchor.getChainId());
        }
        if (anchor.getL1RewardHeadHash() == null || anchor.getConfirmedRoot() == null
                || anchor.getL1Height() < 0) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE LayerAnchor is missing head hash, root or height");
        }
        if (anchor.getSpvProof() == null || !anchor.getSpvProof()
                .verify(anchor.getL1RewardHeadHash(), anchor.getConfirmedRoot())) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE LayerAnchor has no valid SPV proof for its head and root");
        }
        if (anchor.getEventId() != null
                && !(anchor.getChainId() + ":" + anchor.getL1Height()).equals(anchor.getEventId())) {
            throw new BlockInvalidException("L1 CROSSTANGLE LayerAnchor eventId does not match height");
        }
        if (networkParameters != null && networkParameters.isBridgeLightClientEnabled()) {
            if (anchor.getCheckpointEpoch() <= 0 || anchor.getCertificates() == null
                    || anchor.getCertificates().isEmpty()) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE LayerAnchor is missing light-client certificates");
            }
            long slots = networkParameters.getSlotsPerEpoch();
            long expectedHeight;
            try {
                expectedHeight = Math.multiplyExact(anchor.getCheckpointEpoch(), slots);
            } catch (ArithmeticException overflow) {
                throw new BlockInvalidException("L1 CROSSTANGLE LayerAnchor height overflows");
            }
            if (anchor.getL1Height() != expectedHeight) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE LayerAnchor height " + anchor.getL1Height()
                                + " must equal checkpointEpoch * slotsPerEpoch (" + expectedHeight + ")");
            }
            for (LayerAnchor.AnchorBurn burn : anchor.getBurns()) {
                validateAnchorBurnShape(burn);
            }
            verifyLayerAnchorAgainstChain(anchor, store);
            try {
                AnchorService.validateBurnProofs(anchor, networkParameters);
            } catch (BlockInvalidException e) {
                throw e;
            } catch (Exception e) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE LayerAnchor burn proofs are invalid: "
                                + e.getMessage(), e);
            }
        }
    }

    /**
     * H3: a self-anchor recorded on this L1 chain must describe THIS chain's
     * own finalized state, not an unconstrained made-up head. Every
     * certificate link is verified against the chain's real checkpoint block,
     * confirmed-block root and active validator set, and the signatures must
     * form a chain with a finality link out of the anchor checkpoint.
     */
    private void verifyLayerAnchorAgainstChain(LayerAnchor anchor, BlockStoreInterface store)
            throws Exception {
        long slots = networkParameters.getSlotsPerEpoch();
        if (slots <= 0) {
            throw new BlockInvalidException("bridge anchor validation requires slotsPerEpoch");
        }
        // N2: every checkpoint comparison is against the block's OWN branch,
        // never this node's local confirmed-reward table (which can hold a
        // different fork). Missing ancestry defers; only a proven mismatch is
        // invalid.
        Sha256Hash branchAnchor = ReferenceVerdicts.branchAnchorOf(store);
        if (branchAnchor == null) {
            throw new VerificationException.MissingDependencyException(
                    "L1 CROSSTANGLE self-anchor branch anchor is unavailable");
        }
        long anchorEpoch = anchor.getCheckpointEpoch();
        long anchorHeight = Math.multiplyExact(anchorEpoch, slots);
        if (anchorHeight != anchor.getL1Height()) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE LayerAnchor height does not match its checkpoint epoch");
        }
        java.util.List<net.bigtai.bridge.lightclient.BridgeCheckpointCertificate> certs =
                anchor.getCertificates();
        // Structural link/finality check first so a made-up one-certificate
        // anchor fails deterministically without requiring old chain bodies.
        net.bigtai.bridge.lightclient.BridgeCheckpointCertificate first = certs.get(0);
        if (first == null || first.getPreviousCheckpointHash() == null) {
            throw new BlockInvalidException("L1 CROSSTANGLE LayerAnchor first certificate is malformed");
        }
        long cursorEpoch = first.getPreviousEpoch();
        Sha256Hash cursorCheckpoint = first.getPreviousCheckpointHash();
        boolean hasFinalityLink = false;
        for (net.bigtai.bridge.lightclient.BridgeCheckpointCertificate cert : certs) {
            if (cert == null || cert.getBlockHash() == null
                    || cert.getConfirmedBlocksRoot() == null) {
                throw new BlockInvalidException("L1 CROSSTANGLE LayerAnchor certificate is malformed");
            }
            if (!anchor.getChainId().equals(cert.getChainId())) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE LayerAnchor certificate names another chain");
            }
            if (cert.getPreviousEpoch() != cursorEpoch
                    || !cursorCheckpoint.equals(cert.getPreviousCheckpointHash())) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE LayerAnchor certificates do not form a chain");
            }
            if (cert.getEpoch() <= cert.getPreviousEpoch()) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE LayerAnchor certificate does not advance its epoch");
            }
            if (cert.getPreviousEpoch() == anchorEpoch && cert.getEpoch() == anchorEpoch + 1
                    && anchor.getL1RewardHeadHash().equals(cert.getPreviousCheckpointHash())) {
                hasFinalityLink = true;
            }
            cursorEpoch = cert.getEpoch();
            cursorCheckpoint = cert.getBlockHash();
        }
        if (!hasFinalityLink) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE LayerAnchor checkpoint epoch " + anchorEpoch
                            + " has no finality link in its certificate chain");
        }
        try {
            // The anchor's claimed checkpoint must be the chain's real
            // checkpoint block and confirmed-block root at that epoch.
            Sha256Hash actualAnchorCheckpoint = chainCheckpointAtEpoch(anchorEpoch,
                    anchor.getL1RewardHeadHash(), branchAnchor, store);
            if (!actualAnchorCheckpoint.equals(anchor.getL1RewardHeadHash())) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE LayerAnchor head is not this chain's checkpoint block");
            }
            Sha256Hash actualAnchorRoot = BridgeLightClientCommitments
                    .confirmedRootForBoundary(store, actualAnchorCheckpoint, anchorHeight);
            if (actualAnchorRoot == null) {
                throw new VerificationException.MissingDependencyException(
                        "L1 CROSSTANGLE LayerAnchor confirmed-block root is unavailable");
            }
            if (!actualAnchorRoot.equals(anchor.getConfirmedRoot())) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE LayerAnchor confirmed root does not match this chain");
            }
            long startEpoch = first.getPreviousEpoch();
            Sha256Hash startCheckpoint = chainCheckpointAtEpoch(startEpoch,
                    first.getPreviousCheckpointHash(), branchAnchor, store);
            Sha256Hash startRoot = startEpoch == 0 ? Sha256Hash.ZERO_HASH
                    : BridgeLightClientCommitments.confirmedRootForBoundary(store,
                            startCheckpoint, Math.multiplyExact(startEpoch, slots));
            if (startRoot == null) {
                throw new VerificationException.MissingDependencyException(
                        "L1 CROSSTANGLE LayerAnchor start checkpoint root is unavailable");
            }
            net.bigtai.bridge.lightclient.ValidatorSetSnapshot startSet =
                    chainValidatorSetAt(startEpoch, startCheckpoint, store);
            net.bigtai.bridge.lightclient.BridgeLightClientState state =
                    new net.bigtai.bridge.lightclient.BridgeLightClientState(
                            anchor.getChainId(), startEpoch, startCheckpoint, startRoot, startSet);
            for (net.bigtai.bridge.lightclient.BridgeCheckpointCertificate cert : certs) {
                long targetEpoch = cert.getEpoch();
                long targetHeight = Math.multiplyExact(targetEpoch, slots);
                Sha256Hash actualTarget = chainCheckpointAtEpoch(targetEpoch,
                        cert.getBlockHash(), branchAnchor, store);
                if (!actualTarget.equals(cert.getBlockHash())) {
                    throw new BlockInvalidException(
                            "L1 CROSSTANGLE LayerAnchor certificate target is not this chain's checkpoint");
                }
                Sha256Hash actualTargetRoot = BridgeLightClientCommitments
                        .confirmedRootForBoundary(store, actualTarget, targetHeight);
                if (actualTargetRoot == null) {
                    throw new VerificationException.MissingDependencyException(
                            "L1 CROSSTANGLE LayerAnchor certificate checkpoint root is unavailable");
                }
                if (!actualTargetRoot.equals(cert.getConfirmedBlocksRoot())) {
                    throw new BlockInvalidException(
                            "L1 CROSSTANGLE LayerAnchor certificate committed root does not match this chain");
                }
                net.bigtai.bridge.lightclient.ValidatorSetSnapshot actualNextSet =
                        chainValidatorSetAt(targetEpoch, actualTarget, store);
                if (!actualNextSet.getHash().equals(cert.getNextValidatorSetHash())) {
                    throw new BlockInvalidException(
                            "L1 CROSSTANGLE LayerAnchor certificate validator set does not match this chain");
                }
                if (cert.getNextValidatorSet() != null
                        && !cert.getNextValidatorSet().equals(actualNextSet)) {
                    throw new BlockInvalidException(
                            "L1 CROSSTANGLE LayerAnchor carries a forged validator set");
                }
                state = net.bigtai.bridge.lightclient.BridgeCheckpointVerifier
                        .advance(state, cert);
            }
        } catch (BlockInvalidException | VerificationException e) {
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new VerificationException.MissingDependencyException(
                    "L1 CROSSTANGLE LayerAnchor chain data is unavailable: " + e.getMessage());
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw new VerificationException.MissingDependencyException(
                    "L1 CROSSTANGLE LayerAnchor chain data is unavailable: " + e.getMessage());
        } catch (Exception e) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE LayerAnchor verification failed: " + e.getMessage(), e);
        }
    }

    private Sha256Hash chainCheckpointAtEpoch(long epoch, Sha256Hash candidate,
            Sha256Hash branchAnchor, BlockStoreInterface store) throws Exception {
        long slots = networkParameters.getSlotsPerEpoch();
        long chainlength = Math.multiplyExact(epoch, slots);
        if (epoch == 0) {
            // N2: the genesis checkpoint is a chain constant, never this
            // node's mutable confirmed-reward row at height 0.
            return net.bigtai.core.UtilGeneseBlock.createGenesis(networkParameters).getHash();
        }
        Sha256Hash onBranch = rewardHashAtChainlengthOnBranch(chainlength, branchAnchor, epoch,
                store);
        if (candidate != null && !candidate.equals(onBranch)) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE checkpoint at epoch " + epoch
                            + " is not this chain's checkpoint block on the branch");
        }
        return onBranch;
    }

    /**
     * Walks the branch's own reward ancestry from its anchor down to
     * {@code chainlength}. The step is read from the block header when present
     * and from the durable {@code txreward} row otherwise, so a fullpruned node
     * does not defer forever on a boundary it deliberately pruned. A missing
     * durable row defers; a chainlength that does not reach the target is the
     * caller's proven mismatch.
     */
    private Sha256Hash rewardHashAtChainlengthOnBranch(long chainlength,
            Sha256Hash branchAnchor, long epoch, BlockStoreInterface store) throws Exception {
        if (branchAnchor == null) {
            throw new VerificationException.MissingDependencyException(
                    "reward ancestry anchor unavailable for epoch " + epoch);
        }
        Sha256Hash cursor = branchAnchor;
        java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
        while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor) && visited.add(cursor)) {
            // F2 (2026-12-26 review): durable reward step (block header or
            // txreward row), so archive and fullpruned stores agree.
            net.bigtai.server.service.base.SettlementReferences.RewardStep step;
            try {
                step = net.bigtai.server.service.base.SettlementReferences
                        .rewardStep(cursor, store);
            } catch (VerificationException.MissingDependencyException missing) {
                throw new VerificationException.MissingDependencyException(
                        "reward ancestry block unavailable at epoch " + epoch + ": " + cursor);
            } catch (BlockStoreException unreadable) {
                throw new VerificationException.MissingDependencyException(
                        "reward ancestry block unreadable at epoch " + epoch + ": "
                                + unreadable.getMessage());
            }
            if (step.terminal()) {
                throw new BlockInvalidException(
                        "reward ancestry ends at genesis before checkpoint epoch " + epoch);
            }
            if (step.chainlength() == chainlength) {
                return cursor;
            }
            if (step.chainlength() < chainlength) {
                throw new BlockInvalidException(
                        "reward ancestry at chainlength " + step.chainlength()
                                + " does not reach checkpoint epoch " + epoch
                                + " (chainlength " + chainlength + ")");
            }
            cursor = step.prevRewardHash();
        }
        throw new VerificationException.MissingDependencyException(
                "reward ancestry is incomplete before checkpoint epoch " + epoch);
    }

    private net.bigtai.bridge.lightclient.ValidatorSetSnapshot chainValidatorSetAt(long epoch,
            Sha256Hash checkpointHash, BlockStoreInterface store) throws Exception {
        long slots = networkParameters.getSlotsPerEpoch();
        long chainlength = Math.multiplyExact(epoch, slots);
        java.util.List<net.bigtai.core.StakeRecord> active;
        net.bigtai.core.RewardInfo committedInfo = null;
        if (epoch == 0) {
            active = net.bigtai.bridge.lightclient.BridgeProofService
                    .genesisActiveValidators(store, networkParameters);
            if (active == null || active.isEmpty()) {
                net.bigtai.bridge.lightclient.BridgeLightClientState boot =
                        net.bigtai.bridge.lightclient.BridgeLightClientStore.genesisBootstrap(
                                networkParameters, networkParameters.getChainId());
                if (boot != null && boot.getValidatorSet() != null) {
                    return boot.getValidatorSet();
                }
            }
        } else {
            Block boundary;
            try {
                boundary = store.get(checkpointHash);
            } catch (BlockStoreException e) {
                throw new VerificationException.MissingDependencyException(
                        "checkpoint block unreadable at epoch " + epoch + ": " + e.getMessage());
            }
            Sha256Hash prevRewardHash;
            if (boundary != null) {
                if (boundary.getTransactions() == null || boundary.getTransactions().isEmpty()
                        || boundary.getTransactions().get(0) == null
                        || boundary.getTransactions().get(0).getData() == null) {
                    throw new BlockInvalidException(
                            "checkpoint header is unreadable at epoch " + epoch);
                }
                net.bigtai.core.RewardInfo info;
                try {
                    info = new net.bigtai.core.RewardInfo()
                            .parseChecked(boundary.getTransactions().get(0).getData());
                } catch (Exception unreadableHeader) {
                    throw new BlockInvalidException(
                            "checkpoint header is unreadable at epoch " + epoch,
                            unreadableHeader);
                }
                if (info == null || info.getPrevRewardHash() == null) {
                    throw new BlockInvalidException(
                            "checkpoint header is unreadable at epoch " + epoch);
                }
                committedInfo = info;
                prevRewardHash = info.getPrevRewardHash();
            } else {
                // F2 (2026-12-26 review): the checkpoint body was pruned.
                // Reconstruct the reward parent from the durable txreward row so
                // archive and fullpruned stores reach the same verdict. Missing
                // durable rows defer.
                try {
                    long storedLength = store.getRewardChainLength(checkpointHash);
                    if (storedLength < 0) {
                        throw new VerificationException.MissingDependencyException(
                                "checkpoint reward row unavailable at epoch " + epoch
                                        + ": " + checkpointHash);
                    }
                    if (storedLength != chainlength) {
                        throw new BlockInvalidException(
                                "checkpoint reward row at epoch " + epoch
                                        + " is at chainlength " + storedLength
                                        + ", not " + chainlength);
                    }
                    prevRewardHash = store.getRewardPrevBlockHash(checkpointHash);
                } catch (BlockStoreException e) {
                    throw new VerificationException.MissingDependencyException(
                            "checkpoint reward row unreadable at epoch " + epoch + ": "
                                    + e.getMessage());
                }
                if (prevRewardHash == null) {
                    throw new VerificationException.MissingDependencyException(
                            "checkpoint reward link unavailable at epoch " + epoch + ": "
                                    + checkpointHash);
                }
            }
            try {
                active = BridgeLightClientCommitments.activeValidatorsForBoundary(
                        store, epoch, prevRewardHash, chainlength);
            } catch (BlockStoreException e) {
                throw new VerificationException.MissingDependencyException(
                        "checkpoint validator set unreadable at epoch " + epoch + ": "
                                + e.getMessage());
            } catch (net.bigtai.server.data.TransientCheckException e) {
                throw new VerificationException.MissingDependencyException(
                        "checkpoint validator set unavailable at epoch " + epoch + ": "
                                + e.getMessage());
            }
        }
        if (active == null || active.isEmpty()) {
            throw new BlockInvalidException(
                    "no active validator set for checkpoint epoch " + epoch);
        }
        if (active.size() > net.bigtai.bridge.lightclient.ValidatorSetSnapshot.MAX_VALIDATORS) {
            throw new BlockInvalidException(
                    "chain has " + active.size() + " active validators at checkpoint epoch "
                            + epoch + ", exceeding the shared bridge light-client maximum of "
                            + net.bigtai.bridge.lightclient.ValidatorSetSnapshot.MAX_VALIDATORS);
        }
        net.bigtai.bridge.lightclient.ValidatorSetSnapshot snapshot =
                net.bigtai.bridge.lightclient.ValidatorSetSnapshot.fromStakeRecords(active);
        if (committedInfo != null && committedInfo.getValidatorSetHash() != null
                && !committedInfo.getValidatorSetHash().equals(snapshot.getHash())) {
            throw new BlockInvalidException(
                    "checkpoint validator set does not match its committed hash at epoch "
                            + epoch);
        }
        return snapshot;
    }

    /**
     * F4 (2026-12-26 review): true when {@code prevOut} pays any genesis-fixed
     * bridge vault script. Pure function of the genesis-fixed script map.
     */
    private boolean isGenesisVaultScript(UTXO prevOut) {
        if (prevOut == null || networkParameters == null
                || networkParameters.getBridgeVaultScripts() == null) {
            return false;
        }
        String scriptHex;
        if (prevOut.getScript() != null) {
            scriptHex = Utils.HEX.encode(prevOut.getScript().getProgram());
        } else {
            scriptHex = prevOut.getScriptHex();
        }
        if (scriptHex == null) {
            return false;
        }
        String normalized = scriptHex.trim().toLowerCase(java.util.Locale.ROOT);
        for (String vault : networkParameters.getBridgeVaultScripts().values()) {
            if (vault != null
                    && normalized.equals(vault.trim().toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private void validateAnchorBurnShape(LayerAnchor.AnchorBurn burn) throws BlockInvalidException {
        if (burn == null || burn.getAmount() <= 0 || burn.getRecipient() == null
                || burn.getRecipient().isEmpty()
                || !BridgeBurnInfo.isCanonicalTokenId(burn.getTokenIdHex())
                || !BridgeBurnInfo.isCanonicalVaultRef(burn.getVaultRef())) {
            throw new BlockInvalidException("L1 CROSSTANGLE LayerAnchor has a malformed burn");
        }
        try {
            net.bigtai.core.Address.fromBase58(networkParameters, burn.getRecipient());
        } catch (Exception e) {
            throw new BlockInvalidException("L1 CROSSTANGLE LayerAnchor burn recipient is invalid", e);
        }
    }

    private void rejectStablecoinValue(Transaction tx, BlockStoreInterface store) throws Exception {
        for (TransactionOutput out : tx.getOutputs()) {
            rejectStablecoinToken(out.getValue().getTokenid(), store);
        }
        for (TransactionInput in : tx.getInputs()) {
            UTXO utxo = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                    in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
            if (utxo != null && utxo.getValue() != null) {
                rejectStablecoinToken(utxo.getValue().getTokenid(), store);
            }
        }
    }

    private void rejectStablecoinToken(byte[] tokenid, BlockStoreInterface store) throws Exception {
        if (tokenid == null) {
            return;
        }
        String hex = Utils.HEX.encode(tokenid);
        if (NetworkParameters.BIGT_AI_TOKENID_STRING.equals(hex)) {
            return;
        }
        Token token = StablecoinPolicySupport.latestToken(store, hex);
        if (token != null && StablecoinPolicySupport.isStablecoinToken(token)) {
            throw new BlockInvalidException("Track B stablecoin cannot cross the bridge: " + hex);
        }
    }

    /**
     * A zero-input transaction creates value from nothing, so it is only valid
     * as an AUTHENTICATED bridge issuance: it must declare this chain's id and
     * carry a signature by the chain's dedicated issuance key over the
     * transaction hash (which covers the outputs, the declared chain id and the
     * L0 lock reference). Data-only messages (no outputs) are not a mint and
     * pass.
     *
     * <p>LOCK-BACKED BINDING: a mint must declare the EXACT L0 vault lock it
     * claims to back ({@code lockAmount}, {@code lockTokenId},
     * {@code lockBeneficiary}) and the (single) output must match that declared
     * lock in amount, token id AND recipient. This is deterministic on the block
     * data (the declaration is signature-covered), so every node enforces it:
     * an issuance can never mint more, in a different token, or to a different
     * address than the lock it names — the mint is bound 1:1 to a specific L0
     * vault lock. It is the L1 consensus side of the invariant
     * {@code wrapped supply == locked L0 collateral}.
     */
    private void validateIssuance(Transaction tx, Block block, BlockStoreInterface store)
            throws Exception {
        if (tx.getOutputs() == null || tx.getOutputs().isEmpty()) {
            // A data-only transaction is not a mint, but a zero-output
            // IssueWrappedToken is a malformed issuance: reject it explicitly
            // so it can never be mistaken for a lock-backed mint.
            if (ISSUE_WRAPPED_TOKEN_DATA_CLASS.equals(tx.getDataClassName())) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE issuance must have exactly one output (the lock-backed mint)");
            }
            // Known data-only classes (BridgeLightClientUpdate, LayerAnchor)
            // are dispatched before this method. Anything else with no output
            // is an unknown free message, not a protocol payload.
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE zero-input message has unknown data class: "
                            + tx.getDataClassName());
        }
        if (!ISSUE_WRAPPED_TOKEN_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE zero-input tx creates value without authenticated bridge issuance");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
        Object declaredChain = data.get("chainId");
        if (declaredChain == null || !networkParameters.getChainId().equals(declaredChain.toString())) {
            throw new BlockInvalidException("L1 CROSSTANGLE issuance declares chain " + declaredChain
                    + " but this is chain " + networkParameters.getChainId());
        }
        // Enabled chains authenticate issuance through the L0 light-client
        // proof below; the legacy node-local/genesis issuance key authority is
        // retired there. Disabled test/legacy chains keep the old rule.
        if (networkParameters == null || !networkParameters.isBridgeLightClientEnabled()) {
            byte[] signature = tx.getDataSignature();
            if (signature == null || signature.length == 0) {
                throw new BlockInvalidException("L1 CROSSTANGLE issuance is not signed");
            }

            // C2: the genesis-fixed chain rule always wins over node-local
            // bridge.issuance* configuration. Every validator then agrees on the
            // authorized key set and M-of-N threshold from consensus parameters.
            java.util.List<String> chainPubKeyHexList = networkParameters != null
                    ? networkParameters.getIssuanceChainPubKeys(networkParameters.getChainId())
                    : java.util.Collections.emptyList();
            if (chainPubKeyHexList != null && !chainPubKeyHexList.isEmpty()) {
                verifyIssuanceQuorum(signature, chainPubKeyHexList,
                        networkParameters.getIssuanceChainSignersRequired(), tx);
            } else {
                // R4: a DEDICATED issuance key, never the L0 vault key — the vault
                // key must only live on L0 (it signs peg-out releases). Single-key
                // (legacy) or M-of-N: with a configured public-key list, the mint
                // must carry a quorum of DISTINCT authorized signatures over the
                // transaction hash.
                java.util.List<String> pubKeyHexList = bridgeConfiguration == null ? null
                        : bridgeConfiguration.getIssuancePubKeyHexList();
                if (pubKeyHexList != null && !pubKeyHexList.isEmpty()) {
                    verifyIssuanceQuorum(signature, pubKeyHexList,
                            bridgeConfiguration.getIssuanceM(), tx);
                } else {
                    String issuancePubKeyHex = bridgeConfiguration == null ? null
                            : bridgeConfiguration.getIssuancePubKeyHex();
                    if (issuancePubKeyHex == null || issuancePubKeyHex.isEmpty()) {
                        throw new BlockInvalidException(
                                "L1 CROSSTANGLE issuance cannot be authenticated: bridge.issuancePubKeyHex is not configured");
                    }
                    PQKey issuanceKey = PQKey.fromPublicOnly(Utils.HEX.decode(issuancePubKeyHex));
                    if (!PQScriptUtils.verifyPQ(issuanceKey.getPublicKeyBytes(), signature, tx.getHash())) {
                        throw new BlockInvalidException(
                                "L1 CROSSTANGLE issuance signature does not verify under the chain's issuance key");
                    }
                }
            }
        }

        // LOCK-BACKED BINDING: a mint must declare the exact L0 lock it backs and
        // pay that lock's beneficiary with EXACTLY the lock's amount and token.
        // Without this, an issuance-key holder could mint wrapped BIG out of thin
        // air (a fabricated or oversized lock reference) and then burn it to drain
        // a real BIG vault on L0.
        Object lockBlockHash = data.get(LOCK_BLOCK_HASH_KEY);
        Object lockIndex = data.get(LOCK_INDEX_KEY);
        Object lockAmount = data.get(LOCK_AMOUNT_KEY);
        Object lockTokenId = data.get(LOCK_TOKEN_ID_KEY);
        Object lockBeneficiary = data.get(LOCK_BENEFICIARY_KEY);
        if (lockBlockHash == null || lockIndex == null || lockAmount == null || lockTokenId == null
                || lockBeneficiary == null) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE issuance must declare lockBlockHash, lockIndex, lockAmount, "
                            + "lockTokenId and lockBeneficiary (the L0 vault lock it claims to back)");
        }
        if (canonicalLockBlockHash(lockBlockHash) == null) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE issuance lockBlockHash is not a canonical 64-hex hash: "
                            + lockBlockHash);
        }
        if (canonicalLockIndex(lockIndex) == null) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE issuance lockIndex must be a non-negative integer: " + lockIndex);
        }
        Long declaredAmount = positiveLong(lockAmount);
        if (declaredAmount == null) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE issuance lockAmount must be a positive integer: " + lockAmount);
        }
        if (tx.getOutputs().size() != 1) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE issuance must have exactly one output (the lock-backed mint)");
        }
        TransactionOutput out = tx.getOutput(0);
        if (out.getValue().getValue().compareTo(java.math.BigInteger.valueOf(declaredAmount)) != 0) {
            throw new BlockInvalidException("L1 CROSSTANGLE issuance mint amount " + out.getValue().getValue()
                    + " does not match the declared lock amount " + declaredAmount);
        }
        if (!Utils.HEX.encode(out.getValue().getTokenid()).equals(lockTokenId.toString())) {
            throw new BlockInvalidException("L1 CROSSTANGLE issuance mints token "
                    + Utils.HEX.encode(out.getValue().getTokenid()) + " but the lock holds " + lockTokenId);
        }
        Script beneficiaryScript = ScriptBuilder.createOutputScript(
                Address.fromBase58(networkParameters, lockBeneficiary.toString()));
        if (!java.util.Arrays.equals(beneficiaryScript.getProgram(), out.getScriptPubKey().getProgram())) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE issuance mint recipient does not match the declared lock beneficiary "
                            + lockBeneficiary);
        }
        if (issuanceLock(tx) == null) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE issuance has no canonical lock reference");
        }
        // C1 (2026-12-26 review): the genesis-committed carry-over lock list is
        // consensus. Every node rejects a mint of any listed lock, carried or
        // consumed, regardless of any node-local replay file.
        if (networkParameters != null) {
            net.bigtai.core.BridgeGenesisLock genesisLock = networkParameters
                    .getBridgeGenesisLock(
                            Sha256Hash.wrap(canonicalLockBlockHash(lockBlockHash)),
                            canonicalLockIndex(lockIndex));
            if (genesisLock != null) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE issuance lock " + genesisLock.outpoint()
                                + " is " + (genesisLock.isConsumed() ? "consumed"
                                        : "carried") + " in the genesis lock list");
            }
        }
        if (networkParameters != null && networkParameters.isBridgeLightClientEnabled()) {
            validateLightClientProof(tx, data, store);
        }
    }

    /**
     * Consensus-side proof that the declared L0 lock is in a finalized L0
     * checkpoint signed by the previous checkpoint's supermajority. The L1
     * verification uses only its own checked/boosted light-client state and
     * the self-contained proof; no trusted endpoint or fixed issuance key.
     */
    private void validateLightClientProof(Transaction tx, Map<String, Object> data,
            BlockStoreInterface store) throws Exception {
        Object rawProof = data.get(BRIDGE_PROOF_KEY);
        if (rawProof == null) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE light-client issuance is missing bridgeProof");
        }
        net.bigtai.bridge.lightclient.BridgeProofBundle proof;
        try {
            proof = net.bigtai.bridge.lightclient.BridgeProofBundle.parse(
                    Utils.HEX.decode(rawProof.toString()));
        } catch (Exception e) {
            throw new BlockInvalidException("L1 CROSSTANGLE bridgeProof is malformed", e);
        }
        if (!"L0".equals(proof.getSourceChainId())) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE bridgeProof must originate from the L0 chain");
        }
        if (proof.getCheckpointEpoch() <= 0) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE bridgeProof does not name a finalized checkpoint epoch");
        }
        // C5: derive the trusted L0 light-client states from this block's own
        // branch (confirmed issuances) rather than this node's mutable current
        // row, so nodes at different local states reach the same verdict.
        // Missing branch data propagates as a deferral.
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> branchStates = null;
        Sha256Hash branchAnchor = net.bigtai.server.service.base.ReferenceVerdicts
                .branchAnchorOf(store);
        if (branchAnchor == null) {
            // Consensus validation must not fall back to node-local history: a
            // node whose local state diverges would mark a valid block Invalid.
            throw new VerificationException.MissingDependencyException(
                    "L1 CROSSTANGLE light-client issuance has no branch anchor");
        }
        branchStates = net.bigtai.bridge.lightclient.BridgeLightClientStore
                .branchIssuanceStates(proof.getSourceChainId(), branchAnchor,
                        networkParameters, store);
        try {
            // C1: the lock's checkpoint E must be FINAL, not merely justified:
            // the chain must carry a supermajority link out of E.
            if (branchStates != null) {
                java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState>
                        trustedStarts = net.bigtai.bridge.lightclient.BridgeLightClientStore
                                .trustedBootstraps(proof.getSourceChainId(),
                                        networkParameters, store);
                // C1: the ONE shared verifier (recent-start window + conflict
                // rejection), not a per-call historical start lookup.
                net.bigtai.bridge.lightclient.BridgeLightClientStore
                        .verifyFinalizedFromStates(proof.getSourceChainId(), branchStates,
                                trustedStarts, proof.getCertificates(),
                                proof.getCheckpointEpoch(),
                                proof.getCheckpointHash(), proof.getConfirmedRoot(),
                                networkParameters);
            } else {
                net.bigtai.bridge.lightclient.BridgeLightClientStore.verifyFinalizedChain(
                        proof.getSourceChainId(), proof.getCertificates(),
                        proof.getCheckpointEpoch(), proof.getCheckpointHash(),
                        proof.getConfirmedRoot(), networkParameters, store);
            }
        } catch (Exception e) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE bridgeProof certificate chain is invalid: " + e.getMessage(), e);
        }
        Object declaredBlock = data.get(LOCK_BLOCK_HASH_KEY);
        Sha256Hash declaredBlockHash = null;
        try {
            declaredBlockHash = Sha256Hash.wrap(declaredBlock.toString());
        } catch (Exception e) {
            throw new BlockInvalidException("L1 CROSSTANGLE lockBlockHash is malformed");
        }
        net.bigtai.bridge.lightclient.BridgeProofBundle.VerifiedLock verified =
                proof.verifyBlock(networkParameters);
        if (verified == null) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE bridgeProof block/transaction inclusion is invalid");
        }
        if (!declaredBlockHash.equals(verified.getBlockHash())) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE lockBlockHash does not match the proven lock block");
        }
        Transaction lockTx = verified.getTransaction();
        if (lockTx == null || lockTx.getInputs() == null || lockTx.getInputs().isEmpty()
                || lockTx.getOutputs() == null || lockTx.getOutputs().isEmpty()) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE proven lock transaction is not a vault lock");
        }
        // H2: L0 consensus and BridgeService.validatePegIn only record/redeem a
        // one-input, one-vault-output lock at index 0. A multi-input/output
        // lock or a non-zero lockIndex has no L0 VaultRecord (and its burn
        // vaultRef must end in :0), so it must never mint on L1.
        if (lockTx.getInputs().size() != 1 || lockTx.getOutputs().size() != 1) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE proven lock must have exactly one input and one vault output");
        }
        Long lockIndex = canonicalLockIndex(data.get(LOCK_INDEX_KEY));
        if (lockIndex == null || lockIndex != 0L) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE lockIndex must be 0 (the single vault output)");
        }
        Long lockAmount = positiveLong(data.get(LOCK_AMOUNT_KEY));
        Object lockToken = data.get(LOCK_TOKEN_ID_KEY);
        TransactionOutput vaultOut = lockTx.getOutput(0);
        if (lockAmount == null || lockToken == null
                || vaultOut.getValue() == null
                || vaultOut.getValue().getValue().compareTo(java.math.BigInteger.valueOf(lockAmount)) != 0
                || !Utils.HEX.encode(vaultOut.getValue().getTokenid())
                        .equalsIgnoreCase(lockToken.toString())) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE proven lock output does not match the declared lock amount/token");
        }
        String vaultScriptHex = networkParameters.getBridgeVaultScripts() == null ? null
                : networkParameters.getBridgeVaultScripts().get(networkParameters.getChainId());
        if (vaultScriptHex == null
                || !Utils.HEX.encode(vaultOut.getScriptPubKey().getProgram())
                        .equalsIgnoreCase(vaultScriptHex.trim())) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE proven lock output does not pay the genesis-fixed vault");
        }
        String beneficiary = data.get(LOCK_BENEFICIARY_KEY) == null ? null
                : data.get(LOCK_BENEFICIARY_KEY).toString();
        if (beneficiary == null || lockTx.getToAddressInSubtangle() == null
                || !java.util.Arrays.equals(lockTx.getToAddressInSubtangle(),
                        Address.fromBase58(networkParameters, beneficiary).getHash160())) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE proven lock beneficiary does not match the declared beneficiary");
        }
        String lockClass = lockTx.getDataClassName();
        if (lockClass != null && !lockClass.isEmpty() && !"PegInInfo".equals(lockClass)) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE proven lock transaction is not a PegInInfo lock");
        }
        String lockChain = null;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> lockData = Json.jsonmapper()
                    .readValue(lockTx.getData(), Map.class);
            lockChain = lockData == null || lockData.get("chainId") == null ? null
                    : lockData.get("chainId").toString();
        } catch (Exception e) {
            throw new BlockInvalidException("L1 CROSSTANGLE proven lock payload is malformed", e);
        }
        if (lockChain == null || !networkParameters.getChainId().equals(lockChain)) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE proven lock declares another destination chain");
        }
    }

    /**
     * C2 (latest review): a standalone light-client update is a data-only
     * transaction carrying a finality certificate chain for L0. It must
     * extend a trusted branch state and strictly advance it.
     */
    private void validateLightClientUpdate(Transaction tx, BlockStoreInterface store)
            throws Exception {
        if (networkParameters == null || !networkParameters.isBridgeLightClientEnabled()) {
            return;
        }
        if (tx.getOutputs() != null && !tx.getOutputs().isEmpty()) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE bridge update must be a data-only transaction");
        }
        net.bigtai.bridge.lightclient.BridgeLightClientUpdate update;
        try {
            update = net.bigtai.bridge.lightclient.BridgeLightClientUpdate.parse(tx.getData());
        } catch (Exception e) {
            throw new BlockInvalidException("L1 CROSSTANGLE bridge update is malformed", e);
        }
        if (!"L0".equals(update.getSourceChainId())) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE bridge update must originate from the L0 chain");
        }
        if (update.getCheckpointEpoch() <= 0) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE bridge update does not name a finalized checkpoint epoch");
        }
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> branchStates = null;
        Sha256Hash branchAnchor = ReferenceVerdicts.branchAnchorOf(store);
        if (branchAnchor == null) {
            throw new VerificationException.MissingDependencyException(
                    "L1 CROSSTANGLE light-client update has no branch anchor");
        }
        branchStates = net.bigtai.bridge.lightclient.BridgeLightClientStore
                .branchIssuanceStates(update.getSourceChainId(), branchAnchor,
                        networkParameters, store);
        try {
            net.bigtai.bridge.lightclient.BridgeLightClientState target;
            if (branchStates != null) {
                // F3: validation must use the exact shared verifier confirmation
                // uses (recent-start window + branch conflict rejection). Calling
                // verifyFinalizedFrom here accepted an update that confirmation
                // then rejected, blocking its beacon.
                java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState>
                        trustedStarts = net.bigtai.bridge.lightclient.BridgeLightClientStore
                                .trustedBootstraps(update.getSourceChainId(),
                                        networkParameters, store);
                target = net.bigtai.bridge.lightclient.BridgeLightClientStore
                        .verifyFinalizedFromStates(update.getSourceChainId(), branchStates,
                                trustedStarts, update.getCertificates(),
                                update.getCheckpointEpoch(), update.getCheckpointHash(),
                                update.getConfirmedRoot(), networkParameters);
                net.bigtai.bridge.lightclient.BridgeLightClientState branchLatest =
                        branchStates.get(branchStates.size() - 1);
                if (target.getEpoch() <= branchLatest.getEpoch()) {
                    throw new BlockInvalidException(
                            "L1 CROSSTANGLE bridge update does not advance the branch state");
                }
            } else {
                target = net.bigtai.bridge.lightclient.BridgeLightClientStore.verifyFinalizedChain(
                        update.getSourceChainId(), update.getCertificates(),
                        update.getCheckpointEpoch(), update.getCheckpointHash(),
                        update.getConfirmedRoot(), networkParameters, store);
                net.bigtai.bridge.lightclient.BridgeLightClientState current =
                        net.bigtai.bridge.lightclient.BridgeLightClientStore.current(
                                update.getSourceChainId(), networkParameters, store);
                if (target.getEpoch() <= current.getEpoch()) {
                    throw new BlockInvalidException(
                            "L1 CROSSTANGLE bridge update does not advance the light-client state");
                }
            }
        } catch (BlockInvalidException e) {
            throw e;
        } catch (Exception e) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE bridge update certificate chain is invalid: "
                            + e.getMessage(), e);
        }
    }

    /** Encodes an M-of-N issuance signature set as a length-prefixed container. */
    public static byte[] encodeSignatureList(java.util.List<byte[]> signatures) throws Exception {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream dos = new java.io.DataOutputStream(baos);
        dos.writeInt(signatures.size());
        for (byte[] s : signatures) {
            dos.writeInt(s.length);
            dos.write(s);
        }
        dos.flush();
        return baos.toByteArray();
    }

    /** Decodes an M-of-N issuance signature container back into a signature list. */
    public static java.util.List<byte[]> decodeSignatureList(byte[] container) throws Exception {
        if (container == null) {
            throw new IOException("issuance signature container is null");
        }
        java.io.DataInputStream dis = new java.io.DataInputStream(new java.io.ByteArrayInputStream(container));
        int count = dis.readInt();
        if (count < 0 || count > MAX_SIGNATURES) {
            throw new IOException("invalid issuance signature count " + count);
        }
        if (count > dis.available() / Integer.BYTES) {
            throw new IOException("issuance signature container is truncated (count " + count + ")");
        }
        java.util.List<byte[]> out = new java.util.ArrayList<>(count);
        int totalBytes = 0;
        for (int i = 0; i < count; i++) {
            int len = dis.readInt();
            if (len < 0 || len > MAX_SIGNATURE_BYTES || len > dis.available()) {
                throw new IOException("invalid issuance signature length " + len);
            }
            if (len > MAX_SIGNATURE_TOTAL_BYTES - totalBytes) {
                throw new IOException("issuance signature container exceeds total size limit");
            }
            totalBytes += len;
            byte[] s = new byte[len];
            dis.readFully(s);
            out.add(s);
        }
        return out;
    }

    /** Verifies an M-of-N issuance: at least {@code required} DISTINCT authorized keys signed. */
    private void verifyIssuanceQuorum(byte[] signature, java.util.List<String> pubKeyHexList, int required,
            Transaction tx) throws Exception {
        // 1-of-1 genesis-fixed rule: the legacy single-key payload (a raw
        // signature) is valid, and a 1-element quorum container from a node
        // configured with issuancePubKeyHexList is also accepted.
        if (pubKeyHexList.size() == 1 && required == 1) {
            PQKey key = PQKey.fromPublicOnly(Utils.HEX.decode(pubKeyHexList.get(0)));
            if (PQScriptUtils.verifyPQ(key.getPublicKeyBytes(), signature, tx.getHash())) {
                return;
            }
        }
        java.util.List<byte[]> sigs;
        try {
            sigs = decodeSignatureList(signature);
        } catch (Exception e) {
            throw new BlockInvalidException("L1 CROSSTANGLE issuance signature list is malformed");
        }
        java.util.Set<String> matched = new java.util.HashSet<>();
        for (String keyHex : pubKeyHexList) {
            PQKey key = PQKey.fromPublicOnly(Utils.HEX.decode(keyHex));
            for (byte[] s : sigs) {
                if (PQScriptUtils.verifyPQ(key.getPublicKeyBytes(), s, tx.getHash())) {
                    matched.add(Utils.HEX.encode(key.getPublicKeyBytes()));
                    break;
                }
            }
        }
        if (matched.size() < required) {
            throw new BlockInvalidException("L1 CROSSTANGLE issuance signature quorum not met: "
                    + matched.size() + " of " + required + " distinct authorized keys");
        }
    }

    /**
     * The consensus dedup key of an issuance transaction ({@code chainId:
     * lockBlockHash:lockIndex}), or null when the tx is not a lock-backed
     * issuance. The signature covers this data (it is inside tx.getHash()), so
     * a forger cannot alter the declared lock reference.
     */
    public static String issuanceLock(Transaction tx) {
        IssuanceRef ref = issuanceRef(tx);
        if (ref == null) {
            return null;
        }
        return issuedLockKey(ref.chainId(), Sha256Hash.wrap(ref.lockBlockHash()), ref.lockIndex());
    }

    /**
     * The single canonical lock identity used by validation, pre-confirm and
     * reference-conflict resolution: {@code chainId:lowercase64hex:index}.
     */
    public static String issuedLockKey(String chainId, Sha256Hash lockBlockHash, long lockIndex) {
        if (chainId == null || lockBlockHash == null || lockIndex < 0) {
            return null;
        }
        return chainId + ":" + lockBlockHash.toString().toLowerCase(java.util.Locale.ROOT) + ":" + lockIndex;
    }

    /** Parsed lock reference shared by validation and replay identity. */
    record IssuanceRef(String chainId, String lockBlockHash, long lockIndex) {
    }

    private static IssuanceRef issuanceRef(Transaction tx) {
        if (tx.getInputs() != null && !tx.getInputs().isEmpty()) {
            return null;
        }
        // A lock-backed issuance is a MINT: it must create at least one output
        // (validation requires exactly one). A zero-output data message must
        // never reserve an L0 lock identity, or an unsigned poison message
        // could veto the legitimate issuance for that lock forever.
        if (tx.getOutputs() == null || tx.getOutputs().isEmpty()) {
            return null;
        }
        if (!ISSUE_WRAPPED_TOKEN_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return null;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
            Object chainId = data.get("chainId");
            String lockBlockHash = canonicalLockBlockHash(data.get(LOCK_BLOCK_HASH_KEY));
            Long lockIndex = canonicalLockIndex(data.get(LOCK_INDEX_KEY));
            if (chainId == null || lockBlockHash == null || lockIndex == null) {
                return null;
            }
            return new IssuanceRef(chainId.toString(), lockBlockHash, lockIndex);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readIssuanceData(Transaction tx) {
        if (tx == null || tx.getData() == null) {
            return null;
        }
        try {
            return Json.jsonmapper().readValue(tx.getData(), Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    static String canonicalLockBlockHash(Object raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.toString().trim();
        if (!LOCK_BLOCK_HASH_PATTERN.matcher(value).matches()) {
            return null;
        }
        return value.toLowerCase(java.util.Locale.ROOT);
    }

    static Long canonicalLockIndex(Object raw) {
        Long value = integralLong(raw);
        return value != null && value >= 0 ? value : null;
    }

    static Long positiveLong(Object raw) {
        Long value = integralLong(raw);
        return value != null && value > 0 ? value : null;
    }

    private static Long integralLong(Object raw) {
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof java.math.BigInteger) {
            java.math.BigInteger value = (java.math.BigInteger) raw;
            if (value.bitLength() > 63) {
                return null;
            }
            return value.longValue();
        }
        if (raw instanceof java.math.BigDecimal) {
            try {
                return ((java.math.BigDecimal) raw).longValueExact();
            } catch (ArithmeticException nonIntegral) {
                return null;
            }
        }
        return null;
    }

    /**
     * A transaction with inputs must conserve value PER TOKEN and prove
     * ownership of every input (no cross-token mint, no spending of another
     * owner's funds, no moving of bonded stake).
     */
    private void validateConservation(Transaction tx, Block txBlock, BlockStoreInterface store) throws Exception {
        BridgeBurnInfo burn = parseBridgeBurn(tx);
        Map<String, Coin> valueIn = new HashMap<>();
        Map<String, Coin> valueOut = new HashMap<>();
        java.util.Set<String> spentOutpoints = new java.util.HashSet<>();
        for (int j = 0; j < tx.getInputs().size(); j++) {
            TransactionInput in = tx.getInputs().get(j);
            String outpoint = in.getOutpoint().getBlockHash() + ":"
                    + in.getOutpoint().getTxHash() + ":" + in.getOutpoint().getIndex();
            if (!spentOutpoints.add(outpoint)) {
                // Defense in depth: the generic transaction pass also rejects
                // duplicate inputs, but this handler must not double-count a
                // repeated outpoint and mint value if it is ever reached alone.
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE transaction repeats an input: " + in.getOutpoint());
            }
            UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                    in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
            if (prevOut == null) {
                // The input may simply not be synced yet. Defer instead of
                // marking the block permanently invalid on this node.
                throw new VerificationException.MissingDependencyException(
                        "L1 CROSSTANGLE input UTXO not found: " + in.getOutpoint());
            }
            if (prevOut.getScript() == null || in.getScriptSig() == null) {
                throw new BlockInvalidException("L1 CROSSTANGLE input has no script or scriptSig");
            }
            // F4 (2026-12-26 review): an L1 chain holds no genesis bridge vault
            // collateral and has no confirmed burn-anchor state to bind a vault
            // release to. A vault-script output (with or without a fabricated
            // VaultReleaseInfo) is deterministically rejected on every L1 block
            // type by the vault-spend policy; this is the same rule inside the
            // CROSSTANGLE handler for direct validation.
            if (isGenesisVaultScript(prevOut)) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE cannot spend a genesis bridge vault output: "
                                + in.getOutpoint());
            }
            // Ownership proof: only the UTXO's owner can produce a valid scriptSig.
            in.getScriptSig().correctlySpends(tx, j, prevOut.getScript(),
                    networkParameters.getTransactionVerificationFlags());
            // Bonded stake outputs are locked until a withdrawal mechanism exists.
            if (in.getOutpoint().getIndex() == 0) {
                long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
                long spendEpoch = StakeService.evaluationEpoch(txBlock, store, slotsPerEpoch);
                if (StakeService.isGuardedBondOutputAtPosition(
                        in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash(),
                        in.getOutpoint().getIndex(), store, slotsPerEpoch, spendEpoch, txBlock)) {
                    throw new BlockInvalidException(
                            "L1 CROSSTANGLE cannot spend a bonded stake output: " + in.getOutpoint());
                }
            }
            Coin coin = prevOut.getValue();
            valueIn.merge(Utils.HEX.encode(coin.getTokenid()), coin, Coin::add);
        }
        for (TransactionOutput out : tx.getOutputs()) {
            Coin coin = out.getValue();
            if (coin.signum() < 0) {
                throw new BlockInvalidException("L1 CROSSTANGLE output value is negative");
            }
            valueOut.merge(Utils.HEX.encode(coin.getTokenid()), coin, Coin::add);
        }
        if (burn != null) {
            // C1: a BridgeBurnInfo transaction is the only way to destroy
            // wrapped value. The declared token must lose EXACTLY the declared
            // burn amount (input - output), every other token must conserve
            // value exactly, and the declared chain/vault/recipient/token must
            // be canonical. The anchor signer later embeds this burn, so a
            // peg-out can only reference a burn that actually happened.
            //
            // H1: the burn must redeem an issued, unburned lock of the same
            // amount and token on this branch, and may do so only once.
            validateBurnAgainstIssuedLock(burn, txBlock, store);
            String burnToken = burn.getTokenIdHex();
            java.math.BigInteger burnAmount = java.math.BigInteger.valueOf(burn.getAmount());
            boolean burnIsBig = burnToken.equalsIgnoreCase(
                    NetworkParameters.BIGT_AI_TOKENID_STRING);
            java.util.Set<String> tokens = new java.util.HashSet<>();
            tokens.addAll(valueIn.keySet());
            tokens.addAll(valueOut.keySet());
            boolean sawBurnInput = false;
            for (String token : tokens) {
                Coin inCoin = valueIn.get(token);
                Coin outCoin = valueOut.get(token);
                java.math.BigInteger inVal = inCoin == null ? java.math.BigInteger.ZERO : inCoin.getValue();
                java.math.BigInteger outVal = outCoin == null ? java.math.BigInteger.ZERO : outCoin.getValue();
                if (token.equalsIgnoreCase(burnToken)) {
                    sawBurnInput = inCoin != null && inVal.compareTo(burnAmount) >= 0;
                    if (burnIsBig) {
                        // C2/H3: a BIG burn may additionally leave the BIG fee
                        // in the input-output difference; the burn amount
                        // itself is still destroyed.
                        java.math.BigInteger remaining = inVal.subtract(burnAmount);
                        if (remaining.compareTo(java.math.BigInteger.ZERO) < 0
                                || outVal.compareTo(remaining) > 0) {
                            throw new BlockInvalidException(
                                    "L1 CROSSTANGLE burn for token " + token + " must destroy at least "
                                            + burnAmount + " (in=" + inVal + " out=" + outVal + ")");
                        }
                    } else {
                        java.math.BigInteger expectedOut = inVal.subtract(burnAmount);
                        if (expectedOut.compareTo(java.math.BigInteger.ZERO) < 0
                                || outVal.compareTo(expectedOut) != 0) {
                            throw new BlockInvalidException(
                                    "L1 CROSSTANGLE burn for token " + token + " must destroy exactly "
                                            + burnAmount + " (in=" + inVal + " out=" + outVal + ")");
                        }
                    }
                } else if (token.equalsIgnoreCase(NetworkParameters.BIGT_AI_TOKENID_STRING)
                        && !burnIsBig) {
                    // H3: a non-BIG burn pays its fee in BIG; the BIG loss is
                    // the fee, so it is not required to be conserved exactly.
                    if (outVal.compareTo(inVal) > 0) {
                        throw new BlockInvalidException(
                                "L1 CROSSTANGLE burn tx creates BIG: in=" + inVal + " out=" + outVal);
                    }
                } else if (inVal.compareTo(outVal) != 0) {
                    throw new BlockInvalidException(
                            "L1 CROSSTANGLE burn tx does not conserve token " + token
                                    + ": in=" + inVal + " out=" + outVal);
                }
            }
            if (!sawBurnInput) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE burn declares token " + burnToken
                                + " but no input supplies its burned amount");
            }
            return;
        }
        // PER-TOKEN conservation: summing raw amounts across tokens would let a
        // tx spend its own 100 BIG and mint 100 units of ANY other token.
        for (Map.Entry<String, Coin> entry : valueOut.entrySet()) {
            Coin inCoin = valueIn.get(entry.getKey());
            if (inCoin == null || inCoin.compareTo(entry.getValue()) != 0) {
                throw new BlockInvalidException("L1 CROSSTANGLE tx does not conserve value for token "
                        + entry.getKey() + ": in=" + (inCoin == null ? 0 : inCoin.getValue())
                        + " out=" + entry.getValue().getValue());
            }
        }
        for (Map.Entry<String, Coin> entry : valueIn.entrySet()) {
            Coin outCoin = valueOut.get(entry.getKey());
            if (outCoin == null || outCoin.compareTo(entry.getValue()) != 0) {
                throw new BlockInvalidException("L1 CROSSTANGLE tx does not conserve value for token "
                        + entry.getKey());
            }
        }
    }

    /**
     * H1: verify the burn's vaultRef names an issued lock on this branch, that
     * the burn has not already been committed by another block, and that the
     * burned amount/token exactly match the lock that was minted.
     */
    private void validateBurnAgainstIssuedLock(BridgeBurnInfo burn, Block txBlock,
            BlockStoreInterface store) throws Exception {
        if (store == null) {
            throw new VerificationException.MissingDependencyException(
                    "L1 CROSSTANGLE burn validation requires chain state");
        }
        String[] parts = burn.getVaultRef().split(":");
        if (parts.length != 2) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE burn vaultRef must be <lockBlockHash>:0");
        }
        Sha256Hash lockBlockHash;
        long lockIndex;
        try {
            lockBlockHash = Sha256Hash.wrap(parts[0]);
            lockIndex = Long.parseLong(parts[1]);
        } catch (Exception e) {
            throw new BlockInvalidException("L1 CROSSTANGLE burn vaultRef is malformed", e);
        }
        String lockKey = issuedLockKey(burn.getChainId(), lockBlockHash, lockIndex);
        if (lockKey == null) {
            throw new BlockInvalidException("L1 CROSSTANGLE burn has no lock identity");
        }
        Sha256Hash branchAnchor = ReferenceVerdicts.branchAnchorOf(store);
        if (branchAnchor == null && !ReferenceVerdicts.isBranchOverlay(store)) {
            // A consensus burn verdict must be derived from the block's own
            // branch. Without an ancestry anchor there is no branch fact to
            // read: defer instead of consulting node-local marker rows.
            throw new VerificationException.MissingDependencyException(
                    "L1 CROSSTANGLE burn validation has no branch anchor");
        }
        // C1 (2026-12-26 review): a carried-over lock has no issuance block on
        // this fresh chain. Its genesis row marks it CARRIED (one burn allowed)
        // or CONSUMED (already burned; never burn again). Unlisted locks still
        // require an issuer on the branch.
        net.bigtai.core.BridgeGenesisLock genesisLock = networkParameters == null ? null
                : networkParameters.getBridgeGenesisLock(lockBlockHash, lockIndex);
        if (genesisLock != null && genesisLock.isConsumed()) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE burn redeems a lock consumed in the genesis lock list: "
                            + lockKey);
        }
        Sha256Hash issuerBlock = null;
        if (genesisLock == null) {
            issuerBlock = ReferenceVerdicts.branchConflictWinner(store, branchAnchor,
                    "crosstangle-lock:" + lockKey);
            if (issuerBlock == null) {
                throw new BlockInvalidException(
                        "L1 CROSSTANGLE burn redeems a lock that was never issued: " + lockKey);
            }
        }
        // A burn already committed by ANOTHER block on this branch is a replay.
        String burnKey = "crosstangle-burn:" + burn.getChainId() + ":"
                + burn.getVaultRef().toLowerCase(java.util.Locale.ROOT);
        Sha256Hash thisBlock = txBlock == null ? null : txBlock.getHash();
        Sha256Hash burnerBlock = ReferenceVerdicts.branchConflictWinner(store, branchAnchor, burnKey);
        if (burnerBlock != null && thisBlock != null && !burnerBlock.equals(thisBlock)) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE burn was already committed by another block: " + burnKey);
        }
        Long lockAmount = null;
        String lockToken = null;
        if (genesisLock != null) {
            lockAmount = genesisLock.getAmount();
            lockToken = genesisLock.getTokenIdHex();
        } else {
            Block block;
            try {
                block = store.get(issuerBlock);
            } catch (BlockStoreException e) {
                throw new VerificationException.MissingDependencyException(
                        "L1 CROSSTANGLE burn issuing block is not readable: " + issuerBlock
                                + ": " + e.getMessage());
            }
            if (block == null) {
                throw new VerificationException.MissingDependencyException(
                        "L1 CROSSTANGLE burn issuing block is unavailable: " + issuerBlock);
            }
            for (Transaction issuanceTx : block.getTransactions()) {
                if (issuanceTx != null && lockKey.equals(issuanceLock(issuanceTx))) {
                    Map<String, Object> data = readIssuanceData(issuanceTx);
                    Long amount = data == null ? null : positiveLong(data.get(LOCK_AMOUNT_KEY));
                    Object token = data == null ? null : data.get(LOCK_TOKEN_ID_KEY);
                    if (amount != null && token != null) {
                        lockAmount = amount;
                        lockToken = token.toString();
                    }
                    break;
                }
            }
        }
        if (lockAmount == null || lockToken == null) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE burn lock has no recorded amount/token: " + lockKey);
        }
        if (burn.getAmount() != lockAmount) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE burn amount " + burn.getAmount()
                            + " does not match issued lock amount " + lockAmount);
        }
        if (burn.getTokenIdHex() == null
                || !burn.getTokenIdHex().equalsIgnoreCase(lockToken)) {
            throw new BlockInvalidException(
                    "L1 CROSSTANGLE burn token " + burn.getTokenIdHex()
                            + " does not match issued lock token " + lockToken);
        }
    }

    private static Sha256Hash namedHashOrNull(byte[] raw) {
        if (raw == null || raw.length != Sha256Hash.LENGTH) {
            return null;
        }
        try {
            return Sha256Hash.wrap(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static final class IssuedLockInfo {
        final Sha256Hash blockHash;
        final long amount;
        final String tokenIdHex;

        IssuedLockInfo(Sha256Hash blockHash, long amount, String tokenIdHex) {
            this.blockHash = blockHash;
            this.amount = amount;
            this.tokenIdHex = tokenIdHex;
        }
    }

    private static byte[] encodeIssuedLockInfo(Sha256Hash blockHash, Transaction issuanceTx) {
        if (blockHash == null || issuanceTx == null) {
            return null;
        }
        Map<String, Object> data = readIssuanceData(issuanceTx);
        if (data == null) {
            return null;
        }
        Long amount = positiveLong(data.get(LOCK_AMOUNT_KEY));
        Object token = data.get(LOCK_TOKEN_ID_KEY);
        if (amount == null || token == null) {
            return null;
        }
        byte[] tokenBytes = token.toString().toLowerCase(java.util.Locale.ROOT)
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        try {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream out = new java.io.DataOutputStream(baos);
            out.write(blockHash.getBytes());
            out.writeLong(amount);
            out.writeInt(tokenBytes.length);
            out.write(tokenBytes);
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private static IssuedLockInfo decodeIssuedLockInfo(byte[] raw) {
        if (raw == null || raw.length < Sha256Hash.LENGTH + 8 + 4) {
            return null;
        }
        try {
            java.io.DataInputStream in = new java.io.DataInputStream(
                    new java.io.ByteArrayInputStream(raw));
            byte[] hash = new byte[Sha256Hash.LENGTH];
            in.readFully(hash);
            long amount = in.readLong();
            int len = in.readInt();
            if (len <= 0 || len > 128 || len > in.available()) {
                return null;
            }
            byte[] token = new byte[len];
            in.readFully(token);
            if (in.available() != 0) {
                return null;
            }
            return new IssuedLockInfo(Sha256Hash.wrap(hash), amount,
                    new String(token, java.nio.charset.StandardCharsets.US_ASCII));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Parses and validates a {@link BridgeBurnInfo} data payload when present;
     * returns null for every other transaction. A transaction declaring the
     * burn class with malformed/invalid data is deterministically invalid.
     */
    private BridgeBurnInfo parseBridgeBurn(Transaction tx) throws BlockInvalidException {
        if (tx == null || !BridgeBurnInfo.DATA_CLASS.equals(tx.getDataClassName())) {
            return null;
        }
        if (tx.getData() == null) {
            throw new BlockInvalidException("BridgeBurnInfo transaction has no data payload");
        }
        BridgeBurnInfo burn;
        try {
            burn = BridgeBurnInfo.fromBytes(tx.getData());
        } catch (Exception e) {
            throw new BlockInvalidException("BridgeBurnInfo payload is malformed", e);
        }
        burn.validate(networkParameters);
        return burn;
    }
}
