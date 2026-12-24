package net.bigtai.server.handler;

import java.util.ArrayList;
import java.util.List;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.Transaction;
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
	public String referenceConflictKey(Block block) {
		List<String> keys = referenceConflictKeys(block);
		return keys.isEmpty() ? null : keys.get(0);
	}

	@Override
	public List<String> referenceConflictKeys(Block block) {
		if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_TOKEN_CREATION
				|| block.getTransactions() == null || block.getTransactions().isEmpty()) {
			return List.of();
		}
		Transaction tx = block.getTransactions().get(0);
		if (tx == null || tx.getData() == null) {
			return List.of();
		}
		try {
			TokenInfo info = new TokenInfo().parse(tx.getData());
			Token token = info == null ? null : info.getToken();
			if (token == null) {
				return List.of();
			}
			List<String> keys = new ArrayList<>(2);
			long index = token.getTokenindex();
			String tokenid = token.getTokenid();
			if (tokenid != null && !tokenid.isEmpty() && index >= 0) {
				keys.add("token:" + tokenid + ":" + index);
			}
			if (Boolean.TRUE.equals(token.isTokenDomainname())) {
				String name = token.getTokenname();
				String domainPred = token.getDomainNameBlockHash();
				if (name != null && !name.isEmpty() && domainPred != null
						&& !domainPred.isEmpty() && index >= 0) {
					keys.add("domain:" + name.length() + ":" + name + ":"
							+ domainPred.length() + ":" + domainPred + ":" + index);
				}
			}
			return keys;
		} catch (Exception e) {
			return List.of();
		}
	}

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
				- net.bigtai.server.stablecoin.StablecoinPolicySupport.policyDelay(
						ctx.base().getNetworkParameters());
		net.bigtai.core.Sha256Hash branchAnchor =
				net.bigtai.server.stablecoin.StablecoinPolicySupport.branchAnchorFor(ctx, ctx.store());
		return net.bigtai.server.stablecoin.StablecoinTransferHandler.mintOutputsEligible(
				ctx.block(), ctx.store(), ctx.base().getNetworkParameters(), limit, branchAnchor);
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
	public boolean connectStateRequired() {
		return true;
	}

	@Override
	public void connect(SolidityContext ctx) throws BlockStoreException {
		ServiceBaseConnect base = (ServiceBaseConnect) ctx.base();
		base.connectToken(ctx.block(), ctx.store());
	}
}
