package net.bigtangle.layer1.handler;

import net.bigtangle.l1.order.store.OrderBlockStore;
import net.bigtangle.core.Transaction;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.l1.order.order.OrderValidationSupport;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.server.service.base.handler.BlockTypeHandler;
import net.bigtangle.server.service.base.handler.SolidityContext;
import net.bigtangle.server.stablecoin.StablecoinPolicySupport;
import net.bigtangle.server.stablecoin.StablecoinTransferHandler;

public class OrderOpenHandler implements BlockTypeHandler {

	@Override
	public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
		return new OrderValidationSupport(ctx.base().getNetworkParameters(), ctx.store())
				.checkFullOrderOpen(ctx.block(), ctx.height(), ctx.throwExceptions());
	}

	@Override
	public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
		return new OrderValidationSupport(ctx.base().getNetworkParameters(), ctx.store())
				.checkFormalOrderOpen(ctx.block(), ctx.throwExceptions());
	}

	@Override
	public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
		if (ctx.store() == null || ctx.base() == null) {
			return true;
		}
		long limit = ctx.chainlength() - StablecoinPolicySupport.policyDelay();
		for (Transaction tx : ctx.block().getTransactions()) {
			if (!StablecoinTransferHandler.isTransactionEligibleAt(tx, ctx.store(),
					ctx.base().getNetworkParameters(), limit)) {
				return false;
			}
		}
		return true;
	}

	@Override
	public void confirm(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
				ctx.store());
		OrderBlockStore.of(ctx.store()).updateOrderConfirmedOnly(ctx.blockHash(), ctx.confirmation());
	}

	@Override
	public void connect(SolidityContext ctx) throws BlockStoreException {
		new OrderValidationSupport(ctx.base().getNetworkParameters(), ctx.store()).connectOrder(ctx.block());
	}
}
