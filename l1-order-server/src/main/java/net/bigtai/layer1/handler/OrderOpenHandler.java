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
				.checkFullOrderOpen(ctx.block(), ctx.chainlength(), ctx.throwExceptions());
	}

	@Override
	public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
		return new OrderValidationSupport(ctx.base().getNetworkParameters(), ctx.store())
				.checkFormalOrderOpen(ctx.block(), ctx.chainlength(), ctx.throwExceptions());
	}

	@Override
	public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
		if (ctx.store() == null || ctx.base() == null) {
			return true;
		}
		net.bigtai.params.NetworkParameters params = ctx.base().getNetworkParameters();
		long limit = ctx.chainlength() - StablecoinPolicySupport.policyDelay(params);
		boolean moneyFormat = params.isMoneyFormatActive(ctx.chainlength());
		// D3/F7: ORDER hardening binds from block 0 (enforced at startup), so
		// this is the unconditional rule; the height test only preserves the
		// defensive "unknown chainlength" deferral.
		boolean hardened = ctx.chainlength() >= 0;
		if (hardened && ctx.block().getTransactions().size() != 1) {
			return false;
		}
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
		net.bigtai.core.Sha256Hash branchAnchor = StablecoinPolicySupport.branchAnchorFor(ctx, ctx.store());
		java.util.Set<net.bigtai.core.Sha256Hash> rejected = ctx.rejectedReferences();
		if (rejected == null && ctx.referenceVerdict() != null) {
			rejected = new java.util.HashSet<>(ctx.referenceVerdict().vetoed());
			rejected.addAll(ctx.referenceVerdict().branchVetoed());
		}
		if (rejected == null && branchAnchor != null) {
			try {
				rejected = net.bigtai.server.service.base.ReferenceVerdicts
						.recordedOnBranch(ctx.store(), branchAnchor).vetoed();
			} catch (net.bigtai.exception.VerificationException.MissingDependencyException e) {
				throw new net.bigtai.server.data.TransientCheckException(
						"order funding branch veto is not derivable", e);
			}
		}
		// A selected order may settle together with the unconfirmed block that
		// funds it. If that funding block was itself vetoed earlier in this
		// confirmation pass (solid < 0), the order's value does not exist on
		// the chain: reject the order instead of settling it unfunded. The
		// matcher applies the same predicate before admitting the order.
		if (net.bigtai.server.service.base.OrderFundingSupport.spendsVetoedFunding(ctx.block(),
				ctx.store(), rejected)) {
			return false;
		}
		// The same decision the matcher makes: whole order-open transaction
		// (funding input owners + outputs) and the beneficiary.
		return StablecoinPolicySupport.orderOpenEligible(ctx.block(), info.getOfferTokenid(),
				info.getTargetTokenid(), info.getBeneficiaryPubKey(), params, ctx.store(), limit, hardened,
				branchAnchor);
	}

	@Override
	public void confirm(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
				ctx.store());
		OrderBlockStore.of(ctx.store()).updateOrderConfirmedOnly(ctx.blockHash(), ctx.confirmation());
	}

	@Override
	public void connect(SolidityContext ctx) throws BlockStoreException {
		net.bigtai.core.Sha256Hash branchAnchor = ctx.isConnectContext()
				? ctx.connectBranchAnchor() : ctx.branchAnchor();
		new OrderValidationSupport(ctx.base().getNetworkParameters(), ctx.store())
				.connectOrder(ctx.block(), branchAnchor);
	}

	@Override
	public boolean connectStateRequired() {
		return true;
	}

	@Override
	public boolean repairConnectOnReconnect() {
		// Order rows carry deterministic derived fields (decimals, offer value,
		// v1 price) that a re-delivered solid block must repair.
		return true;
	}

	@Override
	public boolean connectUsesBranchAnchor() {
		return true;
	}
}
