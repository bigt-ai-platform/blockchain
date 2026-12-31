package net.bigtai.server.service;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;

/**
 * R20/B23 and B16 pre-window history cleanup.
 *
 * <p>
 * Every deletion here is bounded by the finalized checkpoint's deterministic
 * R15 window ({@code chainlength < C.cl - W_confirmed}) and never touches rows
 * at or above the boundary. {@code brfact} rows are removed only when a
 * verified fold or floor terminator on {@code C}'s reward ancestry covers the
 * deleted range (B16). {@code blocks} headers and {@code txreward} rows are
 * removed only after the durable
 * {@code snapfloor/hdranchain_<anchorChainlength>} {@link HeaderChainAnchor}
 * record for {@code C} has been verified (B23); a missing or mismatched anchor
 * refuses/defer the deletion, never guesses. {@code snapfloor} records,
 * floor terminators and anchors are never deleted here.</p>
 *
 * <p>
 * Each call deletes at most {@link #DEFAULT_BATCH_ROWS} rows per table/page so
 * a scheduled pass stays short and resumable; repeating the call is idempotent
 * and converges to the same state regardless of earlier cleanup stages.</p>
 */
public final class HistoryWindowPruner {

    private static final Logger log = LoggerFactory.getLogger(HistoryWindowPruner.class);

    /** Rows deleted per table per pass; a later pass continues where this one stopped. */
    public static final int DEFAULT_BATCH_ROWS = 1000;

    private static final String[] BRFACT_PREFIXES = {
            "b_", "a_", "xn_", "ti_", "tx_", "xi_" };

    private HistoryWindowPruner() {
    }

    /** Outcome of one bounded cleanup pass. */
    public record Result(int branchFactsPruned, int headerRowsPruned, int rewardRowsPruned,
            boolean deferred, String reason) {

        public int totalRowsPruned() {
            return branchFactsPruned + headerRowsPruned + rewardRowsPruned;
        }
    }

    /**
     * One bounded cleanup pass for the finalized checkpoint {@code C}. Never
     * throws for a missing/mismatched anchor or missing brfact header: those
     * cases return a deferred result and delete nothing unsafe.
     */
    public static Result pruneFinalizedWindow(BlockStoreInterface store, Sha256Hash checkpoint,
            long checkpointChainlength, long slotsPerEpoch) throws BlockStoreException {
        return pruneFinalizedWindowCore(store, checkpoint, checkpointChainlength, slotsPerEpoch,
                null, DEFAULT_BATCH_ROWS);
    }

    public static Result pruneFinalizedWindow(BlockStoreInterface store, Sha256Hash checkpoint,
            long checkpointChainlength, long slotsPerEpoch, int maxRows) throws BlockStoreException {
        return pruneFinalizedWindowCore(store, checkpoint, checkpointChainlength, slotsPerEpoch,
                null, maxRows);
    }

    /** Era-aware cleanup pass using the configured snapshot era for floor checks. */
    public static Result pruneFinalizedWindow(BlockStoreInterface store, Sha256Hash checkpoint,
            long checkpointChainlength, long slotsPerEpoch, long expectedEraId)
            throws BlockStoreException {
        return pruneFinalizedWindow(store, checkpoint, checkpointChainlength, slotsPerEpoch,
                expectedEraId, DEFAULT_BATCH_ROWS);
    }

    /** Era-aware cleanup pass with an explicit batch cap. */
    public static Result pruneFinalizedWindow(BlockStoreInterface store, Sha256Hash checkpoint,
            long checkpointChainlength, long slotsPerEpoch, long expectedEraId, int maxRows)
            throws BlockStoreException {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return pruneFinalizedWindowCore(store, checkpoint, checkpointChainlength, slotsPerEpoch,
                Long.valueOf(expectedEraId), maxRows);
    }

