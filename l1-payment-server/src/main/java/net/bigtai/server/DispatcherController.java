package net.bigtai.server;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.core.Address;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.core.PQKey;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.response.OkResponse;
import net.bigtai.server.service.PrunedHistoryContract;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.ValidatorDutyService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.server.service.CasperService;
import net.bigtai.utils.Json;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/**
 * Layer-1 payment node REST API. Shares the common handlers (getTip, saveBlock,
 * getOutputs, ...) with the other L1 layers via {@link BaseDispatcherController}.
 *
 * Adds the minimal PoS bootstrap handlers (stakeDeposit / activateValidator /
 * getValidators) so a local L1-SOCIAL chain can form its own validator set —
 * same semantics as layer0-server.
 */
@RestController
@RequestMapping("/")
public class DispatcherController extends BaseDispatcherController {

	@Autowired
	private StakeService stakeService;

	@Autowired
	private ValidatorDutyService validatorDutyService;

	@Autowired
	private NetworkParameters networkParameters;

	@Autowired
	private CasperService casperService;

	@Override
	protected String getChainName() {
		return "Bigtangle Payment L1";
	}

	@Override
	protected boolean handleLayerSpecific(ReqCmd reqCmd, byte[] bodyByte, HttpServletResponse httpServletResponse,
			Stopwatch watch, BlockStoreInterface store, String reqCmdName) throws Exception {
		switch (reqCmd) {
		case stakeDeposit: {
			String reqStr = new String(bodyByte, java.nio.charset.StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			if (request.containsKey("privateKey")) {
				this.outPrintJSONString(httpServletResponse, ErrorResponse.create(403), watch, reqCmdName);
				return true;
			}
			String pubkeyHex = (String) request.get("pubkey");
			PQKey configuredKey = validatorDutyService.getValidatorKey();
			if (configuredKey == null) {
				this.outPrintJSONString(httpServletResponse, ErrorResponse.create(403), watch, reqCmdName);
				return true;
			}
			if (!Utils.HEX.encode(configuredKey.getPublicKeyBytes()).equals(pubkeyHex)) {
				this.outPrintJSONString(httpServletResponse, ErrorResponse.create(403), watch, reqCmdName);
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
			stakeService.processDeposit(selected, depositKey.getPubKey(), depositKey, store);
			this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
			return true;
		}
		case activateValidator: {
			String reqStr = new String(bodyByte, java.nio.charset.StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			String pubkeyHex = (String) request.get("pubkey");
			long epoch = Long.parseLong(request.getOrDefault("epoch", "0").toString());
			stakeService.activateValidator(Utils.HEX.decode(pubkeyHex), epoch, store);
			this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
			return true;
		}
		case submitAttestation: {
			net.bigtai.core.AttestationData att = Json.jsonmapper().readValue(
					new String(bodyByte, java.nio.charset.StandardCharsets.UTF_8),
					net.bigtai.core.AttestationData.class);
			casperService.processVote(att, store);
			this.outPrintJSONString(httpServletResponse, OkResponse.create(), watch, reqCmdName);
			return true;
		}
		case getAttestations: {
			String reqStr = new String(bodyByte, java.nio.charset.StandardCharsets.UTF_8);
			Map<String, Object> request = Json.jsonmapper().readValue(reqStr, Map.class);
			long slot = Long.parseLong(request.getOrDefault("slot", "0").toString());
			PrunedHistoryContract.requireSlotReadable(store, "attestation", slot);
			java.util.List<net.bigtai.core.AttestationData> attestations =
					store.getAttestationsForSlot(slot);
			Map<String, Object> result = new java.util.HashMap<>();
			result.put("attestations", attestations);
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(Json.jsonmapper().writeValueAsString(result)),
					watch, reqCmdName);
			return true;
		}
		case getValidators: {
			java.util.List<net.bigtai.core.StakeRecord> validators = store.getActiveStakeDeposits();
			Map<String, Object> result = new java.util.HashMap<>();
			result.put("validators", validators);
			this.outPrintJSONString(httpServletResponse,
					net.bigtai.response.GetStringResponse.create(
							com.fasterxml.jackson.databind.json.JsonMapper.builder().build()
									.writeValueAsString(result)),
					watch, reqCmdName);
			return true;
		}
		default:
			return false;
		}
	}
}
