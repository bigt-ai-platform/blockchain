package net.bigtai.layer0.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.Block;
import net.bigtai.core.Coin;
import net.bigtai.core.MultiSign;
import net.bigtai.core.MultiSignBy;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.response.MultiSignResponse;
import net.bigtai.response.SearchMultiSignResponse;
import net.bigtai.response.TokenIndexResponse;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

@Service
public class MultiSignService {

	private static final Logger log = LoggerFactory.getLogger(MultiSignService.class);

	@Autowired
	private NetworkParameters networkParameters;

	public AbstractResponse getMultiSignListWithAddress(final String tokenid, String address, BlockStoreInterface store)
			throws BlockStoreException {
		if (Utils.isBlank(tokenid)) {
			List<MultiSign> multiSigns = store.getMultiSignListByAddress(address);
			return MultiSignResponse.createMultiSignResponse(multiSigns);
		} else {
			List<MultiSign> multiSigns = store.getMultiSignListByTokenidAndAddress(tokenid, address);
			return MultiSignResponse.createMultiSignResponse(multiSigns);
		}
	}

	public AbstractResponse getCountMultiSign(String tokenid, long tokenindex, int sign, BlockStoreInterface store)
			throws BlockStoreException {
		int count = store.countMultiSign(tokenid, tokenindex, sign);
		return MultiSignResponse.createMultiSignResponse(count);
	}

	public AbstractResponse getMultiSignListWithTokenid(String tokenid, Integer tokenindex, List<String> addresses,
			boolean isSign, BlockStoreInterface store) throws Exception {
		HashSet<String> a = new HashSet<>();
		if (addresses != null) {
			a = new HashSet<>(addresses);
		}
		return getMultiSignListWithTokenid(tokenid, tokenindex, a, isSign, store);
	}

	public AbstractResponse getMultiSignListWithTokenid(String tokenid, Integer tokenindex, Set<String> addresses,
			boolean isSign, BlockStoreInterface store) throws Exception {
		List<MultiSign> multiSigns = store.getMultiSignListByTokenid(tokenid, tokenindex, addresses, isSign);
		List<Map<String, Object>> multiSignList = new ArrayList<>();
		for (MultiSign multiSign : multiSigns) {
			HashMap<String, Object> map = new HashMap<>();
			map.put("id", multiSign.getId());
			map.put("tokenid", multiSign.getTokenid());
			map.put("tokenindex", multiSign.getTokenindex());
			map.put("blockhashHex", multiSign.getBlockhashHex());
			map.put("sign", multiSign.getSign());
			map.put("address", multiSign.getAddress());
			Block block = this.networkParameters.getDefaultSerializer().makeBlock(multiSign.getBlockbytes());
			Transaction transaction = block.getTransactions().get(0);
			TokenInfo tokenInfo = new TokenInfo().parse(transaction.getData());
			map.put("signnumber", tokenInfo.getToken().getSignnumber());
			map.put("tokenname", tokenInfo.getToken().getTokenname());

			Coin fromAmount = new Coin(tokenInfo.getToken().getAmount(), multiSign.getTokenid());
			map.put("amount", fromAmount);
			int signcount;
			if (transaction.getDataSignature() == null) {
				signcount = 0;
			} else {
				String jsonStr = new String(transaction.getDataSignature());
				MultiSignByRequest multiSignByRequest = Json.jsonmapper().readValue(jsonStr, MultiSignByRequest.class);
				signcount = multiSignByRequest.getMultiSignBies().size();
			}
			map.put("signcount", signcount);
			multiSignList.add(map);
		}
		return SearchMultiSignResponse.createSearchMultiSignResponse(multiSignList);
	}

	public AbstractResponse getNextTokenSerialIndex(String tokenid, BlockStoreInterface store) throws BlockStoreException {
		Token tokens = store.getCalMaxTokenIndex(tokenid);
		return TokenIndexResponse.createTokenSerialIndexResponse(tokens.getTokenindex() + 1, tokens.getBlockHash());
	}

}
