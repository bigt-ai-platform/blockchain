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

	public ServiceBaseConnect(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper);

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
			if (!net.bigtai.store.DatabaseFullBlockStoreBase.isCacheSkipped()) {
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
		// Layer strategy: delegate to a registered handler if present.
		if (handlerFor(block.getBlockType()).isPresent()) {
			SolidityContext ctx = SolidityContext.builder().block(block).store(blockStore).base(this).build();
			handlerFor(block.getBlockType()).get().connect(ctx);
			return;
		}
		// fallback when no handler registered
		switch (block.getBlockType()) {

		case BLOCKTYPE_TOKEN_CREATION:
			connectToken(block, blockStore);
			break;

		default:
			break;

		}
	}

	public void connectToken(Block block, BlockStoreInterface blockStore) throws BlockStoreException {
		Transaction tx = block.getTransactions().get(0);
		if (tx.getData() != null) {
			try {
				byte[] buf = tx.getData();
				TokenInfo tokenInfo = new TokenInfo().parse(buf);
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
			} catch (IOException e) {

				throw new RuntimeException(e);
			}

		}
	}

  
 

}
