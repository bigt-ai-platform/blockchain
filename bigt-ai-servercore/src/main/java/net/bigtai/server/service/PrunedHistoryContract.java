package net.bigtai.server.service;

import java.util.List;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UTXO;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.server.data.TransactionStatusRecord;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.schedule.BlockPruneService;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;

/**
 * Deterministic read contract for pruned history (R10/R20, Phase 3a).
 *
 * <p>A node has a retained-history floor derived from the persisted
 * {@code prune/blocks} chainlength and, on a snapshot-imported node, the
 * verified {@code snapfloor/floor} checkpoint chainlength. A read below that
 * floor, or a record whose block bytes were blanked, throws
 * {@link PrunedHistoryException}; API/RPC paths translate that to
 * {@link ErrorResponse#PRUNED_HISTORY} with the canonical message shape. A
 * normal unknown record stays a 404/empty result, and an unreadable floor or
 * incomplete local state remains a separate defer error
 * ({@link ErrorResponse#HISTORY_DEFERRED}).</p>
 */
public final class PrunedHistoryContract {

    /** Prune floor value when no block history has ever been pruned. */
    public static final long NO_FLOOR = 1L;

    private PrunedHistoryContract() {
    }

    /**
     * Current retained-history floor in reward chainlength terms. Positions
     * strictly below this value are pruned or not carried by the snapshot; the
     * floor position itself remains readable when its bytes exist.
     */
    public static long floorChainlength(BlockStoreInterface store) throws BlockStoreException {
        if (store == null) {
            return NO_FLOOR;
        }
        long pruneFloor = BlockPruneService.prunedChainLength(store);
        long snapshotFloor = NO_FLOOR;
        SnapshotFloor floor = snapshotFloor(store);
        if (floor != null) {
            snapshotFloor = Math.max(NO_FLOOR, floor.checkpointChainlength);
        }
        return Math.max(pruneFloor, snapshotFloor);
    }

    /** The verified floor record, or {@code null} when this store has none. */
    public static SnapshotFloor snapshotFloor(BlockStoreInterface store)
            throws BlockStoreException {
        if (store == null) {
            return null;
        }
        return new SnapfloorState(store).loadFloor();
    }

    /** Hex checkpoint hash bound to the snapshot floor, or empty when absent. */
    public static String snapshotFloorHashHex(BlockStoreInterface store)
            throws BlockStoreException {
        SnapshotFloor floor = snapshotFloor(store);
        return floor == null || floor.checkpointHash == null
                || floor.checkpointHash.length == 0
                ? "" : net.bigtai.core.Utils.HEX.encode(floor.checkpointHash);
    }

    /** Reject a single chainlength position below the retained floor. */
    public static void requirePositionReadable(BlockStoreInterface store, String kind,
            long chainlength, String target) throws BlockStoreException, PrunedHistoryException {
        long floor = floorChainlength(store);
        if (floor > NO_FLOOR && chainlength < floor) {
            throw new PrunedHistoryException(kind, target, floor);
        }
    }

    /**
     * Reject a query range that reaches below the retained floor. A range
     * starting at or above the floor is allowed; a completely below-floor
     * range and a range spanning the floor both fail closed instead of
     * silently returning the surviving suffix.
     */
    public static void requireRangeReadable(BlockStoreInterface store, String kind,
            long startChainlength, long endChainlength)
            throws BlockStoreException, PrunedHistoryException {
        long floor = floorChainlength(store);
        if (floor > NO_FLOOR && startChainlength < floor) {
            throw new PrunedHistoryException(kind,
                    "range " + startChainlength + ".." + endChainlength, floor);
        }
    }

    /**
     * Reject a block/hash-targeted read when the block row exists with blanked
     * bytes or its retained chainlength is below the persisted floor.
     */
    public static void assertBlockReadable(BlockStoreInterface store, Sha256Hash hash,
            String kind) throws BlockStoreException, PrunedHistoryException {
        assertBlockReadable(store, hash, kind,
                hash == null ? null : hash.toString());
    }

