package net.bigtai.store;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/**
 * Core-store {@link SnapshotImportCoordinator.CoreJournal} backed by
 * {@link SnapfloorState} (the Node-local {@code snapfloor} pos_state service)
 * and the R17 {@code ancckpt/floor_<checkpointHashHex>} terminator seed.
 *
 * <p>The completion transaction atomically writes {@code floor},
 * {@code membership}, every compact {@code mtree_<module>} image, the durable
 * {@code hdranchain_<anchorChainlength>} anchor and the {@code floor_<C>}
 * terminator, removes the old {@code floor_<old>} terminator when the floor
 * advances, and clears the journal (or writes the transient {@code ACTIVE}
 * completion marker).</p>
 */
public final class SnapfloorCoreJournal implements SnapshotImportCoordinator.CoreJournal {

    /** pos_state service holding the R17 floor terminator (A.3). */
    public static final String ANCCKPT_SERVICE = "ancckpt";

    private final BlockStoreInterface coreStore;
    private final SnapfloorState snapfloor;

    public SnapfloorCoreJournal(BlockStoreInterface coreStore) {
        if (coreStore == null) {
            throw new IllegalArgumentException("coreStore is required");
        }
        this.coreStore = coreStore;
        this.snapfloor = new SnapfloorState(coreStore);
    }

    @Override
    public ImportJournal loadJournal() throws BlockStoreException {
        return snapfloor.loadJournal();
    }

    @Override
    public void saveJournal(ImportJournal journal) throws BlockStoreException {
        snapfloor.saveJournal(journal);
    }

    @Override
    public void clearJournal() throws BlockStoreException {
        snapfloor.clearJournal();
    }

    @Override
    public SnapshotFloor loadFloor() throws BlockStoreException {
        return snapfloor.loadFloor();
    }

    @Override
    public void writeCompletion(SnapshotImportCoordinator.Completion completion)
            throws BlockStoreException {
        if (completion == null || completion.floor() == null
                || completion.membership() == null || completion.membershipImages() == null
                || completion.headerChainAnchor() == null
                || completion.floorTerminator() == null) {
            throw new BlockStoreException("incomplete snapshot completion bundle");
        }
        boolean owner = !coreStore.isDatabaseBatchWrite();
        if (owner) {
            coreStore.beginDatabaseBatchWrite();
        }
        try {
            SnapshotFloor oldFloor = snapfloor.loadFloor();
            SnapshotFloor floor = completion.floor();
            FloorMembership membership = completion.membership();
            FloorTerminator terminator = completion.floorTerminator();
            HeaderChainAnchor anchor = completion.headerChainAnchor();

            snapfloor.saveFloor(floor);
            snapfloor.saveMembership(membership);
            Map<String, FloorMembershipImage> images = completion.membershipImages();
            for (Map.Entry<String, FloorMembershipImage> e : images.entrySet()) {
                snapfloor.saveMembershipImage(e.getKey(), e.getValue());
            }
            // A.10: no mtree_ key may remain for a module not in the floor's
            // module map (module-set equality with membership/floor).
            Set<String> newModules = Set.copyOf(images.keySet());
            Set<String> existingKeys = coreStore.getPosStateKeysByServicePrefix(
                    SnapfloorState.SERVICE, SnapfloorState.MODULE_TREE_PREFIX);
            if (existingKeys != null) {
                for (String key : existingKeys) {
                    if (!key.startsWith(SnapfloorState.MODULE_TREE_PREFIX)) {
                        continue;
                    }
                    String moduleName = key.substring(SnapfloorState.MODULE_TREE_PREFIX.length());
                    if (!newModules.contains(moduleName)) {
                        coreStore.deletePosState(SnapfloorState.SERVICE, key);
                    }
                }
            }
            snapfloor.saveHeaderChainAnchor(anchor);

            coreStore.savePosState(ANCCKPT_SERVICE, terminator.floorKey(), terminator.toBytes());
            if (oldFloor != null
                    && !Arrays.equals(oldFloor.checkpointHash, floor.checkpointHash)) {
                coreStore.deletePosState(ANCCKPT_SERVICE,
                        FloorTerminator.floorKey(oldFloor.checkpointHash));
            }

            if (completion.activeJournal() != null) {
                snapfloor.saveJournal(completion.activeJournal());
            } else {
                snapfloor.clearJournal();
            }
            if (owner) {
                coreStore.commitDatabaseBatchWrite();
            }
        } catch (BlockStoreException | RuntimeException e) {
            if (owner) {
                try {
                    coreStore.abortDatabaseBatchWrite();
                } catch (Exception abortFailure) {
                    e.addSuppressed(abortFailure);
                }
            }
            throw e;
        }
    }
}