    private static Result pruneFinalizedWindowCore(BlockStoreInterface store,
            Sha256Hash checkpoint, long checkpointChainlength, long slotsPerEpoch,
            Long expectedEraId, int maxRows) throws BlockStoreException {
        if (store == null || checkpoint == null || slotsPerEpoch <= 0 || maxRows <= 0) {
            return new Result(0, 0, 0, false, "no-op");
        }
        long cutoff = SnapshotSelector.confirmedWindowStart(checkpointChainlength, slotsPerEpoch);
        if (cutoff <= 0) {
            return new Result(0, 0, 0, false, "outside-window");
        }

        // B16 first: brfact rows need their key block headers to resolve a
        // position, so remove them before any header row can disappear.
        BranchFactCleanup branchFacts = pruneBranchFacts(store, checkpoint,
                checkpointChainlength, cutoff, slotsPerEpoch, maxRows, expectedEraId);
        if (branchFacts.blockingPending()) {
            // Some known pre-window brfact rows could not be removed yet (batch
            // cap or no covering fold/floor). Keep headers so those rows stay
            // resolvable next pass; never orphan them by deleting the header.
            return new Result(branchFacts.deleted(), 0, 0, true, branchFacts.reason());
        }

        // B23: durable anchor guard for blocks headers and txreward rows.
        String anchorRefusal = durableAnchorRefusal(store, checkpoint, checkpointChainlength,
                slotsPerEpoch);
        if (anchorRefusal != null) {
            log.warn("R20 header/txreward cleanup refused at checkpoint {}: {}",
                    checkpoint, anchorRefusal);
            return new Result(branchFacts.deleted(), 0, 0, true, anchorRefusal);
        }

        int rewards = store.pruneRewardRowsBelow(cutoff, maxRows);
        int headers = store.pruneHeaderRowsBelow(cutoff, maxRows);
        if (branchFacts.deleted() + headers + rewards > 0) {
            log.info("R20 window cleanup at checkpoint {} (cl {}) pruned brfact={} headers={} rewards={}",
                    checkpoint, checkpointChainlength, branchFacts.deleted(), headers, rewards);
        }
        return new Result(branchFacts.deleted(), headers, rewards, false, null);
    }

    // ------------------------------------------------------------------
    // B16 brfact
    // ------------------------------------------------------------------

    private record BranchFactCleanup(int deleted, boolean blockingPending, String reason) {
    }

    /**
     * Deletes pre-window {@code brfact} rows only when a verified fold or floor
     * terminator on {@code C}'s ancestry covers the deleted range. Keys whose
     * block header is missing/unreadable are kept (defer), never guessed.
     */
    private static BranchFactCleanup pruneBranchFacts(BlockStoreInterface store,
            Sha256Hash checkpoint, long checkpointChainlength, long cutoff, long slotsPerEpoch,
            int maxRows, Long expectedEraId) {
        TreeSet<String> keys = new TreeSet<>();
        for (String prefix : BRFACT_PREFIXES) {
            Set<String> found;
            try {
                found = store.getPosStateKeysByServicePrefix(BranchFacts.SERVICE, prefix);
            } catch (UnsupportedOperationException unsupported) {
                continue;
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "brfact keys are not readable for prefix " + prefix, e);
            }
            if (found != null) {
                keys.addAll(found);
            }
        }
        if (keys.isEmpty()) {
            return new BranchFactCleanup(0, false, null);
        }

        TreeSet<String> candidates = new TreeSet<>();
        for (String key : keys) {
            if (key == null) {
                continue;
            }
            Sha256Hash blockHash = parseBrfactBlockHash(key);
            if (blockHash == null) {
                // Unknown/malformed key: root computation fails closed; cleanup
                // keeps it rather than guessing.
                continue;
            }
            Long chainlength = headerChainlength(store, blockHash);
            if (chainlength == null) {
                // Missing/unreadable header: keep the row (defer, never guess).
                continue;
            }
            if (chainlength < cutoff) {
                candidates.add(key);
            }
        }
        if (candidates.isEmpty()) {
            return new BranchFactCleanup(0, false, null);
        }

        Coverage coverage = branchFactCoverage(store, checkpoint, checkpointChainlength, cutoff,
                slotsPerEpoch, expectedEraId);
        if (!coverage.covered()) {
            return new BranchFactCleanup(0, true, coverage.reason());
        }

