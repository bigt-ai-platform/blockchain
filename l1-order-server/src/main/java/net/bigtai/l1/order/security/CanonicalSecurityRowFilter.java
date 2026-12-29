package net.bigtai.l1.order.security;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UserData;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.AncestryCheckpointIndex;
import net.bigtai.server.service.CanonicalConfirmation;
import net.bigtai.server.service.PrunedHistoryContract;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateRows;
import net.bigtai.state.StateTree;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;

/**
 * Canonical visibility/confirmation predicate for security action and claim
 * rows (stored as {@code userdata} rows in the payment module).
 *
 * <p>Visibility is a chain fact, never a node-local {@code blocks.confirmed}
 * flag. A row is included when:</p>
 * <ol>
 *   <li>its owning block is canonically confirmed on the current ancestry
 *       ({@link CanonicalConfirmation});</li>
 *   <li>its owning block was confirmed earlier in the current confirm pass
 *       ({@link ServiceBaseConfirmation#isQueuedForConfirmation}, preserving
 *       same-pass duplicate action/sequence/nullifier prevention); or</li>
 *   <li>its owning block is pruned/absent at or below a verified snapshot floor
 *       and the row leaf matches the verified full-state floor membership
 *       image.</li>
 * </ol>
 *
 * <p>Unconfirmed, side-branch and orphan rows are excluded. Rows whose chain
 * position or floor proof cannot be read defer via
 * {@link TransientCheckException}; a below-retained-floor row without a
 * verified floor proof reports {@link PrunedHistoryException} rather than
 * silently disappearing.</p>
 */
public final class CanonicalSecurityRowFilter {

    private static final String USERDATA_MODULE = "payment";
    private static final String USERDATA_DOMAIN = "userdata";

    private static final List<StateRows.Column> USERDATA_COLUMNS = List.of(
            new StateRows.Column("blockhash", StateRows.Kind.BYTES, false),
            new StateRows.Column("dataclassname", StateRows.Kind.TEXT, false),
            new StateRows.Column("data", StateRows.Kind.BYTES, false),
            new StateRows.Column("pubKey", StateRows.Kind.TEXT, true),
            new StateRows.Column("blocktype", StateRows.Kind.I64, true));

    private final BlockStoreInterface store;
    private boolean snapshotFloorResolved;
    private SnapshotFloor snapshotFloor;
    private boolean floorProofResolved;
    private FloorProof floorProof;

    public CanonicalSecurityRowFilter(BlockStoreInterface store) {
        this.store = store;
    }

    public boolean include(UserData row) throws BlockStoreException, PrunedHistoryException {
        Sha256Hash blockHash = row == null ? null : row.getBlockhash();
        if (blockHash == null) {
            return false;
        }
        if (ServiceBaseConfirmation.isQueuedForConfirmation(blockHash)) {
            return true;
        }
        if (CanonicalConfirmation.isBlockConfirmedOnCanonicalBranch(blockHash, store)) {
            return true;
        }
        SnapshotFloor floor = snapshotFloor();
        BlockEvaluation evaluation = ownerEvaluation(blockHash);
        boolean pruned = isBlockPruned(blockHash);
        long ownerChainlength = evaluation == null ? -1L : evaluation.getChainlength();

        if (floor != null) {
            if (evaluation != null && !pruned
                    && ownerChainlength > floor.checkpointChainlength) {
                // Above the verified floor and not canonically confirmed:
                // an unconfirmed/side-branch/orphan row.
                return false;
            }
            return floorProof().includes(row, blockHash);
        }

        long retainedFloor = retainedFloorChainlength();
        if (retainedFloor <= PrunedHistoryContract.NO_FLOOR) {
            // Ordinary unpruned node: keep the historical behaviour of
            // excluding rows whose block is not canonically confirmed.
            return false;
        }
        if (evaluation != null && !pruned && ownerChainlength >= retainedFloor) {
            return false;
        }
        // Below the retained prune floor (or pruned/absent header) with no
        // verified snapshot floor to prove full-state membership: fail closed
        // with the canonical pruned-history error instead of silently dropping
        // a potentially canonical security row.
        throw new PrunedHistoryException("security", blockHash.toString(), retainedFloor);
    }

