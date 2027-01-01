package net.bigtai.server;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import net.bigtai.core.Address;
import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.layer0.service.PayMultiSignService;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.response.GetStringResponse;
import net.bigtai.response.GetTokensResponse;
import net.bigtai.response.OkResponse;
import net.bigtai.bridge.BridgeService;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.FeeService;
import net.bigtai.server.service.SlashingService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.ValidatorDutyService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Layer-0 settlement chain REST API. Extends {@link BaseDispatcherController}
 * with the commands that only Layer 0 provides.
 *
 * <p>Layer-0-only services (unavailable on the layer-1 nodes):
 * <ul>
 *   <li>token creation ({@code signToken} in the base is chain-gated: only the
 *       Layer-0 params allow {@code BLOCKTYPE_TOKEN_CREATION})</li>
 *   <li>token search ({@code searchTokens}, {@code searchWebTokens},
 *       {@code searchExchangeTokens})</li>
 *   <li>multi-sign payment ({@code launchPayMultiSign}, {@code payMultiSign},
 *       {@code getPayMultiSignList}, {@code getPayMultiSignAddressList},
 *       {@code payMultiSignDetails})</li>
 *   <li>bridge peg in/out ({@code processPegIn}, {@code processPegOut})</li>
 *   <li>cross-chain anchors ({@code getAnchors})</li>
 *   <li>PoS consensus ({@code stakeDeposit},
 *       {@code getValidators}, {@code getBaseFee}, {@code setValidatorKey},
 *       {@code getValidatorKey}, {@code submitAttestation},
 *       {@code getAttestations}, {@code submitSlashingProof},
 *       {@code processWithdrawal}, {@code requestValidatorExit})</li>
 *   <li>extended output queries ({@code getOutputByKey},
 *       {@code getOutputsHistory})</li>
 * </ul>
 */
@RestController
@RequestMapping("/")
public class DispatcherController extends BaseDispatcherController {

	private static final Logger logger = LoggerFactory.getLogger(DispatcherController.class);

	@Autowired
	private PayMultiSignService payMultiSignService;
	@Autowired(required = false)
	private BridgeService bridgeService;
	@Autowired
	private CasperService casperService;
	@Autowired
	private SlashingService slashingService;
	@Autowired
	private StakeService stakeService;
	@Autowired
	private FeeService feeService;
	@Autowired
	private ValidatorDutyService validatorDutyService;

	@Autowired
	private net.bigtai.server.service.GhostService ghostService;

	@Override
	protected String getChainName() {
		return "Bigtangle";
	}

	/**
	 * 2026-12-22 review item 24: {@code getAnchors} passed the caller's limit
	 * straight into the store query, so one unauthenticated request could load
	 * an unbounded anchor table into memory. Default and clamp like the other
	 * paged endpoints.
	 */
	static final int DEFAULT_ANCHOR_QUERY_LIMIT = 100;
	static final int MAX_ANCHOR_QUERY_LIMIT = 1000;

	/**
	 * R6: processPegOut scans every confirmed anchor and may contact vault
	 * operators. Keep it single-flight and rate-limited so a caller cannot
	 * queue unbounded scans or race release attempts.
	 */
	static final long PROCESS_PEG_OUT_MIN_INTERVAL_MS = 2000L;
	private final java.util.concurrent.atomic.AtomicBoolean processPegOutRunning =
			new java.util.concurrent.atomic.AtomicBoolean();
	private final java.util.concurrent.atomic.AtomicLong processPegOutLastRunMs =
			new java.util.concurrent.atomic.AtomicLong();

	/**
	 * Item 2 (2026-12-26 review): getBridgeProof and getBridgeUpdate build
	 * certificate chains from local chain data. Bound them to one in-flight
	 * request each with a short minimum interval so repeated calls cannot
	 * exhaust a node's memory or CPU; excess calls get the same 429 envelope
	 * processPegOut uses.
	 */
	static final long BRIDGE_PROOF_MIN_INTERVAL_MS = 250L;
	static final int MAX_BRIDGE_READ_CALLERS = 1024;
	private final java.util.concurrent.ConcurrentHashMap<String, BridgeReadSlot>
			bridgeReadSlots = new java.util.concurrent.ConcurrentHashMap<>();

	private static final class BridgeReadSlot {
		final java.util.concurrent.atomic.AtomicBoolean running =
				new java.util.concurrent.atomic.AtomicBoolean();
		final java.util.concurrent.atomic.AtomicLong lastRunMs =
				new java.util.concurrent.atomic.AtomicLong();
	}

