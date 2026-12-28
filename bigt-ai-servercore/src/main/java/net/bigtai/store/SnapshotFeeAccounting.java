package net.bigtai.store;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.AncestryFold;
import net.bigtai.server.service.SlotService;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateRows;
import net.bigtai.state.StateTree;

/**
 * A.7 canonical {@code fee} singleton computation at checkpoint C.
 *
 * <p>The value is the {@link BigInteger} sum of the canonical per-block fee
 * surplus over every block on {@code ancestry(C)} at chainlength
 * {@code <= C.cl}. It is never copied from the node-local {@code pos_state}
 * {@code fee} rows, which are cumulative admission-time counters that can
 * include unconfirmed blocks and reorged branches. {@link #canonicalFeeAtC}
 * walks the committed ancestry, reads every block body and evaluates
 * {@link SlotService#computeFeeSurplus(Block, BlockStoreInterface,
 * NetworkParameters, long)} at the block's canonical reward position (its own
 * chainlength for a beacon, or the earliest confirming beacon chainlength for
 * a confirmed non-beacon block).</p>
 *
 * <p>Across a verified snapshot floor the pre-floor baseline value is not
 * stored raw by the fixed A.10 layout (the compact leaf-only
 * {@link FloorMembershipImage} keeps only the leaf {@code valueHash}). The
 * rule therefore never fabricates a baseline: it derives the post-floor
 * ancestry contributions deterministically and accepts a baseline candidate
 * (the local cumulative fee counter adjusted by the post-floor sum, the local
 * counter itself, or zero) <em>only</em> when the canonical {@code fee} leaf
 * built from that candidate hashes to the verified floor image's
 * {@code valueHash}. A candidate that cannot be proven against the verified
 * floor is an explicit defer ({@code verified-floor-fee-baseline-unavailable}).
 * Missing/unreadable bodies, floor metadata or membership images also defer.</p>
 */
public final class SnapshotFeeAccounting {

    private static final String DEFER_FLOOR_BASELINE = "verified-floor-fee-baseline-unavailable";

    private SnapshotFeeAccounting() {
    }

    /** Result of the canonical fee computation: either a value or a defer reason. */
    public record Result(BigInteger value, String deferReason) {
        public boolean deferred() {
            return deferReason != null;
        }

        public static Result of(BigInteger value) {
            return new Result(value == null ? BigInteger.ZERO : value, null);
        }

        public static Result defer(String reason) {
            return new Result(null, reason == null || reason.isEmpty()
                    ? "canonical-fee-surplus-unavailable" : reason);
        }
    }

    /** A.7 canonical fee surplus value at C, or a deterministic defer reason. */
    public static Result canonicalFeeAtC(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, SnapshotStateCollector.CheckpointContext cp) {
        if (store == null || params == null || checkpoint == null || cp == null) {
            return Result.defer("missing-fee-computation-inputs");
        }
        SnapshotFloor floor;
        try {
            floor = new SnapfloorState(store).loadFloor();
        } catch (TransientCheckException e) {
            throw e;
        } catch (BlockStoreException e) {
            return Result.defer("snapfloor-unreadable:" + e.getMessage());
        } catch (RuntimeException e) {
            return Result.defer("snapfloor-unreadable:" + e.getMessage());
        }
        if (floor != null && (floor.flags & SnapshotFloor.FLAG_VERIFIED) != 0) {
            return canonicalFeeAcrossVerifiedFloor(store, params, checkpoint, cp, floor);
        }
        return canonicalFeeFromGenesis(store, params, checkpoint, cp);
    }

    /** No verified floor: sum every ancestry block's surplus from genesis. */
    private static Result canonicalFeeFromGenesis(BlockStoreInterface store,
            NetworkParameters params, Sha256Hash checkpoint,
            SnapshotStateCollector.CheckpointContext cp) {
        PositionsAndFold pf = collectAncestryPositions(store, params, checkpoint, cp);
        if (pf.deferReason != null) {
            return Result.defer(pf.deferReason);
        }
        BigInteger total = BigInteger.ZERO;
        for (Map.Entry<Sha256Hash, Long> e : pf.ordered) {
            Contribution c = contribution(store, params, e.getKey(), e.getValue());
            if (c.deferReason != null) {
                return Result.defer(c.deferReason);
            }
            if (c.value.signum() > 0) {
                total = total.add(c.value);
            }
        }
        return Result.of(total);
    }