    /**
     * Same as {@link #assertBlockReadable(BlockStoreInterface, Sha256Hash, String)}
     * with a canonical target label (for a lookup keyed by another identity such
     * as a transaction hash or output key).
     */
    public static void assertBlockReadable(BlockStoreInterface store, Sha256Hash hash,
            String kind, String target) throws BlockStoreException, PrunedHistoryException {
        if (store == null || hash == null) {
            return;
        }
        long floor = floorChainlength(store);
        assertBlockReadableAtFloor(store, hash, kind, target, floor);
    }

    private static void assertBlockReadableAtFloor(BlockStoreInterface store, Sha256Hash hash,
            String kind, String target, long floor)
            throws BlockStoreException, PrunedHistoryException {
        if (store == null || hash == null) {
            return;
        }
        boolean pruned;
        try {
            pruned = store.isBlockPruned(hash);
        } catch (UnsupportedOperationException notSupported) {
            pruned = false;
        }
        if (pruned) {
            throw new PrunedHistoryException(kind, target, floor);
        }
        if (floor > NO_FLOOR) {
            BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(hash);
            if (evaluation != null && evaluation.getChainlength() < floor) {
                throw new PrunedHistoryException(kind, target, floor);
            }
        }
    }

    /** Resolve the reward-chain block hash at the floor position, or defer. */
    private static Sha256Hash floorBlockHash(BlockStoreInterface store, long floor)
            throws BlockStoreException {
        TXReward reward;
        try {
            reward = store.getRewardConfirmedAtHeight(floor);
        } catch (UnsupportedOperationException notSupported) {
            reward = null;
        }
        if (reward != null && reward.getBlockHash() != null) {
            return reward.getBlockHash();
        }
        SnapshotFloor snapshot = snapshotFloor(store);
        if (snapshot != null && snapshot.checkpointChainlength == floor
                && snapshot.checkpointHash != null && snapshot.checkpointHash.length == 32) {
            return Sha256Hash.wrap(snapshot.checkpointHash);
        }
        throw new TransientCheckException(
                "floor block metadata unavailable for chainlength " + floor);
    }

    /** Height of the reward-chain block at the persisted floor, or 0 with no floor. */
    public static long floorHeight(BlockStoreInterface store) throws BlockStoreException {
        long floor = floorChainlength(store);
        if (floor <= NO_FLOOR) {
            return 0L;
        }
        Sha256Hash hash = floorBlockHash(store, floor);
        BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(hash);
        if (evaluation == null) {
            throw new TransientCheckException(
                    "floor block evaluation unavailable for chainlength " + floor);
        }
        return evaluation.getHeight();
    }

    /** Block time (seconds) of the reward-chain block at the floor, or -1 with no floor. */
    public static long floorBlockTimeSeconds(BlockStoreInterface store) throws BlockStoreException {
        long floor = floorChainlength(store);
        if (floor <= NO_FLOOR) {
            return -1L;
        }
        Sha256Hash hash = floorBlockHash(store, floor);
        Block block;
        try {
            block = store.get(hash);
        } catch (UnsupportedOperationException notSupported) {
            block = null;
        }
        if (block == null) {
            throw new TransientCheckException(
                    "floor block time unavailable for chainlength " + floor);
        }
        return block.getTimeSeconds();
    }

    /**
     * Slot (seconds-scale consensus slot) of the reward-chain block at the
     * persisted floor. A snapshot floor carries its verified checkpoint slot;
     * otherwise the retained {@code blocks.slot} header column supplies it.
     * Missing metadata is a defer, never a guessed value.
     */
    public static long floorBlockSlot(BlockStoreInterface store) throws BlockStoreException {
        long floor = floorChainlength(store);
        if (floor <= NO_FLOOR) {
            return -1L;
        }
        SnapshotFloor snapshot = snapshotFloor(store);
        if (snapshot != null && snapshot.checkpointChainlength == floor
                && snapshot.checkpointSlot >= 0) {
            return snapshot.checkpointSlot;
        }
        Sha256Hash hash = floorBlockHash(store, floor);
        long slot = store.getBlockSlot(hash);
        if (slot < 0) {
            throw new TransientCheckException(
                    "floor block slot unavailable for chainlength " + floor);
        }
        return slot;
    }

