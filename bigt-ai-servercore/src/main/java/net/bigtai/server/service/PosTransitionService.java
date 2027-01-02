package net.bigtai.server.service;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.store.BlockStoreInterface;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * C1b: the PoS state transitions are applied at CONFIRM and reverted at
 * UNCONFIRM, in chainlength order — never because a block happened to be
 * received or saved.
 *
 * <p>
 * Why this class exists: the legacy vehicle ({@code BlockStoreService.confirmDo}
 * / {@code unconfirmDo}) is unreachable in production because {@code updateChain()}
 * calls {@code updateChain(false)} and only {@code confirmTimebox} reaches
 * {@code confirmDo}. The live confirmation path is
 * {@code ServiceVerifyReward.verifyRewardChainConfirmReferenced} →
 * {@code confirmBlocksSorted}, and the live unwind is
 * {@code ServiceVerifyReward.unconfirmBlocks} → {@code unconfirmBlocksSorted};
 * this is where the transitions are invoked.
 *
 * <p>
 * Every transition is (a) applied at the BLOCK's own chain epoch and (b)
 * recorded in {@code pos_state} under the block hash, so applying twice is a
 * no-op and an unwind reverts exactly what confirmation applied.
 */
public final class PosTransitionService {

    private static final Logger log = LoggerFactory.getLogger(PosTransitionService.class);

    /** pos_state service recording which transition kind each block applied. */
    public static final String SERVICE = "postx";

    /**
     * M5: a transition that failed during a confirm batch is recorded here so a
     * later batch (or the next process after a restart) retries it. The value
     * carries the chain facts needed to apply it exactly as the original batch
     * would have: chainlength, chain epoch, block hash and confirming beacon.
     */
    public static final String PENDING_PREFIX = "p_";
    /**
     * P3 (2026-12-08 review): a retry must reproduce BOTH epochs of the
     * original batch — the transition/deferral epoch and the CONFIRMING
     * beacon's chain epoch — plus whether the row was a churn deferral. The
     * old payload kept only one epoch, so a failed slash/exit retried with the
     * container's parent epoch and changed its withdrawable epoch.
     */
    private static final int PENDING_PAYLOAD_BYTES = 8 + 8 + 8 + 32 + 32 + 1;
    private static final int LEGACY_PENDING_PAYLOAD_BYTES = 8 + 8 + 32 + 32;

    /** AA-2: decoded pending transition row shared by the drain and floor hold. */
    public record PendingTransition(long chainlength, long transitionEpoch,
            long confirmingEpoch, boolean deferred, byte[] blockHash, byte[] beaconHash) {
    }

    /**
     * AA-2: one parser for queued transition rows, used by the replay drain and
     * the local-floor hold. Returns null for a malformed row (the drain ignores
     * those too).
     */
    public static PendingTransition decodePendingTransition(byte[] payload) {
        if (payload == null) {
            return null;
        }
        boolean legacy = payload.length == LEGACY_PENDING_PAYLOAD_BYTES;
        if (!legacy && payload.length != PENDING_PAYLOAD_BYTES) {
            return null;
        }
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(payload);
        long chainlength = buffer.getLong();
        long transitionEpoch = buffer.getLong();
        long confirmingEpoch;
        boolean deferred;
        if (legacy) {
            // Old rows kept a single epoch and always replayed it as a
            // deferral. Fresh genesis means these are test/migration only.
            confirmingEpoch = transitionEpoch;
            deferred = transitionEpoch >= 0;
        } else {
            confirmingEpoch = buffer.getLong();
            deferred = false; // read after the hashes; the flag is the last byte
        }
        byte[] blockBytes = new byte[32];
        buffer.get(blockBytes);
        byte[] beaconBytes = new byte[32];
        buffer.get(beaconBytes);
        if (!legacy) {
            deferred = buffer.get() != 0;
        }
        return new PendingTransition(chainlength, transitionEpoch, confirmingEpoch,
                deferred, blockBytes, beaconBytes);
    }

    private PosTransitionService() {
    }

    /**
     * Applies the transitions of every confirmed STAKE/SLASHING/EXIT block in the
     * confirming batch.
     *
     * @param stakeService  the stake service (never null)
     * @param blocks        the blocks the beacon just confirmed
     * @param chainEpoch    the CONFIRMING beacon's chain epoch; the slashing/exit
     *                      withdrawable epoch is derived from it, so it is a chain
     *                      fact and not the submitter's choice
     * @param slotsPerEpoch epoch length, for per-block epoch derivation
     */
    public static void applyConfirmed(StakeService stakeService, Collection<net.bigtai.server.core.BlockWrap> blocks,
            long chainEpoch, long slotsPerEpoch, long withdrawalEpochLimit,
            net.bigtai.core.Block confirmingBeacon, BlockStoreInterface store) {
        applyConfirmed(stakeService, null, blocks, chainEpoch, slotsPerEpoch, withdrawalEpochLimit,
                confirmingBeacon, store);
    }

    /**
     * K3 (2026-11-29 review): the live confirm path also applies the inactivity
     * leak at the epoch boundary. The legacy {@code BlockStoreService.confirmDo}
     * vehicle is unreachable in production, so without this the leak never ran.
     */
    public static void applyConfirmed(StakeService stakeService, CasperService casperService,
            Collection<net.bigtai.server.core.BlockWrap> blocks,
            long chainEpoch, long slotsPerEpoch, long withdrawalEpochLimit,
            net.bigtai.core.Block confirmingBeacon, BlockStoreInterface store) {
        if (stakeService == null || blocks == null) {
            return;
        }
        if (confirmingBeacon != null) {
            List<Block> accepted = new ArrayList<>();
            for (net.bigtai.server.core.BlockWrap wrap : blocks) {
                if (wrap != null && wrap.getBlock() != null) {
                    accepted.add(wrap.getBlock());
                }
            }
            // Record the immutable branch fact BEFORE withdrawals/transitions
            // consume it, so a pruned node can derive the same branch without
            // loading old block bodies.
            BranchFacts.record(confirmingBeacon, accepted, store);
        }
        // Finding 3: this method is called ONLY for blocks the confirming beacon
        // actually confirmed. Record each STAKE block's confirming reward
        // position here so the ancestry reader has a positive confirmation fact.
        // It is never written from a mere connect.
        long confirmingPosition = confirmingBeacon != null ? chainlengthOf(confirmingBeacon, store) : -1L;
        if (confirmingBeacon != null && confirmingPosition >= 0) {
            // 2026-12-18 review C6: persist a durable checkpoint snapshot and
            // branch index at fixed chainlength intervals (and the branch
            // pointer for every confirmed beacon) so deep active-set/reference
            // walks terminate at a finalized checkpoint instead of deferring.
            // Best effort: the branch facts recorded above stay authoritative.
            net.bigtai.server.service.AncestryCheckpointIndex.recordConfirmedBeacon(
                    confirmingBeacon, confirmingPosition, withdrawalEpochLimit,
                    slotsPerEpoch, store);
        }
        for (net.bigtai.server.core.BlockWrap wrap : blocks) {
            Block confirmed = wrap != null ? wrap.getBlock() : null;
            if (confirmed == null || confirmed.getBlockType() != BlockType.BLOCKTYPE_STAKE) {
                continue;
            }
            long position = confirmingPosition >= 0 ? confirmingPosition : chainlengthOf(confirmed, store);
            // Finding 3: the record names the CONFIRMING beacon, so an ancestry
            // read can reject a confirmation that lives on a different branch.
            StakeService.recordStakeConfirmation(confirmed, confirmingBeacon, position, store);
            // VAL-4: index the deposit key as soon as its STAKE is confirmed, so
            // attestations resolve without a per-miss ledger scan (which junk
            // gossip could force for every random hash).
            rememberStakeKey(confirmed, store);
        }
        if (!blocks.isEmpty()) {
            // C6: before applying transitions, derive the bond set from the
            // STAKE blocks this node never replayed. Idempotent and marked in
            // pos_state, so it runs at most once.
            try {
                stakeService.ensureBondSetSeeded(store);
            } catch (net.bigtai.server.data.TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                log.warn("Bond-set seeding failed (will retry): {}", e.getMessage());
            }
        }
        // Fourth-review finding 2: leaks (including deferred epochs) and
        // transitions are applied in ONE chainlength-ordered stream. A bulk
        // confirm and N single confirms therefore apply the same operations in
        // the same global order, and a deferred leak is drained at its historical
        // position — before every transition that comes after its boundary —
        // instead of in a HashMap's iteration order.
        applyChainOrderedTransitions(casperService, stakeService, blocks, chainEpoch, slotsPerEpoch,
                confirmingBeacon, store);
        // Slashing transitions record their applied/no-op branch outcomes (and
        // update the confirming beacon's lifecycle fact) before withdrawals
        // consume the branch fold.
        applyWithdrawals(stakeService, casperService, confirmingBeacon, chainEpoch, withdrawalEpochLimit, store);
    }