    private SnapshotFloor snapshotFloor() {
        if (!snapshotFloorResolved) {
            snapshotFloorResolved = true;
            try {
                snapshotFloor = PrunedHistoryContract.snapshotFloor(store);
            } catch (BlockStoreException e) {
                throw new TransientCheckException("snapfloor record is unreadable", e);
            }
        }
        return snapshotFloor;
    }

    private long retainedFloorChainlength() {
        try {
            return PrunedHistoryContract.floorChainlength(store);
        } catch (BlockStoreException e) {
            throw new TransientCheckException("retained history floor is unreadable", e);
        }
    }

    private BlockEvaluation ownerEvaluation(Sha256Hash blockHash) {
        try {
            return store.getBlockEvaluationsByhashs(blockHash);
        } catch (BlockStoreException e) {
            throw new TransientCheckException(
                    "owner block evaluation is unreadable for " + blockHash, e);
        }
    }

    private boolean isBlockPruned(Sha256Hash blockHash) {
        try {
            return store.isBlockPruned(blockHash);
        } catch (UnsupportedOperationException notSupported) {
            return false;
        } catch (BlockStoreException e) {
            throw new TransientCheckException(
                    "owner block prune state is unreadable for " + blockHash, e);
        }
    }

    private FloorProof floorProof() {
        if (!floorProofResolved) {
            floorProofResolved = true;
            floorProof = FloorProof.load(store);
        }
        if (floorProof == null) {
            throw new TransientCheckException("verified snapshot floor is missing");
        }
        return floorProof;
    }

    /**
     * Verified floor membership for the {@code payment} module (which owns the
     * {@code userdata} table). The floor, membership header, membership image
     * and floor terminator must agree; a missing/corrupt piece defers.
     */
    private static final class FloorProof {

        private final Map<String, byte[]> valueHashByKeyMaterialHex;

        private FloorProof(Map<String, byte[]> valueHashByKeyMaterialHex) {
            this.valueHashByKeyMaterialHex = valueHashByKeyMaterialHex;
        }

        static FloorProof load(BlockStoreInterface store) {
            SnapfloorState snapfloor = new SnapfloorState(store);
            SnapshotFloor floor;
            FloorMembership membership;
            try {
                floor = snapfloor.loadFloor();
                if (floor == null) {
                    return null;
                }
                membership = snapfloor.loadMembership();
            } catch (BlockStoreException e) {
                throw new TransientCheckException("snapfloor metadata is unreadable", e);
            }
            if (membership == null) {
                throw new TransientCheckException("snapfloor membership is missing");
            }
            if (!Arrays.equals(membership.floorStateRoot, floor.stateRoot)
                    || !Arrays.equals(membership.floorCoverageDigest, floor.stateCoverageDigest)
                    || membership.floorChainlength != floor.checkpointChainlength) {
                throw new TransientCheckException("snapfloor membership disagrees with floor");
            }
            verifyTerminator(store, floor);

            Map<String, SnapshotFloor.ModuleEntry> floorModules = new HashMap<>();
            for (SnapshotFloor.ModuleEntry module : floor.modules) {
                if (module != null && module.name != null) {
                    floorModules.put(module.name, module);
                }
            }
            Map<String, FloorMembership.MembershipModule> membershipModules = new HashMap<>();
            for (FloorMembership.MembershipModule module : membership.modules) {
                if (module != null && module.moduleName != null) {
                    membershipModules.put(module.moduleName, module);
                }
            }
            if (!membershipModules.keySet().equals(floorModules.keySet())) {
                throw new TransientCheckException("snapfloor membership module set disagrees");
            }
            SnapshotFloor.ModuleEntry floorModule = floorModules.get(USERDATA_MODULE);
            if (floorModule == null) {
                // The verified floor carries no userdata module: no stored
                // userdata row can be part of its full-state baseline.
                return new FloorProof(Map.of());
            }
            FloorMembership.MembershipModule membershipModule = membershipModules.get(USERDATA_MODULE);
            if (membershipModule == null
                    || !Arrays.equals(membershipModule.moduleRoot, floorModule.root)
                    || membershipModule.leafCount != floorModule.leafCount) {
                throw new TransientCheckException("snapfloor membership module "
                        + USERDATA_MODULE + " disagrees with floor");
            }
            FloorMembershipImage image;
            try {
                image = snapfloor.loadMembershipImage(USERDATA_MODULE);
            } catch (BlockStoreException e) {
                throw new TransientCheckException(
                        "snapfloor membership image is unreadable for " + USERDATA_MODULE, e);
            }
            if (image == null) {
                throw new TransientCheckException(
                        "snapfloor membership image is missing for " + USERDATA_MODULE);
            }
            if (!Arrays.equals(image.moduleRoot, floorModule.root)
                    || image.leafCount != floorModule.leafCount
                    || image.leaves.size() != floorModule.leafCount) {
                throw new TransientCheckException("snapfloor membership image disagrees with floor module "
                        + USERDATA_MODULE);
            }
            Map<String, byte[]> values = new HashMap<>();
            for (FloorMembershipImage.ImageLeaf leaf : image.leaves) {
                if (leaf == null || leaf.keyMaterial == null || leaf.valueHash == null) {
                    continue;
                }
                values.put(Utils.HEX.encode(leaf.keyMaterial), leaf.valueHash);
            }
            return new FloorProof(values);
        }

