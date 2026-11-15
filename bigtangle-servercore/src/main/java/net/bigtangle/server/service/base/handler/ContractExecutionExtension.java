package net.bigtangle.server.service.base.handler;

import java.util.List;

import net.bigtangle.core.ContractEventRecord;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.core.ConflictCandidate;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.store.BlockStoreInterface;

/** Chain-module hook for contract/EVM/prediction confirmation on a beacon. */
public interface ContractExecutionExtension {

    void confirmContractExecution(ServiceBaseConfirmation base, BlockWrap block, boolean confirmation,
            BlockStoreInterface store) throws BlockStoreException;

    /**
     * Conflict dependency for a {@code CONTRACTEXECUTE} conflict point. The
     * contract result rows live only in a contract-capable store, so the core
     * switch delegates here instead of knowing the contract schema.
     */
    default long conflictDependency(ServiceBaseConfirmation base, ConflictCandidate candidate,
            boolean checkChainlength, BlockStoreInterface store) throws BlockStoreException {
        return ServiceBaseConfirmation.NoConflict;
    }

    /** Confirmed-state check for a {@code CONTRACTEXECUTE} conflict point. */
    default boolean usedConfirmed(ConflictCandidate candidate, BlockStoreInterface store)
            throws BlockStoreException {
        return false;
    }

    /** Spending block for a {@code CONTRACTEXECUTE} conflict point, or null. */
    default BlockWrap spendingBlock(ServiceBaseConfirmation base, ConflictCandidate candidate,
            BlockStoreInterface store) throws BlockStoreException {
        return null;
    }

    /** Open contract events used by the debug token-sum audit. */
    default List<ContractEventRecord> openContractEvents(String tokenid, BlockStoreInterface store)
            throws BlockStoreException {
        return List.of();
    }
}