    /**
     * Verified floor baseline proof. The floor image's fee leaf authenticates
     * the canonical fee value at {@code F.cl}; the post-floor contributions are
     * recomputed from retained on-ancestry blocks. The baseline is accepted only
     * when a candidate's canonical leaf value hash equals the verified floor
     * image's leaf value hash.
     */
    private static Result canonicalFeeAcrossVerifiedFloor(BlockStoreInterface store,
            NetworkParameters params, Sha256Hash checkpoint,
            SnapshotStateCollector.CheckpointContext cp, SnapshotFloor floor) {
        if (floor.checkpointChainlength > cp.chainlength()) {
            return Result.defer(DEFER_FLOOR_BASELINE);
        }
        String chainId = params.getChainId();
        if (chainId == null || chainId.isEmpty()) {
            return Result.defer("missing-chain-id-for-fee-singleton");
        }
        CoverageEntry feeEntry = feeServiceEntry();
        if (feeEntry == null) {
            return Result.defer("missing-fee-service-entry");
        }

        byte[] targetValueHash = verifiedFloorFeeValueHash(store, floor, feeEntry, chainId);
        if (targetValueHash == null) {
            return Result.defer(DEFER_FLOOR_BASELINE);
        }

        PositionsAndFold pf = collectAncestryPositions(store, params, checkpoint, cp);
        if (pf.deferReason != null) {
            return Result.defer(pf.deferReason);
        }
        BigInteger postFloor = BigInteger.ZERO;
        for (Map.Entry<Sha256Hash, Long> e : pf.ordered) {
            if (e.getValue() <= floor.checkpointChainlength) {
                continue; // pre-floor contribution is authenticated by the floor leaf
            }
            Contribution c = contribution(store, params, e.getKey(), e.getValue());
            if (c.deferReason != null) {
                return Result.defer(c.deferReason);
            }
            if (c.value.signum() > 0) {
                postFloor = postFloor.add(c.value);
            }
        }

        // Candidate baselines are proofs, not guesses: each is accepted only if
        // its canonical leaf hash equals the verified floor leaf valueHash.
        Set<BigInteger> candidates = new LinkedHashSet<>();
        BigInteger localFee = readLocalFeeRow(store, chainId);
        if (localFee != null) {
            BigInteger adjusted = localFee.subtract(postFloor);
            if (adjusted.signum() >= 0) {
                candidates.add(adjusted);
            }
            candidates.add(localFee);
        }
        candidates.add(BigInteger.ZERO);
        for (BigInteger candidate : candidates) {
            if (candidate == null || candidate.signum() < 0) {
                continue;
            }
            java.util.Optional<byte[]> candidateHash = feeLeafValueHash(feeEntry, chainId, candidate);
            if (candidateHash.isPresent() && Arrays.equals(candidateHash.get(), targetValueHash)) {
                return Result.of(candidate.add(postFloor));
            }
        }
        return Result.defer(DEFER_FLOOR_BASELINE);
    }

