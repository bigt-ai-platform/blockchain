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
        if (stakeService == null || blocks == null) {
            return;
        }
        applyWithdrawals(stakeService, chainEpoch, withdrawalEpochLimit, store);
        if (blocks.isEmpty()) {
            return;
        }
        // C6: before the first gated transition, derive the bond set from the
        // STAKE blocks this node never replayed. Idempotent and marked in
        // pos_state, so it runs at most once per activation epoch.
        try {
            stakeService.ensureBondSetSeeded(store);
        } catch (Exception e) {
            log.warn("Bond-set seeding failed (will retry): {}", e.getMessage());
        }
        for (Block block : ordered(blocks, store, false)) {
            if (!appliesAt(stakeService, block, slotsPerEpoch, store)) {
                continue;
            }
            String key = key(block);
            try {
                if (store.getPosState(SERVICE, key) != null) {
                    continue; // already applied — idempotent per block hash
                }
                switch (block.getBlockType()) {
                    case BLOCKTYPE_STAKE:
                        stakeService.applyStakeBlock(block, store);
                        break;
                    case BLOCKTYPE_SLASHING:
                        stakeService.applySlashingBlock(block, store);
                        stakeService.applySlashingConfirmed(block, chainEpoch, store);
                        break;
                    case BLOCKTYPE_EXIT:
                        stakeService.applyExitBlock(block, store);
                        stakeService.applyExitConfirmed(block, chainEpoch, store);
                        break;
                    default:
                        continue;
                }
                byte[] kind = block.getBlockType().name().getBytes(StandardCharsets.UTF_8);
                store.savePosState(SERVICE, key, kind);
                if (confirmingBeacon != null) {
                    // Indexed by the CONFIRMING BEACON as well: the unwind set only
                    // contains reward-chain blocks, so a referenced STAKE/SLASHING/
                    // EXIT block is unconfirmed by traversal and would never be
                    // found from the set alone.
                    store.savePosState(SERVICE, beaconKey(confirmingBeacon, block), kind);
                }
                net.bigtai.server.service.base.L0ConsensusFixGate.notePosTransitionApplied();
            } catch (Exception e) {
                // One inapplicable block must not abort the whole confirmation;
                // a genuinely broken store still fails at the enclosing commit.
                log.warn("Skipping confirm-time PoS transition for {}: {}",
                        block.getHashAsString(), e.getMessage());
            }
        }
    }

    /**
     * Reverts exactly the transitions confirmation applied, in REVERSE
     * chainlength order. A block with no applied marker is left alone: it never
     * applied at confirm, so there is nothing to undo.
     */
    public static void applyUnconfirmed(StakeService stakeService,
            Collection<net.bigtai.server.core.BlockWrap> blocks, long slotsPerEpoch, BlockStoreInterface store) {
        if (stakeService == null || blocks == null || blocks.isEmpty()) {
            return;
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
        for (Block block : toRevert.keySet()) {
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
            stakeService.processWithdrawals(epoch, store);
        } catch (Exception e) {
            // Idempotent: re-executed by the next confirm batch.
            log.warn("Withdrawal processing failed at chain epoch {}: {}", epoch, e.getMessage());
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
