package net.bigtai.store;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.CasperService;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotSelector;

/**
 * Centralized verified R21 floor-baseline loader.
 *
 * <p>A persisted floor is node-local state and cannot be trusted just because
 * its {@code FLAG_VERIFIED} bit is set: a stale record from another
 * chain/genesis, a floor from an orphaned branch, or a tampered
 * floor/membership/image/terminator/anchor bundle must never silently become
 * the snapshot baseline. This loader validates, fail-closed with
 * {@link TransientCheckException}:</p>
 * <ul>
 *   <li>the floor's chain identity against {@link NetworkParameters}, the
 *       resolved genesis hash and the expected schema/rule/era/slots;</li>
 *   <li>the floor/membership/module-image structure, SMT roots,
 *       {@code keySetDigest} and image sizes, and the durable header-chain
 *       anchor and {@code floor_<C>} terminator binding (including the
 *       authenticated lookback floorterm/hdrchain leaves);</li>
 *   <li>that the floor checkpoint lies on {@code ancestry(C)} at exactly the
 *       floor chainlength;</li>
 *   <li>for a missed-slot {@code derivedEpoch + 1} floor epoch, that a current
 *       reward-ancestry witness proves the canonical epoch boundary lands on
 *       the floor checkpoint.</li>
 * </ul>
 *
 * <p>Callers use this from the state collector, fee accounting and canonical
 * position rules so every consumer of the baseline sees the same verified
 * records and the same refusal rules.</p>
 */
public final class VerifiedFloorBaseline {

    public final SnapshotFloor floor;
    public final FloorMembership membership;
    public final Map<String, FloorMembershipImage> images;
    public final HeaderChainAnchor anchor;
    public final FloorTerminator terminator;
    private final Map<String, Map<String, byte[]>> imageValues;
    private final long finalizedEpoch;
    private final Sha256Hash finalizedBoundaryHash;
    private final long finalizedBoundaryChainlength;

    private VerifiedFloorBaseline(SnapshotFloor floor, FloorMembership membership,
            Map<String, FloorMembershipImage> images, HeaderChainAnchor anchor,
            FloorTerminator terminator, long finalizedEpoch, Sha256Hash finalizedBoundaryHash,
            long finalizedBoundaryChainlength) {
        this.floor = floor;
        this.membership = membership;
        Map<String, FloorMembershipImage> copy = new LinkedHashMap<>();
        Map<String, Map<String, byte[]>> values = new HashMap<>();
        for (Map.Entry<String, FloorMembershipImage> e : images.entrySet()) {
            copy.put(e.getKey(), e.getValue());
            Map<String, byte[]> byKey = new HashMap<>();
            for (FloorMembershipImage.ImageLeaf leaf : e.getValue().leaves) {
                byKey.put(hex(leaf.keyMaterial), leaf.valueHash);
            }
            values.put(e.getKey(), byKey);
        }
        this.images = Collections.unmodifiableMap(copy);
        this.anchor = anchor;
        this.terminator = terminator;
        this.imageValues = values;
        this.finalizedEpoch = finalizedEpoch;
        this.finalizedBoundaryHash = finalizedBoundaryHash;
        this.finalizedBoundaryChainlength = finalizedBoundaryChainlength;
    }

    /**
     * Highest finalized epoch authenticated by the floor's signed lookback
     * evidence (the same value the verified floor terminator records), or
     * {@code -1} when the floor has no finalized epoch yet.
     */
    public long finalizedEpoch() {
        return finalizedEpoch;
    }

    /**
     * Authenticated boundary block of {@link #finalizedEpoch()} from the
     * floor's {@code lookback:finality}/{@code lookback:ckpt} evidence, or
     * {@code null} when no finalized epoch is recorded. This is the chain fact
     * a pruned store can use instead of reading pre-floor block bytes.
     */
    public Sha256Hash finalizedBoundaryHash() {
        return finalizedBoundaryHash;
    }

    /** Authenticated chainlength of {@link #finalizedBoundaryHash()}, or -1. */
    public long finalizedBoundaryChainlength() {
        return finalizedBoundaryChainlength;
    }

