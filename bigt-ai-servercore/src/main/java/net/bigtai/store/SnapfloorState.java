package net.bigtai.store;

import java.util.LinkedHashMap;
import java.util.Map;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/**
 * Typed access to the Node-local {@code snapfloor} pos_state service (R24,
 * A.10). Keys are {@code floor}, {@code journal}, {@code membership},
 * {@code mtree_<module>} and {@code hdranchain_<anchorChainlength>}. The
 * records are chain-agnostic and never part of the state root or a snapshot.
 *
 * <p>
 * This wrapper only encodes/decodes the canonical
 * {@link net.bigtai.state.SnapshotRecords} values over the existing
 * {@link BlockStoreInterface} pos_state accessors; validation of a floor and
 * the two-phase import protocol belongs to the snapshot service, not here.
 * Malformed stored bytes are reported as {@link BlockStoreException} so a
 * caller treats them as corrupt state (defer), never as absent data.</p>
 */
public final class SnapfloorState {

    /** Node-local pos_state service name (A.10). */
    public static final String SERVICE = "snapfloor";

    public static final String FLOOR_KEY = "floor";
    public static final String JOURNAL_KEY = "journal";
    /**
     * Node-local verified completion bundle persisted alongside a
     * {@code COMMITTED} import journal so recovery can roll the import
     * forward after a process restart.
     */
    public static final String PENDING_COMPLETION_KEY = "pendingcompletion";
    /**
     * Node-local verified floor evidence persisted in the same atomic
     * completion transaction as the floor: the verified lookback evidence
     * (finality/hdrchain/floorterm/ckpt/just entries) and the expected
     * finality values that bind the stored floor terminator's finality fields
     * to the authenticated {@code lookback} module leaves.
     */
    public static final String FLOOR_EVIDENCE_KEY = "floorevidence";
    public static final String MEMBERSHIP_KEY = "membership";
    public static final String MODULE_TREE_PREFIX = "mtree_";
    public static final String HEADER_CHAIN_PREFIX = "hdranchain_";

    private final BlockStoreInterface store;

    public SnapfloorState(BlockStoreInterface store) {
        if (store == null) {
            throw new IllegalArgumentException("store is required");
        }
        this.store = store;
    }

    // ------------------------------------------------------------------
    // floor (authoritative selector/R21 floor metadata)
    // ------------------------------------------------------------------

    public void saveFloor(SnapshotFloor floor) throws BlockStoreException {
        if (floor == null) {
            throw new IllegalArgumentException("floor is required");
        }
        store.savePosState(SERVICE, FLOOR_KEY, floor.encode());
    }

    /** The stored floor record, or {@code null} when absent. */
    public SnapshotFloor loadFloor() throws BlockStoreException {
        byte[] raw = store.getPosState(SERVICE, FLOOR_KEY);
        if (raw == null) {
            return null;
        }
        try {
            return SnapshotFloor.decode(raw);
        } catch (RuntimeException e) {
            throw corrupt(FLOOR_KEY, e);
        }
    }

    // ------------------------------------------------------------------
    // journal (import coordinator state)
    // ------------------------------------------------------------------

    public void saveJournal(ImportJournal journal) throws BlockStoreException {
        if (journal == null) {
            throw new IllegalArgumentException("journal is required");
        }
        store.savePosState(SERVICE, JOURNAL_KEY, journal.encode());
    }

    /** The stored import journal, or {@code null} when absent. */
    public ImportJournal loadJournal() throws BlockStoreException {
        byte[] raw = store.getPosState(SERVICE, JOURNAL_KEY);
        if (raw == null) {
            return null;
        }
        try {
            return ImportJournal.decode(raw);
        } catch (RuntimeException e) {
            throw corrupt(JOURNAL_KEY, e);
        }
    }

    /** Clears the import journal key (completion/recovery/shared journal). */
    public void clearJournal() throws BlockStoreException {
        store.deletePosState(SERVICE, JOURNAL_KEY);
    }

    // ------------------------------------------------------------------
    // pending verified completion (restart roll-forward)
    // ------------------------------------------------------------------

    public void savePendingCompletion(SnapshotImportCoordinator.Completion completion)
            throws BlockStoreException {
        if (completion == null) {
            throw new IllegalArgumentException("completion is required");
        }
        store.savePosState(SERVICE, PENDING_COMPLETION_KEY,
                SnapshotCompletionRecord.encode(completion));
    }

    /** The persisted verified completion bundle, or {@code null} when absent. */
    public SnapshotImportCoordinator.Completion loadPendingCompletion()
            throws BlockStoreException {
        byte[] raw = store.getPosState(SERVICE, PENDING_COMPLETION_KEY);
        if (raw == null) {
            return null;
        }
        return SnapshotCompletionRecord.decode(raw);
    }

    /** Clears the pending completion key when present (no write when absent). */
    public void clearPendingCompletion() throws BlockStoreException {
        byte[] raw = store.getPosState(SERVICE, PENDING_COMPLETION_KEY);
        if (raw != null) {
            store.deletePosState(SERVICE, PENDING_COMPLETION_KEY);
        }
    }

    // ------------------------------------------------------------------
    // verified floor evidence (completion-time binding, restart reload)
    // ------------------------------------------------------------------

    public void saveFloorEvidence(SnapshotImportCoordinator.Completion completion)
            throws BlockStoreException {
        if (completion == null) {
            throw new IllegalArgumentException("completion is required");
        }
        store.savePosState(SERVICE, FLOOR_EVIDENCE_KEY,
                SnapshotCompletionRecord.encode(completion));
    }

