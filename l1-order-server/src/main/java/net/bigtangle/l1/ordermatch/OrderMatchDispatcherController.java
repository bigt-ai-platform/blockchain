package net.bigtangle.l1.ordermatch;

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
import net.bigtangle.l1.contract.store.ContractBlockStore;
import net.bigtangle.core.Address;
import net.bigtangle.core.ContractExecutionResult;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.Utils;
import net.bigtangle.layer1.service.OrderTickerService;
import net.bigtangle.layer1.service.OrderdataService;
import net.bigtangle.l1.order.store.OrderBlockStore;
import net.bigtangle.l1.prediction.contract.PredictionState;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.ReqCmd;
import net.bigtangle.response.AbstractResponse;
import net.bigtangle.response.ErrorResponse;
import net.bigtangle.response.OkResponse;
import net.bigtangle.server.BaseDispatcherController;
import net.bigtangle.l1.contract.data.Contractresult;
import net.bigtangle.server.service.StakeService;
import net.bigtangle.server.service.ValidatorDutyService;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.utils.Json;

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
	private net.bigtangle.layer1.service.SecurityQueryService securityQueryService;
	@Autowired
	private net.bigtangle.l1.order.security.SecuritySnapshotService securitySnapshotService;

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
				AbstractResponse response = net.bigtangle.response.OrderTickerResponse
						.createOrderRecordResponse(new ArrayList<>(), new HashMap<>());
				this.outPrintJSONString(httpServletResponse, response, watch, reqCmdName);
			} else {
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
						&& java.util.Arrays.equals(u.getValue().getTokenid(), NetworkParameters.BIGTANGLE_TOKENID)) {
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
					net.bigtangle.response.GetStringResponse.create(
							Json.jsonmapper().writeValueAsString(result)), watch, reqCmdName);
			return true;
		}
		case getSecurityActions: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String tokenid = (String) request.get("tokenid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtangle.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.actions(store, tokenid))),
					watch, reqCmdName);
			return true;
		}
		case getSecurityAction: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String actionid = (String) request.get("actionid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtangle.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.action(store, actionid))),
					watch, reqCmdName);
			return true;
		}
		case getSecurityClaims: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String actionid = (String) request.get("actionid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtangle.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.claims(store, actionid))),
					watch, reqCmdName);
			return true;
		}
		case getSecuritySnapshot: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String actionid = (String) request.get("actionid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtangle.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.snapshot(store, actionid))),
					watch, reqCmdName);
			return true;
		}
		case getSecurityEntitlements: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String actionid = (String) request.get("actionid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtangle.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.entitlements(store, actionid))),
					watch, reqCmdName);
			return true;
		}
		case getSecuritySupply: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String tokenid = (String) request.get("tokenid");
			this.outPrintJSONString(httpServletResponse,
					net.bigtangle.response.GetStringResponse.create(Json.jsonmapper()
							.writeValueAsString(securityQueryService.supply(store, tokenid))),
					watch, reqCmdName);
			return true;
		}
		case createSecuritySnapshot: {
			Map<String, Object> request = Json.jsonmapper().readValue(new String(bodyByte, StandardCharsets.UTF_8),
					Map.class);
			String actionid = (String) request.get("actionid");
			net.bigtangle.l1.order.security.SecurityActionSupport.StoredAction stored =
					net.bigtangle.l1.order.security.SecurityActionSupport.confirmedAction(store, actionid);
			if (stored == null) {
				this.outPrintJSONString(httpServletResponse, ErrorResponse.create(404), watch, reqCmdName);
				return true;
			}
			this.outPrintJSONString(httpServletResponse,
					net.bigtangle.response.GetStringResponse.create(Json.jsonmapper().writeValueAsString(
							securitySnapshotService.build(OrderBlockStore.of(store), stored.info, stored.blockHash))),
					watch, reqCmdName);
			return true;
		}
		default:
			return false;
		}
	}
}
