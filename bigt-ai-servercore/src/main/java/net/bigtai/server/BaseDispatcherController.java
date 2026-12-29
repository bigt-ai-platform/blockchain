package net.bigtai.server;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.DisposableBean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.NoBlockException;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.exception.VerificationException;
import net.bigtai.layer0.service.MultiSignService;
import net.bigtai.layer0.service.MultiSignServiceCreate;
import net.bigtai.layer0.service.OutputService;
import net.bigtai.layer0.service.TokenDomainnameService;
import net.bigtai.layer0.service.TokensService;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.AbstractResponse;
import net.bigtai.server.data.TransactionStatus;
import net.bigtai.server.data.TransactionStatusRecord;
import net.bigtai.response.ErrorResponse;
import net.bigtai.response.GetBlockListResponse;
import net.bigtai.response.GetOutputsResponse;
import net.bigtai.response.GetStringResponse;
import net.bigtai.response.GetTXRewardListResponse;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.response.GetTransactionStatusResponse;
import net.bigtai.response.OkResponse;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.AccessGrantService;
import net.bigtai.server.service.AccessPermissionedService;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.BlockService;
import net.bigtai.server.service.BlockServiceCreate;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.server.service.MempoolService;
import net.bigtai.server.service.PrunedHistoryContract;
import net.bigtai.server.service.StoreService;
import net.bigtai.server.service.SubtanglePermissionService;
import net.bigtai.server.service.UserDataService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Shared REST dispatcher for the layer-minimal L1 servers (l1-contract,
 * l1-payment, ...). Holds the request plumbing (auth, errors, response helpers)
 * and the common command handlers. Subclasses register as {@code @RestController}
 * with {@code @RequestMapping("/")} and only supply layer-specific handlers via
 * {@link #handleLayerSpecific(ReqCmd, byte[], HttpServletResponse, Stopwatch, BlockStoreInterface, String)}.
 *
 * <p>The layer-agnostic service dependencies are the {@code layer0.service}
 * types (defined in bigt-ai-servercore), so every L1 server can reuse them
 * without duplicating empty {@code layer1.service} subclasses.
 */
public abstract class BaseDispatcherController implements DisposableBean {

	private static final Logger logger = LoggerFactory.getLogger(BaseDispatcherController.class);

	/** 2026-12-23 review item 15: bound the request queue and the body. */
	private static final int REQUEST_QUEUE_CAPACITY = Integer.getInteger("server.requestQueueCapacity", 1024);
	private static final int MAX_REQUEST_BODY_BYTES = RequestBodyLimit.MAX_REQUEST_BODY_BYTES;
	private final ExecutorService requestExecutor = new java.util.concurrent.ThreadPoolExecutor(
			Math.max(32, Runtime.getRuntime().availableProcessors() * 8),
			Math.max(32, Runtime.getRuntime().availableProcessors() * 8), 60L, TimeUnit.SECONDS,
			new java.util.concurrent.ArrayBlockingQueue<>(REQUEST_QUEUE_CAPACITY),
			new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

	@Autowired
	protected NetworkParameters networkParameters;
	@Autowired
	protected UserDataService userDataService;
	@Autowired
	protected OutputService walletService;
	@Autowired
	protected BlockService blockService;
	@Autowired
	protected BlockServiceCreate blockServiceCreate;
	@Autowired
	protected BlockSaveService blockSaveService;
	@Autowired
	protected SubtanglePermissionService subtanglePermissionService;
	@Autowired
	protected ServerConfiguration serverConfiguration;
	@Autowired
	protected TokenDomainnameService tokenDomainnameService;
	@Autowired
	protected MultiSignService multiSignService;
	@Autowired
	protected MultiSignServiceCreate multiSignServiceCreate;
	@Autowired
	protected TokensService tokensService;
	@Autowired
	protected StoreService storeService;
	@Autowired
	protected AccessPermissionedService accessPermissionedService;
	@Autowired
	protected AccessGrantService accessGrantService;
	@Autowired
	protected CacheBlockPrototypeService cacheBlockPrototypeService;
	@Autowired
	protected MempoolService mempoolService;

	@Override
	public void destroy() {
		requestExecutor.shutdownNow();
	}

	/** Layer-specific display name shown at the root path. */
	protected abstract String getChainName();

	@RequestMapping("/")
	public String index() {
		return getChainName();
	}

	/**
	 * Authoritative Java fee calculation endpoint (plan/fee-market.md §8.2).
	 * Body: {@code {"rawTxHex":"...", "policyVersion":1}}. Returns the same
	 * pure-policy breakdown used by mempool and block validation. Malformed,
	 * non-canonical frames and policy-version mismatches are hard errors.
	 */
	@PostMapping("/fee/calculate")
	public void calculateFee(@RequestBody byte[] contentBytes,
			HttpServletResponse httpServletResponse) throws Exception {
		Stopwatch watch = Stopwatch.createStarted();
		if (contentBytes != null && contentBytes.length > MAX_REQUEST_BODY_BYTES) {
			this.outPrintJSONString(httpServletResponse, ErrorResponse.create(100), watch, "feeCalculate");
			return;
		}
		try {
			@SuppressWarnings("unchecked")
			Map<String, Object> request = Json.jsonmapper().readValue(
					contentBytes == null ? new byte[0] : contentBytes, Map.class);
			Object rawObj = request == null ? null : request.get("rawTxHex");
			if (!(rawObj instanceof String rawHex) || rawHex.isBlank()) {
				throw new IllegalArgumentException("rawTxHex is required");
			}
			byte[] raw;
			try {
				raw = Utils.HEX.decode(rawHex.trim());
			} catch (RuntimeException e) {
				throw new IllegalArgumentException("rawTxHex is not valid hex");
			}
			Transaction tx;
			try {
				tx = networkParameters.getDefaultSerializer().makeTransaction(raw);
			} catch (RuntimeException e) {
				throw new IllegalArgumentException("rawTxHex is not a canonical transaction: "
						+ e.getMessage());
			}
			byte[] canonical = tx.bitcoinSerialize();
			if (!Arrays.equals(canonical, raw)) {
				throw new IllegalArgumentException("rawTxHex is not canonical serialization");
			}
			boolean active = networkParameters.isFeeScheduleActive();
			net.bigtai.core.FeeSchedule schedule = active
					? networkParameters.getFeeSchedule()
					: net.bigtai.core.FeeSchedule.disabled();
			Object versionObj = request.get("policyVersion");
			if (versionObj != null) {
				int requested;
				try {
					requested = versionObj instanceof Number n
							? n.intValue() : Integer.parseInt(versionObj.toString().trim());
				} catch (RuntimeException e) {
					throw new IllegalArgumentException("policyVersion is not an integer");
				}
				int actual = schedule.getVersion();
				if (requested != actual) {
					throw new IllegalArgumentException("policyVersion mismatch: requested "
							+ requested + ", node has " + actual);
				}
			}
			net.bigtai.core.TransactionFeePolicy.Breakdown b;
			java.math.BigInteger requiredFee;
			if (active) {
				b = net.bigtai.core.TransactionFeePolicy.analyze(tx, schedule);
				requiredFee = b.requiredFee();
			} else {
				// Legacy/flat chains report the flat fee; still compute the
				// canonical bytes/sigops with the v1 pure policy so callers see
				// the same wire measurement without applying the schedule.
				net.bigtai.core.TransactionFeePolicy.Breakdown measured =
						net.bigtai.core.TransactionFeePolicy.analyze(tx,
								net.bigtai.core.FeeSchedule.v1());
				long flat = networkParameters.getDefaultFee();
				b = new net.bigtai.core.TransactionFeePolicy.Breakdown(
						0, false, measured.canonicalTxBytes(), measured.outputCount(),
						measured.extraOutputs(), measured.sigOps(),
						measured.persistentPayloadBytes(), measured.weight(),
						measured.includedWeight(), measured.chargeableWeight(),
						measured.extraOutputWeight(), measured.billableWeight(),
						java.math.BigInteger.valueOf(flat), 0L,
						java.math.BigInteger.ZERO, java.math.BigInteger.valueOf(flat));
				requiredFee = java.math.BigInteger.valueOf(flat);
			}
			Map<String, Object> result = new java.util.LinkedHashMap<>();
			result.put("policyVersion", b.policyVersion());
			result.put("policyEnabled", b.policyEnabled());
			result.put("policyHash", networkParameters.consensusDigestHex());
			result.put("canonicalTxBytes", b.canonicalTxBytes());
			result.put("outputCount", b.outputCount());
			result.put("extraOutputs", b.extraOutputs());
			result.put("sigOps", b.sigOps());
			result.put("persistentPayloadBytes", b.persistentPayloadBytes());
			result.put("weight", b.weight());
			result.put("includedWeight", b.includedWeight());
			result.put("chargeableWeight", b.chargeableWeight());
			result.put("extraOutputWeight", b.extraOutputWeight());
			result.put("billableWeight", b.billableWeight());
			result.put("baseFee", b.baseFee().toString());
			result.put("feeRatePerKb", b.feeRatePerKb());
			result.put("weightFee", b.weightFee().toString());
			result.put("requiredFee", requiredFee.toString());
			result.put("breakdown", "weight=" + b.weight() + " = bytes " + b.canonicalTxBytes()
					+ " + persistent " + b.persistentPayloadBytes() + " + 64*sigOps("
					+ b.sigOps() + "); chargeable " + b.chargeableWeight()
					+ " + extraOutputs " + b.extraOutputs() + "*64; requiredFee="
					+ requiredFee);
			byte[] json = Json.jsonmapper().writeValueAsBytes(result);
			httpServletResponse.setStatus(HttpServletResponse.SC_OK);
			httpServletResponse.setContentType("application/json");
			httpServletResponse.setContentLength(json.length);
			httpServletResponse.getOutputStream().write(json);
			httpServletResponse.getOutputStream().flush();
		} catch (Exception invalid) {
			AbstractResponse resp = ErrorResponse.create(400);
			resp.setMessage(invalid.getMessage());
			this.outPrintJSONString(httpServletResponse, resp, watch, "feeCalculate");
		}
	}

	@SuppressWarnings("unchecked")
	@RequestMapping(value = "{reqCmd}", method = { RequestMethod.POST, RequestMethod.GET })
	public void process(@PathVariable("reqCmd") String reqCmd, @RequestBody byte[] contentBytes,
			HttpServletResponse httpServletResponse, HttpServletRequest httprequest) throws Exception {
		userDataService.addStatistcs(reqCmd, remoteAddr(httprequest));
		if (contentBytes != null && contentBytes.length > MAX_REQUEST_BODY_BYTES) {
			AbstractResponse resp = ErrorResponse.create(100);
			resp.setMessage("request body too large: " + contentBytes.length);
			writeJsonResponse(httpServletResponse, resp, reqCmd);
			return;
		}
		if (!userDataService.ipCheck(reqCmd, contentBytes, httprequest)) {
			Stopwatch watch = Stopwatch.createStarted();
			errorLimit(httpServletResponse, watch);
			return;
		}
		@SuppressWarnings("rawtypes")
		final Future<String> handler;
		try {
			handler = requestExecutor.submit((Callable) () -> {
				processDo(reqCmd, contentBytes, httpServletResponse, httprequest);
				return "";
			});
		} catch (java.util.concurrent.RejectedExecutionException e) {
			AbstractResponse resp = ErrorResponse.create(100);
			resp.setMessage("request queue is full");
			writeJsonResponse(httpServletResponse, resp, reqCmd);
			return;
		}
		try {
			handler.get(serverConfiguration.getTimeoutMinute(), TimeUnit.MINUTES);
		} catch (TimeoutException e) {
			logger.debug(" process  Timeout  ");
			handler.cancel(true);
			AbstractResponse resp = ErrorResponse.create(100);
			resp.setMessage("request timed out");
			writeJsonResponse(httpServletResponse, resp, reqCmd);
		} catch (java.util.concurrent.ExecutionException e) {
			logger.error("ERROR ExecutionException reqCmd={} cause={}", reqCmd,
					e.getCause() != null ? e.getCause().getClass().getName() + ": " + e.getCause().getMessage() : "null");
			logger.error("process ExecutionException for reqCmd={}", reqCmd, e.getCause());
			Stopwatch watch = Stopwatch.createStarted();
			AbstractResponse resp = ErrorResponse.create(101);
			resp.setMessage(e.getCause() != null ? e.getCause().getLocalizedMessage() : e.getLocalizedMessage());
			this.outPrintJSONString(httpServletResponse, resp, watch, reqCmd);
		}
	}

	/**
	 * Handles a command that is specific to this layer. Subclasses return
	 * {@code true} when they wrote a response; the shared dispatcher rejects
	 * unhandled commands otherwise.
	 */
	protected abstract boolean handleLayerSpecific(ReqCmd reqCmd, byte[] bodyByte,
			HttpServletResponse httpServletResponse, Stopwatch watch, BlockStoreInterface store, String reqCmdName)
			throws Exception;

	@SuppressWarnings("unchecked")
	public void processDo(@PathVariable("reqCmd") String reqCmd, @RequestBody byte[] contentBytes,
			HttpServletResponse httpServletResponse, HttpServletRequest httprequest) throws Exception {
		Stopwatch watch = Stopwatch.createStarted();
		BlockStoreInterface store = storeService.getStore();
		byte[] bodyByte = new byte[0];
		// Per-request caller identity for layer handlers that throttle per
		// caller (bridge proof/update). Cleared in the finally below so a
		// pooled request thread never carries a previous caller.
		CURRENT_REQUEST_CALLER.set(remoteAddr(httprequest));
		try {

			logger.trace("reqCmd : {} from {}, size : {}, started.", reqCmd, httprequest.getRemoteAddr(),
					contentBytes.length);

			bodyByte = contentBytes;
			ReqCmd reqCmd0000;
			try {
				reqCmd0000 = ReqCmd.valueOf(reqCmd);
			} catch (IllegalArgumentException unknownCommand) {
				// A peer running a newer image can call a command this node does
				// not know (for example during a rolling image change). That is
				// version skew, not an internal failure: match it with a 404 at
				// DEBUG and keep ERROR-level logging for real handler failures.
				logger.debug("reqCmd : {} from {}: unknown command (404)", reqCmd,
						httprequest.getRemoteAddr());
				AbstractResponse resp = ErrorResponse.create(404);
				resp.setErrorcode(404);
				resp.setMessage("unknown command");
				this.outPrintJSONString(httpServletResponse, resp, watch, reqCmd);
				return;
			}
			if (!checkPermission(httpServletResponse, httprequest, watch, store)) {
				return;
			}
			if (!checkReady(httpServletResponse, watch)) {
				return;
			}
			if (isSensitivePosCommand(reqCmd0000)
					&& !checkApiKey(httprequest, httpServletResponse, watch, reqCmd)) {
				return;
			}
			if (handleLayerSpecific(reqCmd0000, bodyByte, httpServletResponse, watch, store, reqCmd)) {
				return;
			}
			switch (reqCmd0000) {
			case getBridgeBootstrapState: {
				// C4/C5 (2026-12-26 review): derive the validator set from the
				// same store-backed active set consensus uses, and accept
				// {"epoch":N} / {"latestFinalized":true} for a recovery
				// bootstrap. An empty body keeps the epoch-0 genesis spec.
				String spec = net.bigtai.server.service.BridgeBootstrapSupport
						.specForRequest(networkParameters, store, bodyByte);
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.GetStringResponse.create(spec), watch, reqCmd);
			}
				break;
			case getTip: {
				// Legacy full-block tip — used by bigtangle-ts Wallet.getTip()
				// and the benchmark suite. Returns the rolling block prototype
				// as {"dataHex": ...} for OkHttp3Util.postAndGetBlock.
				Block rollingBlock = cacheBlockPrototypeService.getBlockPrototype(store);
				this.outPointBinaryArray(httpServletResponse, rollingBlock.bitcoinSerialize(), reqCmd);
			}
				break;
			case getTips: {
				// Lightweight tip positions for client-side block assembly.
				// Replaces the old getTip full-block prototype: clients build
				// their block locally from these hashes; token creation is
				// re-parented server-side at signToken regardless.
				if (!userDataService.ipCheck(reqCmd, contentBytes, httprequest)) {
					logger.debug("bomb getTips {} {}", remoteAddr(httprequest), reqCmd);
					errorLimit(httpServletResponse, watch);
					return;
				}
				Block rollingBlock = cacheBlockPrototypeService.getBlockPrototype(store);
				HashMap<String, Object> tips = new HashMap<>();
				tips.put("prevBlockHash", rollingBlock.getPrevBlockHash().toString());
				tips.put("prevBranchBlockHash", rollingBlock.getPrevBranchBlockHash().toString());
				tips.put("height", rollingBlock.getHeight());
				tips.put("timeSeconds", rollingBlock.getTimeSeconds());
				tips.put("lastMiningRewardBlock", rollingBlock.getLastMiningRewardBlock());
				this.outPrintJSONString(httpServletResponse,
						GetStringResponse.create(Json.jsonmapper().writeValueAsString(tips)), watch, reqCmd);
			}
				break;
			case batchBlock: {
				batchBlock(bodyByte, httpServletResponse, watch, store);
			}
				break;
			case submitTransaction: {
				Transaction tx = networkParameters.getDefaultSerializer().makeTransaction(bodyByte);
				mempoolService.submitTransaction(tx);
				recordMempoolStatus(tx, store);
				blockSaveService.broadcastTransaction(tx);
				this.outPrintJSONString(httpServletResponse, new OkResponse(), watch, reqCmd);
			}
				break;
			case submitTransactions: {
				java.io.DataInputStream dis = new java.io.DataInputStream(
						new java.io.ByteArrayInputStream(bodyByte));
				int count = 0;
				List<Transaction> batch = new ArrayList<>();
				while (dis.available() > 0) {
					if (dis.available() < 4) {
						throw new IllegalArgumentException("truncated transaction batch length");
					}
					int len = dis.readInt();
					// 2026-12-21 review item 27: never allocate a length the body
					// cannot contain (a huge/negative int could OOM the node).
					if (len < 0 || len > dis.available()) {
						throw new IllegalArgumentException("invalid transaction length " + len);
					}
					byte[] txBytes = new byte[len];
					dis.readFully(txBytes);
					batch.add(networkParameters.getDefaultSerializer().makeTransaction(txBytes));
					count++;
				}
				// ONE shared store for the whole batch: UTXO verification reads
				// go through a single pooled connection instead of an
				// open/close cycle per transaction.
				mempoolService.submitTransactions(batch, store);
				// MEMPOOL status is best-effort bookkeeping; collecting the
				// records and flushing them with ONE batched upsert keeps a
				// DB round-trip off the per-tx ingest critical path (a 250-tx
				// batch previously issued 250 synchronous upserts).
				java.util.List<TransactionStatusRecord> mempoolStatuses = new ArrayList<>();
				for (Transaction tx : batch) {
					mempoolStatuses.add(new TransactionStatusRecord(
							tx.getHash(), TransactionStatus.MEMPOOL, null, null,
							TransactionStatusRecord.deriveAddress(tx, networkParameters),
							System.currentTimeMillis(), System.currentTimeMillis()));
					blockSaveService.broadcastTransaction(tx);
				}
				try {
					if (!mempoolStatuses.isEmpty()) {
						store.upsertTransactionStatuses(mempoolStatuses);
					}
				} catch (Exception e) {
					// status tracking is best-effort
				}
				GetStringResponse resp = new GetStringResponse();
				resp.setMessage(String.valueOf(count));
				this.outPrintJSONString(httpServletResponse, resp, watch, reqCmd);
			}
				break;
			case getOutputs: {
				if (!userDataService.ipCheck(reqCmd, contentBytes, httprequest)) {
					logger.debug("getOutputs denied {} {}", remoteAddr(httprequest), reqCmd);
					errorLimit(httpServletResponse, watch);
					return;
				}
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				List<String> keyStrHex000 = Json.jsonmapper().readValue(reqStr, List.class);
				Set<byte[]> pubKeyHashs = new HashSet<>();
				for (String keyStrHex : keyStrHex000) {
					pubKeyHashs.add(Utils.HEX.decode(keyStrHex));
				}
				AbstractResponse response = walletService.getAccountOutputs(pubKeyHashs, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getOutputsHistory: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String fromaddress = (String) request.get("fromaddress");
				String toaddress = (String) request.get("toaddress");
				Long starttime = request.get("starttime") == null ? null
						: ((Number) request.get("starttime")).longValue();
				Long endtime = request.get("endtime") == null ? null : ((Number) request.get("endtime")).longValue();
				PrunedHistoryContract.requireTimeRangeReadable(store, "output",
						starttime, endtime);
				AbstractResponse response = walletService.getOutputsHistory(fromaddress, toaddress, starttime, endtime,
						store);
				if (response instanceof GetOutputsResponse outputsResponse) {
					PrunedHistoryContract.assertOutputsReadable(store,
							outputsResponse.getOutputs(), "output");
				}
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getOutputDetail: {
				// Per-UTXO detail lookup (balance screen "… for more"): fetches ONE
				// output by key (hex "blockHash:outputIndex") and the block that
				// contains it. Done on demand so the bulk outputs/history queries
				// never join the (potentially huge) blocks table.
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String hexStr = (String) request.get("hex");
				if (hexStr == null || hexStr.isEmpty()) {
					this.outPrintJSONString(httpServletResponse, ErrorResponse.create(0), watch, reqCmd);
					break;
				}
				String[] parts = hexStr.split(":");
				net.bigtai.core.UTXO output = store.getOutputsWithHexStr(Utils.HEX.decode(parts[0]),
						Long.parseLong(parts[1]));
				if (output == null) {
					// R10/Phase 3a: a missing output whose owner block is below
					// the floor (or pruned) must not look like an ordinary
					// empty result.
					PrunedHistoryContract.assertBlockReadable(store,
							Sha256Hash.wrap(parts[0]), "output");
					this.outPrintJSONString(httpServletResponse, ErrorResponse.create(0), watch, reqCmd);
					break;
				}
				net.bigtai.core.BlockEvaluation eval = store.getBlockEvaluationsByhashs(output.getBlockHash());
				PrunedHistoryContract.assertOutputReadable(store, output, "output", parts[0]);
				output.setChainlength(eval == null ? 0 : eval.getChainlength());
				AbstractResponse response = net.bigtai.response.OutputDetailResponse.create(output,
						eval == null ? 0 : eval.getHeight(),
						output.getChainlength(),
						eval != null && eval.isConfirmed(),
						output.getTime(),
						output.getBlockHashHex());
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case outputsOfTokenid: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				int offset = intParam(request, "offset", 0, 0, Integer.MAX_VALUE);
				int count = intParam(request, "count", OutputService.OUTPUT_PAGE_DEFAULT, 1,
						OutputService.OUTPUT_PAGE_MAX);
				AbstractResponse response = walletService.getOpenAllOutputsResponse((String) request.get("tokenid"),
						offset, count,
						store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getBalances: {
				if (!userDataService.ipCheck(reqCmd, contentBytes, httprequest)) {
					logger.debug("getOutputs getBalances {} {}", remoteAddr(httprequest), reqCmd);
					return;
				}
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Object parsedRequest = Json.jsonmapper().readValue(reqStr, Object.class);
				Set<byte[]> pubKeyHashs = new HashSet<>();
				AbstractResponse response;
				if (parsedRequest instanceof Map<?, ?> pagedRequest) {
					// Review fix: stable-cursor page request. Legacy clients that
					// send a JSON array keep the original full-list behaviour.
					@SuppressWarnings("unchecked")
					Map<String, Object> request = (Map<String, Object>) pagedRequest;
					Object keysRaw = request.get("keys");
					if (keysRaw instanceof List<?> keys) {
						for (Object key : keys) {
							if (key != null) {
								pubKeyHashs.add(Utils.HEX.decode(key.toString()));
							}
						}
					}
					int limit = intParam(request, "limit", OutputService.OUTPUT_PAGE_DEFAULT,
							1, OutputService.OUTPUT_PAGE_MAX);
					Sha256Hash afterTxHash = null;
					Object afterRaw = request.get("afterTxHash");
					if (afterRaw != null && !afterRaw.toString().isBlank()) {
						try {
							afterTxHash = Sha256Hash.wrap(afterRaw.toString().trim());
						} catch (RuntimeException malformedCursor) {
							afterTxHash = null;
						}
					}
					long afterIndex = 0L;
					Object indexRaw = request.get("afterIndex");
					if (indexRaw instanceof Number number) {
						afterIndex = number.longValue();
					} else if (indexRaw != null) {
						try {
							afterIndex = Long.parseLong(indexRaw.toString().trim());
						} catch (NumberFormatException malformedIndex) {
							afterIndex = 0L;
						}
					}
					response = walletService.getAccountBalanceInfoPage(pubKeyHashs,
							afterTxHash, afterIndex, limit, store);
				} else {
					List<String> keyStrHex000 = (List<String>) parsedRequest;
					for (String keyStrHex : keyStrHex000) {
						pubKeyHashs.add(Utils.HEX.decode(keyStrHex));
					}
					response = walletService.getAccountBalanceInfo(pubKeyHashs, store);
				}
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getTransactionStatus: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String txHashHex = (String) request.get("txHash");
				if (txHashHex == null || txHashHex.isEmpty()) {
					this.outPrintJSONString(httpServletResponse,
							GetStringResponse.create("txHash is required"), watch, reqCmd);
					break;
				}
				net.bigtai.server.data.TransactionStatusRecord record = store
						.getTransactionStatus(Sha256Hash.wrap(txHashHex));
				PrunedHistoryContract.assertTransactionStatusReadable(store, record,
						"transaction");
				AbstractResponse response;
				if (record == null) {
					response = GetTransactionStatusResponse.createEmpty(txHashHex);
				} else {
					response = transactionStatusResponse(record, store);
				}
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;

			case getTransactionsStatusByAddress: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String address = (String) request.get("address");
				if (address == null || address.isEmpty()) {
					this.outPrintJSONString(httpServletResponse,
							GetStringResponse.create("address is required"), watch, reqCmd);
					break;
				}
				List<net.bigtai.server.data.TransactionStatusRecord> records = store
						.getTransactionStatusesByAddress(address);
				PrunedHistoryContract.assertTransactionStatusesReadable(store, records,
						"transaction");
				List<GetTransactionStatusResponse> items = new ArrayList<>();
				for (net.bigtai.server.data.TransactionStatusRecord r : records) {
					items.add(transactionStatusResponse(r, store));
				}
				this.outPrintJSONString(httpServletResponse,
						GetTransactionStatusResponse.GetTransactionsStatusResponse.create(items), watch, reqCmd);
			}
				break;

			case getAccountBalances: {
				if (!userDataService.ipCheck(reqCmd, contentBytes, httprequest)) {
					logger.debug("getOutputs getBalances {} {}", remoteAddr(httprequest), reqCmd);
					return;
				}
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				List<String> keyStrHex000 = Json.jsonmapper().readValue(reqStr, List.class);
				Set<byte[]> pubKeyHashs = new HashSet<>();
				for (String keyStrHex : keyStrHex000) {
					pubKeyHashs.add(Utils.HEX.decode(keyStrHex));
				}
				AbstractResponse response = walletService.getAccountBalanceInfoFromAccount(pubKeyHashs, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case findBlockEvaluation: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				requireBlockEvaluationHeightReadable(store, request);
				AbstractResponse response = this.blockService.searchBlock(request, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;

			case searchBlockByBlockHashs: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				@SuppressWarnings("unchecked")
				List<String> blockhashs = (List<String>) request.get("blockhashs");
				if (blockhashs != null) {
					for (String hashHex : blockhashs) {
						if (hashHex != null) {
							PrunedHistoryContract.assertBlockReadable(store,
									Sha256Hash.wrap(hashHex), "header");
						}
					}
				}
				AbstractResponse response = this.blockService.searchBlockByBlockHashs(request, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;

			case getBlocksByHashList: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				@SuppressWarnings("unchecked")
				List<String> hashHexs = (List<String>) request.get("hashHexs");
				if (hashHexs != null) {
					for (String hashHex : hashHexs) {
						if (hashHex != null) {
							PrunedHistoryContract.assertBlockReadable(store,
									Sha256Hash.wrap(hashHex), "block");
						}
					}
				}
				GetBlockListResponse response = this.blockService.getBlocksByHashList(hashHexs, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getBlockByHash: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				if (request.get("hashHex") != null) {
					Sha256Hash requestedHash = Sha256Hash.wrap(request.get("hashHex").toString());
					PrunedHistoryContract.assertBlockReadable(store, requestedHash, "block");
					Block block = this.blockService.getBlock(requestedHash, store);
					if (block != null) {
						if ("true".equals(request.get("text"))) {
							this.outPrintJSONString(httpServletResponse, GetStringResponse.create(block.toString()),
									watch, reqCmd);
						} else {
							this.outPointBinaryArray(httpServletResponse, block.bitcoinSerialize(), reqCmd);
						}
					} else {
						throw new NoBlockException();
					}
				} else {
					throw new NoBlockException();
				}
			}
				break;
			case adjustHeight: {
				Block block = networkParameters.getDefaultSerializer().makeBlock(bodyByte);
				this.blockServiceCreate.adjustHeightRequiredBlocks(block, store);
				this.outPointBinaryArray(httpServletResponse, block.bitcoinSerialize(), reqCmd);
			}
				break;

			case blocksFromChainLength: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				long startChainlength = Long.valueOf((String) request.get("start"));
				long endChainlength = Long.valueOf((String) request.get("end"));
				PrunedHistoryContract.requireRangeReadable(store, "blocks",
						startChainlength, endChainlength);
				GetBlockListResponse response;
				if (request.get("afterHeight") != null) {
					response = this.blockService.blocksFromChainLength(
							startChainlength,
							endChainlength,
							Long.valueOf((String) request.get("afterHeight")),
							(String) request.get("afterHash"),
							request.get("limit") == null ? null
									: Integer.valueOf((String) request.get("limit")),
							store);
				} else {
					response = this.blockService.blocksFromChainLength(
							startChainlength,
							endChainlength, store);
				}

				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case blocksFromNonChainHeight: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				long cutoffHeight = Long.parseLong(
						request.get("cutoffHeight") == null ? "1" : (String) request.get("cutoffHeight"));
				// 2026-12-22 review item 5: the unpaged non-chain form had no
				// limit clamp; a hostile limit loaded the chain into heap.
				if (request.get("limit") != null) {
					int requested = Integer.parseInt((String) request.get("limit"));
					request.put("limit", Integer.toString(Math.max(1,
							Math.min(requested, 2000))));
				}
				long maxHeight = Long.parseLong(
						request.get("maxHeight") == null ? String.valueOf(Long.MAX_VALUE)
								: (String) request.get("maxHeight"));
				PrunedHistoryContract.requireHeightRangeReadable(store, "blocks",
						cutoffHeight, maxHeight);
				int limit = Integer.parseInt(
						request.get("limit") == null ? "500" : (String) request.get("limit"));
				GetBlockListResponse response;
				if (request.get("afterHeight") != null) {
					Long afterHeight = Long.valueOf((String) request.get("afterHeight"));
					String afterHash = (String) request.get("afterHash");
					response = this.blockService.blocksFromNonChainHeigth(
							cutoffHeight, maxHeight, afterHeight, afterHash, limit, store);
				} else {
					response = this.blockService
							.blocksFromNonChainHeigth(cutoffHeight, maxHeight, limit, store);
				}
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getUserData: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String dataclassname = (String) request.get("dataclassname");
				String pubKey = (String) request.get("pubKey");
				byte[] buf = this.userDataService.getUserData(dataclassname, pubKey, store);
				this.outPointBinaryArray(httpServletResponse, buf, reqCmd);
			}
				break;
			case userDataList: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				int blocktype = (int) request.get("blocktype");
				List<String> pubKeyList = (List<String>) request.get("pubKeyList");
				AbstractResponse response = this.userDataService.getUserDataList(blocktype, pubKeyList, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case regSubtangle: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String pubkey = (String) request.get("pubkey");
				String signHex = (String) request.get("signHex");
				boolean flag = subtanglePermissionService.savePubkey(pubkey, signHex, store);
				if (flag) {
					this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmd);
				} else {
					this.outPrintJSONString(httpServletResponse, ErrorResponse.create(0), watch, reqCmd);
				}
			}
				break;
			case updateSubtangle: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String pubkey = (String) request.get("pubkey");
				String userdataPubkey = (String) request.get("userdataPubkey");
				String status = (String) request.get("status");
				subtanglePermissionService.updateSubtanglePermission(pubkey, "", userdataPubkey, status, store);
				this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmd);
			}
				break;
			case getTokenSignByAddress: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String address = (String) request.get("address");
				String tokenid = (String) request.get("tokenid");
				AbstractResponse response = this.multiSignService.getMultiSignListWithAddress(tokenid, address, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getTokenSigns: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String tokenid = (String) request.get("tokenid");
				long tokenindex = Long.parseLong(request.get("tokenindex") + "");
				int sign = Integer.parseInt(request.get("sign") + "");
				AbstractResponse response = this.multiSignService.getCountMultiSign(tokenid, tokenindex, sign, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getTokenSignByTokenid: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String tokenid = (String) request.get("tokenid");
				String tokenindex = (String) request.get("tokenindex");
				if (tokenindex == null || tokenindex.trim().isEmpty()) {
					tokenindex = "-1";
				}
				Boolean isSign = (Boolean) request.get("isSign");
				AbstractResponse response = this.multiSignService.getMultiSignListWithTokenid(tokenid,
						Integer.valueOf(tokenindex), (List<String>) request.get("addresses"), isSign != null && isSign,
						store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;

			case signToken: {
				Block block = networkParameters.getDefaultSerializer().makeBlock(bodyByte);
				if (!networkParameters.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_TOKEN_CREATION)) {
					throw new VerificationException(
							"Token creation is not allowed on chain " + networkParameters.getChainId());
				}
				this.multiSignServiceCreate.signTokenAndSaveBlock(block, store);
				this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmd);
			}
				break;

			case getTokenIndex: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String tokenid = (String) request.get("tokenid");
				AbstractResponse response = this.multiSignService.getNextTokenSerialIndex(tokenid, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getTokenById: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				AbstractResponse response = tokensService.getTokenById((String) request.get("tokenid"), store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case searchExchangeTokens: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String keyword = request.get("name") != null ? request.get("name").toString()
						: request.get("keyword") != null ? request.get("keyword").toString() : null;
				AbstractResponse response = tokensService.searchTokensByNameOrId(keyword, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case searchContractTokens: {
				AbstractResponse response = tokensService.searchContractTokens(store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getTokenPermissionedAddresses: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				final String domainNameBlockHash = (String) request.get("domainNameBlockHash");
				AbstractResponse response = this.tokenDomainnameService
						.queryDomainnameTokenPermissionedAddresses(domainNameBlockHash, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getDomainNameBlockHash: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				final String domainname = (String) request.get("domainname");
				final String token = (String) request.get("token");
				if (token == null || token.isEmpty()) {
					this.outPrintJSONString(httpServletResponse,
							this.tokenDomainnameService.queryParentDomainnameBlockHash(domainname, store), watch, reqCmd);
				} else {
					this.outPrintJSONString(httpServletResponse,
							this.tokenDomainnameService.queryDomainnameBlockHash(domainname, store), watch, reqCmd);
				}
			}
				break;
			case getStablecoinPolicy: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String tokenid = (String) request.get("tokenid");
				net.bigtai.core.StablecoinPolicy policy = tokenid == null ? null
						: StablecoinPolicySupport.latestPolicy(store, tokenid, true);
				this.outPrintJSONString(httpServletResponse,
						GetStringResponse.create(policy == null ? "" : Json.jsonmapper().writeValueAsString(policy)),
						watch, reqCmd);
			}
				break;

			case getChainNumber: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Json.jsonmapper().readValue(reqStr, Map.class);
				AbstractResponse response = blockService.getMaxConfirmedReward(store);

				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;

			case getAllConfirmedReward: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				int offset = intParam(request, "offset", 0, 0, Integer.MAX_VALUE);
				int count = intParam(request, "count", BlockService.REWARD_PAGE_DEFAULT, 1,
						BlockService.REWARD_PAGE_MAX);
				AbstractResponse response = blockService.getAllConfirmedReward(store, offset, count);
				if (response instanceof GetTXRewardListResponse rewardsResponse) {
					PrunedHistoryContract.assertRewardsReadable(store,
							rewardsResponse.getTxReward(), "reward");
				}
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;
			case getPendingTransactions: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Json.jsonmapper().readValue(reqStr, Map.class);
				// Serve the local mempool so peers can converge on the same set
				// of pending transactions even without a gossip mesh. Coinbase
				// txs are never shared (they are reward-chain internal).
				List<byte[]> serialized = new ArrayList<>();
				for (Transaction tx : mempoolService.getPending()) {
					if (tx.isCoinBase()) {
						continue;
					}
					serialized.add(tx.bitcoinSerialize());
				}
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.GetTransactionListResponse.create(serialized), watch, reqCmd);
			}
				break;
			case findRetryBlocks: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				requireBlockEvaluationHeightReadable(store, request);
				AbstractResponse response = this.blockService.findRetryBlocks(request, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;

			case getSessionRandomNum: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String pubKey = (String) request.get("pubKey");
				AbstractResponse response = this.accessPermissionedService.getSessionRandomNumResp(pubKey, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmd);
			}
				break;

			case addAccessGrant: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String pubKey = (String) request.get("pubKey");
				this.accessGrantService.addAccessGrant(pubKey, store);
				this.outPrintJSONString(httpServletResponse, AbstractResponse.createEmptyResponse(), watch, reqCmd);
			}
				break;

			case deleteAccessGrant: {
				String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
				Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
				String pubKey = (String) request.get("pubKey");
				this.accessGrantService.deleteAccessGrant(pubKey, store);
				this.outPrintJSONString(httpServletResponse, AbstractResponse.createEmptyResponse(), watch, reqCmd);
			}
				break;

			default:
				logger.warn("reqCmd {} rejected: not handled by this {} node", reqCmd,
						store.getStoreDomain());
				this.outPrintJSONString(httpServletResponse,
						ErrorResponse.create(100), watch, reqCmd);
				break;
			}
		} catch (net.bigtai.exception.DensePageException e) {
			// 2026-12-23 review item 13: a typed "smaller page" verdict. The
			// sync client branches on the code instead of matching the message.
			AbstractResponse resp = ErrorResponse.create(ErrorResponse.DENSE_PAGE);
			resp.setMessage(e.getLocalizedMessage());
			this.outPrintJSONString(httpServletResponse, resp, watch, reqCmd);
		} catch (PrunedHistoryException e) {
			logger.debug("reqCmd : {}: {}", reqCmd, e.getMessage());
			this.outPrintJSONString(httpServletResponse,
					PrunedHistoryContract.prunedError(e), watch, reqCmd);
		} catch (TransientCheckException e) {
			logger.debug("reqCmd : {}: history deferred: {}", reqCmd, e.getMessage());
			this.outPrintJSONString(httpServletResponse,
					PrunedHistoryContract.deferredError(e), watch, reqCmd);
		} catch (BlockStoreException e) {
			logger.error("reqCmd : {} from {}, size : {}, started.", reqCmd, httprequest.getRemoteAddr(),
					bodyByte.length, e);
			AbstractResponse resp = ErrorResponse.create(101);
			resp.setErrorcode(101);
			resp.setMessage(e.getLocalizedMessage());
			this.outPrintJSONString(httpServletResponse, resp, watch, reqCmd);
		} catch (NoBlockException e) {
			// A peer/bridge asking for a block this node has not synced yet is a
			// normal 404 (the client retries/syncs). Do not log it at ERROR:
			// match it with the 404 response at DEBUG and keep error-level
			// alerting for real handler failures.
			logger.debug("reqCmd : {} from {}: block not found (404)", reqCmd,
					httprequest.getRemoteAddr());
			AbstractResponse resp = ErrorResponse.create(404);
			resp.setErrorcode(404);
			resp.setMessage(e.getLocalizedMessage());
			this.outPrintJSONString(httpServletResponse, resp, watch, reqCmd);
		} catch (Throwable exception) {
			logger.error("reqCmd : {}, reqHex : {}, {},error.", reqCmd, bodyByte.length, remoteAddr(httprequest),
					exception);
			AbstractResponse resp = ErrorResponse.create(100);
			// Never return a Java stack trace (package/class names and source
			// lines) to an unauthenticated JSON-RPC caller; the full error is
			// logged above for the operator.
			resp.setMessage("internal server error");
			this.outPrintJSONString(httpServletResponse, resp, watch, reqCmd);
		} finally {
			CURRENT_REQUEST_CALLER.remove();
			store.close();
			if (watch.elapsed(TimeUnit.MILLISECONDS) > 1000)
				logger.info("{} takes {} from {}", reqCmd, watch.elapsed(TimeUnit.MILLISECONDS), remoteAddr(httprequest));
			watch.stop();
		}
	}

	private static final ThreadLocal<String> CURRENT_REQUEST_CALLER = new ThreadLocal<>();

	/**
	 * Remote caller address of the request currently handled on this thread,
	 * or {@code null} outside a request.
	 */
	protected String currentCaller() {
		return CURRENT_REQUEST_CALLER.get();
	}

	protected void batchBlock(byte[] bodyByte, HttpServletResponse httpServletResponse, Stopwatch watch,
			BlockStoreInterface store) throws Exception {
		Block block = networkParameters.getDefaultSerializer().makeBlock(bodyByte);

		if (serverConfiguration.getMyserverblockOnly()) {
			if (!blockService.existMyserverblocks(block.getPrevBlockHash(), store)) {
				AbstractResponse resp = ErrorResponse.create(101);
				resp.setErrorcode(403);
				resp.setMessage("server accept only his tip selection for validation");
				this.outPrintJSONString(httpServletResponse, resp, watch, "batchBlock");
			} else {
				blockService.batchBlock(block, store);
				// deleteRegisterBlock(block, store);
				this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, "batchBlock");
			}
		} else {
			blockService.batchBlock(block, store);
			// deleteRegisterBlock(block, store);
			this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, "batchBlock");
		}
	}

	protected void errorLimit(HttpServletResponse httpServletResponse, Stopwatch watch) throws Exception {
		AbstractResponse resp = ErrorResponse.create(101);
		resp.setErrorcode(403);
		resp.setMessage(" limit reached. ");
		this.outPrintJSONString(httpServletResponse, resp, watch, "errorLimit");
	}

	private boolean checkPermission(HttpServletResponse httpServletResponse, HttpServletRequest httprequest,
			Stopwatch watch, BlockStoreInterface store) throws Exception {
		if (!serverConfiguration.getPermissioned()) {
			return true;
		}

		if (httprequest.getRequestURI().endsWith("getSessionRandomNum")) {
			return true;
		}

		// check Permissionadmin
		String header = httprequest.getHeader("accessToken");
		String pubkey = header.split(",")[0];
		byte[] pub = Utils.HEX.decode(pubkey);
		PQKey ecKey = PQKey.fromPublicOnly(pub);

		final String address = ecKey.toAddress(networkParameters).toHex();
		if (!Utils.isBlank(serverConfiguration.getPermissionadmin())
				&& serverConfiguration.getPermissionadmin().equals(address)) {
			return true;
		}

		int count = this.accessGrantService.getCountAccessGrantByAddress(address, store);
		if (count == 0) {
			AbstractResponse resp = ErrorResponse.create(100);
			resp.setMessage("no auth");
			this.outPrintJSONString(httpServletResponse, resp, watch, "checkPermission");
			return false;
		}

		if (!checkAuth(httprequest, store)) {
			AbstractResponse resp = ErrorResponse.create(100);
			resp.setMessage("no auth");
			this.outPrintJSONString(httpServletResponse, resp, watch, "checkPermission");
			return false;
		}

		return true;
	}

	private boolean checkReady(HttpServletResponse httpServletResponse, Stopwatch watch)
			throws Exception {
		if (!serverConfiguration.checkService()) {
			AbstractResponse resp = ErrorResponse.create(103);
			resp.setMessage("service is not ready.");
			this.outPrintJSONString(httpServletResponse, resp, watch, "checkReady");
			return false;
		} else {
			return true;
		}
	}

	/**
	 * Commands that mutate stake/validator state. When {@code server.apiKey}
	 * is configured these require the key in the {@code X-Api-Key} header; an
	 * unauthenticated caller could otherwise stake, activate or withdraw on a
	 * misconfigured node.
	 */
	private static final Set<ReqCmd> SENSITIVE_POS_COMMANDS = Set.of(
			ReqCmd.stakeDeposit, ReqCmd.activateValidator, ReqCmd.processWithdrawal, ReqCmd.setValidatorKey);
	/**
	 * 2026-12-22 item 29: other state-changing admin commands were reachable
	 * without the API key whenever {@code permissioned=false}. They mutate
	 * access grants, subtangle permissions, or force a height adjustment, so
	 * they use the same fail-closed credential gate.
	 */
	private static final Set<ReqCmd> SENSITIVE_ADMIN_COMMANDS = Set.of(
			ReqCmd.regSubtangle, ReqCmd.updateSubtangle, ReqCmd.adjustHeight,
			ReqCmd.addAccessGrant, ReqCmd.deleteAccessGrant, ReqCmd.processPegOut);

	private boolean isSensitivePosCommand(ReqCmd reqCmd) {
		return SENSITIVE_POS_COMMANDS.contains(reqCmd)
				|| SENSITIVE_ADMIN_COMMANDS.contains(reqCmd);
	}

	/**
	 * M4: the admin stake mutations are fail-closed. A configured
	 * {@code server.apiKey} must be presented (constant-time compare). A node
	 * with no key configured is not "open": only a DIRECT loopback caller (the
	 * local operator) is allowed, and a forwarded request never qualifies.
	 * Without this, the default deployment let any remote client stake,
	 * activate or withdraw.
	 */
	private boolean checkApiKey(HttpServletRequest httprequest, HttpServletResponse httpServletResponse,
			Stopwatch watch, String reqCmd) throws Exception {
		String configured = serverConfiguration.getApiKey();
		String provided = httprequest.getHeader("X-Api-Key");
		if (configured != null && !configured.isBlank()) {
			if (provided != null && java.security.MessageDigest.isEqual(
					configured.getBytes(StandardCharsets.UTF_8), provided.getBytes(StandardCharsets.UTF_8))) {
				return true;
			}
			AbstractResponse resp = ErrorResponse.create(403);
			resp.setMessage("API key required for " + reqCmd);
			this.outPrintJSONString(httpServletResponse, resp, watch, reqCmd);
			return false;
		}
		// No shared key: the node operator may still use the local surface.
		// Never trust X-Forwarded-For here — a proxy header must not turn a
		// remote caller into the local admin.
		String remote = httprequest.getRemoteAddr();
		if (httprequest.getHeader("X-Forwarded-For") == null && isLoopback(remote)) {
			return true;
		}
		AbstractResponse resp = ErrorResponse.create(403);
		resp.setMessage("admin credential required for " + reqCmd
				+ " (set server.apiKey or call from localhost)");
		this.outPrintJSONString(httpServletResponse, resp, watch, reqCmd);
		return false;
	}

	private static boolean isLoopback(String address) {
		if (address == null) {
			return false;
		}
		return "127.0.0.1".equals(address)
				|| "0:0:0:0:0:0:0:1".equals(address)
				|| "::1".equals(address);
	}

	public boolean checkAuth(HttpServletRequest httprequest,
			BlockStoreInterface store) {
		String header = httprequest.getHeader("accessToken");
		boolean flag = false;
		if (header != null && !header.trim().isEmpty()) {
			HttpSession session = httprequest.getSession(true);
			if ("key_verified".equals(session.getAttribute("key_verify_flag"))) {
				return true;
			}
			String pubkey = header.split(",")[0];
			String signHex = header.split(",")[1];
			String accessToken = header.split(",")[2];
			PQKey key = PQKey.fromPublicOnly(Utils.HEX.decode(pubkey));

			byte[] buf = Utils.HEX.decode(accessToken);
			byte[] signature = Utils.HEX.decode(signHex);
			flag = net.bigtai.crypto.pq.PQScriptUtils.verifyPQ(key.getPubKey(), signature, Sha256Hash.of(buf));

			if (flag) {
				int count = this.accessPermissionedService.checkSessionRandomNumResp(pubkey, accessToken, store);
				flag = count > 0;
			}
			if (flag) {
				HttpSession a = httprequest.getSession(true);
				if (a != null) {
					a.setAttribute("key_verify_flag", "key_verified");
				}
			}
		}
		return flag;
	}

	public void writeJsonResponse(HttpServletResponse httpServletResponse, AbstractResponse response, String reqCmd)
			throws Exception {
		byte[] data = Json.jsonmapper().writeValueAsBytes(response);
		httpServletResponse.setContentLength(data.length);
		httpServletResponse.getOutputStream().write(data);
		httpServletResponse.getOutputStream().flush();
	}

	public void outPointBinaryArray(HttpServletResponse httpServletResponse, byte[] data, String reqCmd)
			throws Exception {
		httpServletResponse.setCharacterEncoding("UTF-8");

		HashMap<String, Object> result = new HashMap<>();
		result.put("dataHex", Utils.HEX.encode(data));
		httpServletResponse.getOutputStream().write(Json.jsonmapper().writeValueAsBytes(result));
		httpServletResponse.getOutputStream().flush();
	}

	public void outPrintJSONString(HttpServletResponse httpServletResponse, AbstractResponse response, Stopwatch watch,
			String reqCmd) throws Exception {
		long duration = watch.elapsed(TimeUnit.MILLISECONDS);
		response.setDuration(duration);
		writeJsonResponse(httpServletResponse, response, reqCmd);
	}

	// server may accept only block from his server
	public void register(Block block, BlockStoreInterface store) throws BlockStoreException {
		if (serverConfiguration.getMyserverblockOnly())
			blockService.insertMyserverblocks(block.getPrevBlockHash(), block.getHash(), System.currentTimeMillis(),
					store);
	}

	public void deleteRegisterBlock(Block block, BlockStoreInterface store) throws BlockStoreException {
		if (serverConfiguration.getMyserverblockOnly()) {
			blockService.deleteMyserverblocks(block.getPrevBlockHash(), store);
		}
	}

	public String remoteAddr(HttpServletRequest request) {
		return net.bigtai.server.service.UserDataService.resolveRemoteAddr(request, serverConfiguration);
	}

	/**
	 * Reads a bounded integer request field. JSON numbers and numeric strings
	 * are accepted; an absent/invalid value falls back to {@code defaultValue}.
	 */
	private void requireBlockEvaluationHeightReadable(BlockStoreInterface store,
			Map<String, Object> request)
			throws BlockStoreException, PrunedHistoryException {
		Object heightRaw = request.get("height");
		Object lastestAmount = request.get("lastestAmount");
		boolean latestSelector = lastestAmount != null
				&& !lastestAmount.toString().isEmpty()
				&& !"0".equals(lastestAmount.toString());
		if (latestSelector) {
			return;
		}
		// An absent height means "from 0" (the store query uses height >= 0);
		// on a pruned node that range reaches below the floor and must fail
		// closed instead of silently returning the retained suffix.
		long height = heightRaw == null ? 0L : Long.parseLong(heightRaw.toString());
		PrunedHistoryContract.requireHeightReadable(store, "header", height);
	}

	private static int intParam(Map<String, Object> request, String key, int defaultValue, int min, int max) {
		Object value = request == null ? null : request.get(key);
		int parsed;
		if (value instanceof Number) {
			parsed = ((Number) value).intValue();
		} else {
			try {
				parsed = value == null ? defaultValue : Integer.parseInt(value.toString().trim());
			} catch (NumberFormatException e) {
				parsed = defaultValue;
			}
		}
		return Math.max(min, Math.min(parsed, max));
	}

	/** Best-effort: record MEMPOOL status for a user-submitted transaction. */
	private void recordMempoolStatus(Transaction tx, BlockStoreInterface store) {
		try {
			TransactionStatusRecord.mark(store, tx, TransactionStatus.MEMPOOL, null, null, networkParameters);
		} catch (Exception e) {
			// status tracking is best-effort
		}
	}

	/**
	 * Serves a transaction status. CONFIRMED is derived on read from the
	 * block's confirmed flag (the confirm path no longer writes it, see
	 * a8fda429b) so clients polling for CONFIRMED still observe finality.
	 */
	private GetTransactionStatusResponse transactionStatusResponse(
			net.bigtai.server.data.TransactionStatusRecord record, BlockStoreInterface store) {
		net.bigtai.server.data.TransactionStatus status = record.getStatus();
		Sha256Hash blockHash = record.getBlockHash();
		if (blockHash != null && status != net.bigtai.server.data.TransactionStatus.CONFIRMED
				&& status != net.bigtai.server.data.TransactionStatus.DROPPED) {
			try {
				if (store.isBlockConfirmed(blockHash)) {
					status = net.bigtai.server.data.TransactionStatus.CONFIRMED;
				}
			} catch (Exception e) {
				logger.debug("confirm-status derivation failed for {}: {}", record.getTxHash(), e.getMessage());
			}
		}
		return GetTransactionStatusResponse.create(record.getTxHash().toString(), status.name(),
				blockHash == null ? null : blockHash.toString(), record.getChainlength(), record.getAddress(),
				record.getCreatedTime(), record.getUpdatedTime());
	}
}
