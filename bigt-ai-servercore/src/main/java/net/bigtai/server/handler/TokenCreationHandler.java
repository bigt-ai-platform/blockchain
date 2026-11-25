package net.bigtai.server.handler;

import net.bigtai.core.BlockType;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;

/**
 * Layer 0 handler for {@link BlockType#BLOCKTYPE_TOKEN_CREATION} - token
 * issuance validation, confirmation and connection.
 *
 * <p>Registration example:
 * <pre>{@code
 * base.handlerRegistry().register(BlockType.BLOCKTYPE_TOKEN_CREATION, new TokenCreationHandler());
 * }</pre>
 */
public class TokenCreationHandler implements BlockTypeHandler {

	@Override
	public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseCheck base = (ServiceBaseCheck) ctx.base();
		return base.checkFullTokenSolidity(ctx.block(), ctx.height(), ctx.throwExceptions(), ctx.store());
	}

	@Override
	public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseCheck base = (ServiceBaseCheck) ctx.base();
		return base.checkFormalTokenSolidity(ctx.block(), ctx.throwExceptions());
	}

	@Override
	public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
		if (ctx.store() == null || ctx.base() == null) {
			return true;
		}
		long limit = ctx.chainlength()
				- net.bigtai.server.stablecoin.StablecoinPolicySupport.policyDelay();
		return net.bigtai.server.stablecoin.StablecoinTransferHandler.mintOutputsEligible(
				ctx.block(), ctx.store(), ctx.base().getNetworkParameters(), limit);
	}

	@Override
	public void confirm(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseConfirmation base = (ServiceBaseConfirmation) ctx.base();
		BlockWrap w = ctx.base().getBlockWrap(ctx.blockHash(), ctx.store());
		if (w != null) {
			base.confirmToken(w, ctx.confirmation(), ctx.store());
		}
		ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
				ctx.store());
	}

	@Override
	public void connect(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseConnect base = (ServiceBaseConnect) ctx.base();
		base.connectToken(ctx.block(), ctx.store());
	}
}
