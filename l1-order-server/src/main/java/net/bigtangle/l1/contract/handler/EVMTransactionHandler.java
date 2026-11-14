package net.bigtangle.l1.contract.handler;

import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.l1.contract.validation.ContractValidationSupport;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.server.service.base.handler.BlockTypeHandler;
import net.bigtangle.server.service.base.handler.SolidityContext;

/** Solidity/confirm wiring for EVM deploy and call blocks. */
public class EVMTransactionHandler implements BlockTypeHandler {

    @Override
    public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
        return ContractValidationSupport.checkFullEVMTransaction(ctx.block(), ctx.store(), ctx.throwExceptions());
    }

    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
                ctx.store());
    }

    @Override
    public void connect(SolidityContext ctx) {
        // EVM state is applied on beacon confirmation, not at connect time.
    }
}
