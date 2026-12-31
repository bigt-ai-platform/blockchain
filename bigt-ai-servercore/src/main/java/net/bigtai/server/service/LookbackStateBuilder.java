package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.TXReward;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.LookbackCodec.CkptEntry;
import net.bigtai.state.LookbackCodec.EqEntry;
import net.bigtai.state.LookbackCodec.FinalityEntry;
import net.bigtai.state.LookbackCodec.HdrchainEntry;
import net.bigtai.state.LookbackCodec.JustEntry;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateCodec.MalformedEncodingException;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;

/**
 * Production builder for the A.9 {@code lookback} module leaves at checkpoint
 * {@code C} (R23/R20).
 *
 * <p>Every entry is derived from the committed reward ancestry of {@code C}
 * only; no node-local {@code casper} checkpoint map, gossip vote cache or local
 * finality flag is read. The builder is read-only in the sense that it never
 * edits consensus tables; the underlying Casper availability helpers may record
 * their own derived justification seed cache exactly as the consensus read
 * paths do.</p>
 *
 * <p>Missing or unreadable chain state (a required header, a canonical
 * epoch-boundary checkpoint, the header-chain anchor, incomplete ancestry)
 * throws {@link TransientCheckException} so the snapshot collector defers
 * rather than fabricating a value (R5).</p>
 */
public final class LookbackStateBuilder {

    public static final String MODULE_NAME = "lookback";
    public static final int MODULE_VERSION = 1;

    private static final byte[] ZERO_HASH = new byte[32];

    private LookbackStateBuilder() {
    }

    /** Built lookback module leaves plus the canonical entries and diagnostics. */
    public record Result(List<StateTree.Leaf> lookbackLeaves,
            List<LookbackCodec.Entry> entries,
            List<String> diagnostics) {
        public Result {
            lookbackLeaves = lookbackLeaves == null ? List.of() : List.copyOf(lookbackLeaves);
            entries = entries == null ? List.of() : List.copyOf(entries);
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }

        /** Adds this lookback module to a snapshot builder (module version 1). */
        public void addTo(StateSnapshotBuilder builder) {
            if (builder == null) {
                throw new IllegalArgumentException("snapshot builder is required");
            }
            builder.addModule(MODULE_NAME, MODULE_VERSION, lookbackLeaves);
        }
    }

    /** Static helper overload for callers that prefer a functional form. */
    public static void addTo(StateSnapshotBuilder builder, Result result) {
        if (result == null) {
            throw new IllegalArgumentException("lookback result is required");
        }
        result.addTo(builder);
    }

    public static Result build(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, long checkpointChainlength, long checkpointSlot,
            long checkpointEpoch) {
        return buildCore(store, params, checkpoint, checkpointChainlength, checkpointSlot,
                checkpointEpoch, null, null);
    }

    /** Era-aware build: floor/finality checks use the locally configured era. */
    public static Result build(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, long checkpointChainlength, long checkpointSlot,
            long checkpointEpoch, long expectedEraId) {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return buildCore(store, params, checkpoint, checkpointChainlength, checkpointSlot,
                checkpointEpoch, null, Long.valueOf(expectedEraId));
    }

    /**
     * Same build with the reward-ancestry witness that proves a missed-slot
     * logical checkpoint epoch boundary (the checkpoint sits below its
     * logical epoch's chainlength boundary). Without it a missed-slot checkpoint
     * epoch cannot produce its own authenticated
     * {@code lookback:ckpt} entry and the build defers.
     */
    public static Result build(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, long checkpointChainlength, long checkpointSlot,
            long checkpointEpoch, net.bigtai.state.SnapshotSelector.Witness witness) {
        return buildCore(store, params, checkpoint, checkpointChainlength, checkpointSlot,
                checkpointEpoch, witness, null);
    }

    /**
     * Era-aware build with the reward-ancestry witness proving a missed-slot
     * logical checkpoint epoch boundary.
     */
    public static Result build(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, long checkpointChainlength, long checkpointSlot,
            long checkpointEpoch, net.bigtai.state.SnapshotSelector.Witness witness,
            long expectedEraId) {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return buildCore(store, params, checkpoint, checkpointChainlength, checkpointSlot,
                checkpointEpoch, witness, Long.valueOf(expectedEraId));
    }

