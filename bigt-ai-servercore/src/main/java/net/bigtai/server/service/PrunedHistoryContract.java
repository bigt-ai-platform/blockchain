package net.bigtai.server.service;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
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
        if (store == null || hash == null) {
            return;
        }
        long floor = floorChainlength(store);
        boolean pruned;
        try {
            pruned = store.isBlockPruned(hash);
        } catch (UnsupportedOperationException notSupported) {
            pruned = false;
        }
        if (pruned) {
            throw new PrunedHistoryException(kind, hash.toString(), floor);
        }
        if (floor > NO_FLOOR) {
            BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(hash);
            if (evaluation != null && evaluation.getChainlength() < floor) {
                throw new PrunedHistoryException(kind, hash.toString(), floor);
            }
        }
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
