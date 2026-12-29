package net.bigtai.l1.ordermatch;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.layer1.service.OrderTickerService;
import net.bigtai.layer1.service.OrderdataService;
import net.bigtai.l1.order.store.OrderBlockStore;
import net.bigtai.l1.prediction.contract.PredictionState;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.response.OkResponse;
import net.bigtai.server.BaseDispatcherController;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.PrunedHistoryContract;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.ValidatorDutyService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Layer-1 ordermatch node REST API. Extends {@link BaseDispatcherController}
 * with the commands only the order-matching/prediction layer provides.
 *
 * <p>Layer-specific commands:
 * <ul>
 *   <li>{@code getOrders}, {@code getOrdersTicker} — order book / matching
 *       events (order-matching tables)</li>
 *   <li>{@code getPredictionState} — the latest confirmed prediction-market
 *       checkpoint for a contract token (the prediction layer is part of this
 *       node)</li>
 *   <li>{@code stakeDeposit}, {@code activateValidator} — the L1 order chain
 *       runs its own PoS validator set (a separate validator key from Layer 0)</li>
 *   <li>{@code getValidators} — read-only active validator set from this
 *       node's own store (same shape as Layer 0: {@code {"validators": [...]}});
 *       required for post-deploy verification and monitoring</li>
 *   <li>{@code getBridgeState} — read-only trusted bridge light-client state
 *       this node holds for a source chain (default {@code L0}), same binary
 *       {@code dataHex} shape as Layer 0. Used by the deployed L0 + L1 bridge
 *       drill to prove the L1 view of L0 advanced across an idle gap.</li>
 * </ul>
 */
@RestController
@RequestMapping("/")
public class OrderMatchDispatcherController extends BaseDispatcherController {

	@Autowired
	private OrderdataService orderdataService;
	@Autowired
	private OrderTickerService orderTickerService;
	@Autowired
	private StakeService stakeService;
	@Autowired
	private ValidatorDutyService validatorDutyService;
	@Autowired
	private net.bigtai.layer1.service.SecurityQueryService securityQueryService;
	@Autowired
	private net.bigtai.l1.order.security.SecuritySnapshotService securitySnapshotService;

	/**
	 * Bound bridge-proof construction on L1 exactly like L0: one in-flight
	 * request per caller with a short minimum interval. The proof builder walks
	 * the local chain and retained certificates, so unbounded calls could
	 * exhaust CPU/memory.
	 */
	private static final long BRIDGE_PROOF_MIN_INTERVAL_MS = 250L;
	private static final int MAX_BRIDGE_PROOF_CALLERS = 1024;
	private final java.util.concurrent.ConcurrentHashMap<String, BridgeProofSlot>
			bridgeProofSlots = new java.util.concurrent.ConcurrentHashMap<>();

	private static final class BridgeProofSlot {
		final java.util.concurrent.atomic.AtomicBoolean running =
				new java.util.concurrent.atomic.AtomicBoolean();
		final java.util.concurrent.atomic.AtomicLong lastRunMs =
				new java.util.concurrent.atomic.AtomicLong();
	}

	private BridgeProofSlot bridgeProofSlot(String caller) {
		String key = caller == null ? "" : caller;
		BridgeProofSlot existing = bridgeProofSlots.get(key);
		if (existing != null) {
			return existing;
		}
		if (bridgeProofSlots.size() >= MAX_BRIDGE_PROOF_CALLERS) {
			long now = System.currentTimeMillis();
			bridgeProofSlots.entrySet().removeIf(entry ->
					!entry.getValue().running.get()
							&& now - entry.getValue().lastRunMs.get()
									>= BRIDGE_PROOF_MIN_INTERVAL_MS);
		}
		if (bridgeProofSlots.size() >= MAX_BRIDGE_PROOF_CALLERS) {
			java.util.Map.Entry<String, BridgeProofSlot> oldest = null;
			for (java.util.Map.Entry<String, BridgeProofSlot> entry
					: bridgeProofSlots.entrySet()) {
				if (entry.getValue().running.get()) {
					continue;
				}
				if (oldest == null || entry.getValue().lastRunMs.get()
						< oldest.getValue().lastRunMs.get()) {
					oldest = entry;
				}
			}
			if (oldest != null) {
				bridgeProofSlots.remove(oldest.getKey(), oldest.getValue());
			}
		}
		return bridgeProofSlots.computeIfAbsent(key, k -> new BridgeProofSlot());
	}