    private static Result buildCore(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, long checkpointChainlength, long checkpointSlot,
            long checkpointEpoch, net.bigtai.state.SnapshotSelector.Witness witness,
            Long expectedEraId) {
        if (store == null || checkpoint == null) {
            throw new MalformedEncodingException("lookback build requires store and checkpoint");
        }
        if (checkpointChainlength < 0) {
            throw new MalformedEncodingException(
                    "checkpoint chainlength must be >= 0: " + checkpointChainlength);
        }
        if (checkpointSlot < 0) {
            throw new TransientCheckException(
                    "checkpoint slot is unavailable for " + checkpoint);
        }
        if (checkpointEpoch < 0) {
            throw new MalformedEncodingException(
                    "checkpoint epoch must be >= 0: " + checkpointEpoch);
        }
        long slotsPerEpoch = params != null ? params.getSlotsPerEpoch() : 0L;
        if (slotsPerEpoch <= 0) {
            throw new MalformedEncodingException("slotsPerEpoch must be positive");
        }

        List<String> diagnostics = new ArrayList<>();

        // R20/A.9: canonical pre-window header-history commitment.
        long anchorChainlength = SnapshotConstants.expectedHeaderAnchorChainlength(
                checkpointChainlength, slotsPerEpoch);
        byte[] headerChainDigest = resolveHeaderChainDigest(store, checkpoint,
                checkpointChainlength, anchorChainlength, diagnostics, slotsPerEpoch,
                expectedEraId);
        HdrchainEntry hdrchain = new HdrchainEntry(anchorChainlength, headerChainDigest);

        // Chain-derived finality and justification on ancestry(C). Neither
        // reads the node-local casper/ckpt_ map or highestPersistedFinalizedEpoch.
        CasperService.IncludedVotes included;
        try {
            included = (CasperService.IncludedVotes) CasperService.includedAttestationsFrom(
                    checkpoint, store, slotsPerEpoch);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "lookback included attestations are unreadable at " + checkpoint, e);
        }