        private static void verifyTerminator(BlockStoreInterface store, SnapshotFloor floor) {
            Sha256Hash checkpoint = Sha256Hash.wrap(floor.checkpointHash);
            AncestryCheckpointIndex.FloorTerminator terminator =
                    AncestryCheckpointIndex.loadFloor(store, checkpoint);
            if (terminator == null) {
                throw new TransientCheckException(
                        "verified floor terminator is missing for " + checkpoint);
            }
            if (terminator.chainlength() != floor.checkpointChainlength
                    || !Arrays.equals(terminator.stateRoot(), floor.stateRoot)
                    || !Arrays.equals(terminator.coverageDigest(), floor.stateCoverageDigest)) {
                throw new TransientCheckException(
                        "verified floor terminator disagrees with floor at " + checkpoint);
            }
        }

        boolean includes(UserData row, Sha256Hash blockHash) {
            StateTree.Leaf leaf = userDataLeaf(row);
            if (leaf == null) {
                return false;
            }
            byte[] expected = valueHashByKeyMaterialHex.get(Utils.HEX.encode(leaf.keyMaterial()));
            if (expected == null) {
                // The row's canonical leaf is absent from the verified floor
                // full-state baseline: not canonical state-at-floor.
                return false;
            }
            if (!Arrays.equals(expected, StateTree.valueHash(leaf.valueBytes()))) {
                throw new TransientCheckException(
                        "security row value disagrees with verified floor membership for block "
                                + blockHash);
            }
            return true;
        }
    }

    /**
     * Canonical ROW_HASH leaf for one {@code userdata} row (A.1/A.6): key
     * columns blockhash, dataclassname, data, pubKey, blocktype in manifest
     * order. Returns null when the row cannot form a canonical leaf.
     */
    private static StateTree.Leaf userDataLeaf(UserData row) {
        if (row == null || row.getBlockhash() == null || row.getDataclassname() == null
                || row.getData() == null) {
            return null;
        }
        List<Object> values = new ArrayList<>(USERDATA_COLUMNS.size());
        values.add(row.getBlockhash().getBytes());
        values.add(row.getDataclassname());
        values.add(row.getData());
        values.add(row.getPubKey());
        values.add(Long.valueOf(row.getBlocktype()));
        try {
            return StateRows.rowHashLeaf(USERDATA_DOMAIN, USERDATA_COLUMNS, values);
        } catch (RuntimeException malformed) {
            return null;
        }
    }
}