    /** The persisted verified floor evidence, or {@code null} when absent. */
    public SnapshotImportCoordinator.Completion loadFloorEvidence()
            throws BlockStoreException {
        byte[] raw = store.getPosState(SERVICE, FLOOR_EVIDENCE_KEY);
        if (raw == null) {
            return null;
        }
        return SnapshotCompletionRecord.decode(raw);
    }

    /** Clears the verified floor evidence key when present. */
    public void clearFloorEvidence() throws BlockStoreException {
        byte[] raw = store.getPosState(SERVICE, FLOOR_EVIDENCE_KEY);
        if (raw != null) {
            store.deletePosState(SERVICE, FLOOR_EVIDENCE_KEY);
        }
    }

    // ------------------------------------------------------------------
    // membership and per-module compact leaf-only membership images
    // ------------------------------------------------------------------

    public void saveMembership(FloorMembership membership) throws BlockStoreException {
        if (membership == null) {
            throw new IllegalArgumentException("membership is required");
        }
        store.savePosState(SERVICE, MEMBERSHIP_KEY, membership.encode());
    }

    /** The stored floor-membership header, or {@code null} when absent. */
    public FloorMembership loadMembership() throws BlockStoreException {
        byte[] raw = store.getPosState(SERVICE, MEMBERSHIP_KEY);
        if (raw == null) {
            return null;
        }
        try {
            return FloorMembership.decode(raw);
        } catch (RuntimeException e) {
            throw corrupt(MEMBERSHIP_KEY, e);
        }
    }

    public static String membershipImageKey(String moduleName) {
        if (moduleName == null || moduleName.isEmpty()) {
            throw new IllegalArgumentException("moduleName is required");
        }
        return MODULE_TREE_PREFIX + moduleName;
    }

    public void saveMembershipImage(String moduleName, FloorMembershipImage image)
            throws BlockStoreException {
        if (image == null) {
            throw new IllegalArgumentException("image is required");
        }
        store.savePosState(SERVICE, membershipImageKey(moduleName), image.encode());
    }

    /** The stored membership image for {@code moduleName}, or {@code null}. */
    public FloorMembershipImage loadMembershipImage(String moduleName) throws BlockStoreException {
        String key = membershipImageKey(moduleName);
        byte[] raw = store.getPosState(SERVICE, key);
        if (raw == null) {
            return null;
        }
        try {
            return FloorMembershipImage.decode(raw);
        } catch (RuntimeException e) {
            throw corrupt(key, e);
        }
    }

    /** Every stored per-module membership image keyed by module name. */
    public Map<String, FloorMembershipImage> loadMembershipImages() throws BlockStoreException {
        Map<String, byte[]> raw = store.getPosStateByServicePrefix(SERVICE, MODULE_TREE_PREFIX);
        Map<String, FloorMembershipImage> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (Map.Entry<String, byte[]> e : raw.entrySet()) {
            String key = e.getKey();
            if (!key.startsWith(MODULE_TREE_PREFIX)) {
                continue;
            }
            String moduleName = key.substring(MODULE_TREE_PREFIX.length());
            try {
                out.put(moduleName, FloorMembershipImage.decode(e.getValue()));
            } catch (RuntimeException ex) {
                throw corrupt(key, ex);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // durable header-chain anchors
    // ------------------------------------------------------------------

    public void saveHeaderChainAnchor(HeaderChainAnchor anchor) throws BlockStoreException {
        if (anchor == null) {
            throw new IllegalArgumentException("anchor is required");
        }
        store.savePosState(SERVICE, HeaderChainAnchor.stateKey(anchor.anchorChainlength),
                anchor.encode());
    }

    /** The stored anchor for {@code anchorChainlength}, or {@code null}. */
    public HeaderChainAnchor loadHeaderChainAnchor(long anchorChainlength)
            throws BlockStoreException {
        String key = HeaderChainAnchor.stateKey(anchorChainlength);
        byte[] raw = store.getPosState(SERVICE, key);
        if (raw == null) {
            return null;
        }
        try {
            return HeaderChainAnchor.decode(raw, Long.toString(anchorChainlength));
        } catch (RuntimeException e) {
            throw corrupt(key, e);
        }
    }

    /** Every stored header-chain anchor keyed by its {@code anchorChainlength}. */
    public Map<Long, HeaderChainAnchor> loadHeaderChainAnchors() throws BlockStoreException {
        Map<String, byte[]> raw = store.getPosStateByServicePrefix(SERVICE, HEADER_CHAIN_PREFIX);
        Map<Long, HeaderChainAnchor> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (Map.Entry<String, byte[]> e : raw.entrySet()) {
            String key = e.getKey();
            if (!key.startsWith(HEADER_CHAIN_PREFIX)) {
                continue;
            }
            String suffix = key.substring(HEADER_CHAIN_PREFIX.length());
            try {
                long length = Long.parseLong(suffix);
                out.put(length, HeaderChainAnchor.decode(e.getValue(), suffix));
            } catch (RuntimeException ex) {
                throw corrupt(key, ex);
            }
        }
        return out;
    }

    private static BlockStoreException corrupt(String key, RuntimeException cause) {
        return new BlockStoreException("corrupt " + SERVICE + "/" + key + ": "
                + cause.getMessage(), cause);
    }
}