	private BridgeReadSlot bridgeReadSlot(String reqCmdName, String caller) {
		String key = reqCmdName + "|" + (caller == null ? "" : caller);
		BridgeReadSlot existing = bridgeReadSlots.get(key);
		if (existing != null) {
			return existing;
		}
		if (bridgeReadSlots.size() >= MAX_BRIDGE_READ_CALLERS) {
			long now = System.currentTimeMillis();
			bridgeReadSlots.entrySet().removeIf(entry ->
					!entry.getValue().running.get()
							&& now - entry.getValue().lastRunMs.get()
									>= BRIDGE_PROOF_MIN_INTERVAL_MS);
		}
		if (bridgeReadSlots.size() >= MAX_BRIDGE_READ_CALLERS) {
			// Every slot is recent or in flight: evict the least recently
			// used idle caller so a flood of addresses cannot grow the map
			// without bound.
			java.util.Map.Entry<String, BridgeReadSlot> oldest = null;
			for (java.util.Map.Entry<String, BridgeReadSlot> entry
					: bridgeReadSlots.entrySet()) {
				if (entry.getValue().running.get()) {
					continue;
				}
				if (oldest == null || entry.getValue().lastRunMs.get()
						< oldest.getValue().lastRunMs.get()) {
					oldest = entry;
				}
			}
			if (oldest != null) {
				bridgeReadSlots.remove(oldest.getKey(), oldest.getValue());
			}
		}
		return bridgeReadSlots.computeIfAbsent(key, k -> new BridgeReadSlot());
	}

	private boolean bridgeReadThrottled(String reqCmdName, String caller,
			HttpServletResponse response, Stopwatch watch) throws Exception {
		BridgeReadSlot slot = bridgeReadSlot(reqCmdName, caller);
		long now = System.currentTimeMillis();
		if (now - slot.lastRunMs.get() < BRIDGE_PROOF_MIN_INTERVAL_MS
				|| !slot.running.compareAndSet(false, true)) {
			net.bigtai.response.AbstractResponse throttled = ErrorResponse.create(429);
			throttled.setMessage(reqCmdName + " is rate-limited; retry later");
			this.outPrintJSONString(response, throttled, watch, reqCmdName);
			return true;
		}
		return false;
	}

	private void endBridgeRead(String reqCmdName, String caller) {
		BridgeReadSlot slot = bridgeReadSlot(reqCmdName, caller);
		slot.lastRunMs.set(System.currentTimeMillis());
		slot.running.set(false);
	}

	static int clampAnchorQueryLimit(Object requested) {
		if (requested == null) {
			return DEFAULT_ANCHOR_QUERY_LIMIT;
		}
		try {
			// 2026-12-19 review: parse as BigInteger so values above
			// Long.MAX_VALUE still clamp to MAX instead of falling back to the
			// default (the documented cap must apply to every oversized number).
			BigInteger value = new BigInteger(String.valueOf(requested).trim());
			if (value.signum() <= 0) {
				return DEFAULT_ANCHOR_QUERY_LIMIT;
			}
			if (value.compareTo(BigInteger.valueOf(MAX_ANCHOR_QUERY_LIMIT)) >= 0) {
				return MAX_ANCHOR_QUERY_LIMIT;
			}
			return value.intValue();
		} catch (NumberFormatException invalid) {
			return DEFAULT_ANCHOR_QUERY_LIMIT;
		}
	}

	static long parseSinceHeight(Object requested) {
		if (requested == null) {
			return 0L;
		}
		try {
			return Math.max(0L, Long.parseLong(String.valueOf(requested).trim()));
		} catch (NumberFormatException invalid) {
			return 0L;
		}
	}

	/**
	 * Optional deterministic anchor-paging cursor (64-hex block hash). Absent or
	 * malformed values fall back to the legacy height-only query so old clients
	 * keep their exact behavior.
	 */
	static String parseSinceBlockHash(Object requested) {
		if (requested == null) {
			return null;
		}
		String value = requested.toString().trim();
		return value.matches("[0-9a-fA-F]{64}") ? value.toLowerCase(java.util.Locale.ROOT) : null;
	}