        int deleted = 0;
        try {
            for (String key : candidates) {
                if (deleted >= maxRows) {
                    break;
                }
                store.deletePosState(BranchFacts.SERVICE, key);
                deleted++;
            }
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "brfact pre-window cleanup failed", e);
        }
        boolean pending = deleted < candidates.size();
        return new BranchFactCleanup(deleted, pending,
                pending ? "brfact batch pending" : null);
    }

    /** Key block hash of a brfact key, matching SnapshotStateCollector's rules. */
    static Sha256Hash parseBrfactBlockHash(String key) {
        if (key == null || key.length() < 4) {
            return null;
        }
        String hashText = null;
        if (key.startsWith("b_") || key.startsWith("a_")) {
            hashText = key.substring(2);
        } else if (key.startsWith("xn_") || key.startsWith("ti_")) {
            hashText = key.substring(3);
        } else if (key.startsWith("tx_")) {
            int last = key.lastIndexOf('_');
            if (last > 3) {
                hashText = key.substring(last + 1);
            }
        } else if (key.startsWith("xi_")) {
            int last = key.lastIndexOf(':');
            if (last > 3) {
                hashText = key.substring(last + 1);
            }
        }
        if (hashText == null || hashText.length() != 64) {
            return null;
        }
        try {
            return Sha256Hash.wrap(hashText);
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    /** Header chainlength of a block row, or null when absent/negative/unreadable. */
    private static Long headerChainlength(BlockStoreInterface store, Sha256Hash hash) {
        try {
            BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(hash);
            if (evaluation == null) {
                return null;
            }
            long chainlength = evaluation.getChainlength();
            return chainlength >= 0 ? chainlength : null;
        } catch (Exception missingHeader) {
            return null;
        }
    }

    private record Coverage(boolean covered, String reason) {
    }

    /**
     * A verified fold/floor on {@code C}'s ancestry covers the deleted range
     * when its chainlength is at least the highest deleted chainlength
     * ({@code cutoff - 1}), so readers stop there without needing pre-window
     * brfact rows. Any missing/unreadable ancestry link defers.
     */
    private static Coverage branchFactCoverage(BlockStoreInterface store, Sha256Hash checkpoint,
            long checkpointChainlength, long cutoff, long slotsPerEpoch, Long expectedEraId) {
        long minCovered = cutoff - 1;
        try {
            AncestryCheckpointIndex.FloorTerminator floorAtC =
                    AncestryCheckpointIndex.loadFloor(store, checkpoint, slotsPerEpoch,
                            expectedEraId);
            if (floorAtC != null && floorAtC.chainlength() == checkpointChainlength
                    && floorAtC.chainlength() >= minCovered) {
                return new Coverage(true, null);
            }
            // A finalized anchor resolved from a verified floor's authenticated
            // lookback finality fact lies strictly below the floor checkpoint
            // (there are no pre-floor bodies to walk). The same verified floor
            // terminator covers the window; accept it only when the cleanup
            // checkpoint is exactly that verified finality boundary.
            net.bigtai.state.SnapshotRecords.SnapshotFloor currentFloorRecord =
                    new SnapfloorState(store).loadFloor();
            if (currentFloorRecord != null
                    && currentFloorRecord.checkpointChainlength > checkpointChainlength) {
                AncestryCheckpointIndex.FloorBaseline currentFloor =
                        AncestryCheckpointIndex.loadCurrentFloorBaseline(store, slotsPerEpoch,
                                expectedEraId);
                if (currentFloor != null) {
                    AncestryCheckpointIndex.FloorTerminator floor = currentFloor.terminator();
                    net.bigtai.store.VerifiedFloorBaseline baseline = currentFloor.baseline();
                    if (floor.chainlength() >= minCovered
                            && baseline.finalizedBoundaryHash() != null
                            && baseline.finalizedBoundaryHash().equals(checkpoint)
                            && baseline.finalizedBoundaryChainlength() == checkpointChainlength) {
                        return new Coverage(true, null);
                    }
                }
            }
            Sha256Hash latestCheckpoint = AncestryCheckpointIndex.checkpointFor(store, checkpoint);
            if (latestCheckpoint != null) {
                AncestryCheckpointIndex.Fold fold =
                        AncestryCheckpointIndex.load(store, latestCheckpoint);
                if (fold != null && fold.usableForLiveConsensus()
                        && fold.chainlength() >= minCovered) {
                    return new Coverage(true, null);
                }
            }
            // Bounded walk on C's reward ancestry down to the highest deleted
            // chainlength, accepting a fold or floor terminator anywhere above
            // the boundary. Missing links defer rather than guessing.
            long maxSteps = SnapshotConstants.wConfirmed(slotsPerEpoch) + 2;
            Set<Sha256Hash> seen = new HashSet<>();
            Sha256Hash cursor = checkpoint;
            long chainlength = checkpointChainlength;
            long steps = 0;
            while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor)
                    && chainlength >= minCovered) {
                if (!seen.add(cursor)) {
                    return new Coverage(false, "brfact coverage ancestry cycle");
                }
                AncestryCheckpointIndex.Fold fold =
                        AncestryCheckpointIndex.load(store, cursor);
                if (fold != null && fold.usableForLiveConsensus()
                        && fold.chainlength() >= minCovered) {
                    return new Coverage(true, null);
                }
                AncestryCheckpointIndex.FloorTerminator floor =
                        AncestryCheckpointIndex.loadFloor(store, cursor, slotsPerEpoch,
                                expectedEraId);
                if (floor != null && floor.chainlength() >= minCovered
                        && floor.chainlength() == chainlength) {
                    return new Coverage(true, null);
                }
                if (chainlength == minCovered) {
                    break;
                }
                if (steps++ >= maxSteps) {
                    return new Coverage(false, "brfact coverage walk bound exceeded");
                }
                Sha256Hash prev = store.getRewardPrevBlockHash(cursor);
                if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                    return new Coverage(false,
                            "brfact coverage ancestry ended below the window");
                }
                long prevChainlength = store.getRewardChainLength(prev);
                if (prevChainlength < 0 || prevChainlength != chainlength - 1) {
                    return new Coverage(false,
                            "brfact coverage reward link is missing or non-contiguous");
                }
                cursor = prev;
                chainlength = prevChainlength;
            }
            return new Coverage(false,
                    "no verified fold or floor terminator covers the brfact window");
        } catch (Exception e) {
            return new Coverage(false, "brfact coverage read failed: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // B23 durable header-chain anchor
    // ------------------------------------------------------------------

    /**
     * Returns null when the durable anchor matches {@code C}, otherwise the
     * refusal reason. The anchor is never created or repaired here: missing or
     * mismatched state refuses deletion until the root/floor writer persists it.
     */
    static String durableAnchorRefusal(BlockStoreInterface store, Sha256Hash checkpoint,
            long checkpointChainlength, long slotsPerEpoch) {
        long expectedAnchor = SnapshotConstants.expectedHeaderAnchorChainlength(
                checkpointChainlength, slotsPerEpoch);
        HeaderChainAnchor anchor;
        try {
            anchor = new SnapfloorState(store).loadHeaderChainAnchor(expectedAnchor);
        } catch (Exception e) {
            return "durable header-chain anchor is unreadable at chainlength "
                    + expectedAnchor + ": " + e.getMessage();
        }
        if (anchor == null) {
            return "durable header-chain anchor is missing at chainlength " + expectedAnchor;
        }
        if (anchor.anchorChainlength != expectedAnchor) {
            return "durable header-chain anchor chainlength mismatch: "
                    + anchor.anchorChainlength + " != " + expectedAnchor;
        }
        if (anchor.checkpointChainlength != checkpointChainlength) {
            return "durable header-chain anchor checkpoint chainlength mismatch: "
                    + anchor.checkpointChainlength + " != " + checkpointChainlength;
        }
        if (!Arrays.equals(anchor.checkpointHash, checkpoint.getBytes())) {
            return "durable header-chain anchor checkpoint hash mismatch";
        }
        if (anchor.headerChainDigest == null || anchor.headerChainDigest.length != 32) {
            return "durable header-chain anchor digest is malformed";
        }
        return null;
    }
}
