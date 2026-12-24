package net.bigtai.layer1.handler;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.data.SolidityState;
import net.bigtai.l1.contract.validation.ContractValidationSupport;
import net.bigtai.l1.contract.handler.ContractConnectHelper;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.service.base.ServiceBaseConfirmation;

public class ContractEventHandler implements BlockTypeHandler {

	@Override
	public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
		return ContractValidationSupport.checkFormalContractEvent(ctx.block(), ctx.store(), ctx.throwExceptions());
	}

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
		ContractConnectHelper.connectContractEvent(ctx.block(), ctx.store());
	}
}
