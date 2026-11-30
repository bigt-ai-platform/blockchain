/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtai.server.config.ScheduleConfiguration;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluationDisplay;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.core.MemoInfo;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.MultiSignBy;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.InsufficientMoneyException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.GetBlockEvaluationsResponse;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.server.data.BatchBlock;
import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;
import net.bigtai.wallet.FreeStandingTransactionOutput;
import net.bigtai.wallet.Wallet;

public class DirectExchangeTest extends AbstractIntegrationTest {

	private static final Logger log = LoggerFactory.getLogger(DirectExchangeTest.class);

	@Autowired
	private ScheduleConfiguration scheduleConfiguration;

	@Test
	public void testBatchBlock() throws Exception {
		// Ensure tips queue is populated
		try {
			mcmcService.calcNewBlockPrototype(store);
		} catch (Exception e) {
			// If update fails, continue anyway
		}

		Block block = fetchTipSkeleton();
		store.insertBatchBlock(block);

		List<BatchBlock> batchBlocks = store.getBatchBlockList();
		assertTrue(batchBlocks.size() == 1);

		BatchBlock batchBlock = batchBlocks.get(0);

		// String hex1 = Utils.HEX.encode(block.bitcoinSerialize());
		// String hex2 = Utils.HEX.encode(batchBlock.getBlock());
		// assertEquals(hex1, hex2);

		assertArrayEquals(block.bitcoinSerialize(), batchBlock.getBlock());

		store.deleteBatchBlock(batchBlock.getHash());
		batchBlocks = store.getBatchBlockList();
		assertTrue(batchBlocks.size() == 0);
	}

	@Test
	public void testTransactionResolveSubtangleID() throws Exception {
		Transaction transaction = new Transaction(this.networkParameters);

		byte[] subtangleID = new byte[32];
		new Random().nextBytes(subtangleID);

		transaction.setToAddressInSubtangle(subtangleID);

		// Ensure tips queue is populated
		try {
			mcmcService.calcNewBlockPrototype(store);
		} catch (Exception e) {
			// If update fails, continue anyway
		}

		Block block = fetchTipSkeleton();
		block.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
		block.addTransaction(transaction);
		block.addTransaction(wallet.feeTransaction(null));
		// M8: /batchBlock feeds exactly one consumer. This test drains the
		// in-memory mempool (drainMempoolAndCreateBlock), so select the micro
		// batcher for the wire post only; the L0 test context ships with both
		// consumers off, which would queue a row instead.
		boolean microBatchActive = scheduleConfiguration.isMicroBatch_active();
		scheduleConfiguration.setMicroBatch_active(true);
		try {
			OkHttp3Util.post(contextRoot + ReqCmd.batchBlock.name(), block.bitcoinSerialize());
		} finally {
			scheduleConfiguration.setMicroBatch_active(microBatchActive);
		}

		Block predecessor2 = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		Block savedBlock = drainMempoolAndCreateBlock(predecessor2, predecessor2);

		HashMap<String, Object> requestParam = new HashMap<String, Object>();
		requestParam.put("hashHex", Utils.HEX.encode(savedBlock.getHash().getBytes()));
		byte[] data = OkHttp3Util.postAndGetBlock(contextRoot + ReqCmd.getBlockByHash.name(),
				Json.jsonmapper().writeValueAsString(requestParam));
		block = networkParameters.getDefaultSerializer().makeBlock(data);

		Transaction transaction2 = block.getTransactions().get(0);
		assertNotNull(subtangleID);
		assertTrue(Arrays.equals(subtangleID, transaction.getToAddressInSubtangle()));
		assertTrue(Arrays.equals(subtangleID, transaction2.getToAddressInSubtangle()));
	}