	private boolean bridgeProofThrottled(String reqCmdName, String caller,
			HttpServletResponse httpServletResponse, Stopwatch watch) throws Exception {
		BridgeProofSlot slot = bridgeProofSlot(caller);
		long now = System.currentTimeMillis();
		if (now - slot.lastRunMs.get() < BRIDGE_PROOF_MIN_INTERVAL_MS
				|| !slot.running.compareAndSet(false, true)) {
			AbstractResponse throttled = ErrorResponse.create(429);
			throttled.setMessage(reqCmdName + " is rate-limited; retry later");
			this.outPrintJSONString(httpServletResponse, throttled, watch, reqCmdName);
			return true;
		}
		return false;
	}

	private void endBridgeProof(String caller) {
		BridgeProofSlot slot = bridgeProofSlot(caller);
		slot.lastRunMs.set(System.currentTimeMillis());
		slot.running.set(false);
	}

	@Override
	protected String getChainName() {
		return "Bigtangle";
	}

	static Map<String, Object> predictionState(String contractTokenid, BlockStoreInterface store) throws Exception {
		if (contractTokenid == null || contractTokenid.isBlank()) {
			throw new IllegalArgumentException("contractTokenid is required");
		}
		Map<String, Object> response = new HashMap<>();
		response.put("contractTokenid", contractTokenid);
		response.put("confirmed", false);
		response.put("state", null);
		Contractresult checkpoint = ContractBlockStore.of(store).getMaxConfirmedContractresult(contractTokenid);
		if (checkpoint == null || !checkpoint.isConfirmed()) return response;
		if (!contractTokenid.equals(checkpoint.getContracttokenid())) {
			throw new IllegalStateException("prediction checkpoint belongs to another contract");
		}
		ContractExecutionResult execution = new ContractExecutionResult().parseChecked(checkpoint.getContractExecutionResult());
		if (!contractTokenid.equals(execution.getContracttokenid()) || execution.getExtraData() == null
				|| execution.getExtraData().length == 0) {
			throw new IllegalStateException("prediction checkpoint state is missing or mismatched");
		}
		PredictionState state = PredictionState.fromBytes(execution.getExtraData());
		response.put("confirmed", true);
		response.put("blockHash", checkpoint.getBlockHash().toString());
		response.put("chainlength", checkpoint.getChainlength());
		response.put("state", Json.jsonmapper().readValue(state.toBytes(), Map.class));
		return response;
	}