    /** Reject a slot selector below the persisted floor block's slot. */
    public static void requireSlotReadable(BlockStoreInterface store, String kind, long slot)
            throws BlockStoreException, PrunedHistoryException {
        long floor = floorChainlength(store);
        if (floor <= NO_FLOOR) {
            return;
        }
        long floorSlot = floorBlockSlot(store);
        if (slot < floorSlot) {
            throw new PrunedHistoryException(kind, "slot " + slot, floor);
        }
    }

    /**
     * Reject an epoch checkpoint selector whose reward-chainlength position is
     * below the persisted floor. Epoch 0 is genesis identity and is retained by
     * the bootstrap/ancestry paths.
     */
    public static void requireEpochReadable(BlockStoreInterface store, String kind, long epoch,
            long slotsPerEpoch) throws BlockStoreException, PrunedHistoryException {
        if (epoch <= 0 || slotsPerEpoch <= 0) {
            return;
        }
        long chainlength = BridgeLightClientCommitments.checkpointChainlength(
                epoch, slotsPerEpoch);
        if (chainlength <= NO_FLOOR) {
            return;
        }
        long floor = floorChainlength(store);
        if (floor > NO_FLOOR && chainlength < floor) {
            throw new PrunedHistoryException(kind, "epoch " + epoch, floor);
        }
    }

    /** Reject a single height position below the persisted floor's block height. */
    public static void requireHeightReadable(BlockStoreInterface store, String kind, long height)
            throws BlockStoreException, PrunedHistoryException {
        long floor = floorChainlength(store);
        if (floor <= NO_FLOOR) {
            return;
        }
        long floorHeight = floorHeight(store);
        if (height < floorHeight) {
            throw new PrunedHistoryException(kind, "height " + height, floor);
        }
    }

    /** Reject a height range that starts below the persisted floor's block height. */
    public static void requireHeightRangeReadable(BlockStoreInterface store, String kind,
            long startHeight, long endHeight)
            throws BlockStoreException, PrunedHistoryException {
        long floor = floorChainlength(store);
        if (floor <= NO_FLOOR) {
            return;
        }
        long floorHeight = floorHeight(store);
        if (startHeight < floorHeight) {
            throw new PrunedHistoryException(kind,
                    "height range " + startHeight + ".." + endHeight, floor);
        }
    }

    /**
     * Reject a time range that reaches below the floor block's time (seconds).
     * An unbounded start is allowed unless the range ends below the floor, so a
     * caller asking for "all current/retained outputs" still works on a pruned
     * node. Explicit times are compared in block-time seconds.
     */
    public static void requireTimeRangeReadable(BlockStoreInterface store, String kind,
            Long startTimeSeconds, Long endTimeSeconds)
            throws BlockStoreException, PrunedHistoryException {
        long floor = floorChainlength(store);
        if (floor <= NO_FLOOR) {
            return;
        }
        if (startTimeSeconds == null && endTimeSeconds == null) {
            return;
        }
        long floorTime = floorBlockTimeSeconds(store);
        boolean belowFloor = startTimeSeconds != null
                ? startTimeSeconds < floorTime
                : endTimeSeconds != null && endTimeSeconds < floorTime;
        if (belowFloor) {
            throw new PrunedHistoryException(kind, "time range " + startTimeSeconds
                    + ".." + endTimeSeconds, floor);
        }
    }

    /**
     * Reject a transaction status record whose chainlength or owning block is
     * below the floor. A missing record remains a normal unknown status.
     */
    public static void assertTransactionStatusReadable(BlockStoreInterface store,
            TransactionStatusRecord record, String kind)
            throws BlockStoreException, PrunedHistoryException {
        long floor = floorChainlength(store);
        assertTransactionStatusReadableAtFloor(store, record, kind, floor);
    }

