package net.bigtai.server.service;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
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
 * Every transition is (a) gated on the BLOCK's own chain epoch so a replay of
 * pre-activation history takes the legacy path byte for byte, and (b) recorded
 * in {@code pos_state} under the block hash, so applying twice is a no-op and an
 * unwind reverts exactly what confirmation applied.
 */
public final class PosTransitionService {

    private static final Logger log = LoggerFactory.getLogger(PosTransitionService.class);

    /** pos_state service recording which transition kind each block applied. */
    public static final String SERVICE = "postx";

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
     * @param slotsPerEpoch epoch length, for the per-block gate evaluation
     */
    public static void applyConfirmed(StakeService stakeService, Collection<net.bigtai.server.core.BlockWrap> blocks,
            long chainEpoch, long slotsPerEpoch, long withdrawalEpochLimit,
            net.bigtai.core.Block confirmingBeacon, BlockStoreInterface store) {
        applyConfirmed(stakeService, null, blocks, chainEpoch, slotsPerEpoch, withdrawalEpochLimit,
                confirmingBeacon, store);
    }

    /**
     * K3 (2026-11-29 review): the live confirm path also applies the inactivity
     * leak, at the epoch boundary, under its own activation gate. The legacy
     * {@code BlockStoreService.confirmDo} vehicle is unreachable in production,
     * so without this the leak never ran.
     */
    public static void applyConfirmed(StakeService stakeService, CasperService casperService,
            Collection<net.bigtai.server.core.BlockWrap> blocks,
            long chainEpoch, long slotsPerEpoch, long withdrawalEpochLimit,
            net.bigtai.core.Block confirmingBeacon, BlockStoreInterface store) {
        if (stakeService == null || blocks == null) {
            return;
        }
        applyWithdrawals(stakeService, chainEpoch, withdrawalEpochLimit, store);
        // Finding 3: this method is called ONLY for blocks the confirming beacon
        // actually confirmed. Record each STAKE block's confirming reward
        // position here, BEFORE (and independently of) gate B, so the ancestry
        // reader has a positive confirmation fact even in a matrix where G2 is
        // active and B is not. It is never written from a mere connect.
        long confirmingPosition = confirmingBeacon != null ? chainlengthOf(confirmingBeacon, store) : -1L;
        for (net.bigtai.server.core.BlockWrap wrap : blocks) {
            Block confirmed = wrap != null ? wrap.getBlock() : null;
            if (confirmed == null || confirmed.getBlockType() != BlockType.BLOCKTYPE_STAKE) {
                continue;
            }
            long position = confirmingPosition >= 0 ? confirmingPosition : chainlengthOf(confirmed, store);
            // Finding 3: the record names the CONFIRMING beacon, so an ancestry
            // read can reject a confirmation that lives on a different branch.
            StakeService.recordStakeConfirmation(confirmed, confirmingBeacon, position, store);
        }
        if (!blocks.isEmpty()) {
            // C6: before the first gated transition, derive the bond set from the
            // STAKE blocks this node never replayed. Idempotent and marked in
            // pos_state, so it runs at most once per activation epoch.
            try {
                stakeService.ensureBondSetSeeded(store);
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
        if (stakeService == null || blocks == null || blocks.isEmpty()) {
            return;
        }
        if (casperService != null) {
            for (Block block : ordered(blocks, store, true)) {
                if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                    continue;
                }
                try {
                    casperService.revertInactivityLeak(block, store);
                } catch (Exception e) {
                    log.warn("Skipping unconfirm-time inactivity-leak revert for {}: {}",
                            block.getHashAsString(), e.getMessage());
                }
            }
        }
        // Descending chainlength, and BOTH sources:
        //  - blocks in the unwind set that applied a transition themselves;
        //  - referenced transitions confirmed BY a beacon in the set. The unwind
        //    set only holds reward-chain blocks, so a STAKE/SLASHING/EXIT block is
        //    unconfirmed by traversal and is reachable only through this index.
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
                    } catch (Exception e) {
                        continue;
                    }
                    if (referenced != null) {
                        toRevert.putIfAbsent(referenced, Boolean.TRUE);
                    }
                }
            } catch (Exception e) {
                log.warn("Could not enumerate confirm-time transitions of {}: {}",
                        block.getHashAsString(), e.getMessage());
            }
        }
        // Finding 3: confirmation/exit/slash ledgers are branch-keyed. Dropping
        // the rows written by the unconfirmed beacon must not erase another
        // branch's confirmation of the same transition block.
        for (Block block : ordered(blocks, store, true)) {
            if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                StakeService.clearStakeConfirmationsForBeacon(block.getHash(), store);
                StakeService.clearBranchLedgersForBeacon(block.getHash(), store);
            }
        }
        for (Block block : toRevert.keySet()) {
            if (block.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                try {
                    if (!stillConfirmed(block, store)) {
                        StakeService.clearStakeConfirmation(block.getHash(), store);
                    }
                } catch (Exception e) {
                    log.debug("Could not clear stake confirmation for {}: {}",
                            block.getHashAsString(), e.getMessage());
                }
            }
            if (!appliesAt(stakeService, block, slotsPerEpoch, store)) {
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
                        stakeService.revertSlashingBlock(block, store);
                        break;
                    case BLOCKTYPE_EXIT:
                        stakeService.revertExitBlock(block, store);
                        break;
                    default:
                        continue;
                }
                store.deletePosState(SERVICE, key);
                net.bigtai.server.service.base.L0ConsensusFixGate.notePosTransitionReverted();
            } catch (Exception e) {
                // Keep the marker: the next unwind retries the revert rather than
                // leaving state applied on a branch that is already gone.
                log.warn("Skipping unconfirm-time PoS revert for {}: {}",
                        block.getHashAsString(), e.getMessage());
            }
        }
    }

    private static boolean stillConfirmed(Block block, BlockStoreInterface store) {
        try {
            net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(block.getHash());
            return evaluation != null && evaluation.isConfirmed();
        } catch (Exception e) {
            return true; // unknown: do not revert on uncertainty
        }
    }

    /**
     * Bond release, on the live path at last.
     *
     * <p>
     * `processWithdrawals` was only reachable from the dead `confirmDo` (plus an
     * HTTP endpoint), so a slashed or exited validator's bond was never
     * released on any node. It is wired here for gate-B epochs only.
     *
     * <p>
     * Bounded by the FINALIZED epoch: a withdrawal deletes the stake row and its
     * bonds, which an unwind cannot restore. Releasing only at or below finality
     * means no reachable reorg can undo the deposit block, so the deletion stays
     * consistent with every branch a node can still adopt. No finalized
     * checkpoint means no release this batch — the failure mode is a delayed
     * withdrawal, never an unrevertible one.
     */
    private static void applyWithdrawals(StakeService stakeService, long chainEpoch, long withdrawalEpochLimit,
            BlockStoreInterface store) {
        if (withdrawalEpochLimit < 0 || !net.bigtai.server.service.base.L0ConsensusFixGate
                .stateTransitionActive(withdrawalEpochLimit)) {
            return;
        }
        long epoch = Math.min(chainEpoch, withdrawalEpochLimit);
        if (epoch < 0) {
            return;
        }
        try {
            if (net.bigtai.server.service.base.L0ConsensusFixGate.withdrawalEpochActive(epoch)) {
                // Deterministic per-epoch catch-up: the release epoch is the
                // caller's safe epoch, but every epoch since the persisted
                // cursor is processed in order. Two nodes whose local finality
                // heights differ therefore still record the same per-epoch
                // release sets (second-review K2 residual).
                stakeService.processWithdrawalsThrough(epoch, store);
            } else {
                // Gate-off path: preserve the legacy per-call churn cap byte for
                // byte (no cursor, no catch-up).
                stakeService.processWithdrawals(epoch, store);
            }
        } catch (Exception e) {
            // Idempotent: re-executed by the next confirm batch.
            log.warn("Withdrawal processing failed at chain epoch {}: {}", epoch, e.getMessage());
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
        boolean leakConfigured = casperService != null && slotsPerEpoch > 0
                && net.bigtai.server.service.base.L0ConsensusFixGate.inactivityLeakEpoch()
                        != net.bigtai.server.service.base.L0ConsensusFixGate.NEVER_ACTIVATE;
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
                    if (leakEpoch >= 0
                            && net.bigtai.server.service.base.L0ConsensusFixGate
                                    .inactivityLeakActive(leakEpoch)) {
                        Block anchor = casperService.canonicalLeakBoundary(leakEpoch, block, store);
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
                    ops.add(new PosOperation(chainlength, block, -1L));
                }
            }
        }

        if (leakConfigured) {
            ops.addAll(leakByEpoch.values());
            drainPendingLeaks(casperService, store, slotsPerEpoch, leakByEpoch.keySet(), ops);
        }

        ops.sort(java.util.Comparator
                .comparingLong((PosOperation op) -> op.chainlength)
                // Transition (leakEpoch < 0) before a leak at the same position.
                .thenComparingInt(op -> op.leakEpoch >= 0 ? 1 : 0)
                .thenComparing(op -> op.block.getHash().toString()));

        for (PosOperation op : ops) {
            if (op.leakEpoch >= 0) {
                try {
                    casperService.applyInactivityLeak(op.leakEpoch, op.block, store);
                } catch (Exception e) {
                    // Idempotent: the next confirm batch retries the same epoch.
                    log.warn("Skipping confirm-time inactivity leak for epoch {}: {}",
                            op.leakEpoch, e.getMessage());
                }
                continue;
            }
            applyTransition(stakeService, op.block, chainEpoch, slotsPerEpoch, confirmingBeacon, store);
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
            for (Map.Entry<String, byte[]> e : pending.entrySet()) {
                long epoch;
                try {
                    epoch = Long.parseLong(e.getKey().substring("pending_".length()));
                } catch (NumberFormatException ignore) {
                    continue;
                }
                if (alreadyScheduled.contains(epoch)
                        || !net.bigtai.server.service.base.L0ConsensusFixGate
                                .inactivityLeakActive(epoch)) {
                    continue;
                }
                Block beacon;
                try {
                    beacon = store.get(net.bigtai.core.Sha256Hash.wrap(e.getValue()));
                } catch (Exception ignore) {
                    beacon = null;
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
                long chainlength = chainlengthOf(beacon, store);
                if (chainlength <= 0) {
                    // The boundary's evaluation row is gone; place the retry at
                    // the epoch's canonical boundary position instead of dropping
                    // it (pending rows are never pruned).
                    chainlength = (epoch + 1) * slotsPerEpoch;
                }
                ops.add(new PosOperation(chainlength, beacon, epoch));
            }
        } catch (Exception e) {
            log.warn("Could not read pending inactivity leaks: {}", e.getMessage());
        }
    }

    /** One transition block: idempotent per block hash, indexed by the confirming beacon. */
    private static void applyTransition(StakeService stakeService, Block block, long chainEpoch,
            long slotsPerEpoch, Block confirmingBeacon, BlockStoreInterface store) {
        if (!appliesAt(stakeService, block, slotsPerEpoch, store)) {
            return;
        }
        String key = key(block);
        try {
            if (store.getPosState(SERVICE, key) != null) {
                return; // already applied — idempotent per block hash
            }
            switch (block.getBlockType()) {
                case BLOCKTYPE_STAKE:
                    stakeService.applyStakeBlock(block, store);
                    // The confirmation ledger is written by applyConfirmed for
                    // every confirmed STAKE block, independent of this gate.
                    break;
                case BLOCKTYPE_SLASHING:
                    stakeService.applySlashingBlock(block, store);
                    stakeService.applySlashingConfirmed(block, chainEpoch, store);
                    if (confirmingBeacon != null) {
                        stakeService.recordSlashConfirmation(block, confirmingBeacon, store);
                    }
                    break;
                case BLOCKTYPE_EXIT:
                    stakeService.applyExitBlock(block, store);
                    stakeService.applyExitConfirmed(block, chainEpoch, store);
                    if (confirmingBeacon != null) {
                        StakeService.recordExitConfirmation(block, confirmingBeacon, store);
                    }
                    break;
                default:
                    return;
            }
            byte[] kind = block.getBlockType().name().getBytes(StandardCharsets.UTF_8);
            store.savePosState(SERVICE, key, kind);
            if (confirmingBeacon != null) {
                // Indexed by the CONFIRMING BEACON as well: the unwind set only
                // contains reward-chain blocks, so a referenced STAKE/SLASHING/
                // EXIT block is unconfirmed by traversal and would never be found
                // from the set alone.
                store.savePosState(SERVICE, beaconKey(confirmingBeacon, block), kind);
            }
            net.bigtai.server.service.base.L0ConsensusFixGate.notePosTransitionApplied();
        } catch (Exception e) {
            // One inapplicable block must not abort the whole confirmation; a
            // genuinely broken store still fails at the enclosing commit.
            log.warn("Skipping confirm-time PoS transition for {}: {}", block.getHashAsString(),
                    e.getMessage());
        }
    }

    /** A leak retry or a transition block at one chain position. */
    private static final class PosOperation {
        final long chainlength;
        final Block block;
        final long leakEpoch; // >= 0 for a leak, -1 for a transition

        PosOperation(long chainlength, Block block, long leakEpoch) {
            this.chainlength = chainlength;
            this.block = block;
            this.leakEpoch = leakEpoch;
        }
    }

    private static long chainlengthOf(Block block, BlockStoreInterface store) {
        try {
            net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(block.getHash());
            return evaluation != null ? evaluation.getChainlength() : -1L;
        } catch (Exception e) {
            return -1L;
        }
    }

    /** True when this block's own epoch is inside the state-transition activation. */
    private static boolean appliesAt(StakeService stakeService, Block block, long slotsPerEpoch,
            BlockStoreInterface store) {
        BlockType type = block.getBlockType();
        if (type != BlockType.BLOCKTYPE_STAKE && type != BlockType.BLOCKTYPE_SLASHING
                && type != BlockType.BLOCKTYPE_EXIT) {
            return false;
        }
        return net.bigtai.server.service.base.L0ConsensusFixGate.stateTransitionActive(
                StakeService.evaluationEpoch(block, store, slotsPerEpoch));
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
            chainlengths.put(block, chainlength);
        }
        Comparator<Block> byPosition = Comparator
                .comparingLong((Block b) -> chainlengths.getOrDefault(b, 0L))
                .thenComparing(b -> b.getHash().toString());
        out.sort(reverse ? byPosition.reversed() : byPosition);
        return out;
    }

    /** Per-block applied marker (idempotency + direct unwind). */
    private static String key(Block block) {
        return "x_" + Utils.HEX.encode(block.getHash().getBytes());
    }

    /** Per-(confirming beacon, transition block) marker for referenced transitions. */
    private static String beaconKey(Block beacon, Block block) {
        return beaconPrefix(beacon) + Utils.HEX.encode(block.getHash().getBytes());
    }

    private static String beaconPrefix(Block beacon) {
        return "b_" + Utils.HEX.encode(beacon.getHash().getBytes()) + "_";
    }
}
