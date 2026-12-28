package net.bigtai.store;

import java.util.Arrays;
import java.util.List;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.SnapshotRecords.StagedRow;

/**
 * Per-store capability seam for the R24/A.10 snapshot import staging protocol.
 *
 * <p>This is deliberately <em>not</em> on {@link BlockStoreInterface}: only a
 * store that physically owns the Node-local {@code snapshot_staging} and
 * {@code snapshot_apply_state} tables implements it. The coordinator drives
 * every store through this interface; the interface never touches the state
 * root or exports a module-specific method through the chain-agnostic seam.</p>
 *
 * <p>All stages are idempotent: {@link #stage(byte[], List)} upserts by
 * {@code (snapshot_id, store_name, domain, leaf_key)} and assigns a
 * deterministic {@code row_ordinal} within each domain sorted by
 * {@code leaf_key} unsigned; {@link #swapStaged(byte[], byte[], long)} replaces
 * the live domains named by the staged rows and writes the local applied
 * marker in a single transaction.</p>
 */
public interface SnapshotImportStore {

    /** Canonical name of the core store's journal/floor entries. */
    String CORE_STORE_NAME = "core";

    /** Stable store name used in the journal and staging rows (<= 64 bytes). */
    String storeName();

    /**
     * Durably writes the staging rows for {@code snapshotId} without touching
     * any live table. Idempotent by row identity; recomputes the deterministic
     * per-domain {@code row_ordinal}.
     */
    void stage(byte[] snapshotId, List<StagedRow> rows) throws BlockStoreException;

    /**
     * Applies the staged rows for {@code snapshotId} to the live store in one
     * transaction: deletes the live domains represented in staging, inserts
     * the staged rows, and writes the {@code snapshot_apply_state} marker
     * {@code (snapshotId, checkpointHash, checkpointChainlength)}. Idempotent
     * when rerun with the same snapshot.
     */
    void swapStaged(byte[] snapshotId, byte[] checkpointHash, long checkpointChainlength)
            throws BlockStoreException;

    /** Deletes every staging row for {@code snapshotId} owned by this store. */
    void discardStaging(byte[] snapshotId) throws BlockStoreException;

    /**
     * Deletes staging rows for every snapshot other than {@code snapshotId},
     * or every staging row in this store when {@code snapshotIdOrNull} is
     * {@code null} (the no-{@code PREPARED}/{@code COMMITTED}-journal
     * recovery rule).
     */
    void discardOrphanStaging(byte[] snapshotIdOrNull) throws BlockStoreException;

    /**
     * Distinct staged snapshot ids currently present in this store, ordered
     * by unsigned snapshot-id bytes.
     */
    List<byte[]> listStagedSnapshotIds() throws BlockStoreException;

    /**
     * All staged rows for {@code snapshotId} in deterministic
     * {@code (domain UTF-8, leaf_key unsigned)} order.
     */
    List<StagedRow> readStaged(byte[] snapshotId) throws BlockStoreException;

    /** The store-local applied marker, or {@code null} when absent. */
    AppliedMarker readAppliedMarker() throws BlockStoreException;

    /**
     * Upserts the store-local applied marker in its own transaction. The
     * marker equals the current floor identity ({@code snapshotId} is
     * {@code ZERO_HASH} for a local {@code floorSource=0} floor).
     */
    void writeAppliedMarker(byte[] snapshotId, byte[] checkpointHash,
            long checkpointChainlength) throws BlockStoreException;

    /** Deletes the store-local applied marker (used when no floor exists). */
    void clearAppliedMarker() throws BlockStoreException;

    /** One {@code snapshot_apply_state} row. */
    final class AppliedMarker {
        public final byte[] appliedSnapshotId;
        public final byte[] appliedCheckpointHash;
        public final long appliedCheckpointChainlength;

        public AppliedMarker(byte[] appliedSnapshotId, byte[] appliedCheckpointHash,
                long appliedCheckpointChainlength) {
            this.appliedSnapshotId = copy(appliedSnapshotId);
            this.appliedCheckpointHash = copy(appliedCheckpointHash);
            this.appliedCheckpointChainlength = appliedCheckpointChainlength;
        }

        public boolean matches(byte[] snapshotId, byte[] checkpointHash, long checkpointChainlength) {
            return appliedCheckpointChainlength == checkpointChainlength
                    && Arrays.equals(appliedSnapshotId, snapshotId)
                    && Arrays.equals(appliedCheckpointHash, checkpointHash);
        }

        private static byte[] copy(byte[] value) {
            return value == null ? null : value.clone();
        }
    }
}