    /**
     * Reverts exactly the transitions confirmation applied, in REVERSE
     * chainlength order. A block with no applied marker is left alone: it never
     * applied at confirm, so there is nothing to undo.
     */
    public static void applyUnconfirmed(StakeService stakeService,
            Collection<net.bigtai.server.core.BlockWrap> blocks, long slotsPerEpoch, BlockStoreInterface store) {
        applyUnconfirmed(stakeService, null, blocks, slotsPerEpoch, store);
    }

    /**
     * Unconfirm variant that also reverts the inactivity leak applied by an
     * unconfirmed boundary beacon (K3/K7).
     */
    public static void applyUnconfirmed(StakeService stakeService, CasperService casperService,
            Collection<net.bigtai.server.core.BlockWrap> blocks, long slotsPerEpoch, BlockStoreInterface store) {
        applyUnconfirmed(stakeService, casperService, blocks, slotsPerEpoch, null, store);
    }

    /**
     * R-11 (2026-12-15 review): {@code unwindPositions} is captured before the
     * unconfirm pass sets chainlength to -1, so the LK-N5 one-stream order still
     * sees the real positions.
     */
    public static void applyUnconfirmed(StakeService stakeService, CasperService casperService,
            Collection<net.bigtai.server.core.BlockWrap> blocks, long slotsPerEpoch,
            java.util.Map<Block, Long> unwindPositions, BlockStoreInterface store) {
        if (stakeService == null || blocks == null || blocks.isEmpty()) {
            return;
        }
        // STK-N21/FC-N14 (2026-12-13 review): a failed enumeration is missing
        // chain state, not "this beacon referenced nothing". Swallowing it left
        // a transition applied on a branch that is gone.
        java.util.LinkedHashMap<Block, Boolean> toRevert = new java.util.LinkedHashMap<>();
        for (Block block : ordered(blocks, store, true)) {
            toRevert.put(block, Boolean.TRUE);
            if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                continue;
            }
            try {
                String prefix = beaconPrefix(block);
                for (String key : store.getPosStateKeysByServicePrefix(SERVICE, prefix)) {
                    String hashHex = key.substring(prefix.length());
                    Block referenced;
                    try {
                        referenced = store.get(net.bigtai.core.Sha256Hash.wrap(hashHex));
                    } catch (net.bigtai.server.data.TransientCheckException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new net.bigtai.server.data.TransientCheckException(
                                "referenced transition is not readable for " + hashHex, e);
                    }
                    if (referenced != null) {
                        toRevert.putIfAbsent(referenced, Boolean.TRUE);
                    }
                }
            } catch (UnsupportedOperationException notSupported) {
                // A store that cannot enumerate keys has no legacy index; there
                // is nothing this unwind can discover here.
                log.debug("transition enumeration unsupported for {}", block.getHashAsString());
            } catch (net.bigtai.server.data.TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "confirm-time transitions could not be enumerated for "
                                + block.getHashAsString(), e);
            }
        }
        // Finding 3: confirmation/exit/slash ledgers are branch-keyed. Dropping
        // the rows written by the unconfirmed beacon must not erase another
        // branch's confirmation of the same transition block.
        for (Block block : ordered(blocks, store, true)) {
            if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                // H2 (2026-12-05 review): a churn/retry marker written by an
                // unconfirmed beacon must not keep that transition queued — the
                // block may never be confirmed, and the marker would apply it
                // from a branch the chain no longer has.
                clearPendingTransitionsForBeacon(block.getHash(), store);
            }
        }
        // LK-N5 (2026-12-13 review): revert leaks and PoS transitions in ONE
        // descending stream, with the leak first at the same position (the exact
        // inverse of apply, which applies the transition before the leak). The
        // old two-pass order reverted every leak first, so a slash revert could
        // skip a "superseded" leak mint and resurrect a replacement bond from a
        // block that is no longer on the chain.
        for (Block block : orderedUnwind(toRevert.keySet(), store, unwindPositions)) {
            if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON && casperService != null) {
                try {
                    casperService.revertInactivityLeak(block, store);
                } catch (net.bigtai.server.data.TransientCheckException e) {
                    // F2/S5 (2026-12-05 review): a half-reverted leak must abort
                    // the unwind. Logging and continuing committed a partial
                    // revert on the node that hit the failure, leaving its stake
                    // weights different from every peer for good.
                    throw e;
                } catch (Exception e) {
                    // C2: any revert failure may have written only part of the
                    // revert. Abort the unwind so the retry sees the same
                    // half-applied state and can complete it, rather than
                    // committing a partial revert on one node.
                    throw new net.bigtai.server.data.TransientCheckException(
                            "unconfirm-time inactivity-leak revert failed for "
                                    + block.getHashAsString(), e);
                }
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                try {
                    if (!stillConfirmed(block, store)) {
                        StakeService.clearStakeConfirmation(block.getHash(), store);
                    }
                } catch (Exception e) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "could not clear stake confirmation for "
                                    + block.getHashAsString(), e);
                }
            }
            if (!appliesAt(block)) {
                continue;
            }
            String key = key(block);
            try {
                if (store.getPosState(SERVICE, key) == null) {
                    continue;
                }
                if (stillConfirmed(block, store)) {
                    // Another confirmed beacon still references it (or it is on the
                    // winning branch): keep both the state and the marker.
                    continue;
                }
                switch (block.getBlockType()) {
                    case BLOCKTYPE_STAKE:
                        stakeService.revertStakeBlock(block, store);
                        break;
                    case BLOCKTYPE_SLASHING:
                        // Branch-position effects are replayed from the
                        // surviving fold below; there is no per-block undo.
                        if (casperService != null) {
                            casperService.clearSlashingReport(block);
                        }
                        break;
                    case BLOCKTYPE_EXIT:
                        stakeService.revertExitBlock(block, store);
                        break;
                    default:
                        continue;
                }
                store.deletePosState(SERVICE, key);
                net.bigtai.server.service.base.ConsensusFixMetrics.notePosTransitionReverted();
            } catch (net.bigtai.server.data.TransientCheckException e) {
                // H-4 (2026-12-08 review): a retryable store failure must abort
                // the unwind, not commit a half-reverted slash/stake state.
                throw e;
            } catch (net.bigtai.exception.BlockStoreException e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "unconfirm-time PoS revert could not read/write the store for "
                                + block.getHashAsString(), e);
            } catch (Exception e) {
                // S2 (2026-12-17 review): a revert failure must abort the unwind.
                // Logging and skipping left the applied marker in place, so this
                // node refused to re-propose the evidence on the winning branch.
                throw new net.bigtai.server.data.TransientCheckException(
                        "unconfirm-time PoS revert failed for " + block.getHashAsString(), e);
            }
        }
        // Withdrawal releases and slashing outcomes are immutable branch
        // facts. Recompute the affected validators' materialized rows, bonds,
        // lifecycle and release markers from the surviving selected branch's
        // fold. No pre-release snapshot is restored and no individual effect
        // is undone.
        try {
            stakeService.reconcileUnwoundBranchStakeState(toRevert.keySet(), store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "unconfirm-time branch state replay failed", e);
        }
        // Now that the surviving branch state has been materialized, drop the
        // unconfirmed beacons' branch-position facts so the store matches a
        // fresh replay of the surviving branch exactly.
        for (Block block : ordered(blocks, store, true)) {
            if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                StakeService.clearStakeConfirmationsForBeacon(block.getHash(), store);
                StakeService.clearBranchLedgersForBeacon(block.getHash(), store);
                StakeService.clearBranchEffectFactsForBeacon(block.getHash(), store);
            }
        }
    }

    private static boolean stillConfirmed(Block block, BlockStoreInterface store) {
        try {
            // A per-block confirmed flag is node-local mutable state. Use the
            // durable confirming-beacon provenance and require that beacon to be
            // the canonical confirmed reward block at its own height.
            return CanonicalConfirmation.isBlockConfirmedOnCanonicalBranch(block.getHash(), store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // H1 (2026-12-09 review): an unreadable confirmation state is not
            // "still confirmed". Returning true left state applied on a branch
            // that may already be gone.
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirmation state is not derivable for " + block.getHashAsString(), e);
        }
    }

    /**
     * Bond release, on the live path at last.
     *
     * <p>
     * `processWithdrawals` was only reachable from the dead `confirmDo` (plus an
     * HTTP endpoint), so a slashed or exited validator's bond was never
     * released on any node. It is wired here on the confirm path.
     *
     * <p>
     * Bounded by the FINALIZED epoch derived from the CONFIRMING BEACON'S
     * ancestry (H2): a withdrawal deletes the stake row and its bonds, which an
     * unwind cannot restore. Releasing only at or below that finality means no
     * reachable reorg can undo the deposit block, so the deletion stays
     * consistent with every branch a node can still adopt. The bound is a
     * function of the beacon, not this node's counted finality, so two nodes
     * confirming the same beacon release the same tranches. No ancestry-final
     * epoch means no release this batch — the failure mode is a delayed
     * withdrawal, never an unrevertible one.
     */
    private static void applyWithdrawals(StakeService stakeService, CasperService casperService,
            Block confirmingBeacon, long chainEpoch, long withdrawalEpochLimit,
            BlockStoreInterface store) {
        if (withdrawalEpochLimit < 0) {
            return;
        }
        long epoch = Math.min(chainEpoch, withdrawalEpochLimit);
        if (epoch < 0) {
            return;
        }
        try {
            // Deterministic per-epoch catch-up: the release epoch is the
            // caller's safe epoch, but every epoch since the persisted cursor is
            // processed in order. Two nodes whose local finality heights differ
            // therefore still record the same per-epoch release sets
            // (second-review K2 residual).
            stakeService.processWithdrawalsThrough(epoch, casperService, confirmingBeacon, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof net.bigtai.exception.VerificationException.MissingDependencyException) {
                // Review of d843bc856: missing ancestry is not a reason to skip
                // the release silently; the cursor would never advance.
                throw new net.bigtai.server.data.TransientCheckException(
                        "withdrawal ancestry is incomplete at chain epoch " + epoch, e);
            }
            if (e instanceof net.bigtai.exception.BlockStoreException) {
                // FC-7 (review 2026-12-05): a store failure may have released
                // only some rows. Committing the partial release made this node
                // free bonds its peers still guard.
                throw new net.bigtai.server.data.TransientCheckException(
                        "withdrawal processing failed in the store at chain epoch " + epoch, e);
            }
            // C2: any non-missing, non-store failure may have partially
            // released rows; abort so the retry converges with every peer.
            throw new net.bigtai.server.data.TransientCheckException(
                    "withdrawal processing failed at chain epoch " + epoch, e);
        }
    }

    /**
     * Fourth-review finding 2: one chainlength-ordered stream containing the
     * deferred leak drain, this batch's boundary leaks, and this batch's
     * STAKE/SLASHING/EXIT transitions.
     *
     * <p>A bulk confirm and N single confirms then apply the same operations in
     * the same global order: a leak is a cumulative reduction on the mutable
     * stake aggregate, so its position relative to an intervening top-up or slash
     * is what makes the result deterministic. Deferred epochs are drained at
     * their historical chainlength (from the boundary that first needed them),
     * never after newer leaks and never in a {@link java.util.HashMap}'s order.
     *
     * <p>At an identical chainlength a transition is applied before the leak, so
     * a stake block confirmed at the same position is part of the boundary's
     * basis regardless of whether the two arrived in one batch or two.
     */
    private static void applyChainOrderedTransitions(CasperService casperService, StakeService stakeService,
            Collection<net.bigtai.server.core.BlockWrap> blocks, long chainEpoch, long slotsPerEpoch,
            Block confirmingBeacon, BlockStoreInterface store) {
        boolean leakConfigured = casperService != null && slotsPerEpoch > 0;
        java.util.List<PosOperation> ops = new java.util.ArrayList<>();
        // One canonical leak per epoch, not "the first beacon this batch
        // happened to contain" (sixth-review finding 1). A batch with beacons at
        // the start and end of an epoch must pick the earliest position, and two
        // nodes with different batch shapes must still pick the same anchor.
        java.util.Map<Long, PosOperation> leakByEpoch = new java.util.HashMap<>();

        if (blocks != null) {
            for (net.bigtai.server.core.BlockWrap wrap : blocks) {
                Block block = wrap != null ? wrap.getBlock() : null;
                if (block == null) {
                    continue;
                }
                long chainlength = chainlengthOf(block, store);
                if (leakConfigured && block.getBlockType() == BlockType.BLOCKTYPE_BEACON
                        && chainlength > 0) {
                    long leakEpoch = chainlength / slotsPerEpoch - 1;
                    if (leakEpoch >= 0) {
                        Block anchor;
                        try {
                            anchor = casperService.canonicalLeakBoundary(leakEpoch, block, store);
                        } catch (net.bigtai.server.data.TransientCheckException e) {
                            // FIN-N7: the canonical boundary is unreadable. Do
                            // not fall back to this batch's beacon (that froze a
                            // different leaked amount per node); abort so the
                            // confirm is retried once the chain is readable.
                            throw e;
                        }
                        if (anchor == null) {
                            anchor = block;
                        }
                        long anchorChainlength = chainlengthOf(anchor, store);
                        if (anchorChainlength < 0) {
                            anchorChainlength = chainlength;
                        }
                        PosOperation previous = leakByEpoch.get(leakEpoch);
                        if (previous == null || anchorChainlength < previous.chainlength
                                || (anchorChainlength == previous.chainlength
                                        && anchor.getHash().toString()
                                                .compareTo(previous.block.getHash().toString()) < 0)) {
                            leakByEpoch.put(leakEpoch,
                                    new PosOperation(anchorChainlength, anchor, leakEpoch));
                        }
                    }
                }
                if (block.getBlockType() == BlockType.BLOCKTYPE_STAKE
                        || block.getBlockType() == BlockType.BLOCKTYPE_SLASHING
                        || block.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
                    ops.add(new PosOperation(chainlength, block, -1L, -1L, chainEpoch, null));
                }
            }
        }

        if (leakConfigured) {
            ops.addAll(leakByEpoch.values());
            drainPendingLeaks(casperService, store, slotsPerEpoch, leakByEpoch.keySet(), ops);
        }
        // M5: retry transitions that failed in an earlier batch (or before a
        // restart). They are ordered like fresh transitions and are idempotent
        // through the same per-block applied marker.
        drainPendingTransitions(store, ops);

        ops.sort(java.util.Comparator
                .comparingLong((PosOperation op) -> op.chainlength)
                // Transition (leakEpoch < 0) before a leak at the same position.
                .thenComparingInt(op -> op.leakEpoch >= 0 ? 1 : 0)
                .thenComparing(op -> op.block.getHash().toString()));

        for (PosOperation op : ops) {
            if (op.leakEpoch >= 0) {
                if (hasEarlierPendingLeak(op.leakEpoch, store)) {
                    // F6: keep this epoch pending behind the earlier one. The
                    // next drain applies them in ascending epoch order.
                    try {
                        store.savePosState(CasperService.LEAK_SERVICE,
                                "pending_" + op.leakEpoch, op.block.getHash().getBytes());
                    } catch (Exception e) {
                        throw new net.bigtai.server.data.TransientCheckException(
                                "could not defer inactivity leak epoch " + op.leakEpoch, e);
                    }
                    log.info("Inactivity leak epoch {} deferred behind an earlier pending epoch",
                            op.leakEpoch);
                    continue;
                }
                try {
                    casperService.applyInactivityLeak(op.leakEpoch, op.block, store);
                } catch (net.bigtai.server.data.TransientCheckException e) {
                    throw e;
                } catch (Exception e) {
                    // C2: a failed/partial leak write must abort the
                    // confirmation so the retry applies the same epoch state
                    // on every node.
                    throw new net.bigtai.server.data.TransientCheckException(
                            "confirm-time inactivity leak failed for epoch "
                                    + op.leakEpoch, e);
                }
                continue;
            }
            long transitionEpoch = op.chainEpoch >= 0 ? op.chainEpoch : chainEpoch;
            long confirmingEpoch = op.confirmingChainEpoch >= 0 ? op.confirmingChainEpoch : chainEpoch;
            Block transitionBeacon = op.confirmingBeacon != null ? op.confirmingBeacon : confirmingBeacon;
            // F9: a stored epoch means this is a churn deferral, so the
            // activation override must run from the later epoch. A failure
            // retry keeps -1 and re-derives the original epoch, while still
            // carrying the original CONFIRMING epoch separately.
            applyTransition(stakeService, op.block, transitionEpoch, confirmingEpoch, slotsPerEpoch,
                    transitionBeacon, op.deferred(), store);
        }
    }

    /**
     * M5: adds the durable pending retries to the ordered stream. The payload is
     * a fixed-size record written when a transition failed — chainlength, chain
     * epoch, transition block hash and confirming beacon hash — so the retry
     * reproduces the original chain facts after a restart instead of guessing
     * them from this node's tip.
     */
    private static void drainPendingTransitions(BlockStoreInterface store, List<PosOperation> ops) {
        Map<String, byte[]> pending;
        try {
            pending = store.getPosStateByServicePrefix(SERVICE, PENDING_PREFIX);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "pending PoS transitions are not readable", e);
        }
        for (Map.Entry<String, byte[]> entry : pending.entrySet()) {
            PendingTransition decoded = decodePendingTransition(entry.getValue());
            if (decoded == null) {
                log.warn("Ignoring malformed pending PoS transition {}", entry.getKey());
                continue;
            }
            long chainlength = decoded.chainlength();
            long transitionEpoch = decoded.transitionEpoch();
            long confirmingEpoch = decoded.confirmingEpoch();
            boolean deferred = decoded.deferred();
            byte[] blockBytes = decoded.blockHash();
            byte[] beaconBytes = decoded.beaconHash();
            Block block;
            Block beacon = null;
            try {
                block = store.get(net.bigtai.core.Sha256Hash.wrap(blockBytes));
                if (!isAllZero(beaconBytes)) {
                    beacon = store.get(net.bigtai.core.Sha256Hash.wrap(beaconBytes));
                }
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "could not load pending PoS transition " + entry.getKey(), e);
            }
            boolean staleBeacon = block == null || beacon == null;
            if (block != null && beacon != null) {
                try {
                    // H-f: the confirming beacon must still be on the CURRENT
                    // branch. A row written before a reorg must not apply its
                    // transition from a branch the chain no longer has.
                    staleBeacon = !stillConfirmed(block, store)
                            || !stillConfirmed(beacon, store);
                } catch (Exception e) {
                    // C2: unreadable chain state aborts the batch so the retry
                    // sees the same pending row.
                    throw new net.bigtai.server.data.TransientCheckException(
                            "could not verify pending PoS transition " + entry.getKey(), e);
                }
            }
            if (block == null || staleBeacon || !appliesAt(block)) {
                // The block left the store (pruned/reverted), is unconfirmed,
                // or its beacon is off the current branch: the retry has no
                // meaning. Drop the row so it cannot accumulate forever.
                try {
                    store.deletePosState(SERVICE, entry.getKey());
                } catch (Exception e) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "could not drop stale pending transition " + entry.getKey(), e);
                }
                continue;
            }
            ops.add(new PosOperation(chainlength, block, -1L,
                    deferred ? transitionEpoch : -1L, confirmingEpoch, beacon));
        }
    }

    /** H2: drop pending transition markers written by an unconfirmed beacon. */
    private static void clearPendingTransitionsForBeacon(net.bigtai.core.Sha256Hash beaconHash,
            BlockStoreInterface store) {
        if (beaconHash == null) {
            return;
        }
        try {
            Map<String, byte[]> pending = store.getPosStateByServicePrefix(SERVICE, PENDING_PREFIX);
            byte[] wanted = beaconHash.getBytes();
            for (Map.Entry<String, byte[]> entry : pending.entrySet()) {
                byte[] payload = entry.getValue();
                if (payload == null) {
                    continue;
                }
                int beaconOffset;
                if (payload.length == PENDING_PAYLOAD_BYTES) {
                    beaconOffset = 56;
                } else if (payload.length == LEGACY_PENDING_PAYLOAD_BYTES) {
                    beaconOffset = 48;
                } else {
                    continue;
                }
                byte[] stored = java.util.Arrays.copyOfRange(payload, beaconOffset, beaconOffset + 32);
                if (!isAllZero(stored) && java.util.Arrays.equals(stored, wanted)) {
                    store.deletePosState(SERVICE, entry.getKey());
                }
            }
        } catch (Exception e) {
            // H-f: a failed clear must abort the unwind (and be retried), not
            // leave a marker that can apply a transition from a dead branch.
            throw new net.bigtai.server.data.TransientCheckException(
                    "pending transition markers could not be cleared for beacon " + beaconHash, e);
        }
    }

    private static boolean isAllZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static void rememberStakeKey(Block stake, BlockStoreInterface store) {
        try {
            if (stake.getTransactions() == null || stake.getTransactions().isEmpty()
                    || stake.getTransactions().get(0).getData() == null) {
                return;
            }
            byte[][] parts = StakeService.parseStakeDepositData(stake.getTransactions().get(0).getData());
            if (parts.length > 0 && parts[0] != null && parts[0].length > 0) {
                ValidatorPubkeyStore.remember(parts[0], store);
            }
        } catch (java.io.IOException e) {
            // Malformed deposit: no key to index; validation decides the block.
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "could not index the confirmed STAKE key for " + stake.getHashAsString(), e);
        }
    }

    /**
     * M5/P3: persists the chain facts a failed transition needs for its retry.
     *
     * @param deferredEpoch the churn-deferral epoch, or {@code -1} for a
     *                      failure retry that must re-derive the block's own
     *                      epoch exactly as a clean apply would
     * @param confirmingChainEpoch the original CONFIRMING beacon's chain
     *                      epoch (used by slash/exit withdrawable state)
     */
    private static void recordPendingTransition(Block block, long deferredEpoch,
            long confirmingChainEpoch, Block confirmingBeacon, BlockStoreInterface store) {
        if (block == null || confirmingBeacon == null) {
            // H-f: never record a zero beacon. Without a branch identity the
            // drain path cannot tell whether the retry belongs to this chain.
            log.warn("Not recording a pending PoS transition without a confirming beacon for {}",
                    block == null ? "null" : block.getHashAsString());
            return;
        }
        String key = pendingKey(block, confirmingBeacon);
        byte[] payload = java.nio.ByteBuffer.allocate(PENDING_PAYLOAD_BYTES)
                .putLong(chainlengthOf(block, store))
                .putLong(deferredEpoch)
                .putLong(confirmingChainEpoch)
                .put(block.getHash().getBytes())
                .put(confirmingBeacon.getHash().getBytes())
                .put((byte) (deferredEpoch >= 0 ? 1 : 0))
                .array();
        try {
            store.savePosState(SERVICE, key, payload);
        } catch (Exception e) {
            // H-4: if the retry marker cannot be written, the confirmation must
            // abort rather than commit a partially-applied transition.
            throw new net.bigtai.server.data.TransientCheckException(
                    "could not record durable retry for PoS transition "
                            + block.getHashAsString(), e);
        }
    }

    /**
     * STK-N17 (2026-12-13 review): key a durable requeue by the beacon that WROTE
     * it. The old key was only the transition block, so a requeue written by a
     * later beacon overwrote the earlier record; unwinding the later beacon then
     * deleted the only row and could not restore the earlier queued apply.
     */
    private static String pendingKey(Block block, Block confirmingBeacon) {
        return PENDING_PREFIX + Utils.HEX.encode(confirmingBeacon.getHash().getBytes())
                + "_" + Utils.HEX.encode(block.getHash().getBytes());
    }

    /** M5: clears a transition's pending retry once it applied successfully. */
    private static void clearPendingTransition(Block block, Block confirmingBeacon,
            BlockStoreInterface store) {
        if (block == null || confirmingBeacon == null) {
            return;
        }
        try {
            store.deletePosState(SERVICE, pendingKey(block, confirmingBeacon));
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "could not clear pending PoS transition " + block.getHashAsString(), e);
        }
    }

    /**
     * Adds a {@code pending_<epoch>} row to the ordered stream, unless this
     * batch already supplied a boundary for the same epoch (the fresh boundary is
     * the authoritative one). Ascending order comes from the chainlength sort.
     */
    private static void drainPendingLeaks(CasperService casperService, BlockStoreInterface store,
            long slotsPerEpoch, java.util.Set<Long> alreadyScheduled, java.util.List<PosOperation> ops) {
        try {
            Map<String, byte[]> pending = store.getPosStateByServicePrefix(
                    CasperService.LEAK_SERVICE, "pending_");
            if (pending == null || pending.isEmpty()) {
                return;
            }
            for (Map.Entry<String, byte[]> e : pending.entrySet()) {
                long epoch;
                try {
                    epoch = Long.parseLong(e.getKey().substring("pending_".length()));
                } catch (NumberFormatException ignore) {
                    continue;
                }
                if (alreadyScheduled.contains(epoch)) {
                    continue;
                }
                Block beacon;
                try {
                    beacon = store.get(net.bigtai.core.Sha256Hash.wrap(e.getValue()));
                } catch (Exception e2) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "pending inactivity leak beacon is not readable for epoch " + epoch, e2);
                }
                if (beacon == null) {
                    continue;
                }
                // A pending row written by an older build may name a non-canonical
                // beacon. Normalize before computing its stream position so the
                // retry lands at the same chainlength as the boundary-time
                // application.
                Block anchor = casperService.canonicalLeakBoundary(epoch, beacon, store);
                if (anchor != null) {
                    beacon = anchor;
                }
                // STK-4 (review 2026-12-05): a row deferred on a branch that was
                // since unwound must not apply that branch's leak to the live
                // chain. The live branch schedules its own boundary for the epoch.
                if (!stillConfirmed(beacon, store)) {
                    store.deletePosState(CasperService.LEAK_SERVICE, e.getKey());
                    log.info("Dropped pending inactivity leak epoch {}: its boundary {} is no longer confirmed",
                            epoch, beacon.getHashAsString());
                    continue;
                }
                long chainlength = chainlengthOf(beacon, store);
                if (chainlength <= 0) {
                    // The boundary's evaluation row is gone; place the retry at
                    // the epoch's canonical boundary position instead of dropping
                    // it (pending rows are never pruned).
                    chainlength = (epoch + 1) * slotsPerEpoch;
                }
                ops.add(new PosOperation(chainlength, beacon, epoch));
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // F6 (2026-12-05 review): an unreadable pending set is not "none
            // pending". Abort the batch so the same epoch cannot be skipped and
            // a later epoch applied ahead of it.
            throw new net.bigtai.server.data.TransientCheckException(
                    "pending inactivity leaks are not readable", e);
        }
    }

    /**
     * F6: true when a strictly earlier leak epoch is still recorded as pending.
     * The leak is cumulative, so a later epoch must not be applied while an
     * earlier one is unresolved.
     */
    private static boolean hasEarlierPendingLeak(long epoch, BlockStoreInterface store) {
        try {
            Map<String, byte[]> keys = store.getPosStateByServicePrefix(
                    CasperService.LEAK_SERVICE, "pending_");
            if (keys == null || keys.isEmpty()) {
                return false;
            }
            for (String key : keys.keySet()) {
                try {
                    long pendingEpoch = Long.parseLong(key.substring("pending_".length()));
                    if (pendingEpoch < epoch) {
                        return true;
                    }
                } catch (NumberFormatException ignore) {
                    // malformed key: ignore
                }
            }
            return false;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "pending inactivity leaks are not readable", e);
        }
    }

    /** One transition block: idempotent per block hash, indexed by the confirming beacon. */
    static long epochOf(Block block, BlockStoreInterface store, long slotsPerEpoch) {
        long position = net.bigtai.server.service.StakeService.chainPositionOf(block, store);
        return position >= 0 && slotsPerEpoch > 0 ? position / slotsPerEpoch : 0L;
    }

    /**
     * F9 (2026-12-04 review): validators may not join or leave faster than
     * {@code max(1, active/32)} per epoch. The cap is a pure function of the
     * branch's active set and the chain-ordered confirmation ledgers, so every
     * node defers the same blocks.
     */
    static long churnCap(long activeValidators) {
        return StakeService.churnLimit(activeValidators);
    }

    /** F9: true when the epoch already used its join/leave slots. */
    static boolean churnDefers(long usedByOthers, long cap) {
        return usedByOthers >= cap;
    }

    /**
     * F9: how many other STAKE (join) or EXIT (leave) transitions this epoch's
     * chain already confirmed, from the branch-keyed confirmation ledgers. The
     * current block is excluded so the decision does not depend on whether its
     * ledger row was written before or after this call.
     */
    static long churnUsedByOthers(Block block, long epoch, long slotsPerEpoch,
            BlockStoreInterface store) {
        // H5 (2026-12-09 review): count APPLIED transitions for the apply-epoch
        // from the per-block applied markers. The old code counted confirmation
        // ledger rows by their CONFIRMING position, so stakes in one batch
        // counted each other, exits could be counted twice, and a block deferred
        // into a later epoch was never counted in that epoch at all.
        String type = block.getBlockType().name();
        String self = block.getHash().toString();
        long used = 0L;
        try {
            for (Map.Entry<String, byte[]> e : store.getPosStateByServicePrefix(SERVICE, "x_").entrySet()) {
                if (e.getValue() == null) {
                    continue;
                }
                String key = e.getKey();
                int slash = key.lastIndexOf('/');
                String identity = slash >= 0 ? key.substring(slash + 1) : key;
                if (identity.startsWith("x_")) {
                    identity = identity.substring(2);
                }
                if (identity.equals(self)) {
                    continue; // the block under evaluation
                }
                String marker = new String(e.getValue(), StandardCharsets.UTF_8);
                int sep = marker.indexOf('|');
                if (sep <= 0 || !marker.substring(0, sep).equals(type)) {
                    continue;
                }
                try {
                    if (Long.parseLong(marker.substring(sep + 1)) == epoch) {
                        used++;
                    }
                } catch (NumberFormatException ignore) {
                    // malformed marker: cannot count it
                }
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // K6: an unreadable churn ledger is missing chain state, not "no
            // churn was used". Returning 0 applied transitions past the cap.
            throw new net.bigtai.server.data.TransientCheckException(
                    "churn usage is not derivable", e);
        }
        return used;
    }

    private static long churnCapReachedUsed(Block block, long epoch, long slotsPerEpoch,
            Block confirmingBeacon, BlockStoreInterface store) {
        if (slotsPerEpoch <= 0) {
            return -1L;
        }
        long active = 0L;
        // SX-1 (2026-12-17 review): the active set is read on the CONFIRMING
        // beacon's ancestry. The old anchor was block.getPrevBlockHash() — a
        // value the STAKE submitter chooses — so a block could name an old
        // beacon and be measured against a smaller/stale validator set.
        Sha256Hash anchor = confirmingBeacon != null ? confirmingBeacon.getHash()
                : block.getPrevBlockHash();
        try {
            java.util.List<net.bigtai.core.StakeRecord> set = SlotService.seatValidatorsForEpoch(
                    epoch, anchor, store, slotsPerEpoch);
            active = set == null ? 0L : set.size();
        } catch (Exception e) {
            // K6: a failed active-set read is not "no churn used".
            throw new net.bigtai.server.data.TransientCheckException(
                    "active set for churn is not derivable", e);
        }
        return churnUsedByOthers(block, epoch, slotsPerEpoch, store) - churnCap(active);
    }

    static void applyTransition(StakeService stakeService, Block block, long chainEpoch,
            long confirmingChainEpoch, long slotsPerEpoch, Block confirmingBeacon, boolean deferred,
            BlockStoreInterface store) {
        if (!appliesAt(block)) {
            return;
        }
        String key = key(block);
        // K6: derive the block's own epoch OUTSIDE the retry sink. A store
        // failure here must retry the confirmation, never be recorded as a
        // churn deferral at a different epoch.
        long applyEpoch;
        try {
            if (deferred || confirmingBeacon != null) {
                // SX-1 (2026-12-17 review): a transition takes effect at the
                // CONFIRMING beacon's chain epoch, never at the submitter-chosen
                // prevBlockHash. A STAKE that sets prev=genesis otherwise skipped
                // both the activation delay and the churn cap, and its stake
                // could be counted in past epochs' finality (rolling derived
                // finality back). The caller passes the confirming beacon's own
                // epoch (or the later apply epoch for a churn deferral), so every
                // node derives the same value from the same chain.
                if (chainEpoch < 0) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "confirming beacon epoch is not derivable for "
                                    + block.getHashAsString());
                }
                applyEpoch = chainEpoch;
            } else {
                // Legacy/test callers that do not pass a beacon keep the
                // historical derivation. The live confirm path always passes
                // the confirming beacon.
                applyEpoch = epochOf(block, store, slotsPerEpoch);
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "transition epoch is not derivable for " + block.getHashAsString(), e);
        }
        // P3: slash/exit withdrawable state always uses the ORIGINAL confirming
        // beacon's epoch, both on a clean apply and on a failure retry.
        long confirmationEpoch = confirmingChainEpoch >= 0 ? confirmingChainEpoch : applyEpoch;
        try {
            if (store.getPosState(SERVICE, key) != null) {
                return; // already applied — idempotent per block hash
            }
            boolean joinOrLeave = block.getBlockType() == BlockType.BLOCKTYPE_STAKE
                    || block.getBlockType() == BlockType.BLOCKTYPE_EXIT;
            if (joinOrLeave && churnCapReachedUsed(block, applyEpoch, slotsPerEpoch, confirmingBeacon,
                    store) >= 0) {
                // F9: the epoch's join/leave slots are taken. Queue this block for
                // the next epoch; its activation/withdrawable epoch is derived
                // from the LATER apply epoch, so deferral is real.
                recordPendingTransition(block, applyEpoch + 1, confirmationEpoch, confirmingBeacon, store);
                log.info("Churn cap reached at epoch {}; deferring {} to epoch {}",
                        applyEpoch, block.getHashAsString(), applyEpoch + 1);
                return;
            }
            boolean changed = true;
            switch (block.getBlockType()) {
                case BLOCKTYPE_STAKE:
                    // SX-1: the activation epoch runs from the chain-derived
                    // apply epoch (confirming beacon parent), not the STAKE's
                    // own prevBlockHash. The genesis bootstrap epoch keeps the
                    // immediate activation so the first validators can start.
                    long stakeActivation = applyEpoch <= 0 ? 0L
                            : applyEpoch + net.bigtai.server.service.StakeService.activationDelayEpochs();
                    changed = stakeService.applyStakeBlockChanged(block, store, stakeActivation,
                            confirmingBeacon);
                    // The confirmation ledger is written by applyConfirmed for
                    // every confirmed STAKE block, independent of this gate.
                    break;
                case BLOCKTYPE_SLASHING:
                    // STK-N15 (2026-12-13 review): a slash takes effect at the
                    // CONFIRMING BEACON'S PARENT position, never the container's
                    // own (submitter-chosen) parent. The parent position and the
                    // epoch derived from it decide which epochs the slash burns.
                    if (confirmingBeacon == null) {
                        throw new net.bigtai.server.data.TransientCheckException(
                                "slashing transition has no confirming beacon for "
                                        + block.getHashAsString());
                    }
                    long confirmationPosition = confirmationParentPosition(confirmingBeacon, store);
                    if (confirmationPosition < 0) {
                        throw new net.bigtai.server.data.TransientCheckException(
                                "confirming beacon parent position is not derivable for "
                                        + confirmingBeacon.getHashAsString());
                    }
                    long confirmationEpochAtParent = chainEpochAtPosition(confirmationPosition,
                            slotsPerEpoch, confirmingBeacon);
                    stakeService.applySlashingBlockDeferred(block, store, confirmationPosition,
                            confirmingBeacon.getHash());
                    stakeService.applySlashingConfirmed(block, confirmationEpochAtParent, store,
                            confirmingBeacon.getHash(), confirmationPosition);
                    break;
                case BLOCKTYPE_EXIT:
                    stakeService.applyExitBlock(block, store);
                    if (confirmingBeacon != null) {
                        long exitConfirmationPosition = confirmationParentPosition(confirmingBeacon, store);
                        if (exitConfirmationPosition < 0) {
                            throw new net.bigtai.server.data.TransientCheckException(
                                    "confirming beacon parent position is not derivable for "
                                            + confirmingBeacon.getHashAsString());
                        }
                        // C5: when churn deferred the EXIT, the branch-effective
                        // exit position is the admitted apply-epoch boundary
                        // (applyEpoch * slots - 1), not the original confirming
                        // parent. Both exclusion and withdrawable epoch follow it.
                        long exitPosition = branchEffectiveExitPosition(exitConfirmationPosition,
                                applyEpoch, slotsPerEpoch, confirmingBeacon);
                        long exitEpoch = chainEpochAtPosition(exitPosition, slotsPerEpoch, confirmingBeacon);
                        stakeService.applyExitConfirmed(block, exitEpoch, confirmingBeacon, exitPosition, store);
                    } else {
                        stakeService.applyExitConfirmed(block, confirmationEpoch, store);
                    }
                    break;
                default:
                    return;
            }
            if (!changed) {
                // 2026-12-18 review: a STAKE rejected/dropped at apply must not
                // write the per-block applied marker, because churnUsedByOthers
                // counts that marker as a consumed join slot. Drop any stale
                // retry row and leave the epoch's slot available.
                log.info("STAKE {} applied no state change; not consuming a join slot",
                        block.getHashAsString());
                clearPendingTransition(block, confirmingBeacon, store);
                return;
            }
            // H5: carry the APPLY epoch on the per-block marker so the churn cap
            // counts applied transitions per apply-epoch, not confirming
            // positions.
            String marker = joinOrLeave
                    ? block.getBlockType().name() + "|" + applyEpoch
                    : block.getBlockType().name();
            byte[] kind = marker.getBytes(StandardCharsets.UTF_8);
            store.savePosState(SERVICE, key, kind);
            if (confirmingBeacon != null) {
                // Indexed by the CONFIRMING BEACON as well: the unwind set only
                // contains reward-chain blocks, so a referenced STAKE/SLASHING/
                // EXIT block is unconfirmed by traversal and would never be found
                // from the set alone.
                store.savePosState(SERVICE, beaconKey(confirmingBeacon, block), kind);
            }
            // M5: the transition is complete, so a retry marker from an earlier
            // failed attempt (re-delivery, takeover or restart) is obsolete.
            clearPendingTransition(block, confirmingBeacon, store);
            net.bigtai.server.service.base.ConsensusFixMetrics.notePosTransitionApplied();
        } catch (net.bigtai.server.data.TransientCheckException e) {
            // K6: a store failure must retry the whole confirmation at the
            // SAME epoch facts; recording a deferral here changed the epoch.
            throw e;
        } catch (net.bigtai.exception.VerificationException.MissingDependencyException e) {
            // P3: a missing dependency inside a transition is chain state not
            // yet present, not a verdict. Retry the whole confirmation.
            throw new net.bigtai.server.data.TransientCheckException(
                    "transition dependency is not available for " + block.getHashAsString(), e);
        } catch (net.bigtai.exception.BlockStoreException e) {
            // F2: a store failure at ANY write point inside a transition must
            // abort the enclosing confirmation batch so the transaction rolls
            // back. Catching it, recording a retry marker and returning
            // committed whatever partial state the transition had already
            // written (for example the lifecycle pre-image before the exit
            // state), and the retry then operated from a corrupted pre-image.
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirm-time PoS transition failed in the store for "
                            + block.getHashAsString(), e);
        } catch (Exception e) {
            // F2: deterministic inapplicable transitions return changed=false
            // explicitly; an unexpected failure may still have written part of
            // the transition, so it aborts the batch and retries from a clean
            // rollback rather than committing partial state on this node only.
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirm-time PoS transition failed for " + block.getHashAsString(), e);
        }
    }

    /** A leak retry or a transition block at one chain position. */
    private static final class PosOperation {
        final long chainlength;
        final Block block;
        final long leakEpoch; // >= 0 for a leak, -1 for a transition
        /** Stored churn/deferral epoch for a durable retry; -1 means none. */
        final long chainEpoch;
        /** The CONFIRMING beacon's chain epoch for slashing/exit. */
        final long confirmingChainEpoch;
        /** Stored confirming beacon for a durable retry; null means the batch's. */
        final Block confirmingBeacon;

        PosOperation(long chainlength, Block block, long leakEpoch) {
            this(chainlength, block, leakEpoch, -1L, -1L, null);
        }

        PosOperation(long chainlength, Block block, long leakEpoch, long chainEpoch,
                long confirmingChainEpoch, Block confirmingBeacon) {
            this.chainlength = chainlength;
            this.block = block;
            this.leakEpoch = leakEpoch;
            this.chainEpoch = chainEpoch;
            this.confirmingChainEpoch = confirmingChainEpoch;
            this.confirmingBeacon = confirmingBeacon;
        }

        boolean deferred() {
            return chainEpoch >= 0;
        }
    }

    private static long chainlengthOf(Block block, BlockStoreInterface store) {
        try {
            net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(block.getHash());
            return evaluation != null ? evaluation.getChainlength() : -1L;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // 2026-12-12 review: a read failure is not "no chain position". The
            // old -1 silently skipped that epoch's leak or recorded the wrong
            // confirming position, so this node's weights diverged forever.
            if (e instanceof net.bigtai.exception.BlockStoreException
                    || e.getCause() instanceof net.bigtai.exception.BlockStoreException) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "chain position is not readable for " + block.getHashAsString(), e);
            }
            return -1L;
        }
    }

    /**
     * STK-N15 (2026-12-13 review): a slash/exit recorded by a confirming beacon
     * takes effect at the beacon's PARENT position, not at the container's own
     * (submitter-chosen) parent. Returns {@code -1} when the beacon position is
     * not derivable; the caller defers.
     */
    static long confirmationParentPosition(Block confirmingBeacon, BlockStoreInterface store) {
        if (confirmingBeacon == null) {
            return -1L;
        }
        long position = chainlengthOf(confirmingBeacon, store);
        return position > 0 ? position - 1 : -1L;
    }

    /**
     * STK-N15: the epoch of a confirming beacon's parent position. Every node
     * derives the same epoch from the same beacon; a missing epoch length is
     * missing chain configuration, so defer instead of defaulting.
     */
    /**
     * C5: branch-effective EXIT position. For a clean apply this is the
     * confirming beacon's parent position ({@code max(parent, applyEpoch*S - 1)}
     * leaves a non-deferred parent unchanged). A churn-deferred EXIT admitted
     * at a later apply epoch takes effect at that epoch's boundary.
     */
    private static long branchEffectiveExitPosition(long confirmationPosition, long applyEpoch,
            long slotsPerEpoch, Block confirmingBeacon) {
        if (slotsPerEpoch <= 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirming beacon exit boundary is not derivable for "
                            + (confirmingBeacon == null ? "null" : confirmingBeacon.getHashAsString()));
        }
        if (applyEpoch <= 0) {
            return confirmationPosition;
        }
        long boundary;
        try {
            boundary = Math.multiplyExact(applyEpoch, slotsPerEpoch) - 1L;
        } catch (ArithmeticException overflow) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirming beacon exit boundary overflows for "
                            + (confirmingBeacon == null ? "null" : confirmingBeacon.getHashAsString()), overflow);
        }
        return Math.max(confirmationPosition, boundary);
    }

    private static long chainEpochAtPosition(long position, long slotsPerEpoch, Block confirmingBeacon) {
        if (position < 0 || slotsPerEpoch <= 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirming beacon parent epoch is not derivable for "
                            + confirmingBeacon.getHashAsString());
        }
        return position / slotsPerEpoch;
    }

    /** True for a block type that carries a confirm-time PoS transition. */
    private static boolean appliesAt(Block block) {
        BlockType type = block.getBlockType();
        return type == BlockType.BLOCKTYPE_STAKE || type == BlockType.BLOCKTYPE_SLASHING
                || type == BlockType.BLOCKTYPE_EXIT;
    }

    /**
     * LK-N5: the unwind stream. Descending chainlength, and at that position a
     * beacon (whose inactivity leak is reverted) sorts before the PoS transition
     * it confirmed, exactly the reverse of the apply order.
     */
    private static List<Block> orderedUnwind(Collection<Block> blocks, BlockStoreInterface store) {
        return orderedUnwind(blocks, store, null);
    }

    private static List<Block> orderedUnwind(Collection<Block> blocks, BlockStoreInterface store,
            java.util.Map<Block, Long> capturedPositions) {
        List<Block> out = new ArrayList<>(blocks);
        out.sort(Comparator
                .comparingLong((Block b) -> capturedPositions != null && capturedPositions.containsKey(b)
                        ? capturedPositions.get(b) : orderChainlength(b, store)).reversed()
                .thenComparingInt(b -> b.getBlockType() == BlockType.BLOCKTYPE_BEACON ? 0 : 1)
                .thenComparing(Comparator.comparing((Block b) -> b.getHash().toString()).reversed()));
        return out;
    }

    /** Chainlength used only for ordering; a missing row sorts as 0 like {@link #ordered}. */
    private static long orderChainlength(Block block, BlockStoreInterface store) {
        long chainlength = 0L;
        try {
            net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(block.getHash());
            if (evaluation != null) {
                chainlength = evaluation.getChainlength();
            }
        } catch (Exception e) {
            // Unknown position sorts last on unwind; the marker makes the
            // operation idempotent.
        }
        if (chainlength <= 0 && block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            try {
                chainlength = new net.bigtai.core.RewardInfo()
                        .parseChecked(block.getTransactions().get(0).getData()).getChainlength();
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "chain position is not derivable for " + block.getHashAsString(), e);
            }
        }
        return chainlength;
    }

    /** Chainlength order (ascending for apply, descending for unwind), hash as tiebreak. */
    private static List<Block> ordered(Collection<net.bigtai.server.core.BlockWrap> blocks,
            BlockStoreInterface store, boolean reverse) {
        List<Block> out = new ArrayList<>();
        for (net.bigtai.server.core.BlockWrap wrap : blocks) {
            if (wrap != null && wrap.getBlock() != null) {
                out.add(wrap.getBlock());
            }
        }
        java.util.Map<Block, Long> chainlengths = new java.util.HashMap<>();
        for (Block block : out) {
            long chainlength = 0L;
            try {
                net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(block.getHash());
                if (evaluation != null) {
                    chainlength = evaluation.getChainlength();
                }
            } catch (Exception e) {
                // Unknown position sorts first on apply / last on unwind; the
                // marker still makes the operation idempotent.
            }
            if (chainlength <= 0 && block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                // STK-1 (review 2026-12-05): the unwind clears the stored
                // chainlength (-1) before this runs, which reduced the order to
                // hash order and could revert an earlier leak epoch before a
                // later one. The beacon's own RewardInfo carries its position.
                try {
                    chainlength = new net.bigtai.core.RewardInfo()
                            .parseChecked(block.getTransactions().get(0).getData()).getChainlength();
                } catch (Exception e) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "chain position is not derivable for " + block.getHashAsString(), e);
                }
            }
            chainlengths.put(block, chainlength);
        }
        Comparator<Block> byPosition = Comparator
                .comparingLong((Block b) -> chainlengths.getOrDefault(b, 0L))
                .thenComparing(b -> b.getHash().toString());
        out.sort(reverse ? byPosition.reversed() : byPosition);
        return out;
    }

    /** Per-block applied marker (idempotency + direct unwind). */
    static String key(Block block) {
        return "x_" + Utils.HEX.encode(block.getHash().getBytes());
    }

    /** Per-(confirming beacon, transition block) marker for referenced transitions. */
    static String beaconKey(Block beacon, Block block) {
        return beaconPrefix(beacon) + Utils.HEX.encode(block.getHash().getBytes());
    }

    private static String beaconPrefix(Block beacon) {
        return "b_" + Utils.HEX.encode(beacon.getHash().getBytes()) + "_";
    }
}