	public void createTokenSubtangle() throws Exception {
		PQKey ecKey = PQKey.createNew();
		TokenInfo tokenInfo = new TokenInfo();

		Token tokens = Token.buildSubtangleTokenInfo(false, null, Utils.HEX.encode(ecKey.getPubKey()), "subtangle", "", "");
		tokenInfo.setToken(tokens);

		tokenInfo.getMultiSignAddresses().add(new MultiSignAddress(tokens.getTokenid(), "", ecKey.getPublicKeyAsHex()));

		Coin basecoin = Coin.valueOf(0L, ecKey.getPubKey());

		// Ensure tips queue is populated
		try {
			mcmcService.calcNewBlockPrototype(store);
		} catch (Exception e) {
			// If update fails, continue anyway
		}

		HashMap<String, String> requestParam = new HashMap<String, String>();
		Block block = fetchTipSkeleton();
		block.setBlockType(BlockType.BLOCKTYPE_TOKEN_CREATION);
		block.addCoinbaseTransaction(ecKey.getPubKey(), basecoin, tokenInfo, new MemoInfo("coinbase"));

		Transaction transaction = block.getTransactions().get(0);

		Sha256Hash sighash = transaction.getHash();
		SignatureBundle party1Signature = ecKey.sign(sighash);
		byte[] buf1 = party1Signature.serialize();

		List<MultiSignBy> multiSignBies = new ArrayList<MultiSignBy>();
		MultiSignBy multiSignBy0 = new MultiSignBy();
		multiSignBy0.setTokenid(Utils.HEX.encode(ecKey.getPubKey()));
		multiSignBy0.setTokenindex(0);
		multiSignBy0.setAddress(ecKey.toAddress(networkParameters).toHex());
		multiSignBy0.setPublickey(Utils.HEX.encode(ecKey.getPubKey()));
		multiSignBy0.setSignature(Utils.HEX.encode(buf1));
		multiSignBies.add(multiSignBy0);
		MultiSignByRequest multiSignByRequest = MultiSignByRequest.create(multiSignBies);
		transaction.setDataSignature(Json.jsonmapper().writeValueAsBytes(multiSignByRequest));

		// save block
		block = adjustSolve(block);
		OkHttp3Util.post(contextRoot + ReqCmd.signToken.name(), block.bitcoinSerialize());
	}

