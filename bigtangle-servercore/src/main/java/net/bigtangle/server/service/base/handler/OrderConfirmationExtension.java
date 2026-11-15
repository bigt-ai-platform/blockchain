package net.bigtangle.server.service.base.handler;

import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.core.ConflictCandidate;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.server.service.base.ServiceBaseOrder;
import net.bigtangle.store.BlockStoreInterface;

/** Chain-module hook for order-matching confirmation on a beacon block. */
public interface OrderConfirmationExtension {

    void confirmOrderMatching(ServiceBaseOrder base, BlockWrap block, boolean confirmation,
            BlockStoreInterface store) throws BlockStoreException;

    /**
     * Conflict dependency for an {@code ORDEREXECUTE} conflict point. The order
     * result rows live only in an order-capable store, so the core switch
     * delegates here.
     */
    default long conflictDependency(ServiceBaseConfirmation base, ConflictCandidate candidate,
            boolean checkChainlength, BlockStoreInterface store) throws BlockStoreException {
        return ServiceBaseConfirmation.NoConflict;
    }

    /** Confirmed-state check for an {@code ORDEREXECUTE} conflict point. */
    default boolean usedConfirmed(ConflictCandidate candidate, BlockStoreInterface store)
            throws BlockStoreException {
        return false;
    }

    /** Spending block for an {@code ORDEREXECUTE} conflict point, or null. */
    default BlockWrap spendingBlock(ServiceBaseConfirmation base, ConflictCandidate candidate,
            BlockStoreInterface store) throws BlockStoreException {
        return null;
    }
}
