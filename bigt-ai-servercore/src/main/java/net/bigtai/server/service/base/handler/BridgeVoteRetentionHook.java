package net.bigtai.server.service.base.handler;

import net.bigtai.store.BlockStoreInterface;

/**
 * Seam called before persisted attestations are pruned. The bridge module
 * captures link certificates first and can retain votes whose link could not
 * yet be captured (F3a), returning the slot floor below which pruning is safe.
 */
public interface BridgeVoteRetentionHook {

    /**
     * Returns the slot at/after which attestations must be retained, or
     * {@link Long#MAX_VALUE} when the default prune floor is safe. A returned
     * value below {@code defaultPruneBeforeSlot} raises the floor (retains
     * more); it can never prune more than the default.
     */
    long retainFromSlot(BlockStoreInterface store, long currentSlot,
            long defaultPruneBeforeSlot) throws Exception;
}
