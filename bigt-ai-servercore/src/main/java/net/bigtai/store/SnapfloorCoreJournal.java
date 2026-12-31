package net.bigtai.store;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger log = LoggerFactory.getLogger(SnapfloorCoreJournal.class);

    /** pos_state service holding the R17 floor terminator (A.3). */
    public static final String ANCCKPT_SERVICE = "ancckpt";

    private final BlockStoreInterface coreStore;
    private final SnapfloorState snapfloor;
    private final KafkaFloorOffsetMarker.OffsetResolver kafkaOffsetResolver;

    public SnapfloorCoreJournal(BlockStoreInterface coreStore) {
        this(coreStore, KafkaFloorOffsetTracker.sharedResolver());
    }

    /**
     * @param kafkaOffsetResolver supplies the Kafka partition/offset bindings
     *        that correspond to a newly committed floor. The default uses the
     *        node's {@link KafkaFloorOffsetTracker} when installed, otherwise
     *        leaves the marker unbound (the ingest path then falls back to the
     *        existing pre-floor replay guard until a real position is bound).
     */
    public SnapfloorCoreJournal(BlockStoreInterface coreStore,
            KafkaFloorOffsetMarker.OffsetResolver kafkaOffsetResolver) {
        if (coreStore == null) {
            throw new IllegalArgumentException("coreStore is required");
        }
        this.coreStore = coreStore;
        this.snapfloor = new SnapfloorState(coreStore);
        this.kafkaOffsetResolver = kafkaOffsetResolver == null
                ? floor -> KafkaFloorOffsetMarker.OffsetBindings.UNBOUND : kafkaOffsetResolver;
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
    public void savePendingCompletion(SnapshotImportCoordinator.Completion completion)
            throws BlockStoreException {
        snapfloor.savePendingCompletion(completion);
    }

    @Override
    public SnapshotImportCoordinator.Completion loadPendingCompletion()
            throws BlockStoreException {
        return snapfloor.loadPendingCompletion();
    }

    @Override
    public void clearPendingCompletion() throws BlockStoreException {
        snapfloor.clearPendingCompletion();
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
            validateFloorMonotonic(oldFloor, floor);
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
            // The verified bundle is now durably applied; any restart
            // roll-forward artifact is stale in the same transaction.
            snapfloor.clearPendingCompletion();
            // Durable binding of the floor terminator's finality fields and
            // header-chain anchor to the verified lookback evidence, written in
            // the same transaction as the floor so a reload can re-verify the
            // full bundle (including the authenticated lookback leaf values).
            snapfloor.saveFloorEvidence(completion);
            // R9 node-local Kafka offset-to-floor bootstrap marker, written in
            // the same completion transaction as the floor. It is Node-local
            // metadata (settings table), never consensus state. A resolver /
            // marker failure must not abort the authoritative floor commit:
            // the ingest path then falls back to the chainlength replay guard.
            try {
                KafkaFloorOffsetMarker.OffsetBindings binding =
                        kafkaOffsetResolver.resolve(floor);
                if (binding == null) {
                    binding = KafkaFloorOffsetMarker.OffsetBindings.UNBOUND;
                }
                KafkaFloorOffsetMarker.recordFloor(coreStore, floor, binding);
            } catch (Exception markerFailure) {
                log.warn("Kafka floor offset marker update failed for floor {} (replay guard fallback): {}",
                        floor.checkpointChainlength, markerFailure.toString());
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

    /**
     * R17/R24 floor replacement guard: the authoritative floor may advance to
     * a strictly higher checkpoint or be rewritten identically, never move
     * backward or change to a conflicting floor at the same chainlength.
     */
    public static void validateFloorMonotonic(SnapshotFloor current, SnapshotFloor incoming)
            throws BlockStoreException {
        if (incoming == null) {
            throw new BlockStoreException("incoming floor is required");
        }
        if (current == null) {
            return;
        }
        if (incoming.checkpointChainlength < current.checkpointChainlength) {
            throw new BlockStoreException("refusing to move the floor backward from chainlength "
                    + current.checkpointChainlength + " to " + incoming.checkpointChainlength);
        }
        if (incoming.checkpointChainlength == current.checkpointChainlength) {
            byte[] currentBytes;
            byte[] incomingBytes;
            try {
                currentBytes = current.encode();
                incomingBytes = incoming.encode();
            } catch (RuntimeException e) {
                throw new BlockStoreException("floor monotonicity comparison failed: "
                        + e.getMessage(), e);
            }
            if (!Arrays.equals(currentBytes, incomingBytes)) {
                throw new BlockStoreException("refusing a conflicting floor at the same "
                        + "chainlength " + incoming.checkpointChainlength);
            }
        }
    }
}
