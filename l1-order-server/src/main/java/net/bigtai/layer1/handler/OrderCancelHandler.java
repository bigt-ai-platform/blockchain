package net.bigtai.layer1.handler;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.l1.order.order.OrderValidationSupport;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;

public class OrderCancelHandler implements BlockTypeHandler {

	@Override
	public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
		return new OrderValidationSupport(ctx.base().getNetworkParameters(), ctx.store())
				.checkFullOrderCancel(ctx.block(), ctx.chainlength(), ctx.throwExceptions());
	}

	@Override
	public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
		return new OrderValidationSupport(ctx.base().getNetworkParameters(), ctx.store())
				.checkFormalOrderCancel(ctx.block(), ctx.chainlength(), ctx.throwExceptions());
	}

	@Override
	public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
		if (ctx.store() == null || ctx.base() == null) {
			return true;
		}
		net.bigtai.params.NetworkParameters params = ctx.base().getNetworkParameters();
		boolean hardened = params != null && params.isHardeningActive(ctx.chainlength());
		if (hardened && ctx.block().getTransactions().size() != 1) {
			return false;
		}
		if (!new OrderValidationSupport(params, ctx.store()).checkOrderCancelAuthorized(ctx.block(), hardened)) {
			return false;
		}
		long limit = ctx.chainlength() - StablecoinPolicySupport.policyDelay();
		return StablecoinPolicySupport.orderCancelEligible(ctx.block(), params, ctx.store(), limit);
	}

	@Override
	public void confirm(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
				ctx.store());
	}

	@Override
	public void connect(SolidityContext ctx) throws BlockStoreException {
		new OrderValidationSupport(ctx.base().getNetworkParameters(), ctx.store()).connectCancelOrder(ctx.block());
	}
}
