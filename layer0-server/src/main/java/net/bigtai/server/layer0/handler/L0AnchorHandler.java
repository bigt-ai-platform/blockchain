package net.bigtai.server.layer0.handler;

import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.bridge.AnchorService;
import net.bigtai.bridge.BridgeService;
import net.bigtai.bridge.LayerAnchor;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.script.Script;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;

public class L0AnchorHandler implements BlockTypeHandler {

    private static final Logger logger = LoggerFactory.getLogger(L0AnchorHandler.class);

    private final AnchorService anchorService;
    private final BridgeService bridgeService;

    public L0AnchorHandler(AnchorService anchorService, BridgeService bridgeService) {
        this.anchorService = anchorService;
        this.bridgeService = bridgeService;
    }

    @Override
    public SolidityState checkFull(SolidityContext ctx) {
        try {
            long slotsPerEpoch = ctx.base() != null && ctx.base().getNetworkParameters() != null
                    ? ctx.base().getNetworkParameters().getSlotsPerEpoch() : 0L;
            validateCrosstangle(ctx.block(), ctx.store(), slotsPerEpoch);
            return SolidityState.getSuccessState();
        } catch (net.bigtai.server.data.TransientCheckException
                | net.bigtai.exception.VerificationException.MissingDependencyException e) {
            // VAL-6 (review 2026-12-05): missing chain data is a deferral, not a
            // verdict. Mapping it to FailState silently dropped the CROSSTANGLE
            // on this node while peers accepted the beacons that reference it.
            logger.warn("CROSSTANGLE validation deferred for {}: {}", ctx.blockHash(), e.getMessage());
            return SolidityState.fromMissingCalculation(ctx.block() != null
                    ? ctx.block().getPrevBlockHash() : null);
        } catch (Exception e) {
            logger.warn("CROSSTANGLE validation failed for {}: {}", ctx.blockHash(), e.getMessage());
            return SolidityState.getFailState();
        }
    }

