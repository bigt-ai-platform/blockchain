package net.bigtai.layer1.handler;

import net.bigtai.l1.order.store.OrderBlockStore;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.l1.order.order.OrderValidationSupport;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.server.stablecoin.StablecoinTransferHandler;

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
		boolean moneyFormat = ctx.base().getNetworkParameters().isMoneyFormatActive(ctx.chainlength());
		for (Transaction tx : ctx.block().getTransactions()) {
			if (!StablecoinTransferHandler.isTransactionEligibleAt(tx, ctx.store(),
					ctx.base().getNetworkParameters(), limit)) {
				return false;
			}
			// The fixed-width money format is a height-gated consensus rule: a
			// v3 order confirmed before the agreed ORDER height is invalid.
			if ("OrderOpen".equals(tx.getDataClassName()) && tx.getData() != null) {
				try {
					net.bigtai.core.OrderOpenInfo info = new net.bigtai.core.OrderOpenInfo()
							.parseChecked(tx.getData());
					if (info.getVersion() >= 3 && !moneyFormat) {
						return false;
					}
				} catch (RuntimeException e) {
					return false;
				}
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
