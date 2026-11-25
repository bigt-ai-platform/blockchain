package net.bigtai.l1.prediction.handler;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.l1.contract.handler.ContractConnectHelper;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;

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
        ContractConnectHelper.connectContractEventCancel(ctx.block(), ctx.store());
    }
}