        Set<Long> justifiedEpochs;
        try {
            justifiedEpochs = CasperService.justifiedOnAncestry(checkpoint,
                    checkpointChainlength, included, checkpoint, slotsPerEpoch, store);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "lookback justification state is unreadable at " + checkpoint, e);
        }
        if (justifiedEpochs == null) {
            throw new TransientCheckException(
                    "lookback justification state is unavailable at " + checkpoint);
        }

        CasperService.AncestryFinality finality;
        try {
            finality = expectedEraId == null
                    ? CasperService.finalityOnAncestry(checkpoint, checkpointChainlength,
                            store, slotsPerEpoch, checkpointEpoch)
                    : CasperService.finalityOnAncestry(checkpoint, checkpointChainlength,
                            store, slotsPerEpoch, checkpointEpoch, expectedEraId);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "lookback finality state is unreadable at " + checkpoint, e);
        }
        if (finality == null) {
            throw new TransientCheckException(
                    "lookback finality state is unavailable at " + checkpoint);
        }
        if (!finality.complete) {
            throw new TransientCheckException(
                    "lookback finality ancestry is incomplete at " + checkpoint);
        }
        long highestFinalizedEpoch = finality.highestFinalizedEpoch;
        if (highestFinalizedEpoch > checkpointEpoch - 1L) {
            throw new TransientCheckException(
                    "lookback finalized epoch " + highestFinalizedEpoch
                            + " exceeds checkpoint epoch " + checkpointEpoch);
        }

        // If a verified floor terminator exists at C, it must agree with the
        // chain-derived finality (R17/A.10).
        verifyFloorTerminatorFinality(store, checkpoint, checkpointChainlength, finality,
                slotsPerEpoch, expectedEraId);

        BoundaryCache boundaries = new BoundaryCache(store, checkpoint, checkpointChainlength,
                checkpointEpoch, slotsPerEpoch, witness);
        byte[] highestFinalizedHash = ZERO_HASH.clone();
        if (highestFinalizedEpoch >= 0) {
            Boundary boundary = boundaries.forEpoch(highestFinalizedEpoch);
            if (boundary == null) {
                throw new TransientCheckException(
                        "lookback finalized checkpoint boundary is unavailable at epoch "
                                + highestFinalizedEpoch + " for " + checkpoint);
            }
            highestFinalizedHash = boundary.hash.getBytes();
        }
        FinalityEntry finalityEntry = new FinalityEntry(highestFinalizedEpoch,
                highestFinalizedHash, true);

        long windowStartEpoch = Math.max(0L, checkpointEpoch - SnapshotConstants.W_EPOCH);
        TreeMap<Long, Boundary> windowBoundaries = new TreeMap<>();
        for (long epoch = windowStartEpoch; epoch <= checkpointEpoch; epoch++) {
            Boundary boundary = boundaries.forEpoch(epoch);
            if (boundary != null) {
                windowBoundaries.put(epoch, boundary);
            }
        }
        // The floor verifier binds finality.highestFinalizedCheckpointHash to
        // the authenticated ckpt/just entries for the highest finalized epoch,
        // so that boundary entry must exist even when finality lagged behind
        // the lookback window.
        if (highestFinalizedEpoch >= 0L
                && !windowBoundaries.containsKey(highestFinalizedEpoch)) {
            Boundary boundary = boundaries.forEpoch(highestFinalizedEpoch);
            if (boundary == null) {
                throw new TransientCheckException(
                        "lookback finalized checkpoint boundary is unavailable at epoch "
                                + highestFinalizedEpoch + " for " + checkpoint);
            }
            windowBoundaries.put(highestFinalizedEpoch, boundary);
        }

        List<CkptEntry> ckptEntries = new ArrayList<>();
        List<JustEntry> justEntries = new ArrayList<>();
        for (Map.Entry<Long, Boundary> e : windowBoundaries.entrySet()) {
            long epoch = e.getKey();
            Boundary boundary = e.getValue();
            boolean justified = epoch == 0L || justifiedEpochs.contains(epoch);
            boolean finalized = epoch == 0L
                    || (highestFinalizedEpoch >= 0 && epoch <= highestFinalizedEpoch);
            if (finalized && !justified) {
                throw new TransientCheckException(
                        "lookback epoch " + epoch + " is finalized without justification at "
                                + checkpoint);
            }
            ckptEntries.add(new CkptEntry(epoch, boundary.hash.getBytes(),
                    boundary.chainlength, justified, finalized));

            long sourceEpoch = -1L;
            byte[] sourceHash = ZERO_HASH.clone();
            if (epoch > 0L) {
                long best = -1L;
                for (Long candidate : justifiedEpochs) {
                    if (candidate != null && candidate >= 0L && candidate < epoch
                            && candidate > best) {
                        best = candidate;
                    }
                }
                if (best >= 0L) {
                    Boundary sourceBoundary = boundaries.forEpoch(best);
                    if (sourceBoundary == null) {
                        throw new TransientCheckException(
                                "lookback justification source boundary is unavailable at epoch "
                                        + best + " for " + checkpoint);
                    }
                    sourceEpoch = best;
                    sourceHash = sourceBoundary.hash.getBytes();
                }
            }
            justEntries.add(new JustEntry(epoch, sourceEpoch, sourceHash, epoch,
                    boundary.hash.getBytes(), justified));
        }

        List<EqEntry> eqEntries = collectEquivocationEntries(store, checkpoint,
                checkpointChainlength, checkpointEpoch, windowStartEpoch, slotsPerEpoch);

        List<LookbackCodec.Entry> entries = new ArrayList<>();
        entries.addAll(ckptEntries);
        entries.addAll(justEntries);
        entries.addAll(eqEntries);
        entries.add(finalityEntry);
        entries.add(hdrchain);

        List<StateTree.Leaf> leaves = new ArrayList<>(entries.size());
        for (LookbackCodec.Entry entry : entries) {
            leaves.add(new StateTree.Leaf(
                    StateTree.keyMaterial(entry.domainTag(), entry.keyBytes()),
                    entry.valueBytes()));
        }

        diagnostics.add("hdrchain anchorChainlength=" + anchorChainlength);
        diagnostics.add("ckpt entries=" + ckptEntries.size());
        diagnostics.add("just entries=" + justEntries.size());
        diagnostics.add("eq entries=" + eqEntries.size());
        diagnostics.add("highestFinalizedEpoch=" + highestFinalizedEpoch);
        return new Result(leaves, entries, diagnostics);
    }

    // ------------------------------------------------------------------
    // Header-chain digest (R20/A.9)
    // ------------------------------------------------------------------

    private static byte[] resolveHeaderChainDigest(BlockStoreInterface store,
            Sha256Hash checkpoint, long checkpointChainlength, long anchorChainlength,
            List<String> diagnostics, long slotsPerEpoch, Long expectedEraId) {
        if (anchorChainlength < 0) {
            diagnostics.add("hdrchain: empty anchor chainlength");
            return LookbackCodec.emptyHeaderChainDigest();
        }
        HeaderChainAnchor durable = loadDurableAnchor(store, anchorChainlength);
        if (durable != null) {
            validateAnchor(durable, checkpoint, checkpointChainlength, anchorChainlength);
            verifyFloorTerminatorPresent(store, checkpoint, checkpointChainlength, slotsPerEpoch,
                    expectedEraId);
            diagnostics.add("hdrchain: durable anchor at chainlength " + anchorChainlength);
            return durable.headerChainDigest.clone();
        }
        byte[] digest = computeHeaderChainDigest(store, checkpoint, checkpointChainlength,
                anchorChainlength, diagnostics);
        diagnostics.add("hdrchain: walked canonical headers to chainlength " + anchorChainlength);
        return digest;
    }

    private static HeaderChainAnchor loadDurableAnchor(BlockStoreInterface store,
            long anchorChainlength) {
        try {
            return new SnapfloorState(store).loadHeaderChainAnchor(anchorChainlength);
        } catch (UnsupportedOperationException unsupported) {
            return null;
        } catch (BlockStoreException e) {
            throw new TransientCheckException(
                    "durable header-chain anchor is unreadable at chainlength "
                            + anchorChainlength, e);
        } catch (Exception e) {
            if (e instanceof TransientCheckException t) {
                throw t;
            }
            throw new TransientCheckException(
                    "durable header-chain anchor is unreadable at chainlength "
                            + anchorChainlength, e);
        }
    }

    private static void validateAnchor(HeaderChainAnchor anchor, Sha256Hash checkpoint,
            long checkpointChainlength, long anchorChainlength) {
        if (anchor.anchorChainlength != anchorChainlength) {
            throw new TransientCheckException("header-chain anchor chainlength mismatch: "
                    + anchor.anchorChainlength + " != " + anchorChainlength);
        }
        if (anchor.checkpointChainlength != checkpointChainlength) {
            throw new TransientCheckException("header-chain anchor checkpoint chainlength "
                    + anchor.checkpointChainlength + " != " + checkpointChainlength);
        }
        if (!Arrays.equals(anchor.checkpointHash, checkpoint.getBytes())) {
            throw new TransientCheckException("header-chain anchor checkpoint hash mismatch at "
                    + checkpoint);
        }
        if (anchor.headerChainDigest == null || anchor.headerChainDigest.length != 32) {
            throw new TransientCheckException("header-chain anchor digest is malformed");
        }
    }

    private static void verifyFloorTerminatorPresent(BlockStoreInterface store,
            Sha256Hash checkpoint, long checkpointChainlength, long slotsPerEpoch,
            Long expectedEraId) {
        try {
            AncestryCheckpointIndex.FloorTerminator floor =
                    AncestryCheckpointIndex.loadFloor(store, checkpoint, slotsPerEpoch,
                            expectedEraId);
            if (floor != null && floor.chainlength() != checkpointChainlength) {
                throw new TransientCheckException("floor terminator chainlength "
                        + floor.chainlength() + " != checkpoint chainlength "
                        + checkpointChainlength + " at " + checkpoint);
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "floor terminator is unreadable at " + checkpoint, e);
        }
    }

    private static void verifyFloorTerminatorFinality(BlockStoreInterface store,
            Sha256Hash checkpoint, long checkpointChainlength,
            CasperService.AncestryFinality finality, long slotsPerEpoch, Long expectedEraId) {
        try {
            AncestryCheckpointIndex.FloorTerminator floor =
                    AncestryCheckpointIndex.loadFloor(store, checkpoint, slotsPerEpoch,
                            expectedEraId);
            if (floor == null) {
                return;
            }
            if (floor.chainlength() != checkpointChainlength) {
                throw new TransientCheckException("floor terminator chainlength "
                        + floor.chainlength() + " != checkpoint chainlength "
                        + checkpointChainlength + " at " + checkpoint);
            }
            if (floor.highestFinalizedEpoch() != finality.highestFinalizedEpoch
                    || floor.finalityComplete() != finality.complete) {
                throw new TransientCheckException(
                        "floor terminator finality disagrees with lookback finality at "
                                + checkpoint);
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "floor terminator is unreadable at " + checkpoint, e);
        }
    }

    /**
     * Package-visible for the pinned header-chain digest vectors: computes
     * {@code headerChainDigest(anchorChainlength)} over the canonical reward
     * headers on {@code checkpoint}'s ancestry, requiring every header from
     * {@code checkpointChainlength} down to {@code 0} to be present and
     * contiguous.
     */
    static byte[] computeHeaderChainDigest(BlockStoreInterface store, Sha256Hash checkpoint,
            long checkpointChainlength, long anchorChainlength) {
        return computeHeaderChainDigest(store, checkpoint, checkpointChainlength,
                anchorChainlength, new ArrayList<>());
    }

    private static byte[] computeHeaderChainDigest(BlockStoreInterface store,
            Sha256Hash checkpoint, long checkpointChainlength, long anchorChainlength,
            List<String> diagnostics) {
        if (anchorChainlength < 0) {
            return LookbackCodec.emptyHeaderChainDigest();
        }
        if (checkpointChainlength < anchorChainlength) {
            throw new TransientCheckException("header-chain anchor chainlength "
                    + anchorChainlength + " is above checkpoint chainlength "
                    + checkpointChainlength);
        }
        Map<Long, byte[]> prefixHeaders = new HashMap<>();
        Sha256Hash cursor = checkpoint;
        long expected = checkpointChainlength;
        Set<Sha256Hash> visited = new HashSet<>();
        while (true) {
            if (cursor == null || Sha256Hash.ZERO_HASH.equals(cursor)) {
                throw new TransientCheckException(
                        "reward-chain ancestry ended before chainlength 0 while resolving header "
                                + expected + " for " + checkpoint);
            }
            if (!visited.add(cursor)) {
                throw new TransientCheckException(
                        "reward-chain ancestry cycle at " + cursor + " for " + checkpoint);
            }
            RewardHeader header = readRewardHeader(cursor, store);
            if (header == null) {
                throw new TransientCheckException(
                        "required reward-chain header is missing at " + cursor
                                + " (chainlength " + expected + ") for " + checkpoint);
            }
            if (header.chainlength != expected) {
                throw new TransientCheckException(
                        "reward-chain header " + cursor + " has chainlength "
                                + header.chainlength + ", expected " + expected);
            }
            if (expected <= anchorChainlength) {
                prefixHeaders.put(expected, cursor.getBytes());
            }
            if (expected == 0L) {
                break;
            }
            Sha256Hash prev = header.prevReward;
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                throw new TransientCheckException(
                        "required reward-chain predecessor is missing at " + cursor
                                + " (chainlength " + expected + ") for " + checkpoint);
            }
            cursor = prev;
            expected--;
        }
        List<byte[]> ordered = new ArrayList<>((int) Math.min(anchorChainlength + 1,
                1_000_000));
        for (long n = 0L; n <= anchorChainlength; n++) {
            byte[] hash = prefixHeaders.get(n);
            if (hash == null) {
                throw new TransientCheckException(
                        "required pre-window header is missing at chainlength " + n
                                + " for " + checkpoint);
            }
            ordered.add(hash);
        }
        if (diagnostics != null) {
            diagnostics.add("hdrchain: resolved " + ordered.size() + " prefix headers");
        }
        return LookbackCodec.headerChainDigest(ordered);
    }

    private record RewardHeader(long chainlength, Sha256Hash prevReward,
            List<AttestationData> embeddedVotes) {
    }

    private static RewardHeader readRewardHeader(Sha256Hash hash, BlockStoreInterface store) {
        Block block;
        try {
            block = store.get(hash);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("reward-chain header is unreadable at " + hash, e);
        }
        if (block != null) {
            if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return new RewardHeader(0L, null, List.of());
            }
            RewardInfo ri = null;
            try {
                if (block.getTransactions() != null && !block.getTransactions().isEmpty()
                        && block.getTransactions().get(0) != null
                        && block.getTransactions().get(0).getData() != null) {
                    ri = new RewardInfo().parseChecked(
                            block.getTransactions().get(0).getData());
                }
            } catch (Exception ignore) {
                // Fall through to the durable branch fact below (pruned/fixture block).
            }
            if (ri != null && ri.getChainlength() >= 0) {
                List<AttestationData> votes;
                try {
                    votes = CasperService.embeddedAttestationsOf(block);
                } catch (TransientCheckException e) {
                    throw e;
                } catch (Exception e) {
                    votes = List.of();
                }
                return new RewardHeader(ri.getChainlength(), ri.getPrevRewardHash(), votes);
            }
        }
        BranchFacts.BeaconFact fact;
        try {
            fact = BranchFacts.read(hash, store);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "reward-chain header fact is unreadable at " + hash, e);
        }
        if (fact != null && fact.chainlength() >= 0) {
            return new RewardHeader(fact.chainlength(), fact.prevReward(),
                    fact.embeddedVotes());
        }
        // Body and branch fact are both absent (for example a store that only
        // retains the reward ledger): the canonical confirmed txreward row at
        // the hash's own chainlength still carries the previous reward link.
        // It has no embedded votes, which is the correct empty view for a
        // header-only retention window.
        long ledgerChainlength;
        try {
            ledgerChainlength = store.getRewardChainLength(hash);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "reward ledger chainlength is unreadable at " + hash, e);
        }
        if (ledgerChainlength < 0) {
            return null;
        }
        TXReward row;
        try {
            row = store.getRewardConfirmedAtHeight(ledgerChainlength);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "reward ledger row is unreadable at chainlength " + ledgerChainlength, e);
        }
        if (row == null || row.getBlockHash() == null || !hash.equals(row.getBlockHash())) {
            return null;
        }
        return new RewardHeader(ledgerChainlength, row.getPrevBlockHash(),
                List.<AttestationData>of());
    }

    // ------------------------------------------------------------------
    // Epoch-boundary checkpoints, justification and equivocation
    // ------------------------------------------------------------------

    private record Boundary(Sha256Hash hash, long chainlength) {
    }

    /**
     * Lazily resolves canonical epoch-boundary checkpoints on ancestry(C).
     * Returns {@code null} when epoch {@code e} has no boundary at or below
     * C.cl (the chain has not reached the boundary); a reached epoch whose
     * boundary cannot be read defers via {@link TransientCheckException}.
     */
    private static final class BoundaryCache {
        private final BlockStoreInterface store;
        private final Sha256Hash checkpoint;
        private final long checkpointChainlength;
        private final long checkpointEpoch;
        private final long slotsPerEpoch;
        private final net.bigtai.state.SnapshotSelector.Witness witness;
        private final Map<Long, Boundary> cache = new HashMap<>();
        private final Set<Long> missing = new HashSet<>();

        BoundaryCache(BlockStoreInterface store, Sha256Hash checkpoint,
                long checkpointChainlength, long checkpointEpoch, long slotsPerEpoch,
                net.bigtai.state.SnapshotSelector.Witness witness) {
            this.store = store;
            this.checkpoint = checkpoint;
            this.checkpointChainlength = checkpointChainlength;
            this.checkpointEpoch = checkpointEpoch;
            this.slotsPerEpoch = slotsPerEpoch;
            this.witness = witness;
        }

        Boundary forEpoch(long epoch) {
            if (epoch < 0L) {
                return null;
            }
            if (cache.containsKey(epoch)) {
                return cache.get(epoch);
            }
            if (missing.contains(epoch)) {
                return null;
            }
            Boundary boundary = resolve(epoch);
            if (boundary == null) {
                missing.add(epoch);
            } else {
                cache.put(epoch, boundary);
            }
            return boundary;
        }

        private Boundary resolve(long epoch) {
            if (epoch == 0L) {
                Sha256Hash genesis;
                if (checkpointChainlength == 0L) {
                    genesis = checkpoint;
                } else {
                    genesis = CasperService.epochBoundaryHash(0L, checkpoint,
                            checkpointChainlength, slotsPerEpoch, store);
                    if (genesis == null) {
                        throw new TransientCheckException(
                                "canonical epoch-0 boundary is unavailable for " + checkpoint);
                    }
                }
                long chainlength = genesis.equals(checkpoint) && checkpointChainlength == 0L
                        ? 0L
                        : rewardChainlengthOf(genesis, store, epoch);
                return new Boundary(genesis, chainlength);
            }
            long boundaryPosition;
            try {
                boundaryPosition = Math.multiplyExact(epoch, slotsPerEpoch);
            } catch (ArithmeticException overflow) {
                throw new TransientCheckException(
                        "epoch boundary position overflows at epoch " + epoch + " for "
                                + checkpoint, overflow);
            }
            if (epoch == checkpointEpoch && checkpointChainlength <= boundaryPosition) {
                // The checkpoint's own logical epoch. At a missed-slot boundary
                // the checkpoint sits below its epoch's chainlength boundary
                // (the boundary beacon position was skipped), so the boundary is
                // the checkpoint itself, but only when an explicit
                // reward-ancestry witness proves it. Without that proof the
                // epoch-ckpt entry is omitted (fail closed), never fabricated.
                if (checkpointChainlength < boundaryPosition) {
                    requireWitnessBoundary(epoch, boundaryPosition);
                }
                return new Boundary(checkpoint, checkpointChainlength);
            }
            if (checkpointChainlength < boundaryPosition) {
                return null;
            }
            if (checkpointChainlength == boundaryPosition) {
                return new Boundary(checkpoint, checkpointChainlength);
            }
            Sha256Hash hash = CasperService.epochBoundaryHash(epoch, checkpoint,
                    checkpointChainlength, slotsPerEpoch, store);
            if (hash == null) {
                throw new TransientCheckException(
                        "canonical epoch-boundary checkpoint is unavailable at epoch " + epoch
                                + " for " + checkpoint);
            }
            long chainlength = rewardChainlengthOf(hash, store, epoch);
            if (chainlength < 0L) {
                throw new TransientCheckException(
                        "epoch-boundary chainlength is unavailable at epoch " + epoch
                                + " for " + hash);
            }
            return new Boundary(hash, chainlength);
        }

        /**
         * Fails closed unless the checkpoint is the canonical
         * {@code epochBoundaryHash} of {@code epoch} derived from the explicit
         * witness tip at or above the epoch boundary.
         */
        private void requireWitnessBoundary(long epoch, long boundaryPosition) {
            if (witness == null) {
                throw new TransientCheckException("checkpoint " + checkpoint
                        + " claims logical epoch " + epoch + " at chainlength "
                        + checkpointChainlength + " but no reward-ancestry witness proves the "
                        + "missed-slot boundary at " + boundaryPosition);
            }
            Sha256Hash canonical = CasperService.witnessedEpochBoundaryHash(epoch, witness,
                    slotsPerEpoch, store);
            if (canonical == null || !canonical.equals(checkpoint)) {
                throw new TransientCheckException("checkpoint " + checkpoint
                        + " is not the canonical boundary of logical epoch " + epoch
                        + " on the authenticated witness ancestry");
            }
        }

        private long rewardChainlengthOf(Sha256Hash hash, BlockStoreInterface store,
                long epoch) {
            try {
                long chainlength = CanonicalConfirmation.rewardChainlengthOf(hash, store);
                if (chainlength < 0L) {
                    throw new TransientCheckException(
                            "epoch-boundary chainlength is unavailable at epoch " + epoch
                                    + " for " + hash);
                }
                return chainlength;
            } catch (TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new TransientCheckException(
                        "epoch-boundary chainlength is unreadable at epoch " + epoch
                                + " for " + hash, e);
            }
        }
    }

    private static List<EqEntry> collectEquivocationEntries(BlockStoreInterface store,
            Sha256Hash checkpoint, long checkpointChainlength, long checkpointEpoch,
            long windowStartEpoch, long slotsPerEpoch) {
        long lowerBound;
        try {
            lowerBound = Math.multiplyExact(windowStartEpoch, slotsPerEpoch);
        } catch (ArithmeticException overflow) {
            throw new TransientCheckException(
                    "lookback equivocation window overflows at epoch " + windowStartEpoch,
                    overflow);
        }
        Map<Long, Map<String, ValidatorTargets>> byEpoch = new HashMap<>();
        Sha256Hash cursor = checkpoint;
        long expected = checkpointChainlength;
        Set<Sha256Hash> visited = new HashSet<>();
        while (true) {
            if (cursor == null || Sha256Hash.ZERO_HASH.equals(cursor)) {
                throw new TransientCheckException(
                        "reward-chain ancestry ended before the lookback equivocation window at "
                                + expected + " for " + checkpoint);
            }
            if (!visited.add(cursor)) {
                throw new TransientCheckException(
                        "reward-chain ancestry cycle at " + cursor + " for " + checkpoint);
            }
            RewardHeader header = readRewardHeader(cursor, store);
            if (header == null) {
                throw new TransientCheckException(
                        "required reward-chain header is missing at " + cursor
                                + " (chainlength " + expected + ") for " + checkpoint);
            }
            if (header.chainlength != expected) {
                throw new TransientCheckException(
                        "reward-chain header " + cursor + " has chainlength "
                                + header.chainlength + ", expected " + expected);
            }
            if (expected >= lowerBound) {
                for (AttestationData att : header.embeddedVotes) {
                    recordVote(byEpoch, att, windowStartEpoch, checkpointEpoch);
                }
            }
            if (expected <= lowerBound) {
                break;
            }
            if (expected == 0L) {
                break;
            }
            Sha256Hash prev = header.prevReward;
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                throw new TransientCheckException(
                        "required reward-chain predecessor is missing at " + cursor
                                + " (chainlength " + expected + ") for " + checkpoint);
            }
            cursor = prev;
            expected--;
        }

        List<EqEntry> entries = new ArrayList<>();
        for (Map.Entry<Long, Map<String, ValidatorTargets>> epoch : byEpoch.entrySet()) {
            long targetEpoch = epoch.getKey();
            if (targetEpoch < windowStartEpoch || targetEpoch > checkpointEpoch) {
                continue;
            }
            for (ValidatorTargets vt : epoch.getValue().values()) {
                if (vt.targets.size() < 2) {
                    continue;
                }
                List<byte[]> sortedTargets = new ArrayList<>(vt.targets.values());
                sortedTargets.sort(StateCodec::compareUnsigned);
                byte[] keyHash = StateCodec.sha256(vt.pubkey);
                entries.add(new EqEntry(targetEpoch, keyHash, sortedTargets));
            }
        }
        entries.sort((a, b) -> {
            int cmp = Long.compare(a.epoch, b.epoch);
            if (cmp != 0) {
                return cmp;
            }
            return StateCodec.compareUnsigned(a.validatorKeyHash, b.validatorKeyHash);
        });
        return entries;
    }

    private static final class ValidatorTargets {
        final byte[] pubkey;
        final Map<String, byte[]> targets = new LinkedHashMap<>();

        ValidatorTargets(byte[] pubkey) {
            this.pubkey = pubkey.clone();
        }
    }

    private static void recordVote(Map<Long, Map<String, ValidatorTargets>> byEpoch,
            AttestationData att, long windowStartEpoch, long checkpointEpoch) {
        if (att == null || att.getValidatorPubkey() == null
                || att.getValidatorPubkey().length == 0) {
            return;
        }
        long targetEpoch = att.getTargetEpoch();
        if (targetEpoch < windowStartEpoch || targetEpoch > checkpointEpoch) {
            return;
        }
        Sha256Hash target = att.getTargetCheckpoint();
        if (target == null || Sha256Hash.ZERO_HASH.equals(target)) {
            return;
        }
        String pubkeyHex = Utils.HEX.encode(att.getValidatorPubkey());
        ValidatorTargets votes = byEpoch
                .computeIfAbsent(targetEpoch, k -> new HashMap<>())
                .computeIfAbsent(pubkeyHex,
                        k -> new ValidatorTargets(att.getValidatorPubkey()));
        votes.targets.put(Utils.HEX.encode(target.getBytes()), target.getBytes());
    }
}
