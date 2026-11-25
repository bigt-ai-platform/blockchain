package net.bigtai.server.layer1.handler;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;

public class UserDataHandler implements BlockTypeHandler {

	@Override
	public void confirm(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseConfirmation base = (ServiceBaseConfirmation) ctx.base();
		BlockWrap w = ctx.base().getBlockWrap(ctx.blockHash(), ctx.store());
		if (w != null) {
			base.confirmVOSOrUserData(w, ctx.confirmation(), ctx.store());
		}
		ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
				ctx.store());
	}
}