	@Override
	protected boolean handleLayerSpecific(ReqCmd reqCmd, byte[] bodyByte, HttpServletResponse httpServletResponse,
			Stopwatch watch, BlockStoreInterface store, String reqCmdName) throws Exception {
		switch (reqCmd) {
		case processPegIn: {
			if (bridgeService == null) {
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(503), watch, reqCmdName);
				return true;
			}
			// Accept a SIGNED transaction that spends the source UTXO and
			// pays the vault. BridgeService verifies the input scriptSig
			// (ownership proof) before anything is locked — a raw outpoint +
			// beneficiary is never enough to lock someone else's UTXO.
			Transaction tx = networkParameters.getDefaultSerializer().makeTransaction(bodyByte);
			bridgeService.processPegIn(tx, store);
			this.outPrintJSONString(httpServletResponse,
					new net.bigtai.response.OkResponse(), watch, reqCmdName);
			return true;
		}
		case processPegOut: {
			if (bridgeService == null) {
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(503), watch, reqCmdName);
				return true;
			}
			long now = System.currentTimeMillis();
			if (now - processPegOutLastRunMs.get() < PROCESS_PEG_OUT_MIN_INTERVAL_MS
					|| !processPegOutRunning.compareAndSet(false, true)) {
				net.bigtai.response.AbstractResponse throttled =
						net.bigtai.response.ErrorResponse.create(429);
				throttled.setMessage("processPegOut is rate-limited; retry later");
				this.outPrintJSONString(httpServletResponse, throttled, watch, reqCmdName);
				return true;
			}
			// Process peg-out for confirmed anchors with an embedded burn.
			// Anchors are keyed by their L1 chain id (NOT this node's own
			// chain id, which on L0 is always "L0") — so iterate every
			// confirmed anchor; processPegOut is idempotent (already-spent
			// vaults are skipped), making this a safe manual retry for
			// previously-failed peg-outs (F7).
			int attempted = 0;
			int failed = 0;
			try {
				for (net.bigtai.server.data.AnchorRecord anchor : store.getAllAnchors()) {
					if (anchor.isConfirmed() && anchor.getBurnJson() != null && !anchor.getBurnJson().isEmpty()) {
						try {
							bridgeService.processPegOut(anchor, store);
							attempted++;
						} catch (Exception e) {
							failed++;
							logger.warn("processPegOut failed for anchor {} on chain {} height {}: {}",
									anchor.getBlockHash(), anchor.getChainId(), anchor.getL1Height(),
									e.getMessage(), e);
						}
					}
				}
				logger.info("processPegOut: attempted {} confirmed anchor burns, {} failed", attempted, failed);
				this.outPrintJSONString(httpServletResponse,
						new net.bigtai.response.OkResponse(), watch, reqCmdName);
			} finally {
				processPegOutLastRunMs.set(System.currentTimeMillis());
				processPegOutRunning.set(false);
			}
			return true;
		}
		case getBridgeInfo: {
			if (bridgeService == null) {
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(503), watch, reqCmdName);
				return true;
			}
			Map<String, Object> info = new HashMap<>();
			info.put("active", bridgeService.isActive());
			info.put("vaultAddress", bridgeService.vaultAddress().toBase58());
			info.put("vaultScriptHex", Utils.HEX.encode(bridgeService.vaultScript().getProgram()));
			String json = Json.jsonmapper().writeValueAsString(info);
			httpServletResponse.setCharacterEncoding("UTF-8");
			httpServletResponse.getOutputStream().write(json.getBytes(StandardCharsets.UTF_8));
			return true;
		}
		case getBridgeState: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = reqStr.trim().isEmpty()
					? new HashMap<>()
					: Json.jsonmapper().readValue(reqStr, Map.class);
			String sourceChainId = request.get("sourceChainId") != null
					? request.get("sourceChainId").toString()
					: networkParameters.getChainId();
			try {
				net.bigtai.bridge.lightclient.BridgeLightClientState state =
						net.bigtai.bridge.lightclient.BridgeLightClientStore.current(
								sourceChainId, networkParameters, store);
				this.outPointBinaryArray(httpServletResponse,
						net.bigtai.bridge.lightclient.BridgeLightClientStore.encode(state),
						reqCmdName);
			} catch (Exception e) {
				logger.warn("getBridgeState failed for source {}: {}", sourceChainId, e.getMessage());
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(404), watch, reqCmdName);
			}
			return true;
		}
		case getBridgeStates: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = reqStr.trim().isEmpty()
					? new HashMap<>()
					: Json.jsonmapper().readValue(reqStr, Map.class);
			String sourceChainId = request.get("sourceChainId") != null
					? request.get("sourceChainId").toString()
					: networkParameters.getChainId();
			try {
				java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states =
						net.bigtai.bridge.lightclient.BridgeLightClientStore.recentTrustedStates(
								sourceChainId, networkParameters, store,
								net.bigtai.bridge.lightclient.BridgeLightClientStore
										.MAX_RECENT_TRUSTED_STATES);
				if (states == null || states.isEmpty()) {
					throw new IllegalStateException("no trusted bridge state for " + sourceChainId);
				}
				this.outPointBinaryArray(httpServletResponse,
						net.bigtai.bridge.lightclient.BridgeLightClientStore.encodeStateList(states),
						reqCmdName);
			} catch (Exception e) {
				logger.warn("getBridgeStates failed for source {}: {}", sourceChainId, e.getMessage());
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(404), watch, reqCmdName);
			}
			return true;
		}
		case getBridgeProof: {
			if (bridgeReadThrottled(reqCmdName, currentCaller(),
					httpServletResponse, watch)) {
				return true;
			}
			try {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			try {
				long fromEpoch = Long.parseLong(String.valueOf(request.getOrDefault("fromEpoch", "0")));
				long targetEpoch;
				if (request.get("targetEpoch") == null
						|| "latest".equalsIgnoreCase(request.get("targetEpoch").toString())) {
					net.bigtai.core.TXReward maxReward = store.getMaxConfirmedReward();
					Block tip = maxReward == null ? null : store.get(maxReward.getBlockHash());
					net.bigtai.server.service.CasperService.ChainFinalityAnchor fin =
							net.bigtai.server.service.CasperService.finalizedAnchorOnAncestry(
									tip, store, networkParameters.getSlotsPerEpoch());
					if (fin == null) {
						throw new IllegalStateException("no finalized checkpoint available");
					}
					targetEpoch = fin.epoch();
				} else {
					targetEpoch = Long.parseLong(String.valueOf(request.get("targetEpoch")));
				}
				Object fromHashRaw = request.get("fromCheckpoint");
				Sha256Hash fromCheckpoint = fromHashRaw == null || fromHashRaw.toString().isEmpty()
						? null : Sha256Hash.wrap(fromHashRaw.toString());
				Object lockHashRaw = request.get("lockBlockHash");
				if (lockHashRaw == null) {
					throw new IllegalArgumentException("lockBlockHash is required");
				}
				Sha256Hash lockBlockHash = Sha256Hash.wrap(lockHashRaw.toString());
				int txIndex = request.get("txIndex") == null ? 0
						: Integer.parseInt(request.get("txIndex").toString());
				net.bigtai.bridge.lightclient.BridgeProofBundle bundle =
						net.bigtai.bridge.lightclient.BridgeProofService.buildProofBundleChoosingTarget(
								networkParameters.getChainId(), fromEpoch, fromCheckpoint,
								targetEpoch, lockBlockHash, txIndex, networkParameters, store);
				this.outPointBinaryArray(httpServletResponse, bundle.toByteArray(), reqCmdName);
			} catch (Exception e) {
				logger.warn("getBridgeProof failed: {}", e.getMessage());
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(404), watch, reqCmdName);
			}
			} finally {
				endBridgeRead(reqCmdName, currentCaller());
			}
			return true;
		}
		case getBridgeUpdate: {
			if (bridgeReadThrottled(reqCmdName, currentCaller(),
					httpServletResponse, watch)) {
				return true;
			}
			try {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			try {
				long fromEpoch = Long.parseLong(String.valueOf(request.getOrDefault("fromEpoch", "0")));
				long targetEpoch;
				if (request.get("targetEpoch") == null
						|| "latest".equalsIgnoreCase(request.get("targetEpoch").toString())) {
					net.bigtai.core.TXReward maxReward = store.getMaxConfirmedReward();
					Block tip = maxReward == null ? null : store.get(maxReward.getBlockHash());
					net.bigtai.server.service.CasperService.ChainFinalityAnchor fin =
							net.bigtai.server.service.CasperService.finalizedAnchorOnAncestry(
									tip, store, networkParameters.getSlotsPerEpoch());
					if (fin == null) {
						throw new IllegalStateException("no finalized checkpoint available");
					}
					targetEpoch = fin.epoch();
				} else {
					targetEpoch = Long.parseLong(String.valueOf(request.get("targetEpoch")));
				}
				Object fromHashRaw = request.get("fromCheckpoint");
				Sha256Hash fromCheckpoint = fromHashRaw == null || fromHashRaw.toString().isEmpty()
						? null : Sha256Hash.wrap(fromHashRaw.toString());
				net.bigtai.bridge.lightclient.BridgeLightClientUpdate update =
						net.bigtai.bridge.lightclient.BridgeProofService.buildLightClientUpdate(
								networkParameters.getChainId(), fromEpoch, fromCheckpoint,
								targetEpoch, networkParameters, store);
				this.outPointBinaryArray(httpServletResponse, update.toByteArray(), reqCmdName);
			} catch (Exception e) {
				logger.warn("getBridgeUpdate failed: {}", e.getMessage());
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(404), watch, reqCmdName);
			}
			} finally {
				endBridgeRead(reqCmdName, currentCaller());
			}
			return true;
		}
		case signVaultReleaseRequest: {
			if (bridgeService == null) {
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(503), watch, reqCmdName);
				return true;
			}
			try {
				net.bigtai.bridge.VaultReleaseRequest request =
						net.bigtai.bridge.VaultReleaseRequest.fromBytes(bodyByte);
				net.bigtai.bridge.VaultReleasePartialSignature partial =
						bridgeService.signVaultReleaseRequest(request, store);
				httpServletResponse.setCharacterEncoding("UTF-8");
				httpServletResponse.getOutputStream().write(partial.toBytes());
			} catch (Exception e) {
				logger.warn("signVaultReleaseRequest rejected: {}", e.getMessage());
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(400), watch, reqCmdName);
			}
			return true;
		}
		case submitVaultReleasePartial: {
			if (bridgeService == null) {
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(503), watch, reqCmdName);
				return true;
			}
			try {
				net.bigtai.bridge.VaultReleasePartialSubmission submission =
						net.bigtai.bridge.VaultReleasePartialSubmission.fromBytes(bodyByte);
				Sha256Hash releaseHash = bridgeService.submitVaultReleasePartial(
						submission.getRequest(), submission.getPartial(), store);
				Map<String, Object> result = new HashMap<>();
				result.put("submitted", Boolean.TRUE);
				result.put("releaseBlockHash", releaseHash == null ? null : releaseHash.toString());
				httpServletResponse.setCharacterEncoding("UTF-8");
				httpServletResponse.getOutputStream().write(
						Json.jsonmapper().writeValueAsBytes(result));
			} catch (Exception e) {
				logger.warn("submitVaultReleasePartial rejected: {}", e.getMessage());
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(400), watch, reqCmdName);
			}
			return true;
		}
		case getOutputsHistory: {
			outputHistory(bodyByte, httpServletResponse, watch, store);
			return true;
		}
		case searchTokens: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			GetTokensResponse response = tokensService.searchTokens((String) request.get("name"), store);
			this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			return true;
		}
		case searchWebTokens: {
			AbstractResponse response = tokensService.getWebTokensList(store);
			this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			return true;
		}
		case searchExchangeTokens: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			String keyword = request.get("name") != null ? request.get("name").toString()
					: request.get("keyword") != null ? request.get("keyword").toString() : null;
			GetTokensResponse response = tokensService.searchTokensByNameOrId(keyword, store);
			this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			return true;
		}
		case launchPayMultiSign: {
			this.payMultiSignService.launchPayMultiSign(bodyByte, store);
			this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
			return true;
		}
		case payMultiSign: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			AbstractResponse response = this.payMultiSignService.payMultiSign(request, store);
			this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			return true;
		}
		case getPayMultiSignList: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			List<String> keyStrHex000 = Json.jsonmapper().readValue(reqStr, List.class);
			AbstractResponse response = this.payMultiSignService.getPayMultiSignList(keyStrHex000, store);
			this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			return true;
		}
		case getPayMultiSignAddressList: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			String orderid = (String) request.get("orderid");
			AbstractResponse response = this.payMultiSignService.getPayMultiSignAddressList(orderid, store);
			this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			return true;
		}
		case payMultiSignDetails: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			String orderid = (String) request.get("orderid");
			AbstractResponse response = this.payMultiSignService.getPayMultiSignDetails(orderid, store);
			this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			return true;
		}
		case getOutputByKey: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			String hexStr = (String) request.get("hexStr");
			AbstractResponse response = walletService.getOutputsWithHexStr(hexStr, store);
			this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			return true;
		}
		case getAnchors: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			String chainId = (String) request.get("chainId");
			long sinceHeight = parseSinceHeight(request.get("sinceHeight"));
			String sinceBlockHash = parseSinceBlockHash(request.get("sinceBlockHash"));
			String blockHash = parseSinceBlockHash(request.get("blockHash"));
			int limit = clampAnchorQueryLimit(request.get("limit"));
			List<AnchorRecord> anchors;
			if (blockHash != null) {
				// C-3: a targeted lookup lets the L1 watcher re-check a locally
				// confirmed anchor below its fetch floor after L0 may have
				// unconfirmed it.
				AnchorRecord anchor = store.getAnchorByBlockHash(Sha256Hash.wrap(blockHash));
				anchors = anchor == null || (chainId != null && !chainId.equals(anchor.getChainId()))
						? List.of() : List.of(anchor);
			} else if (sinceBlockHash != null) {
				anchors = store.getAnchorsByChainId(chainId, sinceHeight, sinceBlockHash, limit);
			} else {
				anchors = store.getAnchorsByChainId(chainId, sinceHeight, limit);
			}
			String json = Json.jsonmapper().writeValueAsString(anchors);
			httpServletResponse.setCharacterEncoding("UTF-8");
			httpServletResponse.getOutputStream().write(json.getBytes(StandardCharsets.UTF_8));
			return true;
		}
		case submitAttestation: {
			AttestationData att = Json.jsonmapper().readValue(bodyByte, AttestationData.class);
			casperService.processVote(att, store);
			this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
			return true;
		}
		case getAttestations: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			long slot = Long.parseLong(request.getOrDefault("slot", "0").toString());
			List<AttestationData> attestations = store.getAttestationsForSlot(slot);
			Map<String, Object> result = new HashMap<>();
			result.put("attestations", attestations);
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(
							Json.jsonmapper().writeValueAsString(result)), watch, reqCmdName);
			return true;
		}
		case processWithdrawal: {
			// STK-N6 (2026-12-15 review, user-approved): the admin endpoint is
			// removed. Bond release already runs on the consensus confirm path
			// (PosTransitionService -> processWithdrawalsThrough), and driving it
			// from this node's local finalized checkpoint can diverge from peers.
			// Answer explicitly so an operator does not mistake a silent no-op
			// for a completed release.
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.ErrorResponse.create(410), watch, reqCmdName);
			return true;
		}
		case requestValidatorExit: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			String pubkeyHex = (String) request.get("pubkey");
			String signatureHex = (String) request.get("signature");
			// The validator MUST prove key ownership with a signature; the
			// exit travels as a consensus BLOCKTYPE_EXIT block.
			if (signatureHex == null || signatureHex.isEmpty()) {
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(403), watch, reqCmdName);
				return true;
			}
			stakeService.submitExit(Utils.HEX.decode(pubkeyHex),
					Utils.HEX.decode(signatureHex), store);
			this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
			return true;
		}
		case submitSlashingProof: {
			AttestationData att1 = null, att2 = null;
			Map<String, Object> req = null;
			try {
				req = Json.jsonmapper().readValue(bodyByte, Map.class);
				if (req.containsKey("attestation1")) {
					att1 = Json.jsonmapper().convertValue(req.get("attestation1"), AttestationData.class);
				}
				if (req.containsKey("attestation2")) {
					att2 = Json.jsonmapper().convertValue(req.get("attestation2"), AttestationData.class);
				}
			} catch (Exception e) {
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(400), watch, reqCmdName);
				return true;
			}
			if (req != null && req.get("bridgeSigning1") != null) {
				net.bigtai.core.BridgeSigningRecord record1 =
						SlashingService.parseBridgeSigningRecord(req.get("bridgeSigning1"));
				if (record1 == null) {
					this.outPrintJSONString(httpServletResponse,
							net.bigtai.response.ErrorResponse.create(403), watch, reqCmdName);
					return true;
				}
				net.bigtai.core.BridgeSigningRecord record2 = req.get("bridgeSigning2") != null
						? SlashingService.parseBridgeSigningRecord(req.get("bridgeSigning2"))
						: null;
				String proofKey = record1.digest() + "|" + record1.getSignature()
						+ "|" + (record2 != null
								? record2.digest() + "|" + record2.getSignature()
								: "fin=branch");
				if (!slashingService.claimProofKey(proofKey)) {
					this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
					return true;
				}
				boolean slashable;
				boolean submitted = false;
				try {
					if (record2 != null) {
						slashable = SlashingService.isSlashableBridgeSidecar(record1, record2,
								store, networkParameters);
					} else {
						// R5 review fix: never trust a caller-supplied
						// finalizedEpoch. Use the node's branch-finalized anchor.
						net.bigtai.server.service.CasperService.ChainFinalityAnchor branchFinality =
								SlashingService.finalizedAnchorAtLocalTip(store,
										networkParameters);
						slashable = SlashingService.contradictsFinalizedCheckpoint(record1,
								branchFinality, store, networkParameters);
					}
					if (!slashable) {
						this.outPrintJSONString(httpServletResponse,
								net.bigtai.response.ErrorResponse.create(403), watch, reqCmdName);
						return true;
					}
					stakeService.submitBridgeSlashing(req, store);
					submitted = true;
				} finally {
					if (!submitted) {
						slashingService.releaseProofKey(proofKey);
					}
				}
				this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
				return true;
			}
			// A slashing proof must carry TWO attestations from the SAME
			// validator. The cheap structural check runs before any expensive
			// cryptography.
			if (att1 == null || att2 == null
					|| !SlashingService.isWellFormedEvidence(att1)
					|| !SlashingService.isWellFormedEvidence(att2)
					|| !java.util.Arrays.equals(att1.getValidatorPubkey(), att2.getValidatorPubkey())) {
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(403), watch, reqCmdName);
				return true;
			}
			// C-4: the endpoint is unauthenticated and signature verification is
			// expensive. Claim the evidence BEFORE verifying or proposing it, so
			// re-submitting the same proof cannot force another PQ verification
			// round. Release the claim on any failed attempt so a genuine retry
			// still works.
			if (!slashingService.claimProof(att1, att2)) {
				this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
				return true;
			}
			boolean submitted = false;
			try {
				if (!casperService.verifyAttestation(att1)
						|| !casperService.verifyAttestation(att2)) {
					this.outPrintJSONString(httpServletResponse,
							net.bigtai.response.ErrorResponse.create(403), watch, reqCmdName);
					return true;
				}
				// K1 (2026-12-04 review): the endpoint must accept exactly what
				// block validation accepts. Surround is disabled until the vote
				// source is bound to the target's chain-derived justified
				// checkpoint (K3/C3); a post-reorg source regression is not an
				// offence.
				if (!net.bigtai.server.service.SlashingService.isSlashableAttestationPair(att1, att2)) {
					this.outPrintJSONString(httpServletResponse,
							net.bigtai.response.ErrorResponse.create(400), watch, reqCmdName);
					return true;
				}
				stakeService.submitSlashing(att1, att2, store);
				submitted = true;
			} finally {
				if (!submitted) {
					slashingService.releaseProof(att1, att2);
				}
			}
			this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
			return true;
		}
		case stakeDeposit: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			// Security: never accept a raw private key over HTTP. The STAKE
			// transaction is signed with the server's CONFIGURED validator
			// key (pos.validatorKey), and the request pubkey must match it.
			if (request.containsKey("privateKey")) {
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(403), watch, reqCmdName);
				return true;
			}
			String pubkeyHex = (String) request.get("pubkey");
			PQKey configuredKey = validatorDutyService.getValidatorKey();
			if (configuredKey == null) {
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(403), watch, reqCmdName);
				return true;
			}
			if (!Utils.HEX.encode(configuredKey.getPublicKeyBytes()).equals(pubkeyHex)) {
				this.outPrintJSONString(httpServletResponse,
						net.bigtai.response.ErrorResponse.create(403), watch, reqCmdName);
				return true;
			}
			PQKey depositKey = configuredKey;
			String amountStr = (String) request.get("amount");
			java.math.BigInteger amount = new java.math.BigInteger(amountStr);
			Address addr = Address.fromHash160(networkParameters, Utils.sha256hash160(depositKey.getPubKey()));
			List<UTXO> utxos = store.getOpenTransactionOutputs(addr.toBase58());
			UTXO selected = null;
			for (UTXO u : utxos) {
				if (u.getValue().getValue().compareTo(amount) >= 0
						&& java.util.Arrays.equals(u.getValue().getTokenid(), NetworkParameters.BIGT_AI_TOKENID)) {
					selected = u;
					break;
				}
			}
			if (selected == null) {
				this.outPrintJSONString(httpServletResponse, ErrorResponse.create(404), watch, reqCmdName);
				return true;
			}
			if (request.containsKey("withdrawalCredentials")) {
				stakeService.processDeposit(selected,
						Utils.HEX.decode((String) request.get("withdrawalCredentials")), depositKey, store);
			} else {
				stakeService.processDeposit(selected, depositKey.getPubKey(), depositKey, store);
			}
			this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
			return true;
		}
		case activateValidator: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			String pubkeyHex = (String) request.get("pubkey");
			long epoch = Long.parseLong(request.getOrDefault("epoch", "0").toString());
			stakeService.activateValidator(Utils.HEX.decode(pubkeyHex), epoch, store);
			this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
			return true;
		}
		case getValidators: {
			List<StakeRecord> validators = store.getActiveStakeDeposits();
			Map<String, Object> result = new HashMap<>();
			result.put("validators", validators);
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(
							Json.jsonmapper().writeValueAsString(result)), watch, reqCmdName);
			return true;
		}
		case getOptimisticFinality: {
			// Advisory, read-only: the confirmed head's current vote weight vs
			// total active stake, plus the justified/finalized checkpoints.
			// No consensus effect — the FFG finality rules are unchanged.
			net.bigtai.response.OptimisticFinalityResponse resp =
					net.bigtai.response.OptimisticFinalityResponse.create();
			net.bigtai.core.TXReward head = store.getMaxConfirmedReward();
			if (head != null && head.getBlockHash() != null) {
				resp.setHeadBlockHash(head.getBlockHash().toString());
				resp.setChainLength(head.getChainLength());
				long weight = ghostService.branchVoteWeight(head.getBlockHash(), store);
				java.math.BigInteger total = stakeService.getTotalActiveStake(store);
				resp.setHeadVoteWeight(String.valueOf(weight));
				resp.setTotalStake(total.toString());
				// C4 (review: consensus critic): consensus uses the STRICT
				// Casper rule 3 * voted > 2 * total. Reporting >= 2/3 made this
				// read-only diagnostic claim a supermajority at exactly 2/3,
				// where justification/finalization would refuse. Mirror the
				// consensus predicate exactly so the diagnostic cannot mislead.
				resp.setSupermajority(hasStrictSupermajority(java.math.BigInteger.valueOf(weight), total));
			}
			CasperService.Checkpoint justified = casperService.getJustifiedCheckpoint(store);
			if (justified != null) {
				resp.setJustifiedEpoch(justified.getEpoch());
				resp.setJustifiedBlockHash(
						justified.getBlockHash() != null ? justified.getBlockHash().toString() : null);
			}
			CasperService.Checkpoint finalized = casperService.getLastFinalizedCheckpoint(store);
			if (finalized != null) {
				resp.setFinalizedEpoch(finalized.getEpoch());
				resp.setFinalizedBlockHash(
						finalized.getBlockHash() != null ? finalized.getBlockHash().toString() : null);
			}
			this.outPrintJSONString(httpServletResponse, resp, watch, reqCmdName);
			return true;
		}
		case getBaseFee: {
			Map<String, Object> result = new HashMap<>();
			if (networkParameters != null && networkParameters.isFeeScheduleActive()) {
				result.put("baseFee", networkParameters.getFeeSchedule().getBaseFee());
				result.put("feeRatePerKb", networkParameters.getFeeSchedule().getFeeRatePerKb());
				result.put("feeDefault", networkParameters.getFeeSchedule().getBaseFee());
				result.put("policyVersion", networkParameters.getFeeSchedule().getVersion());
				result.put("includedWeight", networkParameters.getFeeSchedule().getIncludedWeight());
				result.put("feeScheduleEnabled", true);
			} else {
				result.put("baseFee", feeService.getBaseFee());
				result.put("feeDefault", networkParameters != null
						? networkParameters.getDefaultFee()
						: Coin.FEE_DEFAULT.getValue().longValue());
				result.put("feeScheduleEnabled", false);
			}
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(
							Json.jsonmapper().writeValueAsString(result)), watch, reqCmdName);
			return true;
		}
		case setValidatorKey: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			String keyHex = (String) request.get("privateKey");
			if (keyHex != null && !keyHex.isEmpty()) {
				PQKey key = PQKey.createNew();
			}
			this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
			return true;
		}
		case getValidatorKey: {
			Map<String, Object> result = new HashMap<>();
			result.put("configured", validatorDutyService.getValidatorKey() != null);
			PQKey key = validatorDutyService.getValidatorKey();
			if (key != null) {
				result.put("pubkey", Utils.HEX.encode(key.getPubKey()));
			}
			// CR-1/CR-4 (plan §16.30 Option B, §16.31): observable imported-floor
			// validator exclusion status. CR-8/M-5/V-7: read-only, pure diagnostic
			// that reports the LAST ENFORCED decision with its slot (or
			// not-evaluated when this node's gate has not evaluated yet) and never
			// starts a probe, increments the counters, replaces lastDecision() or
			// emits a state-change log. It skips the report entirely when no
			// validator key is configured or parameters are absent.
			if (key == null) {
				result.put("validatorDutyAllowed", false);
				result.put("validatorDutyGateRole", "not-applicable");
				result.put("validatorDutyGateReason",
						"not-applicable: no validator key configured");
			} else if (networkParameters == null) {
				result.put("validatorDutyAllowed", false);
				result.put("validatorDutyGateRole", "unavailable");
				result.put("validatorDutyGateReason",
						"network parameters are unavailable for the imported-floor gate");
			} else {
				// M-5/V-7: read THIS node's gate instance (the same counters,
				// lastDecision() and memo the duty path uses) without probing.
				net.bigtai.server.service.ImportedFloorValidatorGate gate =
						validatorDutyService.validatorGate();
				net.bigtai.server.service.ImportedFloorValidatorGate.Decision last =
						gate.lastDecision();
				if (last == null) {
					result.put("validatorDutyAllowed", false);
					result.put("validatorDutyGateRole", "not-evaluated");
					result.put("validatorDutyGateReason",
							"not-evaluated: the gate has not evaluated validator duty yet");
					result.put("validatorDutyGateSlot", -1L);
				} else {
					// W-2: lastDecision() returns the latest refusal when any
					// role is refused, so validatorDutyAllowed is false and
					// the response names the role that is refusing.
					result.put("validatorDutyAllowed", last.allowed());
					result.put("validatorDutyGateRole", last.role().name());
					result.put("validatorDutyGateReason", last.reason());
					result.put("validatorDutyGateSlot", last.slot());
				}
			}
			result.put("validatorDutyGateRefusalCount",
					validatorDutyService.validatorGate().refusalCount());
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(
							Json.jsonmapper().writeValueAsString(result)), watch, reqCmdName);
			return true;
		}
		default:
			return false;
		}
	}

	/**
	 * The read-only optimistic-finality diagnostic must use the SAME strict
	 * {@code 3 * voted > 2 * total} predicate as consensus justification and
	 * finalization, not {@code >=}. Package-private so the threshold boundary is
	 * directly testable without spinning a server.
	 */
	static boolean hasStrictSupermajority(java.math.BigInteger voted, java.math.BigInteger total) {
		if (voted == null || total == null || total.signum() <= 0) {
			return false;
		}
		return voted.multiply(java.math.BigInteger.valueOf(3))
				.compareTo(total.multiply(java.math.BigInteger.valueOf(2))) > 0;
	}

	@Override
	public boolean checkAuth(HttpServletRequest httprequest, BlockStoreInterface store) {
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
			// Layer 0 keeps the legacy auth behaviour: the session token is
			// treated as the raw sighash (Sha256Hash.wrap), whereas the
			// layer-1 nodes hash it again (Sha256Hash.of).
			flag = PQScriptUtils.verifyPQ(key.getPublicKeyBytes(), signature, Sha256Hash.wrap(buf));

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

	private void outputHistory(byte[] bodyByte, HttpServletResponse httpServletResponse, Stopwatch watch,
			BlockStoreInterface store)
			throws Exception {
		String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
		@SuppressWarnings("unchecked")
		Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
		String fromaddress = request.get("fromaddress") == null ? "" : request.get("fromaddress").toString();
		String toaddress = request.get("toaddress") == null ? "" : request.get("toaddress").toString();
		Long starttime = request.get("starttime") == null ? null : Long.valueOf(request.get("starttime").toString());
		Long endtime = request.get("endtime") == null ? null : Long.valueOf(request.get("endtime").toString());
		AbstractResponse response = walletService.getOutputsHistory(fromaddress, toaddress, starttime, endtime, store);
		this.outPrintJSONString(httpServletResponse, response, watch, "outputHistory");
	}
}