	@Test
	public void testGiveMoney() throws Exception {

		// Ensure tips queue is populated before wallet operations
		try {
			mcmcService.calcNewBlockPrototype(store);
		} catch (Exception e) {
			// If update fails, continue anyway
		}

		PQKey genesiskey = PQKey.createNew();
		List<UTXO> balance1 = getBalance(false, genesiskey);
		log.info("balance1 : " + balance1);
		// two utxo to spent
		List<PQKey> outKeys = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			outKeys.add(PQKey.createNew());
		}
		List<FreeStandingTransactionOutput> coinList = wallet.calculateAllSpendCandidates(null, false);
		List<FreeStandingTransactionOutput> bigUtxos = new ArrayList<>();
		for (FreeStandingTransactionOutput co : coinList) {
			if (java.util.Arrays.equals(NetworkParameters.BIGT_AI_TOKENID, co.getUTXO().getTokenidBuf())) {
				bigUtxos.add(co);
			}
		}
		Coin total = Coin.valueOf(0, NetworkParameters.BIGT_AI_TOKENID);
		Coin totalSend = Coin.valueOf(0, NetworkParameters.BIGT_AI_TOKENID);
		Transaction tx = new Transaction(networkParameters);
		for (int i = 0; i < 3; i++) {
			tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, Coin.COIN, outKeys.get(i)));
			totalSend = totalSend.add(Coin.COIN);
		}
		Coin sendWithFee = totalSend.add(Coin.FEE_DEFAULT);
		for (FreeStandingTransactionOutput co : bigUtxos) {
			tx.addInput(co.getUTXO().getBlockHash(), co);
			total = total.add(co.getValue());
			if (total.getValue().compareTo(sendWithFee.getValue()) >= 0) {
				Coin change = total.subtract(sendWithFee);
				if (!change.isNegative() && !change.isZero()) {
					PQKey changeKey = wallet.walletKeys(null).get(0);
					tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, change, changeKey));
				}
				break;
			}
		}
		if (total.getValue().compareTo(totalSend.getValue()) < 0) {
			throw new InsufficientMoneyException(totalSend + " outputs size= " + bigUtxos.size());
		}
		wallet.signTransaction(tx, null);
		wallet.submitTransaction(tx);
		Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		Block payblock = drainMempoolAndCreateBlock(predecessor, predecessor);
		makeRewardBlock(payblock);

		List<UTXO> balance = getBalance(false, genesiskey);
		log.info("balance : " + balance);
		for (UTXO utxo : balance) {

			assertTrue(utxo.getValue().getValue()
					.equals(NetworkParameters.BigtaiCoinTotal
							.subtract(Coin.COIN.getValue().multiply(BigInteger.valueOf(3)))
							.subtract(Coin.FEE_DEFAULT.getValue())));

		}
	}

	@Test
	public void testRatingRead() throws Exception {

		// Ensure tips queue is populated before wallet operations
		try {
			mcmcService.calcNewBlockPrototype(store);
		} catch (Exception e) {
			// If update fails, continue anyway
		}

		PQKey genesiskey = PQKey.createNew();
		List<UTXO> balance1 = getBalance(false, genesiskey);
		log.info("balance1 : " + balance1);
		// two utxo to spent
		List<PQKey> outKeys = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			outKeys.add(PQKey.createNew());
		}
		List<FreeStandingTransactionOutput> coinList = wallet.calculateAllSpendCandidates(null, false);
		List<FreeStandingTransactionOutput> bigUtxos = new ArrayList<>();
		for (FreeStandingTransactionOutput co : coinList) {
			if (java.util.Arrays.equals(NetworkParameters.BIGT_AI_TOKENID, co.getUTXO().getTokenidBuf())) {
				bigUtxos.add(co);
			}
		}
		Coin total = Coin.valueOf(0, NetworkParameters.BIGT_AI_TOKENID);
		Coin totalSend = Coin.valueOf(0, NetworkParameters.BIGT_AI_TOKENID);
		Transaction tx = new Transaction(networkParameters);
		for (int i = 0; i < 3; i++) {
			tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, Coin.COIN, outKeys.get(i)));
			totalSend = totalSend.add(Coin.COIN);
		}
		Coin sendWithFee = totalSend.add(Coin.FEE_DEFAULT);
		for (FreeStandingTransactionOutput co : bigUtxos) {
			tx.addInput(co.getUTXO().getBlockHash(), co);
			total = total.add(co.getValue());
			if (total.getValue().compareTo(sendWithFee.getValue()) >= 0) {
				Coin change = total.subtract(sendWithFee);
				if (!change.isNegative() && !change.isZero()) {
					PQKey changeKey = wallet.walletKeys(null).get(0);
					tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, change, changeKey));
				}
				break;
			}
		}
		if (total.getValue().compareTo(totalSend.getValue()) < 0) {
			throw new InsufficientMoneyException(totalSend + " outputs size= " + bigUtxos.size());
		}
		wallet.signTransaction(tx, null);
		wallet.submitTransaction(tx);
		Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		Block b = drainMempoolAndCreateBlock(predecessor, predecessor);
		makeRewardBlock(b);

		Map<String, Object> requestParam = new HashMap<String, Object>();

		List<String> blockhashs = new ArrayList<String>();
		blockhashs.add(b.getHashAsString());
		requestParam.put("blockhashs", blockhashs);

		byte[] response = OkHttp3Util.postString(contextRoot + ReqCmd.searchBlockByBlockHashs.name(),
				Json.jsonmapper().writeValueAsString(requestParam));

		GetBlockEvaluationsResponse getBlockEvaluationsResponse = Json.jsonmapper().readValue(response,
				GetBlockEvaluationsResponse.class);
		List<BlockEvaluationDisplay> blockEvaluations = getBlockEvaluationsResponse.getEvaluations();

		assertTrue(!blockEvaluations.isEmpty());

	}

	@Test
	public void searchBlock() throws Exception {
		List<PQKey> keys = wallet.walletKeys(null);
		List<String> address = new ArrayList<String>();
		for (PQKey ecKey : keys) {
			address.add(ecKey.toAddress(networkParameters).toHex());
		}
		HashMap<String, Object> request = new HashMap<String, Object>();
		request.put("address", address);

		byte[] response = OkHttp3Util.post(contextRoot + ReqCmd.findBlockEvaluation.name(),
				Json.jsonmapper().writeValueAsString(request).getBytes());

		log.info("searchBlock resp : " + response);

	}

	public void exchangeTokenComplete(Transaction tx) throws Exception {
		// Ensure tips queue is populated
		try {
			mcmcService.calcNewBlockPrototype(store);
		} catch (Exception e) {
			// If update fails, continue anyway
		}

		// get new Block to be used from server
		HashMap<String, String> requestParam = new HashMap<String, String>();
		Block rollingBlock = fetchTipSkeleton();
		rollingBlock.addTransaction(tx);

		byte[] res = OkHttp3Util.post(contextRoot + ReqCmd.batchBlock.name(), rollingBlock.bitcoinSerialize());
		log.debug(res.toString());
	}

	// Pay BIG
	public void payToken(PQKey outKey, Wallet wallet) throws Exception {
		payToken(100, outKey, NetworkParameters.BIGT_AI_TOKENID, wallet);
	}

	public void payToken(int amount, PQKey outKey, byte[] tokenbuf, Wallet wallet) throws Exception {
		// Ensure tips queue is populated
		try {
			mcmcService.calcNewBlockPrototype(store);
		} catch (Exception e) {
			// If update fails, continue anyway
		}

		HashMap<String, String> requestParam = new HashMap<String, String>();
		Block rollingBlock = fetchTipSkeleton();
		// get other tokenid from wallet
		UTXO utxo = null;
		List<UTXO> ulist = getBalance();

		for (UTXO u : ulist) {
			if (Arrays.equals(u.getTokenidBuf(), tokenbuf)) {
				utxo = u;
			}
		}
		log.debug(utxo.getValue().toString());
		// Coin baseCoin = utxo.getValue().subtract(Coin.parseCoin("10000",
		// utxo.getValue().getTokenid()));
		// log.debug(baseCoin);

		Coin coinbase = Coin.valueOf(amount, utxo.getValue().getTokenid());
		List<FreeStandingTransactionOutput> candidates = wallet.calculateAllSpendCandidates(null, false);
		List<FreeStandingTransactionOutput> tokenUtxos = new ArrayList<>();
		for (FreeStandingTransactionOutput co : candidates) {
			if (java.util.Arrays.equals(tokenbuf, co.getUTXO().getTokenidBuf())) {
				tokenUtxos.add(co);
			}
		}
		Coin total = Coin.valueOf(0, tokenbuf);
		Transaction payTx = new Transaction(networkParameters);
		payTx.addOutput(TransactionOutput.fromCoinKey(networkParameters, payTx, coinbase, outKey));
		for (FreeStandingTransactionOutput co : tokenUtxos) {
			payTx.addInput(co.getUTXO().getBlockHash(), co);
			total = total.add(co.getValue());
			Coin change = total.subtract(coinbase).subtract(Coin.FEE_DEFAULT);
			if (!change.isNegative()) {
				if (change.isPositive()) {
					PQKey changeKey = wallet.walletKeys(null).get(0);
					payTx.addOutput(TransactionOutput.fromCoinKey(networkParameters, payTx, change, changeKey));
				}
				break;
			}
		}
		if (total.getValue().compareTo(coinbase.getValue()) < 0) {
			throw new InsufficientMoneyException(coinbase + " outputs size= " + tokenUtxos.size());
		}
		wallet.signTransaction(payTx, null);
		wallet.submitTransaction(payTx);

		log.info("req block, hex : " + Utils.HEX.encode(rollingBlock.bitcoinSerialize()));
		makeRewardBlock();

		checkBalance(coinbase, wallet.walletKeys(null));
	}

	@Test
	public void createTransaction() throws Exception {

		// Ensure tips queue is populated before wallet operations
		try {
			mcmcService.calcNewBlockPrototype(store);
		} catch (Exception e) {
			// If update fails, continue anyway
		}

		Address destination = Address.fromBase58(networkParameters, "1NWN57peHapmeNq1ndDeJnjwPmC56Z6x8j");

		Coin amount = Coin.valueOf(2, NetworkParameters.BIGT_AI_TOKENID);

		List<Block> rollingBlock = wrapTransactions(wallet.pay(null, destination.toString(), amount, ""));

		log.info("req block, hex : " + rollingBlock.get(0));

		getBalance();

		// log.info("transaction, tokens : " +
		// Json.jsonmapper().writeValueAsString(transaction.getTokenInfo()));

	}



}
