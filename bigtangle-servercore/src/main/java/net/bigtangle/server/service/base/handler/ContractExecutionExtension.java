package net.bigtangle.server.service.base.handler;

import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.store.BlockStoreInterface;

/** Chain-module hook for contract/EVM/prediction confirmation on a beacon. */
public interface ContractExecutionExtension {

    void confirmContractExecution(ServiceBaseConfirmation base, BlockWrap block, boolean confirmation,
            BlockStoreInterface store) throws BlockStoreException;
}