	@Override
	protected boolean handleLayerSpecific(ReqCmd reqCmd, byte[] bodyByte, HttpServletResponse httpServletResponse,
			Stopwatch watch, BlockStoreInterface store, String reqCmdName) throws Exception {
		switch (reqCmd) {
		case getPredictionState: {
			Map<String, Object> request = Json.jsonmapper().readValue(bodyByte, Map.class);
			byte[] data = Json.jsonmapper().copy().setSerializationInclusion(JsonInclude.Include.ALWAYS).writeValueAsBytes(
					predictionState((String) request.get("contractTokenid"), store));
			httpServletResponse.setContentType("application/json");
			httpServletResponse.setContentLength(data.length);
			httpServletResponse.getOutputStream().write(data);
			httpServletResponse.getOutputStream().flush();
			return true;
		}
		case getOrders: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			String address = (String) request.get("address");
			String tokenid = (String) request.get("tokenid");
			List<String> addresses = (List<String>) request.get("addresses");
			AbstractResponse response = orderdataService.getOrderdataList(address, addresses, tokenid,
					store);
			this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			return true;
		}
		case getOrdersTicker: {
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			Long startDate = (Long) request.get("startDate");
			Long endDate = (Long) request.get("endDate");
			Integer count = (Integer) request.get("count");
			String basetoken = (String) request.get("basetoken");
			String interval = (String) request.get("interval");
			// tokenids is an OPTIONAL filter: the explorer chart omits it and an
			// unconditional new HashSet<>(null) threw a NullPointerException,
			// surfaced to the client as "Server Error: 100" (cc chart page).
			// Absent/null/empty means "all tokens for basetoken".
			List<String> tokenidList = (List<String>) request.get("tokenids");
			Set<String> tokenids = tokenidList != null ? new HashSet<>(tokenidList) : new HashSet<>();

			if (count != null) {
				AbstractResponse response = orderTickerService.getLastMatchingEvents(tokenids, basetoken, store);
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			} else if (tokenids.isEmpty() || startDate == null || endDate == null) {
				// The time-series paths dereference the first tokenid / the dates,
				// so an unfiltered or dateless request returns an empty (but
				// valid) ticker instead of a 5xx-equivalent error code.
				AbstractResponse response = net.bigtai.response.OrderTickerResponse
						.createOrderRecordResponse(new ArrayList<>(), new HashMap<>());
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			} else {
				PrunedHistoryContract.requireTimeRangeReadable(store, "order",
						startDate / 1000L, endDate / 1000L);
				AbstractResponse response;
				if ("43200".equals(interval)) {
					response = orderTickerService.getTimeAVBGBetweenMatchingEvents(tokenids, basetoken, null, null,
							store);
				} else {
					response = orderTickerService.getTimeBetweenMatchingEvents(tokenids, basetoken,
							startDate / 1000, endDate / 1000, store);
				}
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			}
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
						ErrorResponse.create(403), watch, reqCmdName);
				return true;
			}
			String pubkeyHex = (String) request.get("pubkey");
			PQKey configuredKey = validatorDutyService.getValidatorKey();
			if (configuredKey == null) {
				this.outPrintJSONString(httpServletResponse,
						ErrorResponse.create(403), watch, reqCmdName);
				return true;
			}
			if (!Utils.HEX.encode(configuredKey.getPublicKeyBytes()).equals(pubkeyHex)) {
				this.outPrintJSONString(httpServletResponse,
						ErrorResponse.create(403), watch, reqCmdName);
				return true;
			}
			PQKey depositKey = configuredKey;
			String amountStr = (String) request.get("amount");
			BigInteger amount = new BigInteger(amountStr);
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
		case getBridgeProof: {
			// Read-only parity with L0: build a self-contained proof bundle
			// from this chain's retained link certificates. No consensus
			// effect; used by bridge tooling and the deployed light-client
			// drill to construct a hostile-anchor proof locally.
			String caller = currentCaller();
			if (bridgeProofThrottled(reqCmdName, caller, httpServletResponse, watch)) {
				return true;
			}
			try {
				Map<String, Object> request = Json.jsonmapper().readValue(
						new String(bodyByte, StandardCharsets.UTF_8), Map.class);
				long fromEpoch = Long.parseLong(
						String.valueOf(request.getOrDefault("fromEpoch", "0")));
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
					targetEpoch = Long.parseLong(request.get("targetEpoch").toString());
				}
				Object fromHashRaw = request.get("fromCheckpoint");
				Sha256Hash fromCheckpoint = fromHashRaw == null
						|| fromHashRaw.toString().isEmpty()
						? null : Sha256Hash.wrap(fromHashRaw.toString());
				Object lockHashRaw = request.get("lockBlockHash");
				if (lockHashRaw == null) {
					throw new IllegalArgumentException("lockBlockHash is required");
				}
				Sha256Hash lockBlockHash = Sha256Hash.wrap(lockHashRaw.toString());
				int txIndex = request.get("txIndex") == null ? 0
						: Integer.parseInt(request.get("txIndex").toString());
				PrunedHistoryContract.assertBlockReadable(store, lockBlockHash, "block");
				PrunedHistoryContract.requireEpochReadable(store, "bridge", fromEpoch,
						networkParameters.getSlotsPerEpoch());
				PrunedHistoryContract.requireEpochReadable(store, "bridge", targetEpoch,
						networkParameters.getSlotsPerEpoch());
				net.bigtai.bridge.lightclient.BridgeProofBundle bundle =
						net.bigtai.bridge.lightclient.BridgeProofService
								.buildProofBundleChoosingTarget(
										networkParameters.getChainId(), fromEpoch,
										fromCheckpoint, targetEpoch, lockBlockHash,
										txIndex, networkParameters, store);
				this.outPointBinaryArray(httpServletResponse, bundle.toByteArray(), reqCmdName);
			} catch (PrunedHistoryException e) {
				throw e;
			} catch (TransientCheckException e) {
				throw e;
			} catch (Exception e) {
				this.outPrintJSONString(httpServletResponse, ErrorResponse.create(404),
						watch, reqCmdName);
			} finally {
				endBridgeProof(caller);
			}
			return true;
		}
		case getFinalityEvidence: {
			// Rollout gate: the node's own validator identity and the slots in
			// which it cast an attestation. The active-stake table is
			// replicated, so it alone cannot prove this container votes; its
			// local attestation rows can.
			Map<String, Object> result = new HashMap<>();
			PQKey key = validatorDutyService.getValidatorKey();
			result.put("validatorConfigured", key != null);
			long slot = validatorDutyService.getCurrentSlotPublic();
			result.put("slot", slot);
			List<Long> attestedSlots = new ArrayList<>();
			if (key != null) {
				result.put("validatorPubkey", Utils.HEX.encode(key.getPubKey()));
				for (long s = Math.max(0, slot - 3); s <= slot; s++) {
					List<net.bigtai.core.AttestationData> attestations = store.getAttestationsForSlot(s);
					if (attestations == null) continue;
					for (net.bigtai.core.AttestationData a : attestations) {
						if (a != null && a.getValidatorPubkey() != null
								&& java.util.Arrays.equals(a.getValidatorPubkey(), key.getPubKey())) {
							attestedSlots.add(s);
							break;
						}
					}
				}
			}
			result.put("attestedSlots", attestedSlots);
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(
							Json.jsonmapper().writeValueAsString(result)), watch, reqCmdName);
			return true;
		}
		case getSecurityActions: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String tokenid = (String) request.get("tokenid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.actions(store, tokenid))),
					watch, reqCmdName);
			return true;
		}
		case getSecurityAction: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String actionid = (String) request.get("actionid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.action(store, actionid))),
					watch, reqCmdName);
			return true;
		}
		case getSecurityClaims: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String actionid = (String) request.get("actionid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.claims(store, actionid))),
					watch, reqCmdName);
			return true;
		}
		case getSecuritySnapshot: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String actionid = (String) request.get("actionid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.snapshot(store, actionid))),
					watch, reqCmdName);
			return true;
		}
		case getSecurityEntitlements: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String actionid = (String) request.get("actionid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.entitlements(store, actionid))),
					watch, reqCmdName);
			return true;
		}
		case getSecuritySupply: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String tokenid = (String) request.get("tokenid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.supply(store, tokenid))),
					watch, reqCmdName);
			return true;
		}
		case createSecuritySnapshot: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String actionid = (String) request.get("actionid");
			net.bigtai.l1.order.security.SecurityActionSupport.StoredAction stored =
					net.bigtai.l1.order.security.SecurityActionSupport.confirmedAction(store, actionid);
			if (stored == null) {
				this.outPrintJSONString(httpServletResponse, ErrorResponse.create(404), watch, reqCmdName);
				return true;
			}
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(Json.jsonmapper().writeValueAsString(
							securitySnapshotService.build(OrderBlockStore.of(store), stored.info, stored.blockHash))),
					watch, reqCmdName);
			return true;
		}
		case getBridgeState: {
			// Read-only: the trusted L0 light-client state on this L1 node. The
			// source chain defaults to L0 (the only source an L1 chain tracks).
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = reqStr.trim().isEmpty()
					? new HashMap<>()
					: Json.jsonmapper().readValue(reqStr, Map.class);
			String sourceChainId = request.get("sourceChainId") != null
					? request.get("sourceChainId").toString()
					: "L0";
			try {
				net.bigtai.bridge.lightclient.BridgeLightClientState state =
						net.bigtai.bridge.lightclient.BridgeLightClientStore.current(
								sourceChainId, networkParameters, store);
				this.outPointBinaryArray(httpServletResponse,
						net.bigtai.bridge.lightclient.BridgeLightClientStore.encode(state),
						reqCmdName);
			} catch (Exception e) {
				this.outPrintJSONString(httpServletResponse, ErrorResponse.create(404), watch, reqCmdName);
			}
			return true;
		}
		case getBridgeStates: {
			// R3: bounded recent trusted states newest first, so a proof builder
			// can fall back past an orphaned justified checkpoint.
			String reqStr = new String(bodyByte, StandardCharsets.UTF_8);
			Map<String, Object> request = reqStr.trim().isEmpty()
					? new HashMap<>()
					: Json.jsonmapper().readValue(reqStr, Map.class);
			String sourceChainId = request.get("sourceChainId") != null
					? request.get("sourceChainId").toString()
					: "L0";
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
				this.outPrintJSONString(httpServletResponse, ErrorResponse.create(404), watch, reqCmdName);
			}
			return true;
		}
		default:
			return false;
		}
	}
}
