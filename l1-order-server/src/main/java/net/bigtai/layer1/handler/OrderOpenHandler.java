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
		net.bigtai.params.NetworkParameters params = ctx.base().getNetworkParameters();
		boolean moneyFormat = params.isMoneyFormatActive(ctx.chainlength());
		net.bigtai.core.OrderOpenInfo info;
		try {
			Transaction tx = ctx.block().getTransactions().get(0);
			if (!"OrderOpen".equals(tx.getDataClassName()) || tx.getData() == null) {
				return false;
			}
			info = new net.bigtai.core.OrderOpenInfo().parseChecked(tx.getData());
		} catch (RuntimeException e) {
			return false;
		}
		// The fixed-width money format is a height-gated consensus rule: a v3
		// order confirmed before the agreed ORDER height is invalid.
		if (info.getVersion() >= 3 && !moneyFormat) {
			return false;
		}
		// A selected order may settle together with the unconfirmed block that
		// funds it. If that funding block was itself vetoed earlier in this
		// confirmation pass (solid < 0), the order's value does not exist on
		// the chain: reject the order instead of settling it unfunded.
		for (net.bigtai.core.Transaction tx : ctx.block().getTransactions()) {
			if (tx.isCoinBase()) {
				continue;
			}
			for (net.bigtai.core.TransactionInput input : tx.getInputs()) {
				if (input.getOutpoint() == null) {
					continue;
				}
				net.bigtai.core.BlockEvaluation funding = ctx.store()
						.getBlockEvaluationsByhashs(input.getOutpoint().getBlockHash());
				if (funding != null && funding.getSolid() < 0) {
					return false;
				}
			}
		}
		// The same decision the matcher makes: whole order-open transaction
		// (funding input owners + outputs) and the beneficiary.
		return StablecoinPolicySupport.orderOpenEligible(ctx.block(), info.getOfferTokenid(),
				info.getTargetTokenid(), info.getBeneficiaryPubKey(), params, ctx.store(), limit,
				params.isHardeningActive(ctx.chainlength()));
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
