package net.bigtangle.l1.prediction.handler;

import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.server.service.base.ServiceBaseCheck;
import net.bigtangle.server.service.base.ServiceBaseConnect;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.server.service.base.handler.BlockTypeHandler;
import net.bigtangle.server.service.base.handler.SolidityContext;

/**
 * Solidity/connect/confirm wiring for {@code BLOCKTYPE_CONTRACT_EVENT} on the
 * L1-order chain (copy of the contract-chain handler, kept local so the
 * order/prediction node does not depend on l1-contract-server).
 */
public class PredictionContractEventHandler implements BlockTypeHandler {

    @Override
    public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseCheck base = (ServiceBaseCheck) ctx.base();
        return base.checkFormalContractEventSolidity(ctx.block(), ctx.throwExceptions(), ctx.store());
    }

    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
                ctx.store());
    }

    @Override
    public void connect(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseConnect base = (ServiceBaseConnect) ctx.base();
        base.connectContractEvent(ctx.block(), ctx.store());
    }
}
