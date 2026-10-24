/*******************************************************************************
 *  Copyright   2018  Inasset GmbH.
 *
 *******************************************************************************/
package net.bigtangle.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;

import org.apache.commons.lang3.tuple.Pair;
import org.jgrapht.graph.DefaultDirectedGraph;
import org.jgrapht.graph.DefaultEdge;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.bouncycastle.crypto.params.KeyParameter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockitoTestExecutionListener;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.Sets;
import com.google.common.math.LongMath;

import net.bigtangle.core.Address;
import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.BlockEvaluation;
import net.bigtangle.core.BlockEvaluationDisplay;
import net.bigtangle.core.Coin;
import net.bigtangle.core.ContractEventCancelInfo;
import net.bigtangle.core.ContractEventRecord;
import net.bigtangle.core.ContractExecutionResult;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Key;
import net.bigtangle.core.KeyValue;
import net.bigtangle.core.MemoInfo;
import net.bigtangle.core.MultiSign;
import net.bigtangle.core.MultiSignAddress;
import net.bigtangle.core.MultiSignBy;
import net.bigtangle.core.OrderCancelInfo;
import net.bigtangle.core.OrderRecord;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.TXReward;
import net.bigtangle.core.Token;
import net.bigtangle.core.TokenInfo;
import net.bigtangle.core.TokenKeyValues;
import net.bigtangle.core.Tokensums;
import net.bigtangle.core.TokensumsMap;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionInput;
import net.bigtangle.core.TransactionOutPoint;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.TransactionSignature;
import net.bigtangle.crypto.pq.PQConstants;
import net.bigtangle.crypto.pq.SignatureBundle;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.exception.InsufficientMoneyException;
import net.bigtangle.exception.UTXOProviderException;
import net.bigtangle.exception.VerificationException;
import net.bigtangle.layer0.server.Layer0ServerStart;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.ReqCmd;
import net.bigtangle.response.GetBalancesResponse;
import net.bigtangle.response.GetBlockEvaluationsResponse;
import net.bigtangle.response.GetTokensResponse;
import net.bigtangle.response.MultiSignByRequest;
import net.bigtangle.response.MultiSignResponse;
import net.bigtangle.response.OrderdataResponse;
import net.bigtangle.response.PermissionedAddressesResponse;
import net.bigtangle.response.TokenIndexResponse;
import net.bigtangle.script.Script;
import net.bigtangle.script.ScriptBuilder;
import net.bigtangle.server.config.ScheduleConfiguration;
import net.bigtangle.server.config.ServerConfiguration;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.data.Contractresult;
import net.bigtangle.server.service.BlockSaveService;
import net.bigtangle.server.service.BlockService;
import net.bigtangle.server.service.BlockServiceCreate;
import net.bigtangle.server.service.CacheBlockPrototypeService;
import net.bigtangle.server.service.CacheBlockService;
import net.bigtangle.server.service.MempoolService;
import net.bigtangle.server.service.StoreService;
import net.bigtangle.server.service.SyncBlockService;
import net.bigtangle.server.service.base.ServiceBaseConnect;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.store.BlockStoreService;
import net.bigtangle.utils.Json;
import net.bigtangle.utils.MonetaryFormat;
import net.bigtangle.utils.OkHttp3Util;
import net.bigtangle.utils.UUIDUtil;
import net.bigtangle.wallet.FreeStandingTransactionOutput;
import net.bigtangle.wallet.Wallet;

@ExtendWith(SpringExtension.class)
@SpringBootTest(classes = Layer0ServerStart.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "server.net=Test", "service.schedule.initsync=false", "server.runKafkaStream=false",
				"spring.main.allow-circular-references=true" })

@TestExecutionListeners(value = { DependencyInjectionTestExecutionListener.class, MockitoTestExecutionListener.class,

})
public abstract class AbstractIntegrationTest {

	private static final String CONTEXT_ROOT_TEMPLATE = "http://localhost:%s/";
	protected static final Logger log = LoggerFactory.getLogger(AbstractIntegrationTest.class);
	public String contextRoot;

	private final Map<String, LongAdder> opTiming = new ConcurrentHashMap<>();

	protected <T> T timed(String op, Callable<T> c) throws Exception {
		LongAdder acc = opTiming.computeIfAbsent(op, k -> new LongAdder());
		long start = System.nanoTime();
		try { return c.call(); } finally { acc.add(System.nanoTime() - start); }
	}
	protected void timed(String op, Runnable r) {
		LongAdder acc = opTiming.computeIfAbsent(op, k -> new LongAdder());
		long start = System.nanoTime();
		try { r.run(); } finally { acc.add(System.nanoTime() - start); }
	}

	/*
	 * default wallet which has key testpriv and yuanTokenPriv
	 */
	public Wallet wallet;

	protected final KeyParameter aesKey = null;

	@Autowired
	protected BlockStoreService blockGraph;
	@Autowired
	protected BlockService blockService;
	@Autowired
	protected BlockServiceCreate blockServiceCreate;
	@Autowired
	protected MCMCService mcmcService;
	@Autowired
	protected RewardService rewardService;

	@Autowired
	protected NetworkParameters networkParameters;

	@Autowired
	protected StoreService storeService;

	@Autowired
	protected TipsService tipsService;
	@Autowired
	protected SyncBlockService syncBlockService;

	@Autowired
	protected ServerConfiguration serverConfiguration;

	@Autowired
	protected CacheBlockService cacheBlockService;
	@Autowired
	private ScheduleConfiguration scheduleConfiguration;
	@Autowired
	protected CacheBlockPrototypeService cacheBlockPrototypeService;
	@Autowired
	protected BlockSaveService blockSaveService;
	@Autowired
	protected MempoolService mempoolService;
	@Autowired
	protected ObjectMapper jsonmapper;
	@Autowired
	protected net.bigtangle.server.service.GhostService ghostService;
	@Autowired
	protected net.bigtangle.server.service.CasperService casperService;

	@Autowired
	protected transient javax.sql.DataSource dataSource;

	@Autowired
	protected void prepareContextRoot(@Value("${local.server.port}") int port) {
		contextRoot = String.format(CONTEXT_ROOT_TEMPLATE, port);
	}

	public static String testPub = "02721b5eb0282e4bc86aab3380e2bba31d935cba386741c15447973432c61bc975";
	public static String testPriv = "ec1d240521f7f254c52aea69fca3f28d754d1b89f310f42b0fb094d16814317f";
	public static String yuanTokenPub = "02a717921ede2c066a4da05b9cdce203f1002b7e2abeee7546194498ef2fa9b13a";
	public static String yuanTokenPriv = "8db6bd17fa4a827619e165bfd4b0f551705ef2d549a799e7f07115e5c3abad55";

	protected static ObjectMapper objectMapper = new ObjectMapper();
	public BlockStoreInterface store;

	protected Block addFixedBlocks(int num, Block startBlock, List<Block> blocksAddedAll, Transaction feeTransaction)
			throws BlockStoreException, UTXOProviderException, InsufficientMoneyException, IOException,
			InterruptedException, ExecutionException, Exception {
		Block rollingBlock1 = startBlock;
		for (int i = 0; i < num; i++) {
			rollingBlock1 = batchTransactions(feeTransaction, rollingBlock1, rollingBlock1);
			blocksAddedAll.add(rollingBlock1);
		}
		return rollingBlock1;
	}

	protected Block addFixedBlocks(int num, Block startBlock, List<Block> blocksAddedAll) throws Exception {
		Block rollingBlock1 = startBlock;
		for (int i = 0; i < num; i++) {
			rollingBlock1 = batchTransactions(wallet.feeTransaction(null), rollingBlock1, rollingBlock1);
			rewardWithBlock(blocksAddedAll, rollingBlock1);
		}
		return rollingBlock1;
	}

	protected Block addFixedBlocks(Block startBlock, List<Block> blocksAddedAll) throws Exception {
		Block rollingBlock1 = startBlock;
		rollingBlock1 = batchTransactions(wallet.feeTransaction(null), rollingBlock1, rollingBlock1);
		return rollingBlock1;
	}

	protected Block batchTransactions(Transaction tx, Block prevBlock, Block branchBlock) throws Exception {
		submitTransactionsToMempool(java.util.Collections.singletonList(tx));
		return drainMempoolAndCreateBlock(prevBlock, branchBlock);
	}

	protected Block batchTransactions(java.util.List<Transaction> txs, Block prevBlock, Block branchBlock) throws Exception {
		submitTransactionsToMempool(txs);
		return drainMempoolAndCreateBlock(prevBlock, branchBlock);
	}

	protected void submitTransactionsToMempool(java.util.List<Transaction> txs) throws java.io.IOException {
		java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
		java.io.DataOutputStream dos = new java.io.DataOutputStream(baos);
		for (Transaction tx : txs) {
			byte[] txBytes = tx.bitcoinSerialize();
			dos.writeInt(txBytes.length);
			dos.write(txBytes);
		}
		dos.flush();
		OkHttp3Util.post(contextRoot + ReqCmd.submitTransactions.name(), baos.toByteArray());
	}

	protected Block drainMempoolAndCreateBlock(Block prevBlock, Block branchBlock) throws Exception {
		java.util.List<Transaction> txns = mempoolService.drainAll();
		if (txns.isEmpty()) {
			return null;
		}
		Block block = Block.createBlock(networkParameters, prevBlock, branchBlock);
		for (Transaction tx : txns) {
			block.addTransaction(tx);
		}
		BlockSaveService.setBlockTypeFromTransactions(block);
		blockGraph.addBlock(block, false, store);
		blockGraph.updateChain(false);
		store.commitDatabaseBatchWrite();
		return block;
	}

	public void checkTokenAssertTrue(String tokenid, String domainname) throws Exception {
		HashMap<String, Object> requestParam0 = new HashMap<String, Object>();
		requestParam0.put("tokenid", tokenid);
		byte[] resp = OkHttp3Util.postString(contextRoot + ReqCmd.getTokenById.name(),
				Json.jsonmapper().writeValueAsString(requestParam0));

		GetTokensResponse getTokensResponse = Json.jsonmapper().readValue(resp, GetTokensResponse.class);
		Token token_ = getTokensResponse.getTokens().get(0);
		assertTrue(token_.getDomainName().equals(domainname));
	}

	/** Compact SlotData tx; attester keys are registered so it decodes. */
	protected Transaction slotDataTx(net.bigtangle.core.SlotData sd) throws IOException {
		if (sd.getAttestations() != null) {
			for (net.bigtangle.core.AttestationData a : sd.getAttestations()) {
				net.bigtangle.core.ValidatorPubkeyIndex.register(a.getValidatorPubkey());
			}
		}
		return net.bigtangle.core.SlotDataCodec.toTransaction(networkParameters, sd);
	}

	/** Delivers a vote to fork choice the way peers do: embedded in an observed beacon. */
	protected void observeVote(net.bigtangle.core.AttestationData att) throws IOException {
		Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
		Block carrier = Block.createBlock(networkParameters, genesis, genesis);
		carrier.setBlockType(BlockType.BLOCKTYPE_BEACON);
		net.bigtangle.core.SlotData sd = new net.bigtangle.core.SlotData(att.getSlot(),
				att.getSlot() / networkParameters.getSlotsPerEpoch(), 0, genesis.getHash());
		sd.setAttestations(List.of(att));
		sd.setAttestationRoot(net.bigtangle.server.service.CasperService.computeAttestationRoot(List.of(att)));
		carrier.addTransaction(slotDataTx(sd));
		ghostService.observeBeacon(carrier);
	}

	@BeforeEach
	public void setUp() throws Exception {
		long setupStart = System.nanoTime();
		Utils.unsetMockClock();
		scheduleConfiguration.setInitSync(false);
		// Disable the automatic parallel-branch reconcile sweep: tests assert on
		// the confirmed chain as they left it and invoke
		// blockGraph.reconcileParallelBranches(store) explicitly when a pass is
		// wanted. Without this, a background updateChain tick could reorg under
		// a test mid-assertion.
		blockGraph.setReconcileMinIntervalMs(0);
		store = storeService.getStore();
		resetStore();
		rewardService.resetSlots();
		// Use deterministic genesis key that matches TestParams.genesisPub
		// (ML-DSA-87 only: genesisPub is derived from the 0x01 ML-DSA seed)
		byte[] mlDsaSeed = new byte[32];
		java.util.Arrays.fill(mlDsaSeed, (byte) 0x01);
		PQKey genesisKey = PQKey.fromMLDSA(mlDsaSeed);
		wallet = Wallet.fromKeys(networkParameters, genesisKey, contextRoot);
		// Add genesis coinbase as spendable UTXO for the wallet's genesis key
		Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
		Transaction coinbaseTx = genesis.getTransactions().get(0);
		TransactionOutput genesisOut = coinbaseTx.getOutput(0);
		UTXO utxo = new UTXO();
		utxo.setHash(coinbaseTx.getHash());
		utxo.setIndex(0);
		utxo.setValue(genesisOut.getValue());
		utxo.setCoinbase(true);
		utxo.setScript(genesisOut.getScriptPubKey());
		utxo.setAddress(Address.fromHash160(networkParameters, genesisKey.getPubKeyHash()).toBase58());
		utxo.setBlockHash(genesis.getHash());
		utxo.setTokenid(NetworkParameters.BIGTANGLE_TOKENID_STRING);
		utxo.setConfirmed(true);
		utxo.setSpent(false);
		List<UTXO> utxos = new ArrayList<>();
		utxos.add(utxo);
		store.addUnspentTransactionOutput(utxos);
		serverConfiguration.setServiceReady(true);
		// Rebuild in-memory PoS fork-choice/finality state from the fresh store so
		// no attestation votes / checkpoints leak between test classes (the Spring
		// context is shared across the suite).
		ghostService.restoreState();
		casperService.restoreState();
		mcmcService.update(store);
		opTiming.computeIfAbsent("setUp", k -> new LongAdder()).add(System.nanoTime() - setupStart);
	}

