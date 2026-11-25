package net.bigtai.l1.contract.handler;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.l1.contract.validation.ContractValidationSupport;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;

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
