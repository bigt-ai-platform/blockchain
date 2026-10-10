package net.bigtangle.l1.prediction.handler;

import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.server.service.base.ServiceBaseConnect;
import net.bigtangle.server.service.base.handler.BlockTypeHandler;
import net.bigtangle.server.service.base.handler.SolidityContext;

/**
 * Solidity/connect/confirm wiring for {@code BLOCKTYPE_CONTRACTEVENT_CANCEL}
 * on the prediction chain (voids a pending event before it is collected).
 */
public class PredictionContractEventCancelHandler implements BlockTypeHandler {

    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
                ctx.store());
    }

    @Override
    public void connect(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseConnect base = (ServiceBaseConnect) ctx.base();
        base.connectContractEventCancel(ctx.block(), ctx.store());
    }
}
