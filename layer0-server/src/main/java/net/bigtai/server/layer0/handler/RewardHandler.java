package net.bigtai.server.layer0.handler;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;

public class RewardHandler implements BlockTypeHandler {

	@Override
	public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseCheck base = (ServiceBaseCheck) ctx.base();
		// Pass the actual DAG parents. Passing null skipped the beacon height
		// rule (height must be max(parents, reward parent) + 1) on the L0
		// handler path while the in-class path enforced it.
		BlockWrap prev = ctx.block().getPrevBlockHash() == null ? null
				: base.getBlockWrap(ctx.block().getPrevBlockHash(), ctx.store());
		BlockWrap prevBranch = ctx.block().getPrevBranchBlockHash() == null ? null
				: base.getBlockWrap(ctx.block().getPrevBranchBlockHash(), ctx.store());
		return base.checkFullRewardSolidity(ctx.block(), prev, prevBranch, ctx.height(),
				ctx.throwExceptions(), ctx.store());
	}

	@Override
	public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseCheck base = (ServiceBaseCheck) ctx.base();
		return base.checkFormalRewardSolidity(ctx.block(), ctx.throwExceptions());
	}

	@Override
	public void confirm(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseConfirmation base = (ServiceBaseConfirmation) ctx.base();
		BlockWrap w = ctx.base().getBlockWrap(ctx.blockHash(), ctx.store());
		if (w != null) {
			base.confirmReward(w, ctx.confirmation(), ctx.store());
		}
		ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
				ctx.store());
	}
}