    /**
     * Reads the verified floor's canonical fee leaf {@code valueHash} from the
     * floor membership image. Any missing/inconsistent metadata returns null
     * (the caller defers the baseline).
     */
    private static byte[] verifiedFloorFeeValueHash(BlockStoreInterface store, SnapshotFloor floor,
            CoverageEntry feeEntry, String chainId) {
        SnapfloorState sf = new SnapfloorState(store);
        FloorMembership membership;
        FloorMembershipImage image;
        try {
            membership = sf.loadMembership();
            if (membership == null) {
                return null;
            }
            if (!Arrays.equals(membership.floorStateRoot, floor.stateRoot)
                    || !Arrays.equals(membership.floorCoverageDigest, floor.stateCoverageDigest)
                    || membership.floorChainlength != floor.checkpointChainlength) {
                return null;
            }
            SnapshotFloor.ModuleEntry floorModule = null;
            for (SnapshotFloor.ModuleEntry m : floor.modules) {
                if (m.name.equals(feeEntry.module())) {
                    floorModule = m;
                    break;
                }
            }
            if (floorModule == null) {
                return null;
            }
            FloorMembership.MembershipModule membershipModule = null;
            for (FloorMembership.MembershipModule m : membership.modules) {
                if (m.moduleName.equals(feeEntry.module())) {
                    membershipModule = m;
                    break;
                }
            }
            if (membershipModule == null
                    || !Arrays.equals(membershipModule.moduleRoot, floorModule.root)
                    || membershipModule.leafCount != floorModule.leafCount) {
                return null;
            }
            image = sf.loadMembershipImage(feeEntry.module());
            if (image == null
                    || !Arrays.equals(image.moduleRoot, floorModule.root)
                    || image.leafCount != floorModule.leafCount
                    || image.leaves.size() != floorModule.leafCount) {
                return null;
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (BlockStoreException e) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
        byte[] keyMaterial = feeLeafKeyMaterial(feeEntry, chainId);
        for (FloorMembershipImage.ImageLeaf leaf : image.leaves) {
            if (leaf != null && Arrays.equals(leaf.keyMaterial, keyMaterial)) {
                return leaf.valueHash;
            }
        }
        return null;
    }

    /**
     * The canonical {@code pos_state:fee} leaf key material for {@code chainId}.
     * Uses the same A.1 key column (nullable does not affect key encoding) as
     * the collector's singleton materialization.
     */
    private static byte[] feeLeafKeyMaterial(CoverageEntry feeEntry, String chainId) {
        StateRows.Column keyColumn = new StateRows.Column("key", StateRows.Kind.TEXT, false);
        byte[] keyBytes = StateRows.encodeKey(List.of(keyColumn), List.of(chainId));
        return StateTree.keyMaterial(feeEntry.domainTag(), keyBytes);
    }

    /** Canonical fee leaf value hash for a candidate value, or empty if unencodable. */
    private static java.util.Optional<byte[]> feeLeafValueHash(CoverageEntry feeEntry, String chainId,
            BigInteger value) {
        try {
            StateRows.Column valueColumn = new StateRows.Column("value", StateRows.Kind.BYTES, true);
            byte[] valueBytes = StateRows.encodeValue(List.of(valueColumn),
                    List.of((Object) encode(value)));
            return java.util.Optional.of(StateTree.valueHash(valueBytes));
        } catch (RuntimeException e) {
            return java.util.Optional.empty();
        }
    }

    private static BigInteger readLocalFeeRow(BlockStoreInterface store, String chainId) {
        try {
            byte[] raw = store.getPosState("fee", chainId);
            if (raw == null || raw.length == 0) {
                return null;
            }
            return new BigInteger(raw);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    private static CoverageEntry feeServiceEntry() {
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_SERVICE && "fee".equals(e.name())) {
                return e;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // ancestry positions / per-block contribution
    // ------------------------------------------------------------------

    private static final class PositionsAndFold {
        final List<Map.Entry<Sha256Hash, Long>> ordered;
        final String deferReason;

        PositionsAndFold(List<Map.Entry<Sha256Hash, Long>> ordered, String deferReason) {
            this.ordered = ordered;
            this.deferReason = deferReason;
        }
    }

    private static PositionsAndFold collectAncestryPositions(BlockStoreInterface store,
            NetworkParameters params, Sha256Hash checkpoint,
            SnapshotStateCollector.CheckpointContext cp) {
        AncestryFold fold;
        try {
            fold = AncestryFold.walk(checkpoint, cp.chainlength(), store, params);
        } catch (TransientCheckException e) {
            return new PositionsAndFold(List.of(), "ancestry-unavailable:" + e.getMessage());
        } catch (BlockStoreException e) {
            return new PositionsAndFold(List.of(), "ancestry-unavailable:" + e.getMessage());
        } catch (RuntimeException e) {
            return new PositionsAndFold(List.of(), "ancestry-unavailable:" + e.getMessage());
        }

        // Collect every block on ancestry(C) at <= C.cl and its canonical
        // reward position. Beacons use their own chainlength; confirmed blocks
        // use the earliest confirming beacon chainlength (fold.confirmedBlocks).
        Map<Sha256Hash, Long> positions = new HashMap<>();
        for (AncestryFold.Beacon beacon : fold.beacons()) {
            if (beacon == null || beacon.hash() == null) {
                continue;
            }
            if (beacon.chainlength() <= cp.chainlength()) {
                positions.merge(beacon.hash(), beacon.chainlength(), Math::min);
            }
        }
        for (Map.Entry<Sha256Hash, Long> e : fold.confirmedBlocks().entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (e.getValue() <= cp.chainlength()) {
                positions.merge(e.getKey(), e.getValue(), Math::min);
            }
        }
        List<Map.Entry<Sha256Hash, Long>> ordered = new ArrayList<>(positions.entrySet());
        ordered.sort(Comparator
                .comparingLong((Map.Entry<Sha256Hash, Long> e) -> e.getValue())
                .thenComparing(e -> e.getKey().toString()));
        return new PositionsAndFold(ordered, null);
    }

    private static final class Contribution {
        final BigInteger value;
        final String deferReason;

        Contribution(BigInteger value, String deferReason) {
            this.value = value;
            this.deferReason = deferReason;
        }
    }

    private static Contribution contribution(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash hash, long position) {
        Block block;
        try {
            block = store.get(hash);
        } catch (BlockStoreException ex) {
            return new Contribution(null, "fee-block-unreadable:" + hash + ":" + ex.getMessage());
        }
        if (block == null) {
            return new Contribution(null, "fee-block-body-missing:" + hash);
        }
        try {
            BigInteger contribution = SlotService.computeFeeSurplus(block, store, params, position);
            return new Contribution(contribution == null || contribution.signum() <= 0
                    ? BigInteger.ZERO : contribution, null);
        } catch (BlockStoreException ex) {
            return new Contribution(null, "fee-surplus-unavailable:" + hash + ":" + ex.getMessage());
        } catch (Exception ex) {
            return new Contribution(null, "fee-surplus-unavailable:" + hash + ":" + ex.getMessage());
        }
    }

    /** Canonical encoded fee leaf value ({@code BigInteger.toByteArray()}, zero is {0x00}). */
    public static byte[] encode(BigInteger value) {
        return (value == null ? BigInteger.ZERO : value).toByteArray();
    }
}