    /**
     * Loads and verifies the persisted floor baseline, or returns {@code null}
     * when no floor is persisted. Every corrupt, stale or off-ancestry floor
     * fails closed with {@link TransientCheckException}.
     */
    public static VerifiedFloorBaseline load(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, long checkpointChainlength, long windowStart,
            long expectedEraId) {
        if (store == null || params == null || checkpoint == null) {
            throw new TransientCheckException("verified floor baseline requires store, params and checkpoint");
        }
        if (params.getSlotsPerEpoch() <= 0) {
            throw new TransientCheckException("verified floor baseline requires positive slotsPerEpoch");
        }
        if (checkpointChainlength < 0) {
            throw new TransientCheckException("verified floor baseline requires checkpoint chainlength");
        }
        SnapfloorState snapfloor = new SnapfloorState(store);
        SnapshotFloor floor;
        try {
            floor = snapfloor.loadFloor();
        } catch (BlockStoreException e) {
            throw new TransientCheckException("snapfloor/floor is unreadable", e);
        }
        if (floor == null) {
            return null;
        }
        if (floor.checkpointChainlength > checkpointChainlength) {
            throw new TransientCheckException("snapfloor floor is above checkpoint C");
        }
        if (floor.checkpointChainlength < windowStart) {
            throw new TransientCheckException("snapfloor floor is older than W_confirmed");
        }
        String chainId = params.getChainId();
        if (chainId == null || chainId.isEmpty()) {
            throw new TransientCheckException("verified floor baseline requires a chain id");
        }
        if (!chainId.equals(floor.chainId)) {
            throw new TransientCheckException("snapfloor floor chainId disagrees with the local chain");
        }
        byte[] parametersDigest = params.consensusDigest();
        if (parametersDigest == null || parametersDigest.length != 32
                || !Arrays.equals(parametersDigest, floor.parametersDigest)) {
            throw new TransientCheckException(
                    "snapfloor floor parameters digest disagrees with the local chain");
        }
        int ruleVersion = params.getSnapshotRuleVersion();
        if (floor.ruleVersion != ruleVersion) {
            throw new TransientCheckException("snapfloor floor ruleVersion "
                    + floor.ruleVersion + " disagrees with the local chain " + ruleVersion);
        }
        int schemaVersion = SnapshotComputation.defaultCoverage().schemaVersion();
        if (floor.schemaVersion != schemaVersion) {
            throw new TransientCheckException("snapfloor floor schemaVersion "
                    + floor.schemaVersion + " disagrees with the local coverage " + schemaVersion);
        }
        if (floor.eraId != expectedEraId) {
            throw new TransientCheckException("snapfloor floor eraId " + floor.eraId
                    + " disagrees with the configured era " + expectedEraId);
        }
        byte[] genesisHash = resolveGenesisHash(store, params);
        if (genesisHash == null || genesisHash.length != 32
                || !Arrays.equals(genesisHash, floor.genesisHash)) {
            throw new TransientCheckException(
                    "snapfloor floor genesisHash disagrees with the local genesis");
        }

        FloorMembership membership;
        Map<String, FloorMembershipImage> images;
        HeaderChainAnchor anchor;
        FloorTerminator terminator;
        try {
            membership = snapfloor.loadMembership();
            if (membership == null) {
                throw new TransientCheckException("snapfloor/membership is missing");
            }
            images = snapfloor.loadMembershipImages();
            anchor = snapfloor.loadHeaderChainAnchor(floor.headerAnchorChainlength);
            if (anchor == null) {
                throw new TransientCheckException("snapfloor durable header-chain anchor is missing");
            }
        } catch (BlockStoreException e) {
            throw new TransientCheckException("snapfloor metadata is unreadable", e);
        }
        byte[] rawTerminator;
        try {
            rawTerminator = store.getPosState(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                    FloorTerminator.floorKey(floor.checkpointHash));
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("floor terminator is unreadable", e);
        }
        if (rawTerminator == null) {
            throw new TransientCheckException("snapfloor floor terminator is missing");
        }
        try {
            terminator = FloorTerminator.fromBytes(rawTerminator);
        } catch (RuntimeException e) {
            throw new TransientCheckException("floor terminator is corrupt: " + e.getMessage(), e);
        }

        long slotsPerEpoch = params.getSlotsPerEpoch();
        SnapshotFloorVerifier.ChainIdentity identity = new SnapshotFloorVerifier.ChainIdentity(
                schemaVersion, ruleVersion, parametersDigest, chainId, expectedEraId, genesisHash,
                slotsPerEpoch);

        // The verified completion evidence persisted atomically with the floor
        // binds the stored terminator's finality fields and header-chain anchor
        // to the authenticated lookback module leaves. Without it the stored
        // records cannot be re-verified fail-closed.
        SnapshotImportCoordinator.Completion evidence;
        try {
            evidence = snapfloor.loadFloorEvidence();
        } catch (BlockStoreException e) {
            throw new TransientCheckException("snapfloor verified floor evidence is unreadable", e);
        }
        if (evidence == null) {
            throw new TransientCheckException("snapfloor verified floor evidence is missing");
        }
        requireEvidenceMatchesStoredBundle(evidence, floor, membership, images, anchor, terminator);
        if (evidence.expectedHighestFinalizedEpoch() == null
                || evidence.expectedFinalityComplete() == null) {
            throw new TransientCheckException(
                    "snapfloor verified floor evidence lacks lookback:finality expectations");
        }
        SnapshotFloorVerifier.BoundaryProof boundaryProof;
        long derivedEpoch = floor.checkpointChainlength / slotsPerEpoch;
        if (floor.checkpointEpoch == derivedEpoch + 1L) {
            SnapshotFloorVerifier.BoundaryProof persisted = evidence.boundaryProof();
            if (floor.floorSource == SnapshotFloor.FLOOR_SOURCE_SNAPSHOT
                    && persisted != null && persisted.pinnedToAnchor()) {
                // A snapshot floor accepted under the operator-pinned anchor
                // expectation (C == A) keeps that proof across reload; the
                // import path already verified the floor against the trusted
                // local expectation and the snapshot QC.
                boundaryProof = persisted;
            } else {
                boundaryProof = verifyMissedSlotBoundary(store, floor, slotsPerEpoch);
            }
        } else {
            boundaryProof = null;
        }
        try {
            SnapshotFloorVerifier.verify(floor, membership, images, anchor, terminator, identity,
                    evidence.expectedHighestFinalizedEpoch(),
                    evidence.expectedFinalityComplete(), evidence.lookbackEvidence(),
                    boundaryProof);
        } catch (SnapshotFloorVerifier.CorruptFloorException e) {
            throw new TransientCheckException("snapfloor baseline failed verification: "
                    + e.getMessage(), e);
        }
        requireOnAncestry(store, checkpoint, checkpointChainlength, floor);
        SnapshotFloorVerifier.LookbackEvidence lookbackEvidence = evidence.lookbackEvidence();
        LookbackCodec.FinalityEntry finalizedEntry = lookbackEvidence.finality();
        LookbackCodec.CkptEntry finalizedBoundary = lookbackEvidence.highestFinalizedCheckpoint();
        long finalizedEpoch = finalizedEntry == null ? -1L : finalizedEntry.highestFinalizedEpoch;
        Sha256Hash finalizedHash = null;
        long finalizedChainlength = -1L;
        if (finalizedEpoch >= 1L && finalizedBoundary != null
                && finalizedEntry.highestFinalizedCheckpointHash != null
                && finalizedEntry.highestFinalizedCheckpointHash.length == 32) {
            finalizedHash = Sha256Hash.wrap(finalizedEntry.highestFinalizedCheckpointHash);
            finalizedChainlength = finalizedBoundary.boundaryChainlength;
        }
        return new VerifiedFloorBaseline(floor, membership, images, anchor, terminator,
                finalizedEpoch, finalizedHash, finalizedChainlength);
    }

