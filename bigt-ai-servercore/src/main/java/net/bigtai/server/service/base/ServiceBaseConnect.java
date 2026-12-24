/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.server.service.base;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BlockEvaluationDisplay;
import net.bigtai.core.Coin;
import net.bigtai.core.ContractEventCancel;
import net.bigtai.core.ContractEventCancelInfo;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.ContractEventRecord;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.PQKey;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.OrderCancel;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderExecutionResult;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.OutputsMulti;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.GetBlockEvaluationsResponse;
import net.bigtai.script.Script;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;

public class ServiceBaseConnect extends ServiceBaseConfirmation
		implements net.bigtai.server.service.base.handler.ContractConnectSupport {

	private static final Logger logger = LoggerFactory.getLogger(ServiceBaseConnect.class);

	/**
	 * Fallback requirement when NO handler is registered at all: these protocol
	 * block types insert consensus-visible connect rows on every chain that
	 * accepts them. The authoritative declaration is
	 * {@link net.bigtai.server.service.base.handler.BlockTypeHandler#connectStateRequired()};
	 * this set only lets a missing registration fail closed instead of silently
	 * no-op connecting.
	 */
	private static final java.util.EnumSet<BlockType> DEFAULT_CONNECT_STATE_REQUIRED =
			java.util.EnumSet.of(BlockType.BLOCKTYPE_TOKEN_CREATION, BlockType.BLOCKTYPE_ORDER_OPEN,
					BlockType.BLOCKTYPE_ORDER_CANCEL, BlockType.BLOCKTYPE_CONTRACT_EVENT,
					BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL);

	public ServiceBaseConnect(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper);

	}

	public ServiceBaseConnect(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper,
			net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry sharedHandlerRegistry) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper, sharedHandlerRegistry);
	}

	/*
	 * failed blocks without conflict for retry
	 */
	public AbstractResponse findRetryBlocks(Map<String, Object> request, BlockStoreInterface store)
			throws BlockStoreException {
		@SuppressWarnings("unchecked")
		List<String> address = (List<String>) request.get("address");
		String lastestAmount = request.get("lastestAmount") == null ? "0" : request.get("lastestAmount").toString();
		long height = request.get("height") == null ? 0L : Long.parseLong(request.get("height").toString());
		List<BlockEvaluationDisplay> evaluations = store.getSearchBlockEvaluations(address, lastestAmount, height,
				serverConfiguration.getMaxsearchblocks());
		return GetBlockEvaluationsResponse.create(evaluations);
	}

	public static class RewardBuilderResult {
		Transaction tx;

		public RewardBuilderResult(Transaction tx) {
			this.tx = tx;
		}

		public Transaction getTx() {
			return tx;
		}
	}

	@Override
	public void connectUTXOs(Block block, BlockStoreInterface blockStore) throws BlockStoreException {
		List<Transaction> transactions = block.getTransactions();
		connectUTXOs(block, transactions, blockStore);
	}

	@Override
	protected void connectUTXOs(Block block, List<Transaction> transactions, BlockStoreInterface blockStore)
			throws BlockStoreException {
		List<UTXO> allUtxos = new ArrayList<>();
		for (final Transaction tx : transactions) {
			boolean isCoinBase = tx.isCoinBase();
			for (TransactionOutput out : tx.getOutputs()) {
				Script script = getScript(out.getScriptBytes());
				String fromAddress = fromAddress(tx, isCoinBase);
				int minsignnumber = 1;
				if (script.isSentToMultiSig()) {
					minsignnumber = script.getNumberOfSignaturesRequiredToSpend();
				}
				UTXO newOut = new UTXO(tx.getHash(), out.getIndex(), out.getValue(), isCoinBase, script,
						getScriptAddress(script), block.getHash(), fromAddress, tx.getMemo(),
						Utils.HEX.encode(out.getValue().getTokenid()), false, false, false, minsignnumber, 0,
						block.getTimeSeconds(), null);

				if (!newOut.isZero()) {
					allUtxos.add(newOut);
					if (script.isSentToMultiSig()) {
						for (PQKey ecKey : script.getPubKeys()) {
							String toaddress = ecKey.toAddress(networkParameters).toBase58();
							OutputsMulti outputsMulti = new OutputsMulti(newOut.getTxHash(), toaddress,
									newOut.getIndex());
							blockStore.insertOutputsMulti(outputsMulti);
						}
					}
				}
			}
		}
		if (!allUtxos.isEmpty()) {
			blockStore.addUnspentTransactionOutput(allUtxos);
			if (cacheBlockService != null && !net.bigtai.store.DatabaseFullBlockStoreBase.isCacheSkipped()) {
				// Large batches: one bulk cache clear instead of thousands of
				// individual evictions (per-UTXO eviction dominated beacon
				// connect for 2k-tx batch blocks).
				if (allUtxos.size() > 64) {
					cacheBlockService.evictAllTransactionOutputs();
				} else {
					for (UTXO u : allUtxos)
						cacheBlockService.evictTransactionOutput(u, blockStore);
				}
			}
		}
	}

	public void connectTypeSpecificUTXOs(Block block, BlockStoreInterface blockStore) throws BlockStoreException {
		connectTypeSpecificUTXOs(block, blockStore, null);
	}

	/**
	 * True when {@code type} is declared stateful by its registered handler (or,
	 * when no handler is registered, by the protocol-level fallback set).
	 */
	public static boolean connectStateRequiredFor(net.bigtai.server.service.base.handler.BlockTypeHandler handler,
			BlockType type) {
		if (handler != null) {
			return handler.connectStateRequired();
		}
		return type != null && DEFAULT_CONNECT_STATE_REQUIRED.contains(type);
	}

	@Override
	protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface blockStore,
			net.bigtai.core.Sha256Hash branchAnchor) throws BlockStoreException {
		if (block == null) {
			return;
		}
		// Layer strategy: delegate to a registered handler if present.
		java.util.Optional<net.bigtai.server.service.base.handler.BlockTypeHandler> handler =
				handlerFor(block.getBlockType());
		if (handler.isPresent()) {
			net.bigtai.server.service.base.handler.BlockTypeHandler h = handler.get();
			if (h.connectStateRequired() && !implementsConnect(h)) {
				ConnectConfigurationException error = new ConnectConfigurationException(
						"handler " + h.getClass().getName() + " for " + block.getBlockType()
								+ " requires connect state but does not implement connect (block "
								+ block.getHash() + ")");
				ConnectConfigurationHealth.report(block.getBlockType(), error.getMessage());
				logger.error(error.getMessage());
				throw error;
			}
			net.bigtai.core.Sha256Hash effectiveAnchor = branchAnchor;
			if (effectiveAnchor == null) {
				effectiveAnchor = ReferenceVerdicts.branchAnchorOf(blockStore);
			}
			if (effectiveAnchor == null && h.connectUsesBranchAnchor()) {
				effectiveAnchor = net.bigtai.server.stablecoin.StablecoinPolicySupport
						.branchAnchorForBlock(block, blockStore);
			}
			if (effectiveAnchor == null && h.connectUsesBranchAnchor()) {
				// Branch-anchored connect must never derive from node-local token
				// rows: defer until the block's branch ancestry is available.
				throw new net.bigtai.exception.VerificationException.MissingDependencyException(
						"connect branch anchor is unavailable for " + block.getBlockType() + " block "
								+ block.getHash());
			}
			SolidityContext ctx = SolidityContext.connectContext(block, blockStore, this,
					effectiveAnchor);
			h.connect(ctx);
			ConnectConfigurationHealth.clear(block.getBlockType());
			return;
		}
		// fallback when no handler registered
		switch (block.getBlockType()) {

		case BLOCKTYPE_TOKEN_CREATION:
			connectToken(block, blockStore);
			ConnectConfigurationHealth.clear(block.getBlockType());
			break;

		default:
			if (DEFAULT_CONNECT_STATE_REQUIRED.contains(block.getBlockType())) {
				ConnectConfigurationException error = new ConnectConfigurationException(
						"no type-specific connect handler registered for " + block.getBlockType()
								+ " block " + block.getHash());
				ConnectConfigurationHealth.report(block.getBlockType(), error.getMessage());
				logger.error(error.getMessage());
				throw error;
			}
			break;

		}
	}

	/**
	 * True when the handler class actually overrides the default no-op
	 * {@code connect}. A validation-only handler that inherits the interface
	 * default would otherwise silently skip consensus-visible state.
	 */
	private static boolean implementsConnect(net.bigtai.server.service.base.handler.BlockTypeHandler handler) {
		try {
			java.lang.reflect.Method connect = handler.getClass()
					.getMethod("connect", SolidityContext.class);
			return connect.getDeclaringClass() != net.bigtai.server.service.base.handler.BlockTypeHandler.class;
		} catch (NoSuchMethodException e) {
			return false;
		}
	}

	public void connectToken(Block block, BlockStoreInterface blockStore) throws BlockStoreException {
		if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
			throw new BlockInvalidException("TOKEN_CREATION block has no transactions");
		}
		Transaction tx = block.getTransactions().get(0);
		byte[] data = tx.getData();
		if (data == null) {
			throw new BlockInvalidException("TOKEN_CREATION block has no payload");
		}
		TokenInfo tokenInfo;
		try {
			tokenInfo = new TokenInfo().parseChecked(data);
		} catch (RuntimeException e) {
			throw new BlockInvalidException("malformed token-creation payload", e);
		}
		if (tokenInfo.getToken() == null) {
			throw new BlockInvalidException("token-creation payload has no token");
		}
		// Correctly insert tokens
		tokenInfo.getToken().setConfirmed(false);
		tokenInfo.getToken().setBlockHash(block.getHash());

		blockStore.insertToken(block.getHash(), tokenInfo.getToken());

		// Correctly insert additional data
		for (MultiSignAddress permissionedAddress : tokenInfo.getMultiSignAddresses()) {
			if (permissionedAddress == null)
				continue;
			// The primary key must be the correct block
			permissionedAddress.setBlockhash(block.getHash());
			permissionedAddress.setTokenid(tokenInfo.getToken().getTokenid());
			if (permissionedAddress.getAddress() != null)
				blockStore.insertMultiSignAddress(permissionedAddress);
		}
	}

  
 

}
