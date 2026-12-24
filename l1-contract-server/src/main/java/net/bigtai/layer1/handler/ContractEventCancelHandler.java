package net.bigtai.layer1.handler;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.l1.contract.handler.ContractConnectHelper;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.service.base.ServiceBaseConfirmation;

public class ContractEventCancelHandler implements BlockTypeHandler {

	@Override
	public void confirm(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
				ctx.store());
	}

	@Override
	public boolean connectStateRequired() {
		return true;
	}

	@Override
	public void connect(SolidityContext ctx) throws BlockStoreException {
		ContractConnectHelper.connectContractEventCancel(ctx.block(), ctx.store());
	}
}