	@AfterEach
	public void close() throws Exception {
		store.close();
		if (!opTiming.isEmpty()) {
			System.out.println("=== " + getClass().getSimpleName() + " op timing ===");
			opTiming.entrySet().stream()
				.sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()))
				.forEach(e -> System.out.printf("  %-35s %dms%n", e.getKey(), e.getValue().sum() / 1_000_000));
			opTiming.clear();
		}
	}

	/**
	 * Resets the store by deleting the contents of the tables and reinitialising
	 * them.
	 *
	 * @throws BlockStoreException If the tables couldn't be cleared and
	 *                             initialised.
	 */
	public void resetStore() throws BlockStoreException {

		store.resetStore();
		mempoolService.clear();
		// The wallet caches outpoints it spent in unconfirmed submissions to
		// avoid double-spending them; those spends do not exist on the reset
		// chain, so a reused wallet must forget them or every later payment
		// sees an empty output list (RewardService2Test resets mid-test).
		if (wallet != null) {
			wallet.clearPendingSpentInputs();
		}
		// Genesis block must exist for PoS + HTTP endpoints
		Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
		genesis.setLastMiningRewardBlock(0);
		genesis.setBlockType(BlockType.BLOCKTYPE_INITIAL);
		store.put(genesis);
		cacheBlockService.evictOutputs();
		cacheBlockService.evictBlock();
		cacheBlockService.evictAccountBalance();
		cacheBlockService.evictMaxConfirmedReward();
		cacheBlockService.evictBlockEvaluation();
		cacheBlockService.evictAllTransactionOutputs();
		cacheBlockService.evictApproverHashes();
		net.bigtangle.server.service.base.ServiceBaseCheck.clearVerificationCaches();
		// The scheduled HeathCheckService can observe the transient
		// "relation settings does not exist" while resetStore() drops/recreates
		// the tables and mark the server not-ready. Re-assert readiness after the
		// schema is whole again (tests that reset mid-test would otherwise get
		// "service is not ready" on their next submit).
		serverConfiguration.setServiceReady(true);

	}

	public void resetBucket() throws BlockStoreException {
	}

	protected void payTestTokenTo(PQKey beneficiary, PQKey testKey, BigInteger amount) throws Exception {
		payTestTokenTo(beneficiary, testKey, amount, new ArrayList<>());
	}

	protected Block payBigTo(PQKey beneficiary, BigInteger amount, List<Block> addedBlocks) throws Exception {
		List<FreeStandingTransactionOutput> coinList = wallet.calculateAllSpendCandidates(null, false);
		List<FreeStandingTransactionOutput> bigUtxos = new ArrayList<>();
		for (FreeStandingTransactionOutput co : coinList) {
			if (Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, co.getUTXO().getTokenidBuf())) {
				bigUtxos.add(co);
			}
		}
		if (bigUtxos.isEmpty()) {
			throw new InsufficientMoneyException(new Coin(amount, NetworkParameters.BIGTANGLE_TOKENID) + " outputs size= 0");
		}
		Coin sendAmount = new Coin(amount, NetworkParameters.BIGTANGLE_TOKENID);
		Coin required = sendAmount.add(Coin.FEE_DEFAULT);
		Coin total = Coin.valueOf(0, NetworkParameters.BIGTANGLE_TOKENID);
		Transaction tx = new Transaction(networkParameters);
		tx.setVersion(PQConstants.TX_PQ_VERSION);
		PQKey walletKey = wallet.walletKeys(null).get(0);
		for (FreeStandingTransactionOutput co : bigUtxos) {
			tx.addInput(co.getUTXO().getBlockHash(), co);
			tx.getInputs().get(tx.getInputs().size()-1).getOutpoint().connectedOutput = co;
			total = total.add(co.getValue());
			if (total.getValue().compareTo(required.getValue()) >= 0) {
				break;
			}
		}
		// The fee is paid by the input/change difference. Selecting inputs that
		// only cover the send amount used to submit a zero-fee transaction
		// (NoFeeException) whenever the shuffled candidate order put an exact
		// match first; require send+fee up front.
		if (total.getValue().compareTo(required.getValue()) < 0) {
			throw new InsufficientMoneyException(required + " outputs size= " + bigUtxos.size());
		}
		tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, sendAmount, beneficiary));
		Coin change = total.subtract(required);
		if (!change.isNegative() && change.getValue().signum() > 0) {
			tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, change, walletKey));
		}
		wallet.signTransaction(tx, null);
		wallet.submitTransaction(tx);
		Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		Block b = drainMempoolAndCreateBlock(predecessor, predecessor);
		if (b != null && addedBlocks != null) {
			addedBlocks.add(b);
		}
		if (b != null) {
			makeRewardBlock(b);
		}
		return b;
	}

	/**
	 * Unique output index for {@link #addConfirmedBigUtxo} so it never collides
	 * with the genesis coinbase (index 0) or other inserted test UTXOs.
	 */
	private static final java.util.concurrent.atomic.AtomicLong CONFIRMED_FEE_INDEX = new java.util.concurrent.atomic.AtomicLong(
			1_000_000_000L);

	/**
	 * Inserts a fresh CONFIRMED, spendable BC UTXO for {@code key} directly into
	 * the store (same shape as the genesis coinbase). Once a token block is
	 * saved, the server marks the wallet's fee UTXO spend-pending even though
	 * the block is not yet confirmed, so a subsequent token creation needs a new
	 * confirmed fee source instead of reusing the committed one.
	 */
	protected void addConfirmedBigUtxo(PQKey key, BigInteger value) throws Exception {
		Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
		TransactionOutput genesisOut = genesis.getTransactions().get(0).getOutput(0);
		UTXO utxo = new UTXO();
		utxo.setHash(genesis.getTransactions().get(0).getHash());
		utxo.setIndex(CONFIRMED_FEE_INDEX.getAndIncrement());
		utxo.setValue(new Coin(value, NetworkParameters.BIGTANGLE_TOKENID));
		utxo.setCoinbase(true);
		utxo.setScript(genesisOut.getScriptPubKey());
		utxo.setAddress(Address.fromHash160(networkParameters, key.getPubKeyHash()).toBase58());
		utxo.setBlockHash(genesis.getHash());
		utxo.setTokenid(NetworkParameters.BIGTANGLE_TOKENID_STRING);
		utxo.setConfirmed(true);
		utxo.setSpent(false);
		store.addUnspentTransactionOutput(new ArrayList<>(java.util.List.of(utxo)));
	}

	protected Block wrapTransaction(Transaction tx) {
		if (tx == null) return null;
		Block block = Block.setBlock2(networkParameters, NetworkParameters.BLOCK_VERSION_GENESIS);
		block.addTransaction(tx);
		return block;
	}

	protected List<Block> wrapTransactions(List<Transaction> txs) {
		if (txs == null) return null;
		List<Block> blocks = new ArrayList<>();
		for (Transaction tx : txs) {
			blocks.add(wrapTransaction(tx));
		}
		return blocks;
	}

	private Block payList(List<Block> addedBlocks, HashMap<String, BigInteger> giveMoneyResult, byte[] tokenid)
			throws JsonProcessingException, IOException, InsufficientMoneyException, Exception {
		// Ensure tips queue is populated before wallet operations that need tips
		try {
			// mcmcService.calcNewBlockPrototype(store);
		} catch (Exception e) {
			// If update fails (e.g., not enough blocks), continue anyway
		}

		wallet.payMoneyToECKeyList(null, giveMoneyResult, tokenid, "payList");
		Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		Block b = drainMempoolAndCreateBlock(predecessor, predecessor);
		if (b == null || b.getTransactions().isEmpty()) {
			return null;
		}
		if (addedBlocks != null) {
			addedBlocks.add(b);
		}
		Block re = makeRewardBlock(b);
		if (addedBlocks != null) {
			addedBlocks.add(re);
		}
		return b;
	}

	protected void payTestTokenTo(PQKey beneficiary, PQKey testKey, BigInteger amount, List<Block> addedBlocks)
			throws Exception {
		payBigTo(testKey, Coin.FEE_DEFAULT.getValue(), addedBlocks);
		makeRewardBlock(addedBlocks);
		String addr = Address.fromHash160(networkParameters, beneficiary.getPubKeyHash()).toBase58();
		HashMap<String, BigInteger> giveMoneyTestToken = new HashMap<String, BigInteger>();
		giveMoneyTestToken.put(addr, amount);
		Wallet w = Wallet.fromKeys(networkParameters, testKey, contextRoot);
		w.payToList(null, giveMoneyTestToken, testKey.getPubKey(), "");
		Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		Block b = drainMempoolAndCreateBlock(predecessor, predecessor);
		if (b != null) {
			addedBlocks.add(b);
			rewardWithBlock(addedBlocks, b);
		}
	}

	protected Block makeTestToken(PQKey testKey, List<Block> addedBlocks)
			throws JsonProcessingException, Exception, BlockStoreException {
		Block block = makeTestToken(testKey, BigInteger.valueOf(77777L), addedBlocks, 0);
		return block;
	}

	protected Block makeTestTokenWithSpare(PQKey testKey, List<Block> addedBlocks)
			throws JsonProcessingException, Exception, BlockStoreException {

		Block block = makeTestToken(testKey, BigInteger.valueOf(77777L), addedBlocks, 0);
		/*
		 * HashMap<String, BigInteger> giveMoneyResult = new HashMap<String,
		 * BigInteger>();
		 *
		 * giveMoneyResult.put(testKey.toAddress(networkParameters).toHex(),
		 * BigInteger.valueOf(500000));
		 * giveMoneyResult.put(testKey.toAddress(networkParameters).toHex(),
		 * BigInteger.valueOf(400000));
		 * giveMoneyResult.put(testKey.toAddress(networkParameters).toHex(),
		 * BigInteger.valueOf(300000));
		 * giveMoneyResult.put(testKey.toAddress(networkParameters).toHex(),
		 * BigInteger.valueOf(200000));
		 * giveMoneyResult.put(testKey.toAddress(networkParameters).toHex(),
		 * BigInteger.valueOf(100000)); payList(addedBlocks, giveMoneyResult,
		 * testKey.getPubKey());
		 */
		return block;
	}

	protected void payBigToAmount(PQKey beneficiary, List<Block> addedBlocks)
			throws JsonProcessingException, Exception, BlockStoreException {
		payBigTo(beneficiary, BigInteger.valueOf(500000000), addedBlocks);
	}

	protected Block resetAndMakeTestToken(PQKey testKey, BigInteger amount, List<Block> addedBlocks)
			throws JsonProcessingException, Exception, BlockStoreException {
		return makeTestToken(testKey, amount, addedBlocks, 0);
	}

	protected Block makeTestToken(PQKey testKey, BigInteger amount, List<Block> addedBlocks, int decimal)
			throws JsonProcessingException, Exception, BlockStoreException {

		// Make the "test" token
		Block block = null;
		TokenInfo tokenInfo = new TokenInfo();

		Coin coinbase = new Coin(amount, testKey.getPubKey());
		// BigInteger amount = coinbase.getValue();
		Token tokens = Token.buildSimpleTokenInfo(true, null, testKey.getPublicKeyAsHex(), testKey.getPublicKeyAsHex(),
				"", 1, 0, amount, true, decimal, UtilGeneseBlock.createGenesis(networkParameters).getHashAsString());

		tokenInfo.setToken(tokens);
		tokenInfo.getMultiSignAddresses()
				.add(new MultiSignAddress(tokens.getTokenid(), "", testKey.getPublicKeyAsHex()));

		block = saveTokenUnitTest(tokenInfo, coinbase, testKey, null, addedBlocks);
		addedBlocks.add(block);

		rewardWithBlock(addedBlocks, block);

		return block;
	}

	protected Block makeAndConfirmTransaction(PQKey fromKey, PQKey beneficiary, String tokenId, long sellAmount,
			List<Block> addedBlocks) throws Exception {

		Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		return makeAndConfirmTransaction(fromKey, beneficiary, tokenId, sellAmount, addedBlocks, predecessor);
	}

	protected Block makeAndConfirmTransaction(PQKey fromKey, PQKey beneficiary, String tokenId, long sellAmount,
			List<Block> addedBlocks, Block predecessor) throws Exception {
		Block block = null;

		// Make transaction
		Transaction tx = new Transaction(networkParameters);
		Coin amount = Coin.valueOf(sellAmount, tokenId);
		List<UTXO> outputs = getBalance(false, fromKey).stream()
				.filter(out -> Utils.HEX.encode(out.getValue().getTokenid()).equals(tokenId))
				.filter(out -> out.getValue().getValue().compareTo(amount.getValue()) > 0).collect(Collectors.toList());
		TransactionOutput spendableOutput = new FreeStandingTransactionOutput(this.networkParameters, outputs.get(0));
		tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, amount, beneficiary));
		tx.addOutput(
				TransactionOutput.fromCoinKey(networkParameters, tx, spendableOutput.getValue().subtract(amount),
						fromKey));
		TransactionInput input = tx.addInput(outputs.get(0).getBlockHash(), spendableOutput);

		// Sign
		Sha256Hash sighash = tx.hashForSignature(0, spendableOutput.getScriptBytes(), Transaction.SigHash.ALL, false);
		SignatureBundle sig = fromKey.sign(sighash);
		Script inputScript = ScriptBuilder.createInputScriptForPQ(sig, fromKey);
		input.setScriptSig(inputScript);

		// Submit tx to mempool and create block from batch
		block = batchTransactions(tx, predecessor, predecessor);
		addedBlocks.add(block);

		// Confirm and return
		makeRewardBlock(addedBlocks);
		return block;
	}

	protected Block makeAndConfirmBlock(List<Block> addedBlocks, Block predecessor) throws Exception {
		Block block = null;

		// Create and add block
		block = UtilsTest.createBlock(networkParameters, predecessor, predecessor);
		block = adjustSolve(block);
		this.blockGraph.addBlock(block, true, store);
		addedBlocks.add(block);

		// Confirm and return
		makeRewardBlock(addedBlocks);
		return block;
	}

	protected Block makeAndAddBlock(Block predecessor) throws Exception {
		Block block = null;

		// Create and add block
		block = UtilsTest.createBlock(networkParameters, predecessor, predecessor);
		block = adjustSolve(block);
		this.blockGraph.addBlock(block, true, store);
		return block;
	}

	protected Block makeSellOrder(PQKey beneficiary, String tokenId, long sellPrice, long sellAmount,
			List<Block> addedBlocks) throws Exception {

		return makeAndConfirmSellOrder(beneficiary, tokenId, sellPrice, sellAmount,
				NetworkParameters.BIGTANGLE_TOKENID_STRING, addedBlocks);
	}

	protected Block makeAndConfirmSellOrder(PQKey beneficiary, String tokenId, long sellPrice, long sellAmount,
			List<Block> addedBlocks) throws Exception {

		Block block = makeSellOrder(beneficiary, tokenId, sellPrice, sellAmount,
				NetworkParameters.BIGTANGLE_TOKENID_STRING, addedBlocks);
		makeOrderExecutionAndReward(addedBlocks,block);
		return block;
	}

	protected void makeSellOrderNoReward(PQKey beneficiary, String tokenId, long sellPrice, long sellAmount,
			List<Block> addedBlocks) throws Exception {
		makeSellOrder(beneficiary, tokenId, sellPrice, sellAmount, NetworkParameters.BIGTANGLE_TOKENID_STRING,
				addedBlocks);
		executeOrderAndConfirm(addedBlocks);

	}

	private void executeOrderAndConfirm(List<Block> addedBlocks) throws Exception, BlockStoreException {
		makeRewardBlock(addedBlocks);
	}

	protected Block makeSellOrder(PQKey beneficiary, String tokenId, long sellPrice, long sellAmount, String basetoken,
			List<Block> addedBlocks) throws Exception {
		payBigTo(beneficiary, Coin.FEE_DEFAULT.getValue(), addedBlocks);
		// Ensure tips queue is updated before wallet operations
		Wallet w = Wallet.fromKeys(networkParameters, beneficiary, contextRoot);
		w.sellOrder(null, tokenId, sellPrice, sellAmount, null, null, basetoken, true);
		Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		Block block = drainMempoolAndCreateBlock(predecessor, predecessor);
		if (block != null) {
			addedBlocks.add(block);
		}
		return block;

	}

	protected Block makeAndConfirmSellOrder(PQKey beneficiary, String tokenId, long sellPrice, long sellAmount,
			String basetoken, List<Block> addedBlocks) throws Exception {

		Block block = makeSellOrder(beneficiary, tokenId, sellPrice, sellAmount, basetoken, addedBlocks);
		makeOrderExecutionAndReward(addedBlocks,block);
		return block;
	}

	protected Block makeAndConfirmPayContract(PQKey beneficiary, String tokenId, BigInteger buyAmount,
			String contractTokenid, List<Block> addedBlocks) throws Exception {
		Wallet w = Wallet.fromKeys(networkParameters, beneficiary, contextRoot);

		// Ensure tips queue is updated before wallet operations
		// mcmcService.calcNewBlockPrototype(store);
		Block block = wrapTransaction(w.payContract(null, tokenId, buyAmount, null, null, contractTokenid));
		addedBlocks.add(block);
		makeRewardBlock(addedBlocks);
		return block;

	}

	protected Block makeBuyOrder(PQKey beneficiary, String tokenId, long buyPrice, long buyAmount,
			List<Block> addedBlocks) throws Exception {

		Block block = makeAndConfirmBuyOrder(beneficiary, tokenId, buyPrice, buyAmount,
				NetworkParameters.BIGTANGLE_TOKENID_STRING, addedBlocks);
		return block;
	}

	protected void makeBuyOrderNoReward(PQKey beneficiary, String tokenId, long buyPrice, long buyAmount,
			List<Block> addedBlocks) throws Exception {

		makeBuyOrder(beneficiary, tokenId, buyPrice, buyAmount, NetworkParameters.BIGTANGLE_TOKENID_STRING,
				addedBlocks);
		executeOrderAndConfirm(addedBlocks);

	}

	protected Block makeAndConfirmBuyOrder(PQKey beneficiary, String tokenId, long buyPrice, long buyAmount,
			List<Block> addedBlocks) throws Exception {

		Block block = makeBuyOrder(beneficiary, tokenId, buyPrice, buyAmount,
				NetworkParameters.BIGTANGLE_TOKENID_STRING, addedBlocks);
		
		makeOrderExecutionAndReward(addedBlocks,block);
		return block;
	}

	private Block makeBuyOrder(PQKey beneficiary, String tokenId, long buyPrice, long buyAmount, String basetoken,
			List<Block> addedBlocks) throws Exception {
		Wallet w = Wallet.fromKeys(networkParameters, beneficiary, contextRoot);
		w.setServerURL(contextRoot);
		payBigTo(beneficiary, Coin.FEE_DEFAULT.getValue(), addedBlocks);
		w.buyOrder(null, tokenId, buyPrice, buyAmount, null, null, basetoken, true);
		Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		Block block = drainMempoolAndCreateBlock(predecessor, predecessor);
		if (block != null) {
			addedBlocks.add(block);
		}

		return block;
	}

	protected Block makeAndConfirmBuyOrder(PQKey beneficiary, String tokenId, long buyPrice, long buyAmount,
			String basetoken, List<Block> addedBlocks) throws Exception {

		Block block = makeBuyOrder(beneficiary, tokenId, buyPrice, buyAmount, basetoken, addedBlocks);
		makeOrderExecutionAndReward(addedBlocks,block);
		return block;
	}

	protected Block makeCancelOp(Block order, PQKey legitimatingKey, List<Block> addedBlocks) throws Exception {

		Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		return makeCancelOp(order, legitimatingKey, addedBlocks, predecessor);
	}

	protected Block makeCancelOp(Block order, PQKey legitimatingKey, List<Block> addedBlocks, Block predecessor)
			throws Exception {
		// Make an order op
		Transaction tx = new Transaction(networkParameters);
		OrderCancelInfo info = new OrderCancelInfo(order.getHash());
		tx.setData(info.toByteArray());

		// Legitimate it by signing
		Sha256Hash sighash1 = tx.getHash();
		SignatureBundle party1Signature = legitimatingKey.sign(sighash1, null);
		byte[] buf1 = party1Signature.serialize();
		tx.setDataSignature(buf1);

		// Submit tx and fee to mempool and create block from batch
		java.util.List<Transaction> txs = new java.util.ArrayList<>();
		txs.add(tx);
		txs.add(wallet.feeTransaction(null));
		Block block = batchTransactions(txs, predecessor, predecessor);
		addedBlocks.add(block);

		makeOrderExecutionAndReward(addedBlocks,block);
		return block;
	}

	protected Block makeContractEventCancel(Block order, PQKey legitimatingKey, List<Block> addedBlocks,
			Block predecessor) throws Exception {
		// Make an order op
		Transaction tx = new Transaction(networkParameters);
		ContractEventCancelInfo info = new ContractEventCancelInfo(order.getHash());
		tx.setData(info.toByteArray());

		// Legitimate it by signing
		Sha256Hash sighash1 = tx.getHash();
		SignatureBundle party1Signature = legitimatingKey.sign(sighash1, null);
		byte[] buf1 = party1Signature.serialize();
		tx.setDataSignature(buf1);

		// Submit tx and fee to mempool and create block from batch
		java.util.List<Transaction> txs = new java.util.ArrayList<>();
		txs.add(tx);
		txs.add(wallet.feeTransaction(null));
		Block block = batchTransactions(txs, predecessor, predecessor);
		addedBlocks.add(block);

		return block;
	}

	protected Block makeRewardBlock() throws Exception {
		Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		return makeRewardBlock(predecessor);
	}

	protected Block makeRewardBlock(List<Block> addedBlocks) throws Exception {

		Sha256Hash prevRewardHash = cacheBlockService.getMaxConfirmedReward(store).getBlockHash();
		Block reward = rewardService.createReward(prevRewardHash, store);
		blockGraph.updateChain(false);
		if (addedBlocks != null)
			addedBlocks.add(reward);

		return reward;
	}

	protected Block makeOrdermatch() throws Exception {
		return null;

	}

	protected Block makeOrderExecutionAndReward(List<Block> addedBlocks, Block b) throws Exception {
		return rewardWithBlock(addedBlocks, b);
	}

	public Block rewardWithBlock(List<Block> addedBlocks, Block b) throws Exception {
		return makeRewardBlock(addedBlocks);
	}

	protected Block makeRewardBlock(Block predecessor) throws Exception {
		if (predecessor == null || predecessor.getHash() == null 
				|| Sha256Hash.ZERO_HASH.equals(predecessor.getPrevBlockHash())) {
			return makeRewardBlock(tipsService.getValidatedBlockPair(store).getLeft().getBlock().getHash());
		}
		return makeRewardBlock(predecessor.getHash());
	}

	protected Block makeRewardBlock(Sha256Hash predecessor) throws Exception {
		TXReward prevReward = cacheBlockService.getMaxConfirmedReward(store);
		Sha256Hash prevRewardHash = prevReward != null ? prevReward.getBlockHash() 
				: UtilGeneseBlock.createGenesis(networkParameters).getHash();
		Block block = makeRewardBlock(prevRewardHash, predecessor,
				predecessor);

		return block;
	}

	protected Block makeAndConfirmContractExecution(List<Block> addedBlocks) throws Exception {

		Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();

		Block block = makeRewardBlock(cacheBlockService.getMaxConfirmedReward(store).getBlockHash(),
				predecessor.getHash(), predecessor.getHash());
		addedBlocks.add(block);

		// Confirm
		makeRewardBlock();

		return block;
	}

	protected void assertCurrentTokenAmountEquals(HashMap<String, Long> origTokenAmounts) throws BlockStoreException {
		assertCurrentTokenAmountEquals(origTokenAmounts, true);
	}

	protected void assertCurrentTokenAmountEquals(HashMap<String, Long> origTokenAmounts, boolean skipBig)
			throws BlockStoreException {
		// Asserts that the current token amounts are equal to the given token
		// amounts
		HashMap<String, Long> currTokenAmounts = getCurrentTokenAmounts();
		for (Entry<String, Long> origTokenAmount : origTokenAmounts.entrySet()) {
			if (skipBig && origTokenAmount.getKey().equals(NetworkParameters.BIGTANGLE_TOKENID_STRING))
				continue;

			assertTrue(currTokenAmounts.containsKey(origTokenAmount.getKey()));
			try {
			assertEquals(origTokenAmount.getValue(), currTokenAmounts.get(origTokenAmount.getKey()));
			}catch (AssertionError e) {
				 log.debug("origTokenAmount" + origTokenAmount.toString());
				 log.debug("currTokenAmounts" + currTokenAmounts.toString());
				 throw e;
			}
		}
		for (Entry<String, Long> currTokenAmount : currTokenAmounts.entrySet()) {
			if (skipBig && currTokenAmount.getKey().equals(NetworkParameters.BIGTANGLE_TOKENID_STRING))
				continue;

			assertTrue(origTokenAmounts.containsKey(currTokenAmount.getKey()));
			assertEquals(origTokenAmounts.get(currTokenAmount.getKey()), currTokenAmount.getValue());
		}
	}

	protected void assertHasAvailableToken(PQKey testKey, String tokenId_, Long amount) throws Exception {
		// Asserts that the given PQKey possesses the given amount of tokens
		List<UTXO> balance = getBalance(false, testKey);
		HashMap<String, Long> hashMap = new HashMap<>();
		for (UTXO o : balance) {
			String tokenId = Utils.HEX.encode(o.getValue().getTokenid());
			if (!hashMap.containsKey(tokenId))
				hashMap.put(tokenId, 0L);
			hashMap.put(tokenId, hashMap.get(tokenId) + o.getValue().getValue().longValue());
		}

		try {
			assertEquals(amount == 0 ? null : amount, hashMap.get(tokenId_));
		} catch (AssertionError e) {
			for (UTXO utxo : balance) {
				log.info(utxo.toString());
			}
			throw e;
		}
	}

	protected HashMap<String, Long> getCurrentTokenAmounts() throws BlockStoreException {
		// Adds the token values of open orders and UTXOs to a hashMap
		HashMap<String, Long> hashMap = new HashMap<>();
		addCurrentUTXOTokens(hashMap);
		addCurrentOrderTokens(hashMap);
		return hashMap;
	}

	protected void addCurrentOrderTokens(HashMap<String, Long> hashMap) throws BlockStoreException {
		// Adds the token values of open orders to the hashMap
		List<OrderRecord> orders = store.getAllOpenOrdersSorted(null, null);
		for (OrderRecord o : orders) {
			log.debug(o.toString());
			String tokenId = o.getOfferTokenid();
			if (!hashMap.containsKey(tokenId))
				hashMap.put(tokenId, 0L);
			hashMap.put(tokenId, hashMap.get(tokenId) + o.getOfferValue());
		}
	}

	protected void addCurrentUTXOTokens(HashMap<String, Long> hashMap) throws BlockStoreException {
		// Adds the token values of open UTXOs to the hashMap
		List<UTXO> utxos = store.getAllAvailableUTXOsSorted();
		for (UTXO o : utxos) {
			String tokenId = Utils.HEX.encode(o.getValue().getTokenid());
			if (!hashMap.containsKey(tokenId))
				hashMap.put(tokenId, 0L);
			hashMap.put(tokenId, hashMap.get(tokenId) + o.getValue().getValue().longValue());
		}
	}

	protected void showOrders() throws BlockStoreException {
		// Snapshot current state
		List<OrderRecord> allOrdersSorted = store.getAllOpenOrdersSorted(null, null);
		for (OrderRecord o : allOrdersSorted) {
			log.debug(o.toString());
		}
	}

	protected void checkAllOpenOrders(int ordersize) throws BlockStoreException {
		// Snapshot current state
		List<OrderRecord> allOpenOrdersSorted = store.getAllOpenOrdersSorted(null, null);
		for (OrderRecord o : allOpenOrdersSorted)
			log.debug(o.toString());
		assertTrue(allOpenOrdersSorted.size() == ordersize);

	}

	protected void readdConfirmedBlocksAndAssertDeterministicExecution(List<Block> addedBlocks)
			throws BlockStoreException, JsonParseException, JsonMappingException, IOException, InterruptedException,
			ExecutionException {
		// Snapshot current state

		List<OrderRecord> allOrdersSorted = store.getAllOpenOrdersSorted(null, null);
		List<UTXO> allUTXOsSorted = store.getAllAvailableUTXOsSorted();
		// Redo and assert snapshot equal to new state
		resetStore();
		for (Block b : addedBlocks) {
			if (b != null)
				add(b, true, true, store);
		}

		List<OrderRecord> allOrdersSorted2 = store.getAllOpenOrdersSorted(null, null);
		List<UTXO> allUTXOsSorted2 = store.getAllAvailableUTXOsSorted();
		assertEquals(allOrdersSorted.toString(), allOrdersSorted2.toString());
		assertTrue(Sets.difference(Sets.newHashSet(allUTXOsSorted), Sets.newHashSet(allUTXOsSorted2)).isEmpty());
		assertTrue(Sets.difference(Sets.newHashSet(allUTXOsSorted2), Sets.newHashSet(allUTXOsSorted)).isEmpty());
		// assertEquals(allUTXOsSorted.toString(), allUTXOsSorted2.toString());
	}

	protected Sha256Hash getRandomSha256Hash() {
		byte[] rawHashBytes = new byte[32];
		new Random().nextBytes(rawHashBytes);
		Sha256Hash sha256Hash = Sha256Hash.wrap(rawHashBytes);
		return sha256Hash;
	}

	protected Block createAndAddNextBlock(Block b1, Block b2) throws VerificationException, BlockStoreException {
		Block block = UtilsTest.createBlock(networkParameters, b1, b2);
		this.blockGraph.addBlock(block, true, store);
		return block;
	}

	protected Block createAndAddNextBlockWithTransaction(Block b1, Block b2, Transaction prevOut, boolean mcmc)
			throws VerificationException, BlockStoreException, JsonParseException, JsonMappingException, IOException,
			UTXOProviderException, InsufficientMoneyException, InterruptedException, ExecutionException {
		Block block1 = UtilsTest.createBlock(networkParameters, b1, b2);
		block1.addTransaction(prevOut);
		// block1.addTransaction(wallet.feeTransaction(null));
		block1 = adjustSolve(block1);
		this.blockGraph.addBlock(block1, true, store);
		if (mcmc)
			mcmcServiceUpdate();
		return block1;
	}

	protected Block createAndAddNextBlockWithTransaction(Block b1, Block b2, Transaction prevOut)
			throws Exception {

		return createAndAddNextBlockWithTransaction(b1, b2, prevOut, true);
	}

	public Block adjustSolve(Block block) throws IOException, JsonParseException, JsonMappingException {
		// save block
		byte[] resp = OkHttp3Util.post(contextRoot + ReqCmd.adjustHeight.name(), block.bitcoinSerialize());
		@SuppressWarnings("unchecked")
		HashMap<String, Object> result = Json.jsonmapper().readValue(resp, HashMap.class);
		String dataHex = (String) result.get("dataHex");

		Block adjust = networkParameters.getDefaultSerializer().makeBlock(Utils.HEX.decode(dataHex));
		return adjust;
	}

	protected Transaction createTestTransaction() throws Exception {
		PQKey walletKey = wallet.walletKeys(null).get(0);
		List<UTXO> outputs = getBalance(false, walletKey);
		UTXO output = getLargeUTXO(outputs);
		// Debug: verify the UTXO script matches what we expect
		Script outputScript = output.getScript();
		assert outputScript != null : "UTXO script is null";
		assert outputScript.isSentToAddress() : "UTXO script is not P2PKH: " + outputScript;
		TransactionOutput spendableOutput = new FreeStandingTransactionOutput(this.networkParameters, output);
		Coin amount = Coin.valueOf(2, NetworkParameters.BIGTANGLE_TOKENID);
		Transaction tx = new Transaction(networkParameters);
		tx.setVersion(PQConstants.TX_PQ_VERSION);
		tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, amount, walletKey));
		tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx,
				spendableOutput.getValue().subtract(amount).subtract(Coin.FEE_DEFAULT), walletKey));
		TransactionInput input = tx.addInput(output.getBlockHash(), spendableOutput);
		input.getOutpoint().connectedOutput = spendableOutput;
		Sha256Hash sighash = tx.hashForSignature(0, spendableOutput.getScriptBytes(), Transaction.SigHash.ALL, false);

		SignatureBundle sigBundle = walletKey.sign(sighash);
		Script inputScript = ScriptBuilder.createInputScriptForPQ(sigBundle, walletKey);
		input.setScriptSig(inputScript);
		return tx;
	}

	protected UTXO getLargeUTXO(List<UTXO> outputs) {
		UTXO a = outputs.get(0);
		for (UTXO b : outputs) {
			if (b.getValue().isGreaterThan(a.getValue())) {
				a = b;
			}
		}
		return a;
	}

	protected List<UTXO> getBalance() throws Exception {
		return getBalance(false);
	}

	// get balance for the walletKeys
	protected List<UTXO> getBalance(boolean withZero) throws Exception {
		return getBalance(withZero, wallet.walletKeys(null));
	}

	protected UTXO getBalance(String tokenid, boolean withZero, List<? extends Key> keys) throws Exception {
		List<UTXO> ulist = getBalance(withZero, keys);

		for (UTXO u : ulist) {
			if (tokenid.equals(u.getTokenId())) {
				return u;
			}
		}

		throw new RuntimeException();
	}

	// get balance for the walletKeys
	protected List<UTXO> getBalance(boolean withZero, List<? extends Key> keys) throws Exception {
		List<UTXO> listUTXO = new ArrayList<UTXO>();
		List<String> keyStrHex000 = new ArrayList<String>();

		for (Key ecKey : keys) {
			// keyStrHex000.add(ecKey.toAddress(networkParameters).toHex());
			keyStrHex000.add(Utils.HEX.encode(ecKey.getPubKeyHash()));
		}
		byte[] response = OkHttp3Util.post(contextRoot + ReqCmd.getBalances.name(),
				Json.jsonmapper().writeValueAsString(keyStrHex000).getBytes());

		GetBalancesResponse getBalancesResponse = Json.jsonmapper().readValue(response, GetBalancesResponse.class);

		// byte[] response = mvcResult.getResponse().getContentAsString();
		for (UTXO utxo : getBalancesResponse.getOutputs()) {
			if (withZero) {
				listUTXO.add(utxo);
			} else if (utxo.getValue().getValue().signum() > 0) {
				listUTXO.add(utxo);
			}
		}

		return listUTXO;
	}

	protected List<Coin> getBalanceAccount(boolean withZero, List<? extends Key> keys) throws Exception {
		List<Coin> listCoin = new ArrayList<Coin>();
		List<String> keyStrHex000 = new ArrayList<String>();

		for (Key ecKey : keys) {
			// keyStrHex000.add(ecKey.toAddress(networkParameters).toHex());
			keyStrHex000.add(Utils.HEX.encode(ecKey.getPubKeyHash()));
		}
		byte[] response = OkHttp3Util.post(contextRoot + ReqCmd.getAccountBalances.name(),
				Json.jsonmapper().writeValueAsString(keyStrHex000).getBytes());

		GetBalancesResponse getBalancesResponse = Json.jsonmapper().readValue(response, GetBalancesResponse.class);

		// byte[] response = mvcResult.getResponse().getContentAsString();
		listCoin.addAll(getBalancesResponse.getBalance());
		for (Coin coin : listCoin) {
			log.debug("coin:" + coin.toString());
		}
		return listCoin;
	}

	// get balance for the walletKeys
	protected List<UTXO> getBalance(String address) throws Exception {
		List<UTXO> listUTXO = new ArrayList<UTXO>();
		List<String> keyStrHex000 = new ArrayList<String>();

		keyStrHex000.add(Utils.HEX.encode(Address.fromBase58(networkParameters, address).getHash160()));
		byte[] response = OkHttp3Util.post(contextRoot + ReqCmd.getBalances.name(),
				Json.jsonmapper().writeValueAsString(keyStrHex000).getBytes());

		GetBalancesResponse getBalancesResponse = Json.jsonmapper().readValue(response, GetBalancesResponse.class);

		for (UTXO utxo : getBalancesResponse.getOutputs()) {
			listUTXO.add(utxo);
		}

		return listUTXO;
	}

	protected List<UTXO> getBalance(boolean withZero, Key ecKey) throws Exception {
		List<Key> keys = new ArrayList<Key>();
		keys.add(ecKey);
		return getBalance(withZero, keys);
	}

	protected Block testCreateToken(PQKey outKey, String tokennameName, List<Block> blocksAddedAll)
			throws JsonProcessingException, Exception {
		return testCreateToken(outKey, tokennameName,
				UtilGeneseBlock.createGenesis(networkParameters).getHashAsString(),
				blocksAddedAll);
	}

	protected Block testCreateToken(PQKey outKey, String tokennameName) throws JsonProcessingException, Exception {
		return testCreateToken(outKey, tokennameName,
				UtilGeneseBlock.createGenesis(networkParameters).getHashAsString(), null);
	}

	protected Block testCreateToken(PQKey outKey, String tokennameName, String domainpre, List<Block> blocksAddedAll)
			throws JsonProcessingException, Exception {
		return testCreateToken(outKey, tokennameName, domainpre, 77777L, blocksAddedAll);
	}

	protected Block testCreateToken(PQKey outKey, String tokennameName, String domainpre, Long amountgiven,
			List<Block> blocksAddedAll) throws JsonProcessingException, Exception {
		// PQKey outKey = walletKeys.get(0);
		byte[] pubKey = outKey.getPubKey();
		// Use SHA-256 hash of pubkey as token ID to keep it within varchar(1024)
		byte[] tokenIdBytes = Sha256Hash.hash(pubKey);
		TokenInfo tokenInfo = new TokenInfo();

		String tokenid = Utils.HEX.encode(tokenIdBytes);

		Coin basecoin = Coin.valueOf(amountgiven, tokenIdBytes);
		BigInteger amount = basecoin.getValue();

		Token token = Token.buildSimpleTokenInfo(true, null, tokenid, tokennameName, "", 1, 0, amount, true, 0,
				domainpre);

		tokenInfo.setToken(token);

		// add MultiSignAddress item
		tokenInfo.getMultiSignAddresses().add(new MultiSignAddress(token.getTokenid(), "", outKey.getPublicKeyAsHex()));

		List<MultiSignAddress> multiSignAddresses = tokenInfo.getMultiSignAddresses();
		PermissionedAddressesResponse permissionedAddressesResponse = this
				.getPrevTokenMultiSignAddressList(tokenInfo.getToken());
		if (permissionedAddressesResponse != null && permissionedAddressesResponse.getMultiSignAddresses() != null
				&& !permissionedAddressesResponse.getMultiSignAddresses().isEmpty()) {
			for (MultiSignAddress multiSignAddress : permissionedAddressesResponse.getMultiSignAddresses()) {
				final String pubKeyHex = multiSignAddress.getPubKeyHex();
				multiSignAddresses.add(new MultiSignAddress(tokenid, "", pubKeyHex, 0));
			}
		}

		Block b = this.saveToken(tokenInfo, basecoin, outKey, null);
		if (blocksAddedAll != null)
			blocksAddedAll.add(b);

		Block re = this.pullBlockDoMultiSign(tokenid, outKey, aesKey);
		if (blocksAddedAll != null)
			blocksAddedAll.add(re);
		return re != null ? re : b;
	}

	public Block saveToken(TokenInfo tokenInfo, Coin basecoin, PQKey ownerKey, KeyParameter aesKey) throws Exception {
		// Ensure tips queue is updated before wallet operations
		// mcmcService.calcNewBlockPrototype(store);
		return wallet.saveToken(tokenInfo, basecoin, ownerKey, aesKey, ownerKey.getPubKey(), new MemoInfo("coinbase"));
	}

	protected void checkResponse(byte[] resp) throws JsonParseException, JsonMappingException, IOException {
		checkResponse(resp, 0);
	}

	protected void checkResponse(byte[] resp, int code) throws JsonParseException, JsonMappingException, IOException {
		@SuppressWarnings("unchecked")
		HashMap<String, Object> result2 = Json.jsonmapper().readValue(resp, HashMap.class);
		int error = (Integer) result2.get("errorcode");
		assertTrue(error == code);
	}

	protected void checkBalance(Coin coin, Key ecKey) throws Exception {
		ArrayList<Key> a = new ArrayList<Key>();
		a.add(ecKey);
		checkBalance(coin, a);
	}

	protected void checkBalance(Coin coin, List<? extends Key> a) throws Exception {
		List<UTXO> ulist = getBalance(false, a);
		UTXO myutxo = null;
		for (UTXO u : ulist) {
			if (coin.getTokenHex().equals(u.getTokenId()) && coin.getValue().equals(u.getValue().getValue())) {
				myutxo = u;
				break;
			}
		}
		assertTrue(myutxo != null);
		assertTrue(myutxo.getAddress() != null && !myutxo.getAddress().isEmpty());
		log.debug(myutxo.toString());
	}

	protected void checkBalanceSum(Coin coin, Key a) throws Exception {
		List<Key> keys = new ArrayList<>();
		keys.add(a);
		checkBalanceSum(coin, keys);
	}

	protected void checkBalanceSum(Coin coin, List<? extends Key> a) throws Exception {
		List<UTXO> ulist = getBalance(false, a);

		Coin sum = new Coin(0, coin.getTokenid());
		for (UTXO u : ulist) {
			if (coin.getTokenHex().equals(u.getTokenId())) {
				sum = sum.add(u.getValue());

			}
		}
		if (coin.getValue().compareTo(sum.getValue()) != 0) {
			log.error(" expected: " + coin + " got: " + sum);
		}
		assertTrue(coin.getValue().compareTo(sum.getValue()) == 0, coin + " != " + sum);

	}

	// create a token with multi sign
	protected void testCreateMultiSigToken(List<PQKey> keys, TokenInfo tokenInfo)
			throws JsonProcessingException, Exception {
		// First issuance cannot be multisign but instead needs the signature of
		// the token id
		// Hence we first create a normal token with multiple permissioned, then
		// we can issue via multisign

		String tokenid = createFirstMultisignToken(keys, tokenInfo);

		makeRewardBlock();

		BigInteger amount = new BigInteger("200000");
		Coin basecoin = new Coin(amount, tokenid);

		// TokenInfo tokenInfo = new TokenInfo();

		HashMap<String, String> requestParam00 = new HashMap<String, String>();
		requestParam00.put("tokenid", tokenid);
		byte[] resp2 = OkHttp3Util.postString(contextRoot + ReqCmd.getTokenIndex.name(),
				Json.jsonmapper().writeValueAsString(requestParam00));

		TokenIndexResponse tokenIndexResponse = Json.jsonmapper().readValue(resp2, TokenIndexResponse.class);
		long tokenindex_ = tokenIndexResponse.getTokenindex();
		;

		Token tokens = Token.buildSimpleTokenInfo(true, tokenIndexResponse.getBlockhash(), tokenid, "test", "test", 3,
				tokenindex_, amount, false, 0, UtilGeneseBlock.createGenesis(networkParameters).getHashAsString());
		KeyValue kv = new KeyValue();
		kv.setKey("testkey");
		kv.setKey("testvalue");
		tokens.addKeyvalue(kv);

		tokenInfo.setToken(tokens);

		PQKey key1 = keys.get(1);
		tokenInfo.getMultiSignAddresses().add(new MultiSignAddress(tokenid, "", key1.getPublicKeyAsHex()));

		PQKey key2 = keys.get(2);
		tokenInfo.getMultiSignAddresses().add(new MultiSignAddress(tokenid, "", key2.getPublicKeyAsHex()));

		List<MultiSignAddress> multiSignAddresses = tokenInfo.getMultiSignAddresses();
		PermissionedAddressesResponse permissionedAddressesResponse = this
				.getPrevTokenMultiSignAddressList(tokenInfo.getToken());
		if (permissionedAddressesResponse != null && permissionedAddressesResponse.getMultiSignAddresses() != null
				&& !permissionedAddressesResponse.getMultiSignAddresses().isEmpty()) {
			for (MultiSignAddress multiSignAddress : permissionedAddressesResponse.getMultiSignAddresses()) {
				final String pubKeyHex = multiSignAddress.getPubKeyHex();
				multiSignAddresses.add(new MultiSignAddress(tokenid, "", pubKeyHex));
			}
		}

		mcmcService.update(store);
		Block tipP = cacheBlockPrototypeService.getBlockPrototype(store);
		Block prev = store.get(tipP.getPrevBlockHash());
		Block prevBranch = store.get(tipP.getPrevBranchBlockHash());
		// The MCMC prototype's predecessor tips may not be persisted yet (they
		// are queued prototypes, not saved blocks), so store.get can return null.
		// Fall back to genesis, which is always present, to keep the token block
		// buildable (matches the StakeService approach for STAKE blocks).
		if (prev == null) {
			prev = UtilGeneseBlock.createGenesis(networkParameters);
		}
		if (prevBranch == null) {
			prevBranch = prev;
		}
		Block block = Block.createBlock(networkParameters, prev, prevBranch);
		block.setBlockType(BlockType.BLOCKTYPE_TOKEN_CREATION);
		block.addCoinbaseTransaction(keys.get(2).getPubKey(), basecoin, tokenInfo, new MemoInfo("coinbase"));
		block = adjustSolve(block);

		log.debug("block hash : " + block.getHashAsString());

		// save block, but no signature and is not saved as block, but in a
		// table for signs
		OkHttp3Util.post(contextRoot + ReqCmd.signToken.name(), block.bitcoinSerialize());

		List<PQKey> ecKeys = new ArrayList<PQKey>();
		ecKeys.add(key1);
		ecKeys.add(key2);

		for (PQKey ecKey : ecKeys) {
			HashMap<String, Object> requestParam0 = new HashMap<String, Object>();
			requestParam0.put("address", ecKey.toAddress(networkParameters).toHex());
			byte[] resp = OkHttp3Util.postString(contextRoot + ReqCmd.getTokenSignByAddress.name(),
					Json.jsonmapper().writeValueAsString(requestParam0));
			System.out.println(resp);

			MultiSignResponse multiSignResponse = Json.jsonmapper().readValue(resp, MultiSignResponse.class);

			if (multiSignResponse.getMultiSigns().isEmpty())
				continue;

			String blockhashHex = multiSignResponse.getMultiSigns().get((int) tokenindex_).getBlockhashHex();
			byte[] payloadBytes = Utils.HEX.decode(blockhashHex);

			Block block0 = networkParameters.getDefaultSerializer().makeBlock(payloadBytes);
			Transaction transaction = block0.getTransactions().get(0);

			List<MultiSignBy> multiSignBies = null;
			if (transaction.getDataSignature() == null) {
				multiSignBies = new ArrayList<MultiSignBy>();
			} else {
				MultiSignByRequest multiSignByRequest = Json.jsonmapper().readValue(transaction.getDataSignature(),
						MultiSignByRequest.class);
				multiSignBies = multiSignByRequest.getMultiSignBies();
			}
			Sha256Hash sighash = transaction.getHash();
			SignatureBundle party1Signature = ecKey.sign(sighash);
			byte[] buf1 = party1Signature.serialize();

			MultiSignBy multiSignBy0 = new MultiSignBy();
			multiSignBy0.setTokenid(tokenid);
			multiSignBy0.setTokenindex(tokenindex_);
			multiSignBy0.setAddress(ecKey.toAddress(networkParameters).toHex());
			multiSignBy0.setPublickey(Utils.HEX.encode(ecKey.getPubKey()));
			multiSignBy0.setSignature(Utils.HEX.encode(buf1));
			multiSignBies.add(multiSignBy0);
			MultiSignByRequest multiSignByRequest = MultiSignByRequest.create(multiSignBies);
			transaction.setDataSignature(Json.jsonmapper().writeValueAsBytes(multiSignByRequest));
			checkResponse(OkHttp3Util.post(contextRoot + ReqCmd.signToken.name(), block0.bitcoinSerialize()));

		}

		checkBalance(basecoin, key1);
	}

	private String createFirstMultisignToken(List<PQKey> keys, TokenInfo tokenInfo)
			throws Exception, JsonProcessingException, IOException, JsonParseException, JsonMappingException {
		String tokenid = keys.get(1).getPublicKeyAsHex();

		Coin basecoin = MonetaryFormat.FIAT.noCode().parse("678900000");

		// TokenInfo tokenInfo = new TokenInfo();

		HashMap<String, String> requestParam00 = new HashMap<String, String>();
		requestParam00.put("tokenid", tokenid);
		byte[] resp2 = OkHttp3Util.postString(contextRoot + ReqCmd.getTokenIndex.name(),
				Json.jsonmapper().writeValueAsString(requestParam00));

		TokenIndexResponse tokenIndexResponse = Json.jsonmapper().readValue(resp2, TokenIndexResponse.class);
		long tokenindex_ = tokenIndexResponse.getTokenindex();
		Sha256Hash prevblockhash = tokenIndexResponse.getBlockhash();

		Token tokens = Token.buildSimpleTokenInfo(true, prevblockhash, tokenid, "test", "test", 3, tokenindex_,
				basecoin.getValue(), false, 0, UtilGeneseBlock.createGenesis(networkParameters).getHashAsString());
		tokenInfo.setToken(tokens);

		PQKey key1 = keys.get(1);
		tokenInfo.getMultiSignAddresses().add(new MultiSignAddress(tokenid, "", key1.getPublicKeyAsHex()));

		PQKey key2 = keys.get(2);
		tokenInfo.getMultiSignAddresses().add(new MultiSignAddress(tokenid, "", key2.getPublicKeyAsHex()));

		List<MultiSignAddress> multiSignAddresses = tokenInfo.getMultiSignAddresses();
		PermissionedAddressesResponse permissionedAddressesResponse = this
				.getPrevTokenMultiSignAddressList(tokenInfo.getToken());
		if (permissionedAddressesResponse != null && permissionedAddressesResponse.getMultiSignAddresses() != null
				&& !permissionedAddressesResponse.getMultiSignAddresses().isEmpty()) {
			for (MultiSignAddress multiSignAddress : permissionedAddressesResponse.getMultiSignAddresses()) {
				final String pubKeyHex = multiSignAddress.getPubKeyHex();
				multiSignAddresses.add(new MultiSignAddress(tokenid, "", pubKeyHex));
			}
		}

		this.saveToken(tokenInfo, basecoin, keys.get(1), null);
		return tokenid;
	}

	public Block saveTokenUnitTest(TokenInfo tokenInfo, Coin basecoin, PQKey outKey, KeyParameter aesKey)
			throws Exception {
		return saveTokenUnitTest(tokenInfo, basecoin, outKey, aesKey, null);
	}

	// for unit tests
	public Block saveTokenUnitTest(TokenInfo tokenInfo, Coin basecoin, PQKey outKey, KeyParameter aesKey,
			List<Block> addedBlocks) throws Exception {

		tokenInfo.getToken().setTokenname(UUIDUtil.randomUUID());
		return saveTokenUnitTest(tokenInfo, basecoin, outKey, aesKey, null, null, addedBlocks, true);
	}

	public Block saveTokenUnitTestWithTokenname(TokenInfo tokenInfo, Coin basecoin, PQKey outKey, KeyParameter aesKey)
			throws Exception {
		return saveTokenUnitTestWithTokenname(tokenInfo, basecoin, outKey, aesKey, null);
	}

	public Block saveTokenUnitTestWithTokenname(TokenInfo tokenInfo, Coin basecoin, PQKey outKey, KeyParameter aesKey,
			List<Block> addedBlocks) throws Exception {
		return saveTokenUnitTest(tokenInfo, basecoin, outKey, aesKey, null, null, addedBlocks, true);
	}

	public Block saveTokenUnitTestWithTokenname(TokenInfo tokenInfo, Coin basecoin, PQKey outKey, KeyParameter aesKey,
			List<Block> addedBlocks, boolean feepay) throws Exception {
		return saveTokenUnitTest(tokenInfo, basecoin, outKey, aesKey, null, null, addedBlocks, feepay);
	}

	public Block saveTokenUnitTest(TokenInfo tokenInfo, Coin basecoin, PQKey outKey, KeyParameter aesKey,
			Block overrideHash1, Block overrideHash2, List<Block> addedBlocks, boolean feepay)
			throws IOException, Exception {
		if (feepay)
			payBigTo(outKey, Coin.FEE_DEFAULT.getValue(), addedBlocks);
		Block block = makeTokenUnitTest(tokenInfo, basecoin, outKey, aesKey, overrideHash1, overrideHash2);
		OkHttp3Util.post(contextRoot + ReqCmd.signToken.name(), block.bitcoinSerialize());

		PermissionedAddressesResponse permissionedAddressesResponse = this
				.getPrevTokenMultiSignAddressList(tokenInfo.getToken());
		String tokenid = tokenInfo.getToken().getTokenid();
		if (permissionedAddressesResponse != null && permissionedAddressesResponse.getMultiSignAddresses() != null
				&& !permissionedAddressesResponse.getMultiSignAddresses().isEmpty()) {
			MultiSignAddress multiSignAddress = permissionedAddressesResponse.getMultiSignAddresses().get(0);
		}

		pullBlockDoMultiSign(tokenid, outKey, aesKey);
		// Sign with genesis domain key to satisfy checkDomainPermission
		pullBlockDoMultiSign(tokenid, wallet.walletKeys().get(0), aesKey);

		return block;
	}

	public Block makeTokenUnitTest(TokenInfo tokenInfo, Coin basecoin, PQKey outKey, KeyParameter aesKey)
			throws JsonProcessingException, IOException, Exception {
		return makeTokenUnitTest(tokenInfo, basecoin, outKey, aesKey, null, null);
	}

	public Block makeTokenUnitTest(TokenInfo tokenInfo, Coin basecoin, PQKey outKey, KeyParameter aesKey,
			Block overrideHash1, Block overrideHash2) throws JsonProcessingException, IOException, Exception {

		final String tokenid = tokenInfo.getToken().getTokenid();
		List<MultiSignAddress> multiSignAddresses = tokenInfo.getMultiSignAddresses();
		PermissionedAddressesResponse permissionedAddressesResponse = this
				.getPrevTokenMultiSignAddressList(tokenInfo.getToken());
		if (permissionedAddressesResponse != null && permissionedAddressesResponse.getMultiSignAddresses() != null
				&& !permissionedAddressesResponse.getMultiSignAddresses().isEmpty()) {
			if (Utils.isBlank(tokenInfo.getToken().getDomainName())) {
				tokenInfo.getToken().setDomainName(permissionedAddressesResponse.getDomainName());
			}
			for (MultiSignAddress multiSignAddress : permissionedAddressesResponse.getMultiSignAddresses()) {
				final String pubKeyHex = multiSignAddress.getPubKeyHex();
				multiSignAddresses.add(new MultiSignAddress(tokenid, "", pubKeyHex, 0));
			}
		}

		mcmcService.update(store);
		Block tipP = cacheBlockPrototypeService.getBlockPrototype(store);
		Block prev = store.get(tipP.getPrevBlockHash());
		Block prevBranch = store.get(tipP.getPrevBranchBlockHash());
		// The MCMC prototype's predecessor tips may not be persisted yet (they
		// are queued prototypes, not saved blocks), so store.get can return null.
		// Fall back to genesis, which is always present, to keep the token block
		// buildable (matches the StakeService approach for STAKE blocks).
		if (prev == null) {
			prev = UtilGeneseBlock.createGenesis(networkParameters);
		}
		if (prevBranch == null) {
			prevBranch = prev;
		}
		Block block = Block.createBlock(networkParameters, prev, prevBranch);
		block.setBlockType(BlockType.BLOCKTYPE_TOKEN_CREATION);

		if (overrideHash1 != null && overrideHash2 != null) {
			block.setPrevBlockHash(overrideHash1.getHash());
			block.setPrevBranchBlockHash(overrideHash2.getHash());
			block.setHeight(Math.max(overrideHash2.getHeight(), overrideHash1.getHeight()) + 1);
		}

		block.addCoinbaseTransaction(outKey.getPubKey(), basecoin, tokenInfo, new MemoInfo("coinbase"));

		Transaction transaction = block.getTransactions().get(0);

		Sha256Hash sighash = transaction.getHash();

		List<MultiSignBy> multiSignBies = new ArrayList<MultiSignBy>();

		SignatureBundle party1Signature = outKey.sign(sighash, aesKey);
		byte[] buf1 = party1Signature.serialize();
		MultiSignBy multiSignBy0 = new MultiSignBy();
		multiSignBy0.setTokenid(tokenInfo.getToken().getTokenid().trim());
		multiSignBy0.setTokenindex(0);
		multiSignBy0.setAddress(outKey.toAddress(networkParameters).toHex());
		multiSignBy0.setPublickey(Utils.HEX.encode(outKey.getPubKey()));
		multiSignBy0.setSignature(Utils.HEX.encode(buf1));
		multiSignBies.add(multiSignBy0);

		PQKey genesiskey = PQKey.createNew();
		SignatureBundle party2Signature = genesiskey.sign(sighash, aesKey);
		byte[] buf2 = party2Signature.serialize();
		multiSignBy0 = new MultiSignBy();
		multiSignBy0.setTokenid(tokenInfo.getToken().getTokenid().trim());
		multiSignBy0.setTokenindex(0);
		multiSignBy0.setAddress(genesiskey.toAddress(networkParameters).toHex());
		multiSignBy0.setPublickey(Utils.HEX.encode(genesiskey.getPubKey()));
		multiSignBy0.setSignature(Utils.HEX.encode(buf2));
		multiSignBies.add(multiSignBy0);

		MultiSignByRequest multiSignByRequest = MultiSignByRequest.create(multiSignBies);
		transaction.setDataSignature(Json.jsonmapper().writeValueAsBytes(multiSignByRequest));

		// add fee
		Wallet w = Wallet.fromKeys(networkParameters, outKey, contextRoot);
		block.addTransaction(w.feeTransaction(aesKey));
		// save block
		block = adjustSolve(block);
		//

		return block;
	}

	public TokenIndexResponse getServerCalTokenIndex(String tokenid) throws Exception {
		HashMap<String, String> requestParam = new HashMap<String, String>();
		requestParam.put("tokenid", tokenid);
		byte[] resp = OkHttp3Util.postString(contextRoot + ReqCmd.getTokenIndex.name(),
				Json.jsonmapper().writeValueAsString(requestParam));
		TokenIndexResponse tokenIndexResponse = Json.jsonmapper().readValue(resp, TokenIndexResponse.class);
		return tokenIndexResponse;
	}

	public Block pullBlockDoMultiSign(final String tokenid, PQKey outKey, KeyParameter aesKey) throws Exception {
		return timed("pullBlockDoMultiSign", () -> {
			HashMap<String, Object> requestParam = new HashMap<String, Object>();

			String address = outKey.toAddress(networkParameters).toBase58();
			requestParam.put("address", address);
			requestParam.put("tokenid", tokenid);

			byte[] resp = OkHttp3Util.postString(contextRoot + ReqCmd.getTokenSignByAddress.name(),
					Json.jsonmapper().writeValueAsString(requestParam));

			MultiSignResponse multiSignResponse = Json.jsonmapper().readValue(resp, MultiSignResponse.class);
			if (multiSignResponse.getMultiSigns().isEmpty())
				return null;
			MultiSign multiSign = multiSignResponse.getMultiSigns().get(0);

			byte[] payloadBytes = Utils.HEX.decode((String) multiSign.getBlockhashHex());
			Block block0 = networkParameters.getDefaultSerializer().makeBlock(payloadBytes);
			Transaction transaction = block0.getTransactions().get(0);

			List<MultiSignBy> multiSignBies = null;
			if (transaction.getDataSignature() == null) {
				multiSignBies = new ArrayList<MultiSignBy>();
			} else {
				MultiSignByRequest multiSignByRequest = Json.jsonmapper().readValue(transaction.getDataSignature(),
						MultiSignByRequest.class);
				multiSignBies = multiSignByRequest.getMultiSignBies();
			}
			Sha256Hash sighash = transaction.getHash();
			SignatureBundle party1Signature = outKey.sign(sighash, aesKey);
			byte[] buf1 = party1Signature.serialize();

			MultiSignBy multiSignBy0 = new MultiSignBy();

			multiSignBy0.setTokenid(multiSign.getTokenid());
			multiSignBy0.setTokenindex(multiSign.getTokenindex());
			multiSignBy0.setAddress(outKey.toAddress(networkParameters).toHex());
			multiSignBy0.setPublickey(Utils.HEX.encode(outKey.getPubKey()));
			multiSignBy0.setSignature(Utils.HEX.encode(buf1));
			multiSignBies.add(multiSignBy0);
			MultiSignByRequest multiSignByRequest = MultiSignByRequest.create(multiSignBies);
			transaction.setDataSignature(Json.jsonmapper().writeValueAsBytes(multiSignByRequest));
			OkHttp3Util.post(contextRoot + ReqCmd.signToken.name(), block0.bitcoinSerialize());
			return block0;
		});
	}

	public PermissionedAddressesResponse getPrevTokenMultiSignAddressList(Token token) throws Exception {
		HashMap<String, String> requestParam = new HashMap<String, String>();
		requestParam.put("domainNameBlockHash", token.getDomainNameBlockHash());
		byte[] resp = OkHttp3Util.postString(contextRoot + ReqCmd.getTokenPermissionedAddresses.name(),
				Json.jsonmapper().writeValueAsString(requestParam));
		PermissionedAddressesResponse permissionedAddressesResponse = Json.jsonmapper().readValue(resp,
				PermissionedAddressesResponse.class);
		return permissionedAddressesResponse;
	}

	public Block makeRewardBlock(Sha256Hash prevHash, Sha256Hash prevTrunk, Sha256Hash prevBranch) throws Exception {
		return timed("makeRewardBlock", () -> {
			BlockWrap trunkWrap = blockService.getBlockWrap(prevTrunk, store);
			BlockWrap branchWrap = blockService.getBlockWrap(prevBranch, store);
			if (trunkWrap == null || branchWrap == null) return null;
			Block block = rewardService.createMiningRewardBlock(prevHash, trunkWrap, branchWrap, false, store);
			if (block != null) {
				blockSaveService.saveBlock(block, store);
				blockGraph.updateChain(false);
			}
			return block;
		});
	}

	public void send() throws JsonProcessingException, Exception {

		// Ensure tips queue is populated before getting tip
		try {
			mcmcService.update(store);
		} catch (Exception e) {
			// If update fails, continue anyway
		}

		HashMap<String, String> requestParam = new HashMap<String, String>();
		Block rollingBlock = fetchTipSkeleton();

		OkHttp3Util.post(contextRoot + ReqCmd.batchBlock.name(), rollingBlock.bitcoinSerialize());

	}

	private List<BlockEvaluationDisplay> getBlockInfos() throws Exception {

		String lastestAmount = "200";
		Map<String, Object> requestParam = new HashMap<String, Object>();

		requestParam.put("lastestAmount", lastestAmount);
		byte[] response = OkHttp3Util.postString(contextRoot + "/" + ReqCmd.findBlockEvaluation.name(),
				Json.jsonmapper().writeValueAsString(requestParam));
		GetBlockEvaluationsResponse getBlockEvaluationsResponse = Json.jsonmapper().readValue(response,
				GetBlockEvaluationsResponse.class);
		return getBlockEvaluationsResponse.getEvaluations();
	}

	public Block createToken(PQKey key, String tokename, int decimals, String domainname, String description,
			BigInteger amount, boolean increment, TokenKeyValues tokenKeyValues, int tokentype, String tokenid,
			Wallet w) throws Exception {
		w.importKey(key);
		Token token = Token.buildSimpleTokenInfo(true, Sha256Hash.ZERO_HASH, tokenid, tokename, description, 1, 0,
				amount, !increment, decimals, "");
		token.setTokenKeyValues(tokenKeyValues);
		token.setTokentype(tokentype);
		List<MultiSignAddress> addresses = new ArrayList<MultiSignAddress>();
		addresses.add(new MultiSignAddress(tokenid, "", key.getPublicKeyAsHex()));
		return createToken(key, domainname, increment, token, addresses, w);

	}

	public Block createToken(PQKey key, String domainname, boolean increment, Token token,
			List<MultiSignAddress> addresses, Wallet w) throws Exception {
		return w.createToken(key, domainname, increment, token, addresses, key.getPubKey(), new MemoInfo("coinbase"));
	}

	public Block createToken(PQKey key, String tokename, int decimals, String domainname, String description,
			BigInteger amount, boolean increment, TokenKeyValues tokenKeyValues, int tokentype, String tokenid,
			Wallet w, byte[] pubkeyTo, MemoInfo memoInfo) throws Exception {

		Token token = Token.buildSimpleTokenInfo(true, Sha256Hash.ZERO_HASH, tokenid, tokename, description, 1, 0,
				amount, !increment, decimals, "");
		token.setTokenKeyValues(tokenKeyValues);
		token.setTokentype(tokentype);
		List<MultiSignAddress> addresses = new ArrayList<MultiSignAddress>();
		addresses.add(new MultiSignAddress(tokenid, "", key.getPublicKeyAsHex()));
		return w.createToken(key, domainname, increment, token, addresses, pubkeyTo, memoInfo);

	}

	public void mcmcServiceUpdate() throws InterruptedException, ExecutionException, BlockStoreException {
		mcmcService.update(store);
		blockGraph.confirmDo(store);
	}

	public void mcmc() throws JsonProcessingException, InterruptedException, ExecutionException, BlockStoreException {
		mcmcServiceUpdate();
	}

	public BlockWrap defaultBlockWrap(Block block) throws Exception {
		return new BlockWrap(block, BlockEvaluation.buildInitial(block), networkParameters);
	}

	public BlockEvaluation getBlockEvaluation(Sha256Hash hash, BlockStoreInterface store) throws BlockStoreException {
		return store.getBlockWrap(hash).getBlockEvaluation();
	}

	/*
	 * check sum and create dag
	 */
	public TokensumsMap checkSum(TokensumsMap last) throws JsonProcessingException, Exception {
		return checkSum(last, false);
	}

	public TokensumsMap checkSum(TokensumsMap last, boolean dag) throws JsonProcessingException, Exception {
		try {
			store.beginDatabaseBatchWrite();
			TokensumsMap map = new ServiceBaseConnect(serverConfiguration, networkParameters, cacheBlockService,
					jsonmapper).checkToken(store);
			Map<String, Tokensums> r11 = map.getTokensumsMap();

			for (Entry<String, Tokensums> a : r11.entrySet()) {
				log.debug(a.getValue().toString());
				if (!a.getValue().check()) {
					if (last != null) {
						checkSumDiffLog(map, last, a.getKey());
					}
					// checkContractResult(map, a.getKey());

					createDAG("failed");
					createDAGRequired("failedRequired", 0, 10000000, false);
				}
				assertTrue(a.getValue().check(), " " + a.toString());
				if (dag) {
					createDAG("Ok");
					createDAGRequired("OKRequired", 0, 10000000, false);
				}
				balance(a.getValue());
			}
			// log.debug(" checkSum ok ");
			store.commitDatabaseBatchWrite();
			return map;
		} finally {
			store.defaultDatabaseBatchWrite();
		}
	}

	public void checkContractResult(TokensumsMap newMap, String tokenid) throws Exception {
		Tokensums a = newMap.getTokensumsMap().get(tokenid);
		checkContract(a);
		// checkUTXOSUM(a);
		checkContractSpent(a, tokenid);
		// checkUnconfirmedContract(tokenid);
	}

	public void balance(Tokensums a) throws Exception {

		Map<String, BigInteger> totalMapValue = new HashMap<String, BigInteger>();

		for (UTXO utxo : a.getUtxos()) {
			String address = utxo.getAddress();
			BigInteger amount = utxo.getValue().getValue();
			if (totalMapValue.containsKey(address)) {
				BigInteger temp = totalMapValue.get(address);
				totalMapValue.put(address, temp.add(amount));
			// } else {
				totalMapValue.put(address, amount);
			}

		}
		log.debug(totalMapValue.toString());
	}

	private void checkUTXOSUM(Tokensums a) throws IOException, BlockStoreException {
		Map<Sha256Hash, List<ContractEventRecord>> maps = new HashMap<>();
		a.getUtxos().stream().forEach(n -> {
			try {
				for (ContractEventRecord contractEventRecord : store.getContractEvents(n.getBlockHash())) {

					List<ContractEventRecord> f = maps.getOrDefault(contractEventRecord.getBlockHash(),
							new ArrayList<>());
					f.add(contractEventRecord);
					maps.put(contractEventRecord.getBlockHash(), f);
				}
			} catch (BlockStoreException e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}

		});
		for (Map.Entry<Sha256Hash, List<ContractEventRecord>> entry : maps.entrySet()) {

			BlockWrap bw = getBlockWrap(entry.getKey());

			boolean spent = true;
			for (ContractEventRecord c : entry.getValue()) {
				Contractresult contractresult = store.getContractresult(c.getCollectinghash());
				if (contractresult.getChainlength() < 0 && bw.getBlockEvaluation().getChainlength() < 0) {
					spent = false;
					log.debug(" \n ContractEventRecord :  " + c.toString());
					log.debug("   execution result:  " + contractresult.toString());

				}
			}
			if (!spent) {
				log.debug(" block:  " + bw);
			}
		}
	}

	private void checkContract(Tokensums a) {
		a.getContracts().stream().forEach(n -> {
			// check the contracteven block outputs must be spent
			try {
				List<ContractEventRecord> contractEvents = store.getContractEvents(n.getBlockHash());
				log.debug("all contractevents size=  " + contractEvents.size());
				for (ContractEventRecord contractEventRecord : contractEvents) {
					Contractresult contractresult = store.getContractresult(contractEventRecord.getCollectinghash());
					log.debug(" contractevents:  " + contractEventRecord.toString());
					log.debug(" execution result:  " + contractresult.toString());
				}

			} catch (BlockStoreException e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}
		});
	}

	private void checkUnconfirmedContract(String tokenid) throws BlockStoreException, IOException {
		List<Contractresult> all = getContractresults();
		// check all conflicts from Contractresults
		List<BlockWrap> blocks = new ArrayList<>();
		for (Contractresult a : all) {
			if (!a.isConfirmed()) {
				ContractExecutionResult r = new ContractExecutionResult().parse(a.getContractExecutionResult());
				for (Sha256Hash b : r.getReferencedBlocks()) {
					BlockWrap bw = getBlockWrap(b);
					log.debug("Contractresult  unconfirmed  {}", a);
					log.debug("size {} getReferencedBlocks {} ", r.getReferencedBlocks().size(), bw);
					logConfirmed(all, bw);
					logBlockTransaction(tokenid, bw);
				}
			}
		}

	}

	private void logConfirmed(List<Contractresult> all, BlockWrap bw) throws IOException {
		for (Contractresult a1 : all) {
			if (a1.isConfirmed()) {
				ContractExecutionResult r1 = new ContractExecutionResult().parse(a1.getContractExecutionResult());
				for (Sha256Hash b1 : r1.getReferencedBlocks()) {
					if (b1.equals(bw.getBlockHash()))
						log.debug(" Block find in Contractresult confirmed  {}", a1);

				}
			}
		}
	}

	private void logBlockTransaction(String tokenid, BlockWrap bw) throws BlockStoreException {
		for (Transaction tx : bw.getBlock().getTransactions()) {
			for (TransactionOutput txout : tx.getOutputs()) {
				UTXO u = store.getTransactionOutput(bw.getBlockHash(), tx.getHash(), txout.getIndex());
				if (u == null)
					log.debug("TransactionOutput no  UTXO  {}", txout);
				else {
					if (u.getTokenId().equals(tokenid)) {
						log.debug("TransactionOutput  {}", u);

					}
				}
			}

			for (int index = 0; index < tx.getInputs().size(); index++) {
				TransactionInput in = tx.getInputs().get(index);
				UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash(),
						in.getOutpoint().getIndex());
				if (prevOut.getTokenId().equals(tokenid)) {
					log.debug(" TransactionInput  {}", prevOut);

				}
			}
		}
	}

	private void checkContractSpent(Tokensums a, String tokenid) {
		Coin sum = new Coin(BigInteger.ZERO, tokenid);

		for (ContractEventRecord n : a.getContracts()) {
			// check all not spent contract event block outputs must be spent
			try {
				BlockWrap bw = getBlockWrap(n.getBlockHash());
				log.debug(" {}", bw);
				Coin diff = new Coin(BigInteger.ZERO, n.getTargetTokenid());
				for (Transaction tx : bw.getBlock().getTransactions()) {
					for (TransactionOutput txout : tx.getOutputs()) {
						UTXO u = store.getTransactionOutput(bw.getBlockHash(), tx.getHash(), txout.getIndex());
						if (u.getTokenId().equals(n.getTargetTokenid())) {
							log.debug("TransactionOutput  {}", u);
							diff = diff.subtract(u.getValue());
						}
					}

					// log.debug(" contractevents: " + contractEventRecord.toString());
					// log.debug(" execution result: " + contractresult.toString());
					// log.debug(" Transactions {}", tx);
					for (int index = 0; index < tx.getInputs().size(); index++) {
						TransactionInput in = tx.getInputs().get(index);
						UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
								in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
						if (prevOut.getTokenId().equals(n.getTargetTokenid())) {
							log.debug(" TransactionInput  {}", prevOut);
							diff = diff.add(prevOut.getValue());
						}
					}
				}
				log.debug(" diff input - out =  {}", diff);
				sum = sum.add(diff);
			} catch (Exception e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}
		}
		log.debug(" sum of the  transaction =  {}", sum);
	}

	public void checkSumDiffLog(TokensumsMap newMap, TokensumsMap last, String tokenid)
			throws JsonProcessingException, Exception {
		Tokensums a = newMap.getTokensumsMap().get(tokenid);
		Tokensums b = last.getTokensumsMap().get(tokenid);
		a.getUtxos().stream().forEach(n -> {
			if (!b.getUtxos().stream().anyMatch(p -> p.getBlockHash().equals(n.getBlockHash())
					&& p.getTxHash().equals(n.getTxHash()) && p.getIndex() == (n.getIndex()))) {
				log.debug(" new not in last " + n.toString());
			}
		});
		b.getUtxos().stream().forEach(n -> {
			if (!a.getUtxos().stream().anyMatch(p -> p.getBlockHash().equals(n.getBlockHash())
					&& p.getTxHash().equals(n.getTxHash()) && p.getIndex() == (n.getIndex()))) {
				log.debug(" last not in new " + n.toString());
			}
		});

		a.getContracts().stream().forEach(n -> {
			if (!b.getContracts().stream().anyMatch(p -> p.getBlockHash().equals(n.getBlockHash()))) {
				log.debug(" new not in last " + n.toString());
			}
		});
		b.getContracts().stream().forEach(n -> {
			if (!a.getContracts().stream().anyMatch(p -> p.getBlockHash().equals(n.getBlockHash()))) {
				log.debug(" last not in new " + n.toString());
			}
		});

		a.getOrders().stream().forEach(n -> {
			if (!b.getOrders().stream().anyMatch(p -> p.getBlockHash().equals(n.getBlockHash()))) {
				log.debug(" new not in last " + n.toString());
			}
		});
		b.getOrders().stream().forEach(n -> {
			if (!a.getOrders().stream().anyMatch(p -> p.getBlockHash().equals(n.getBlockHash()))) {
				log.debug(" last not in new " + n.toString());
			}
		});

	}

	public void sell(List<Block> blocksAddedAll) throws Exception {

		List<String> keyStrHex000 = new ArrayList<String>();

		for (PQKey ecKey : wallet.walletKeys()) {
			keyStrHex000.add(Utils.HEX.encode(ecKey.getPubKeyHash()));
		}

		byte[] response = OkHttp3Util.post(contextRoot + ReqCmd.getBalances.name(),
				Json.jsonmapper().writeValueAsString(keyStrHex000).getBytes());

		GetBalancesResponse getBalancesResponse = Json.jsonmapper().readValue(response, GetBalancesResponse.class);
		List<UTXO> utxos = getBalancesResponse.getOutputs();
		Collections.shuffle(utxos);
		// long q = 8;
		for (UTXO utxo : utxos) {
			if (!NetworkParameters.BIGTANGLE_TOKENID_STRING.equals(utxo.getTokenId())
					&& utxo.getValue().isGreaterThan(Coin.ZERO)) {
				wallet.setServerURL(contextRoot);
				try {
				Block sellOrder = wrapTransaction(wallet.sellOrder(null, utxo.getTokenId(), 100, 1000, null, null,
						NetworkParameters.BIGTANGLE_TOKENID_STRING, true));
				blocksAddedAll.add(sellOrder);

				} catch (InsufficientMoneyException e) {
					// ignore: handle exception
				} catch (Exception e) {
					e.printStackTrace();
				}
				// break;
			}

		}
	}

	public void payMoneyToWallet1(List<Block> blocksAddedAll) throws Exception {

		HashMap<String, BigInteger> giveMoneyResult = new HashMap<>();

		for (int i = 0; i < 10; i++) {
			PQKey key = PQKey.createNew();
			giveMoneyResult.put(Address.fromHash160(networkParameters, key.getPubKeyHash()).toBase58(),
					BigInteger.valueOf(3333000000l / LongMath.pow(2, 1)));
		}

		Block b = wrapTransaction(wallet.payMoneyToECKeyList(null, giveMoneyResult, "payMoneyToWallet1"));
		blocksAddedAll.add(b);
		// makeRewardBlock(blocksAddedAll);
	}

	public void buy(List<Block> blocksAddedAll) throws Exception {

		HashMap<String, Object> requestParam = new HashMap<String, Object>();
		byte[] response0 = OkHttp3Util.post(contextRoot + ReqCmd.getOrders.name(),
				Json.jsonmapper().writeValueAsString(requestParam).getBytes());

		OrderdataResponse orderdataResponse = Json.jsonmapper().readValue(response0, OrderdataResponse.class);

		for (OrderRecord orderRecord : orderdataResponse.getAllOrdersSorted()) {
			try {
				buy(orderRecord, blocksAddedAll);
			} catch (InsufficientMoneyException e) {
				Thread.sleep(4000);
			} catch (Exception e) {
				log.debug("", e);
			}
		}
	}

	public void buy(OrderRecord orderRecord, List<Block> blocksAddedAll) throws Exception {

		if (!NetworkParameters.BIGTANGLE_TOKENID_STRING.equals(orderRecord.getOfferTokenid())) {
			// sell order and make buy
			long price = orderRecord.getTargetValue() / orderRecord.getOfferValue();

			Block buyOrder = wrapTransaction(wallet.buyOrder(null, orderRecord.getOfferTokenid(), price, orderRecord.getOfferValue(),
					null, null, NetworkParameters.BIGTANGLE_TOKENID_STRING, false));
			blocksAddedAll.add(buyOrder);
			// makeOrderExecutionAndReward(blocksAddedAll);

		}

	}

	public void unconfirmDo(Sha256Hash hash, HashSet<Sha256Hash> traversedUnconfirms, BlockStoreInterface blockStore)
			throws Exception {

		try {
			blockStore.beginDatabaseBatchWrite();
			ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters, cacheBlockService,
					jsonmapper);
			HashSet<BlockWrap> blocksToUnconfirm = new HashSet<>();
			// if (re.getBlockEvaluation().isConfirmed())
			blocksToUnconfirm.add(getBlockWrap(hash));

			// serviceBase.removeChainlengthConflicts(blocksToUnconfirm, blockStore);

			serviceBase.unconfirmBlocksSorted(blockStore, blocksToUnconfirm, new HashSet<>(), true);
			blockStore.commitDatabaseBatchWrite();
		} catch (

		Exception e) {
			blockStore.abortDatabaseBatchWrite();
			throw e;
		} finally {
			blockStore.defaultDatabaseBatchWrite();
		}
	}

	public void confirmDo(BlockWrap block, HashSet<Sha256Hash> traversedConfirms, BlockStoreInterface blockStore)
			throws BlockStoreException {
		ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
		TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(blockStore);
		long cutoffHeight = serviceBase.getCurrentCutoffHeight(maxConfirmedReward, blockStore);
		Set<BlockWrap> blocksToAdd = new HashSet<>();
		blocksToAdd.add(block);
		blockGraph.confirmDo(blockStore, cutoffHeight, blocksToAdd, true, maxConfirmedReward.getChainLength());
	}

	public List<PQKey> createUserkey() {
		List<PQKey> userkeys = new ArrayList<PQKey>();
		String[] s = new String[] { "0927cf94d82b0a0f1c8f06f127844034820aecd0adbaaf67c962d3eb6b0a6ea8",
				"a2ba304ed68e2835ba3282e10380e31c8fe605fc232b88e497846654193ba38a",
				"b96358b80bbf822fea87f2a5eea33dcffbf15e7f1c9691b3cd643cbb24ea6821",
				"256f4faea34cbec71ae22d6f6b4ea80bddd5d7ef7c70530be78506b83bed7aea",
				"6d2538a814150fb28d086dec83a1389d1f4f5583d996883c1cd0972c21d773c1",
				"8ee39e7c10e31d7cfcf31d99d469b107e78120d84cff23aa38224504413e6b52",

				"0d59be5cafdf76f40be223c818d7ed61c9c374a973f6356c4a87cc13d610a2e2",
				"f42955011b4848fd6d26f898f937176a8549f3641000845223cef81078c8b92b",
				"2212ea2b6bb6479021f994632fa66f891b5953e04db0f5316347de2a45e1d6c2",
				"0b3451d9dd2d411a177ca3131e0e90c3f028c1534ca886f13af52ac442edd6fa"

		};
		for (String priv : s) {
			PQKey key = PQKey.createNew();
		}
		return userkeys;
	}

	// Convert JGraphT Graph to DOT format
	private String toDot(DefaultDirectedGraph<String, DefaultEdge> dag) {
		StringBuilder sb = new StringBuilder();
		sb.append("digraph DAG {\n");
		for (String vertex : dag.vertexSet()) {
			sb.append("  \"").append(vertex).append("\";\n");
		}
		for (DefaultEdge edge : dag.edgeSet()) {
			String source = dag.getEdgeSource(edge);
			String target = dag.getEdgeTarget(edge);
			sb.append("  \"").append(source).append("\" -> \"").append(target).append("\";\n");
		}
		sb.append("}");
		return sb.toString();
	}

	private void runDot(String dotFilePath, String svgFilePath) {
		try {
			// Construct the command
			String[] command = { "dot", "-Tsvg", dotFilePath, "-o", svgFilePath };
			ProcessBuilder pb = new ProcessBuilder(command);
			Process process = pb.start();

			// Read error stream to handle any errors during dot execution
			try (BufferedReader errorReader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
				String line;
				while ((line = errorReader.readLine()) != null) {
					System.err.println(line);
				}
			}
			// Wait for the process to complete
			int exitCode = process.waitFor();
			if (exitCode != 0) {
				throw new RuntimeException("Graphviz 'dot' failed with exit code: " + exitCode);
			}
		} catch (IOException | InterruptedException e) {
			throw new RuntimeException("Error running Graphviz dot command", e);
		}
	}

	private File createTempFile(String fileExtension, String fileContent) throws IOException {
		File tempFile = File.createTempFile("dag-", fileExtension);
		tempFile.deleteOnExit();
		if (fileContent != null) {
			try (BufferedWriter writer = new BufferedWriter(new FileWriter(tempFile))) {
				writer.write(fileContent);
			}
		}
		return tempFile;
	}

	private File createSVGFile(String fileExtension, String fileContent) throws IOException {
		File tempFile = new File("logs", fileExtension);
		tempFile.delete();
		if (fileContent != null) {
			try (BufferedWriter writer = new BufferedWriter(new FileWriter(tempFile))) {
				writer.write(fileContent);
			}
		}
		return tempFile;
	}

	public void createDAG(String filename) throws IOException, BlockStoreException {
		createDAG(filename, 0, 10000000);
	}

	public void createDAG(String filename, long from, long to) throws IOException, BlockStoreException {
		// 1. Create your DAG using JGraphT
		DefaultDirectedGraph<String, DefaultEdge> dag = new DefaultDirectedGraph<>(DefaultEdge.class);
		blockDAGPredecossors(from, to, dag);

		// drawDAG(filename, dag);
	}

	private void drawDAG(String filename, DefaultDirectedGraph<String, DefaultEdge> dag) throws IOException {
		// 2. Convert DAG to DOT language format
		String dotString = toDot(dag);
		// 3. Generate the Graphviz .dot file
		File dotFile = createTempFile(".dot", dotString);

		// 4. Execute Graphviz `dot` to generate the SVG output
		File svgFile = createSVGFile(filename + ".svg", null);
		runDot(dotFile.getAbsolutePath(), svgFile.getAbsolutePath());

		// 5. Display or process the generated SVG
		// System.out.println("SVG generated at " + svgFile.getAbsolutePath());

		// Displaying in the browser or a JavaFX WebView or etc is upto you
		// For now let's display the content as a test
		String content = Files.readString(Paths.get(svgFile.getAbsolutePath()));
		// System.out.println(content);
	}

	private void blockDAGPredecossors(long from, long to, DefaultDirectedGraph<String, DefaultEdge> dag)
			throws BlockStoreException, IOException {
		PriorityQueue<BlockWrap> blockQueue = getBlocks(from, to);
		dag.addVertex("");
		// Initialize weight and depth of blocks
		for (BlockWrap block : blockQueue) {
			dag.addVertex(getVertex(block.getBlockHash()));
		}
		for (BlockWrap block : blockQueue) {
			try {
				if (block.getBlock().getHeight() > 0) {
					String b = getVertex(block.getBlockHash());
					dag.addEdge(b, getVertex(block.getBlock().getPrevBlockHash()));

					dag.addEdge(b, getVertex(block.getBlock().getPrevBranchBlockHash()));
				}
			} catch (Exception e) {
				e.printStackTrace();
			}
		}
	}

	public String getVertex(Sha256Hash hash) throws IOException, BlockStoreException {
		BlockWrap block = store.getBlockWrap(hash);
		if (block == null)
			return "";
		if (block.getBlockEvaluation().getChainlength() < 0) {

			log.debug("");
		}
		return block.getBlock().getHeight() + "/D" + 0 + "/M"
				+ block.getBlockEvaluation().getChainlength() + "/T" + block.getBlock().getBlockType().ordinal() + "/"
				+ block.getBlockEvaluation().isConfirmed() + "/" + block.getBlockHash().toString().substring(3, 7);
	}

	public void createDAGRequired(String filename, long from, long to, boolean withReferenced)
			throws IOException, BlockStoreException {
		// 1. Create your DAG using JGraphT
		DefaultDirectedGraph<String, DefaultEdge> dag = new DefaultDirectedGraph<>(DefaultEdge.class);
		blocksDAG(from, to, dag, withReferenced);

		// drawDAG(filename, dag);
	}

	public void createExecutionDAGRequired(String filename, long from, long to, boolean withReferenced)
			throws IOException, BlockStoreException {
		// 1. Create your DAG using JGraphT
		DefaultDirectedGraph<String, DefaultEdge> dag = new DefaultDirectedGraph<>(DefaultEdge.class);
		List<Contractresult> s = getContractresults();
		List<BlockWrap> blocks = new ArrayList<>();
		for (Contractresult c : s) {
			blocks.add(getBlockWrap(c.getBlockHash()));
		}
		blocksDAG(dag, withReferenced, blocks);
		// drawDAG(filename, dag);
	}

	public List<Contractresult> getContractresults() throws BlockStoreException {

		List<Contractresult> re = new ArrayList<>();
		try (PreparedStatement preparedStatement = dataSource.getConnection()
				.prepareStatement("SELECT  blockhash,  contracttokenid, confirmed, spent, spenderblockhash,  "
						+ " contractresult, prevblockhash, inserttime, rewardchainlength,chainlength "
						+ " FROM contractresult ")) {

			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				re.add(setContractresult(resultSet));
			}
			return re;

		} catch (Exception e) {
			throw new BlockStoreException(e);
		}
		// throw new BlockStoreException("Could not close statement");
	}

	private Contractresult setContractresult(ResultSet resultSet) throws SQLException {
		return new Contractresult(Sha256Hash.wrap(resultSet.getBytes("blockhash")), resultSet.getBoolean("confirmed"),
				resultSet.getBoolean("spent"), Sha256Hash.wrap(resultSet.getBytes("prevblockhash")),
				Sha256Hash.wrap(resultSet.getBytes("spenderblockhash")), resultSet.getBytes("contractresult"),
				resultSet.getString("contracttokenid"), resultSet.getLong("rewardchainlength"),
				resultSet.getLong("chainlength"), resultSet.getLong("inserttime"));

	}

	private void blocksDAG(long from, long to, DefaultDirectedGraph<String, DefaultEdge> dag, boolean withReferenced)
			throws BlockStoreException, IOException {
		PriorityQueue<BlockWrap> blockQueue = getBlocks(from, to);
		blocksDAG(dag, withReferenced, blockQueue);
	}

	private void blocksDAG(DefaultDirectedGraph<String, DefaultEdge> dag, boolean withReferenced,
			Collection<BlockWrap> blockQueue) throws IOException, BlockStoreException {
		dag.addVertex("");
		// Initialize weight and depth of blocks
		for (BlockWrap block : blockQueue) {
			dag.addVertex(getVertex(block.getBlockHash()));
		}
		for (BlockWrap block : blockQueue) {
			try {
				if (block.getBlock().getHeight() > 0) {
					String b = getVertex(block.getBlockHash());
					for (Sha256Hash req : new ServiceBaseConnect(serverConfiguration, networkParameters,
							cacheBlockService, jsonmapper)
							.getAllRequiredBlockHashes(block.getBlock(), withReferenced)) {
						dag.addEdge(b, getVertex(req));
					}
				}
			} catch (Exception e) {
				e.printStackTrace();
			}
		}
	}

	public BlockWrap getBlockWrap(Sha256Hash hash) throws IOException, BlockStoreException {
		return new ServiceBaseConnect(serverConfiguration, networkParameters, cacheBlockService, jsonmapper)
				.getBlockWrap(hash, store);
	}

	/**
	 * Selects two blocks to approve via MCMC for the given prototype block such
	 * that the two approved blocks are not conflicting with the prototype block
	 * itself
	 *
	 * @param prototype Existing solid block that is considered when walking
	 * @return
	 * @throws VerificationException if the given prototype is not compatible with
	 *                               the current chainlength
	 */
	public Pair<BlockWrap, BlockWrap> getValidatedBlockPairCompatibleWithExisting(Block prototype,
			BlockStoreInterface store) throws BlockStoreException {
		TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
		ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
		long prevChainlength = store.getRewardChainLength(maxConfirmedReward.getPrevBlockHash());
		long cutoffHeight = serviceBase.getCurrentCutoffHeight(maxConfirmedReward, store);
		HashSet<BlockWrap> currentApprovedNonChainlengthBlocks = new HashSet<>();
		BlockWrap blockWrap = serviceBase.getBlockWrap(prototype.getHash(), store);
		serviceBase.addRequiredUnconfirmedBlocksTo(currentApprovedNonChainlengthBlocks, blockWrap, cutoffHeight, store);
		serviceBase.dagBlockHashesFrom(currentApprovedNonChainlengthBlocks, blockWrap, cutoffHeight, prevChainlength,
				null, false, false, store);
		// Check if the prototype block was filtered out due to conflicts
		if (!currentApprovedNonChainlengthBlocks.contains(blockWrap)) {
			throw new VerificationException("Prototype block conflicts with confirmed blocks");
		}
		return tipsService.getValidatedBlockPair(maxConfirmedReward, currentApprovedNonChainlengthBlocks, store);
	}

	public UTXO getUTXO(TransactionOutPoint out, BlockStoreInterface store) throws BlockStoreException {
		return store.getTransactionOutput(out.getBlockHash(), out.getTxHash(), out.getIndex());
	}

	public void checkConflict(Block b1, Block b2) throws IOException, BlockStoreException {
		Set<BlockWrap> allApprovedNewBlocks = new HashSet<>();
		allApprovedNewBlocks.add(getBlockWrap(b1.getHash()));
		allApprovedNewBlocks.add(getBlockWrap(b2.getHash()));
		assertTrue(new ServiceBaseConnect(serverConfiguration, networkParameters, cacheBlockService, jsonmapper)
				.findBlockWithSpentOrUnconfirmedInputs(allApprovedNewBlocks, store));
	}

	public boolean add(Block block, boolean allowUnsolid, boolean updatechain, BlockStoreInterface store)
			throws BlockStoreException {
		boolean a = blockGraph.addBlock(block, allowUnsolid, store);
		if (updatechain) {
			blockGraph.updateChain();
		}
		return a;
	}

	public PriorityQueue<BlockWrap> getBlocks(long cutoffHeight, long maxHeight) throws BlockStoreException {
		PriorityQueue<BlockWrap> blocksByHeight = new PriorityQueue<>(
				Comparator.comparingLong((BlockWrap b) -> b.getBlockEvaluation().getHeight()));

		try (PreparedStatement preparedStatement = dataSource.getConnection()
				.prepareStatement("select *   FROM blocks WHERE   height >= ? AND height <= ?")) {
			preparedStatement.setLong(1, cutoffHeight);
			preparedStatement.setLong(2, maxHeight);
			ResultSet resultSet = preparedStatement.executeQuery();
			while (resultSet.next()) {
				BlockEvaluation blockEvaluation = setBlockEvaluation(resultSet);

				Block block = networkParameters.getDefaultSerializer()
						.makeZippedBlockStream(resultSet.getBinaryStream("block"));

				blocksByHeight.add(new BlockWrap(block, blockEvaluation, networkParameters));
			}
			return blocksByHeight;
		} catch (Exception ex) {
			throw new BlockStoreException(ex);
		}
		// throw new BlockStoreException("Could not close statement");
	}

	private BlockEvaluation setBlockEvaluation(ResultSet resultSet) throws SQLException {
		return BlockEvaluation.build(Sha256Hash.wrap(resultSet.getBytes("hash")), resultSet.getLong("height"),
				resultSet.getLong("chainlength"), resultSet.getLong("chainlengthlastupdate"),
				resultSet.getLong("inserttime"), resultSet.getLong("solid"), resultSet.getBoolean("confirmed"));
	}

    /**
     * In-process tip skeleton: same as the old getTip round-trip, but calls
     * the prototype service directly (no HTTP).
     */
    protected Block fetchTipSkeleton() throws Exception {
        return cacheBlockPrototypeService.getBlockPrototype(store);
    }

}