    /**
     * Requires the persisted verified completion evidence to describe exactly
     * the stored floor bundle (floor, membership, images, anchor and
     * terminator), so a stale/tampered evidence record can never authorize a
     * different live floor.
     */
    private static void requireEvidenceMatchesStoredBundle(
            SnapshotImportCoordinator.Completion evidence, SnapshotFloor floor,
            FloorMembership membership, Map<String, FloorMembershipImage> images,
            HeaderChainAnchor anchor, FloorTerminator terminator) {
        try {
            if (evidence.floor() == null || evidence.membership() == null
                    || evidence.headerChainAnchor() == null
                    || evidence.floorTerminator() == null
                    || evidence.lookbackEvidence() == null) {
                throw new TransientCheckException(
                        "snapfloor verified floor evidence is incomplete");
            }
            if (!Arrays.equals(evidence.floor().encode(), floor.encode())
                    || !Arrays.equals(evidence.membership().encode(), membership.encode())
                    || !Arrays.equals(evidence.headerChainAnchor().encode(), anchor.encode())
                    || !Arrays.equals(evidence.floorTerminator().toBytes(),
                            terminator.toBytes())) {
                throw new TransientCheckException(
                        "snapfloor verified floor evidence disagrees with the stored floor bundle");
            }
            Map<String, FloorMembershipImage> evidenceImages = evidence.membershipImages();
            if (!evidenceImages.keySet().equals(images.keySet())) {
                throw new TransientCheckException(
                        "snapfloor verified floor evidence module set disagrees with the stored "
                                + "membership images");
            }
            for (Map.Entry<String, FloorMembershipImage> e : images.entrySet()) {
                FloorMembershipImage other = evidenceImages.get(e.getKey());
                if (other == null || !Arrays.equals(other.encode(), e.getValue().encode())) {
                    throw new TransientCheckException("snapfloor verified floor evidence image "
                            + e.getKey() + " disagrees with the stored image");
                }
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TransientCheckException(
                    "snapfloor verified floor evidence is not canonical: " + e.getMessage(), e);
        }
    }

    /** Value hash for one leaf of a verified floor membership image, or null. */
    public byte[] valueHash(String module, byte[] keyMaterial) {
        if (module == null || keyMaterial == null) {
            return null;
        }
        Map<String, byte[]> values = imageValues.get(module);
        if (values == null) {
            return null;
        }
        return values.get(hex(keyMaterial));
    }

    /** Whether the floor baseline carries {@code module}. */
    public boolean hasModule(String module) {
        return module != null && images.containsKey(module);
    }

    /**
     * Resolves the canonical genesis block hash for {@code params} from the
     * store's height-0 reward row, falling back to the genesis block builder.
     */
    public static byte[] resolveGenesisHash(BlockStoreInterface store,
            NetworkParameters params) {
        if (store != null) {
            try {
                TXReward genesisReward = store.getRewardConfirmedAtHeight(0);
                if (genesisReward != null && genesisReward.getBlockHash() != null) {
                    return genesisReward.getBlockHash().getBytes();
                }
            } catch (Exception ignored) {
                // fall through to the deterministic genesis builder
            }
        }
        if (params == null) {
            return null;
        }
        try {
            return UtilGeneseBlock.createGenesis(params).getHash().getBytes();
        } catch (Exception e) {
            return null;
        }
    }

    private static SnapshotFloorVerifier.BoundaryProof verifyMissedSlotBoundary(
            BlockStoreInterface store, SnapshotFloor floor, long slotsPerEpoch) {
        long derivedEpoch = floor.checkpointChainlength / slotsPerEpoch;
        if (floor.checkpointEpoch != derivedEpoch + 1L) {
            return null;
        }
        long boundary;
        try {
            boundary = Math.multiplyExact(floor.checkpointEpoch, slotsPerEpoch);
        } catch (ArithmeticException overflow) {
            throw new TransientCheckException("snapfloor floor epoch overflows its boundary",
                    overflow);
        }
        TXReward tip;
        try {
            tip = store.getMaxConfirmedReward();
        } catch (Exception e) {
            throw new TransientCheckException("missed-slot witness tip is unreadable", e);
        }
        if (tip == null || tip.getBlockHash() == null || tip.getChainLength() <= boundary) {
            throw new TransientCheckException("snapfloor floor claims missed-slot epoch "
                    + floor.checkpointEpoch + " without a reward-ancestry witness above "
                    + boundary);
        }
        SnapshotSelector.Witness witness = new SnapshotSelector.Witness(
                tip.getBlockHash().getBytes(), tip.getChainLength());
        Sha256Hash canonical;
        try {
            canonical = CasperService.witnessedEpochBoundaryHash(floor.checkpointEpoch, witness,
                    slotsPerEpoch, store);
        } catch (TransientCheckException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TransientCheckException("missed-slot epoch boundary proof is unavailable", e);
        }
        if (canonical == null || !Arrays.equals(canonical.getBytes(), floor.checkpointHash)) {
            throw new TransientCheckException("snapfloor floor is not the canonical boundary of "
                    + "missing-slot logical epoch " + floor.checkpointEpoch);
        }
        return SnapshotFloorVerifier.BoundaryProof.witness(witness);
    }

    /**
     * Proves the floor checkpoint is the reward-chain block at exactly
     * {@code floor.checkpointChainlength} on {@code ancestry(C)} by walking
     * canonical reward predecessors from C.
     */
    private static void requireOnAncestry(BlockStoreInterface store, Sha256Hash checkpoint,
            long checkpointChainlength, SnapshotFloor floor) {
        long floorCl = floor.checkpointChainlength;
        if (floorCl == checkpointChainlength) {
            if (!Arrays.equals(floor.checkpointHash, checkpoint.getBytes())) {
                throw new TransientCheckException(
                        "snapfloor floor checkpoint is not checkpoint C at the same chainlength");
            }
            return;
        }
        long actualCl;
        try {
            actualCl = store.getRewardChainLength(checkpoint);
        } catch (Exception e) {
            throw new TransientCheckException("checkpoint chainlength is unreadable", e);
        }
        if (actualCl >= 0L && actualCl != checkpointChainlength) {
            throw new TransientCheckException("checkpoint " + checkpoint + " chainlength "
                    + actualCl + " disagrees with the collector context " + checkpointChainlength);
        }
        Sha256Hash cursor = checkpoint;
        long cl = checkpointChainlength;
        Set<String> visited = new HashSet<>();
        while (true) {
            if (cl < floorCl) {
                throw new TransientCheckException("snapfloor floor checkpoint is not on ancestry(C)");
            }
            if (cl == floorCl) {
                if (!Arrays.equals(cursor.getBytes(), floor.checkpointHash)) {
                    throw new TransientCheckException(
                            "snapfloor floor checkpoint is not on ancestry(C) at chainlength "
                                    + floorCl);
                }
                return;
            }
            if (!visited.add(cursor.toString())) {
                throw new TransientCheckException("reward-chain ancestry cycle at " + cursor);
            }
            Sha256Hash prev;
            try {
                prev = store.getRewardPrevBlockHash(cursor);
            } catch (Exception e) {
                throw new TransientCheckException("reward-chain link is unreadable at " + cursor, e);
            }
            if (prev == null || prev.equals(Sha256Hash.ZERO_HASH)) {
                throw new TransientCheckException("reward chain ends before the floor at "
                        + cursor + " (chainlength " + cl + ")");
            }
            long prevCl;
            try {
                prevCl = store.getRewardChainLength(prev);
            } catch (Exception e) {
                throw new TransientCheckException("reward-chain position is unreadable at "
                        + prev, e);
            }
            if (prevCl < 0L || prevCl >= cl) {
                throw new TransientCheckException("reward-chain position " + prevCl
                        + " is invalid at " + prev + " (from " + cl + ")");
            }
            if (prevCl < floorCl) {
                throw new TransientCheckException("snapfloor floor checkpoint is not on ancestry(C)");
            }
            cursor = prev;
            cl = prevCl;
        }
    }

    private static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }
}