    /** List variant of {@link #assertTransactionStatusReadable}. */
    public static void assertTransactionStatusesReadable(BlockStoreInterface store,
            List<TransactionStatusRecord> records, String kind)
            throws BlockStoreException, PrunedHistoryException {
        long floor = floorChainlength(store);
        if (records == null) {
            return;
        }
        for (TransactionStatusRecord record : records) {
            assertTransactionStatusReadableAtFloor(store, record, kind, floor);
        }
    }

    private static void assertTransactionStatusReadableAtFloor(BlockStoreInterface store,
            TransactionStatusRecord record, String kind, long floor)
            throws BlockStoreException, PrunedHistoryException {
        if (record == null || floor <= NO_FLOOR) {
            return;
        }
        String target = record.getTxHash() == null ? "" : record.getTxHash().toString();
        if (record.getChainlength() != null) {
            if (record.getChainlength() < floor) {
                throw new PrunedHistoryException(kind, target, floor);
            }
            return;
        }
        assertBlockReadableAtFloor(store, record.getBlockHash(), kind, target, floor);
    }

    /**
     * Reject a reward-ledger page that contains a row below the floor. A page
     * containing only retained rows (or an empty page) is returned normally.
     */
    public static void assertRewardsReadable(BlockStoreInterface store,
            List<TXReward> rewards, String kind)
            throws BlockStoreException, PrunedHistoryException {
        long floor = floorChainlength(store);
        if (rewards == null || floor <= NO_FLOOR) {
            return;
        }
        for (TXReward reward : rewards) {
            if (reward == null) {
                continue;
            }
            if (reward.getChainLength() < floor) {
                String target = reward.getBlockHash() == null
                        ? "chainlength " + reward.getChainLength()
                        : reward.getBlockHash().toString();
                throw new PrunedHistoryException(kind, target, floor);
            }
        }
    }

    /**
     * Reject a UTXO detail whose spend is below the floor. Unspent outputs are
     * full-state and remain readable even when their creating block is old.
     */
    public static void assertOutputReadable(BlockStoreInterface store, UTXO output,
            String kind, String target)
            throws BlockStoreException, PrunedHistoryException {
        long floor = floorChainlength(store);
        assertOutputReadableAtFloor(store, output, kind, target, floor);
    }

    /** List variant of {@link #assertOutputReadable} for output history pages. */
    public static void assertOutputsReadable(BlockStoreInterface store, List<UTXO> outputs,
            String kind)
            throws BlockStoreException, PrunedHistoryException {
        long floor = floorChainlength(store);
        if (outputs == null || floor <= NO_FLOOR) {
            return;
        }
        for (UTXO output : outputs) {
            assertOutputReadableAtFloor(store, output, kind,
                    outputTarget(output), floor);
        }
    }

    private static void assertOutputReadableAtFloor(BlockStoreInterface store, UTXO output,
            String kind, String target, long floor)
            throws BlockStoreException, PrunedHistoryException {
        if (output == null || floor <= NO_FLOOR || !output.isSpent()) {
            return;
        }
        Sha256Hash spender = output.getSpenderBlockHash();
        if (spender == null) {
            return;
        }
        assertBlockReadableAtFloor(store, spender, kind,
                target == null || target.isEmpty() ? spender.toString() : target, floor);
    }

    private static String outputTarget(UTXO output) {
        if (output == null) {
            return "";
        }
        String block = output.getBlockHashHex();
        return block == null || block.isEmpty()
                ? String.valueOf(output.getIndex())
                : block + ":" + output.getIndex();
    }

    /** Canonical JSON-RPC/API error response for a pruned-history failure. */
    public static AbstractResponse prunedError(PrunedHistoryException e) {
        AbstractResponse response = ErrorResponse.create(ErrorResponse.PRUNED_HISTORY);
        response.setMessage(e.getMessage());
        return response;
    }

    /** Canonical defer error response, distinct from pruned and not-found. */
    public static AbstractResponse deferredError(TransientCheckException e) {
        AbstractResponse response = ErrorResponse.create(ErrorResponse.HISTORY_DEFERRED);
        response.setMessage("history deferred: " + e.getMessage());
        return response;
    }
}