    @Override
    public SolidityState checkFormal(SolidityContext ctx) {
        // Structural check: every CROSSTANGLE tx must have at least one
        // transaction and no zero-input value creation (checked in checkFull).
        if (ctx.block() == null || ctx.block().getTransactions() == null
                || ctx.block().getTransactions().isEmpty()) {
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }

    /**
     * Real consensus validation for CROSSTANGLE blocks — the cross-chain message
     * type carries value, so it is NOT exempt:
     * <ul>
     * <li>every input's scriptSig must correctly spend its connected UTXO
     *     (ownership proof — no locking/releasing someone else's funds),</li>
     * <li>no input may spend a bonded stake output (validators cannot move
     *     locked bond via a cross-chain message),</li>
     * <li>value must be conserved PER TOKEN (inputs == outputs for every token
     *     id; no zero-input mint of arbitrary value),</li>
     * <li>an embedded {@link LayerAnchor} (if any) must pass
     *     {@link AnchorService#validateAnchor} (signature, SPV proof, burn).</li>
     * </ul>
     */
    private void validateCrosstangle(Block block, BlockStoreInterface store, long slotsPerEpoch) throws Exception {
        for (Transaction tx : block.getTransactions()) {
            Map<String, Coin> valueIn = new HashMap<>();
            Map<String, Coin> valueOut = new HashMap<>();
            for (int j = 0; j < tx.getInputs().size(); j++) {
                TransactionInput in = tx.getInputs().get(j);
                UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                        in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
                if (prevOut == null) {
                    // VAL-6: the input may simply not be synced yet. Defer.
                    throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                            "CROSSTANGLE input UTXO not found: " + in.getOutpoint());
                }
                if (prevOut.getScript() == null || in.getScriptSig() == null) {
                    throw new BlockStoreException("CROSSTANGLE input has no script or scriptSig");
                }
                // Ownership proof: only the UTXO's owner can produce a valid scriptSig.
                in.getScriptSig().correctlySpends(tx, j, prevOut.getScript(), Script.ALL_VERIFY_FLAGS);
                // Bonded stake outputs are locked until a withdrawal mechanism
                // exists; a cross-chain message must not be able to move them.
                // F8 (2026-12-04 review): the lock is a function of the block's
                // POSITION (the bond's release marker), not this node's live
                // stake row — a lagging node must reach the same verdict.
                if (in.getOutpoint().getIndex() == 0) {
                    long spendEpoch = net.bigtai.server.service.StakeService.evaluationEpoch(block,
                            store, slotsPerEpoch);
                    if (net.bigtai.server.service.StakeService.isGuardedBondOutputAtPosition(
                            in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash(),
                            in.getOutpoint().getIndex(), store, slotsPerEpoch, spendEpoch, block)) {
                        throw new BlockStoreException(
                                "CROSSTANGLE cannot spend a bonded stake output: " + in.getOutpoint());
                    }
                }
                Coin coin = prevOut.getValue();
                valueIn.merge(Utils.HEX.encode(coin.getTokenid()), coin, Coin::add);
            }
            for (TransactionOutput out : tx.getOutputs()) {
                Coin coin = out.getValue();
                if (coin.signum() < 0) {
                    throw new BlockStoreException("CROSSTANGLE output value is negative");
                }
                valueOut.merge(Utils.HEX.encode(coin.getTokenid()), coin, Coin::add);
            }
            // No zero-input value creation (the unauthenticated arbitrary-mint vector).
            if (tx.getInputs().isEmpty() && valueOut.values().stream().anyMatch(c -> c.signum() > 0)) {
                throw new BlockStoreException("CROSSTANGLE tx creates value from nothing");
            }
            // PER-TOKEN value conservation: a cross-chain message moves value, it
            // does not mint it. Summing raw amounts across tokens would let a tx
            // spend its own 100 BIG and mint 100 units of ANY other token.
            for (Map.Entry<String, Coin> entry : valueOut.entrySet()) {
                Coin inCoin = valueIn.get(entry.getKey());
                if (inCoin == null || inCoin.compareTo(entry.getValue()) != 0) {
                    throw new BlockStoreException("CROSSTANGLE tx does not conserve value for token "
                            + entry.getKey() + ": in=" + (inCoin == null ? 0 : inCoin.getValue())
                            + " out=" + entry.getValue().getValue());
                }
            }
            for (Map.Entry<String, Coin> entry : valueIn.entrySet()) {
                Coin outCoin = valueOut.get(entry.getKey());
                if (outCoin == null || outCoin.compareTo(entry.getValue()) != 0) {
                    throw new BlockStoreException("CROSSTANGLE tx does not conserve value for token "
                            + entry.getKey() + ": in=" + entry.getValue().getValue()
                            + " out=" + (outCoin == null ? 0 : outCoin.getValue()));
                }
            }
        }
        int anchors = 0;
        for (Transaction tx : block.getTransactions()) {
            if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
                anchors++;
                if (anchors > 1) {
                    // V4: reject before parsing/verifying any of them, so a
                    // two-anchor block costs zero signature checks.
                    throw new BlockStoreException("CROSSTANGLE block carries more than one LayerAnchor");
                }
            }
        }
        for (Transaction tx : block.getTransactions()) {
            if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
                LayerAnchor anchor = LayerAnchor.parseCanonical(tx.getData());
                anchorService.validateAnchor(anchor);
                // 2026-12-23 review item 10: the copy/conflict verdict is NOT
                // decided here from this node's local anchor table. It is a
                // reference-order conflict resolved in ReferenceVerdicts
                // against the confirming beacon's reward ancestry, so every
                // node reaches the same verdict with different local rows.
            }
        }
    }

    /**
     * True when another recorded anchor at one of this block's anchor heights
     * is on the SAME branch (its containing block is an ancestor of, or shares
     * the parent beacon with, this block). A sibling-branch record is not a
     * conflict: the node must still follow a reorg to it.
     */
    static boolean anchorCopyOnSameBranch(Block candidate,
            java.util.List<net.bigtai.server.data.AnchorRecord> records, BlockStoreInterface store)
            throws BlockStoreException {
        if (candidate == null || records == null || records.isEmpty()) {
            return false;
        }
        java.util.Set<Long> heights = new java.util.HashSet<>();
        for (Transaction tx : candidate.getTransactions()) {
            if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
                try {
                    heights.add(LayerAnchor.parseCanonical(tx.getData()).getL1Height());
                } catch (Exception e) {
                    throw new BlockStoreException("anchor payload is unreadable", e);
                }
            }
        }
        Sha256Hash newParent = candidate.getPrevBlockHash();
        if (newParent == null) {
            return false;
        }
        for (net.bigtai.server.data.AnchorRecord record : records) {
            if (record == null || record.getBlockHash() == null
                    || record.getBlockHash().equals(candidate.getHash())
                    || !heights.contains(record.getL1Height())) {
                continue;
            }
            Block recorded = store.get(record.getBlockHash());
            if (recorded == null) {
                continue; // cannot prove the branch; do not block a reorg to it
            }
            // 2026-12-22 review item 3: resolve the branch on the CONFIRMING
            // beacon's reward ancestry, never the block's submitter-chosen DAG
            // parent. The recorded anchor is on this branch when an ancestor
            // beacon of the candidate names it in its reference set.
            if (anchorOnConfirmingAncestry(store, newParent, record.getBlockHash())) {
                return true;
            }
        }
        return false;
    }

    /** Bounded per-block retry ledger for a deterministically failing anchor. */
    private static final java.util.concurrent.ConcurrentHashMap<Sha256Hash, Integer> ANCHOR_CONFIRM_FAILURES =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_ANCHOR_CONFIRM_RETRIES = 5;

    /**
     * True when the reward ancestry rooted at {@code startBeacon} (the
     * candidate's parent) contains {@code anchorBlockHash} in some beacon's
     * reference set. Bounded walk; a missing intermediate block defers.
     */
    private static boolean anchorOnConfirmingAncestry(BlockStoreInterface store, Sha256Hash startBeacon,
            Sha256Hash anchorBlockHash) throws BlockStoreException {
        Sha256Hash cursor = startBeacon;
        java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
        int steps = 0;
        while (cursor != null && visited.add(cursor) && steps++ < 4096) {
            if (cursor.equals(anchorBlockHash)) {
                return true;
            }
            Block b = store.get(cursor);
            if (b == null) {
                if (steps == 1) {
                    return false;
                }
                throw new net.bigtai.server.data.TransientCheckException(
                        "anchor ancestry block is unavailable: " + cursor);
            }
            if (b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return false;
            }
            if (b.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                // A deterministic non-beacon parent is a rejection, not a
                // retryable deferral that could wedge the node forever.
                return true;
            }
            net.bigtai.core.RewardInfo ri;
            try {
                ri = new net.bigtai.core.RewardInfo().parseChecked(b.getTransactions().get(0).getData());
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "anchor ancestry reward header is unreadable at " + cursor, e);
            }
            if (ri.getBlocks() != null && ri.getBlocks().contains(anchorBlockHash)) {
                return true;
            }
            cursor = ri.getPrevRewardHash();
        }
        return false;
    }

    /**
     * (chainId, L1 height) is the anchor conflict point. Used by the shared
     * reference evaluator: first accepted anchor for a pair wins, later copies
     * in the same beacon or on the confirming beacon's reward ancestry are
     * vetoed. Parsing is best-effort; checkFull/validateAnchor decides a
     * malformed payload.
     */
    @Override
    public String referenceConflictKey(Block block) {
        return anchorConflictKey(block);
    }

    public static String anchorConflictKey(Block block) {
        if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_CROSSTANGLE
                || block.getTransactions() == null) {
            return null;
        }
        for (Transaction tx : block.getTransactions()) {
            if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
                try {
                    LayerAnchor anchor = LayerAnchor.parseCanonical(tx.getData());
                    if (anchor.getChainId() != null && anchor.getChainId().length() > 0
                            && anchor.getL1Height() >= 0) {
                        return "anchor:" + anchor.getChainId() + ":" + anchor.getL1Height();
                    }
                } catch (Exception ignore) {
                    return null;
                }
            }
        }
        return null;
    }

    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
                ctx.store());
        try {
            if (ctx.confirmation()) {
                anchorService.processReceivedAnchor(ctx.block(), ctx.store());
            }
            anchorService.confirmAnchor(ctx.block(), ctx.confirmation(), ctx.store());
            ANCHOR_CONFIRM_FAILURES.remove(ctx.blockHash());
            if (ctx.confirmation()) {
                // Settle the peg-out ONLY on actual chain confirmation — not at
                // save time — so a reorged (unconfirmed) anchor can never release
                // vault funds. processPegOut is a no-op when this node holds no
                // matching vault.
                AnchorRecord rec = ctx.store().getAnchorByBlockHash(ctx.blockHash());
                if (rec != null && rec.isConfirmed() && bridgeService != null) {
                    bridgeService.processPegOut(rec, ctx.store());
                }
            }
        } catch (BlockStoreException e) {
            throw e;
        } catch (Exception e) {
            // 2026-12-19 review: swallowing a non-store failure let this node
            // confirm the anchor without recording it (and without the peg-out),
            // while its peers recorded it. A failed confirmation is not a
            // verdict: surface it as retryable so the block is re-evaluated.
            logger.error("Failed to process anchor at confirmation", e);
            int attempts = ANCHOR_CONFIRM_FAILURES.merge(ctx.blockHash(), 1, Integer::sum);
            if (attempts > MAX_ANCHOR_CONFIRM_RETRIES) {
                // 2026-12-21 review item 23: an anchor that fails deterministically
                // on THIS node retried forever. Quarantine it (bounded map) and
                // record the confirmation without the bridge effect instead of
                // wedging the confirm loop; a restart/reorg re-arms it.
                if (ANCHOR_CONFIRM_FAILURES.size() > 8192) {
                    ANCHOR_CONFIRM_FAILURES.clear();
                    ANCHOR_CONFIRM_FAILURES.put(ctx.blockHash(), attempts);
                }
                logger.error("Anchor confirmation for {} failed {} times; quarantining this node's "
                        + "anchor effect", ctx.blockHash(), attempts);
                return;
            }
            throw new BlockStoreException("anchor confirmation failed", e);
        }
    }

    @Override
    public void connect(SolidityContext ctx) {
    }
}
