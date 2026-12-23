/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/

package net.bigtangle.layer0.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.google.common.collect.Lists;

import net.bigtangle.core.Address;
import net.bigtangle.core.Coin;
import net.bigtangle.core.Token;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.TransactionOutPoint;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.Utils;
import net.bigtangle.exception.AddressFormatException;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.exception.UTXOProviderException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.response.AbstractResponse;
import net.bigtangle.response.GetBalancesResponse;
import net.bigtangle.response.GetOutputsResponse;
import net.bigtangle.response.OutputsDetailsResponse;
import net.bigtangle.core.FilterToken;
import net.bigtangle.server.service.CacheBlockService;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.utils.Json;
import net.bigtangle.wallet.FreeStandingTransactionOutput;

@Service
public class OutputService {

	private static final Logger logger = LoggerFactory.getLogger(OutputService.class);

	/** Public outputsOfTokenid page bounds. */
	public static final int OUTPUT_PAGE_DEFAULT = 500;
	public static final int OUTPUT_PAGE_MAX = 2000;

	/**
	 * A spend-pending claim older than this is stale (its spender block never
	 * confirmed) and must stop hiding the output. Matches the timeout the
	 * wallet and block validator already apply in {@code checkSpendpending}.
	 */
	private static final long SPEND_PENDING_TIMEOUT_MS = 300_000L;

	@Autowired
	private NetworkParameters networkParameters;
	@Autowired
	protected CacheBlockService cacheBlockService;
	@Autowired
	private net.bigtangle.server.service.MempoolService mempoolService;

	public AbstractResponse getAccountBalanceInfo(Set<byte[]> pubKeyHashs, BlockStoreInterface store)
			throws BlockStoreException {
		List<UTXO> outputs = new ArrayList<>();
		List<TransactionOutput> transactionOutputs = this.calculateAllSpendCandidatesFromUTXOProvider(pubKeyHashs,
				 store);
		Map<String, Coin> values = new HashMap<>();

		for (TransactionOutput transactionOutput : transactionOutputs) {
			FreeStandingTransactionOutput freeStandingTransactionOutput = (FreeStandingTransactionOutput) transactionOutput;
			UTXO output = freeStandingTransactionOutput.getUTXO();
			outputs.add(output);
			Coin v = output.getValue();
			if (values.containsKey(v.getTokenHex())) {
				Coin nv = values.get(v.getTokenHex()).add(v);
				values.put(output.getValue().getTokenHex(), nv);
			} else {
				values.put(v.getTokenHex(), v);
			}
		}
		List<Coin> tokens = new ArrayList<>();
		for (Map.Entry<String, Coin> entry : values.entrySet()) {
			tokens.add(entry.getValue());
		}

		return GetBalancesResponse.create(tokens, filterToken(outputs), getTokename(outputs, store));
	}

	public AbstractResponse getAccountBalanceInfoFromAccount(Set<byte[]> pubKeyHashs,
															 BlockStoreInterface store) throws BlockStoreException {

		List<Coin> tokens = new ArrayList<>();

		for (byte[] key : pubKeyHashs) {
			Address address =   Address.fromHash160(networkParameters, key);
			List<Coin> accountBalance = cacheBlockService.getAccountBalance(address.toString(), store);
			if (accountBalance != null)
				tokens.addAll(accountBalance);
		}
		return GetBalancesResponse.create(tokens, null, getTokenameByCoin(tokens, store));
	}

	public List<UTXO> filterToken(List<UTXO> outputs) {
		List<UTXO> re = new ArrayList<>();
		for (UTXO u : outputs) {
			if (!FilterToken.filter(u.getTokenId())) {
				re.add(u);
			}
		}
		return re;
	}

	public LinkedList<TransactionOutput> calculateAllSpendCandidatesFromUTXOProvider(Set<byte[]> pubKeyHashs,
		 BlockStoreInterface store) {
		LinkedList<TransactionOutput> candidates = Lists.newLinkedList();
		try {

			for (UTXO output : getStoredOutputsFromUTXOProvider(pubKeyHashs, store)) {
				if (output.isSpent() || !output.isConfirmed())
					continue;
				// A spend-pending claim held by a still-unconfirmed block makes
				// the outpoint unavailable: handing it out again lets wallets
				// build conflicting double-spends. Claims are normally released
				// when the spender confirms or is unconfirmed
				// (updateTransactionOutputSpent), but a spender that never lands
				// leaves the claim set forever and would strand the output from
				// every balance/spend path. Expire stale claims the same way the
				// wallet/validator checkSpendpending does.
				if (output.isSpendPending()
						&& (System.currentTimeMillis() - output.getSpendPendingTime()) <= SPEND_PENDING_TIMEOUT_MS)
					continue;
				candidates.add(new FreeStandingTransactionOutput(networkParameters, output));

			}
		} catch (Exception e) {
			throw new RuntimeException("UTXO provider error", e);
		}
		return candidates;
	}

	private List<UTXO> getStoredOutputsFromUTXOProvider(Set<byte[]> pubKeyHashs, BlockStoreInterface store)
			throws UTXOProviderException, IOException {
		if (pubKeyHashs.isEmpty()) {
			return new ArrayList<>();
		}
		// One batched query for all addresses instead of one query per address
		// (a 5k-address getOutputs previously issued 5k sequential queries on
		// the shared JDBC connection and hung for minutes).
		List<Address> addresses = new ArrayList<>(pubKeyHashs.size());
		for (byte[] key : pubKeyHashs) {
			addresses.add(Address.fromHash160(networkParameters, key));
		}
		return store.getOpenTransactionOutputs(addresses);
	}

	public List<UTXO> getOpenTransactionOutputs(String address, BlockStoreInterface store)
			throws UTXOProviderException, IOException {
		List<UTXO> re = new ArrayList<>();
		for (byte[] d : cacheBlockService.getOpenTransactionOutputs(address, store)) {
			re.add(Json.jsonmapper().readValue(d, UTXO.class));
		}
		return re;
	}

	public List<UTXO> getOpenAllOutputs(String tokenid, BlockStoreInterface store) throws UTXOProviderException {
		return store.getOpenAllOutputs(tokenid);

	}

	public GetOutputsResponse getOpenAllOutputsResponse(String tokenid, BlockStoreInterface store)
			throws BlockStoreException, UTXOProviderException {
		return getOpenAllOutputsResponse(tokenid, 0, OUTPUT_PAGE_DEFAULT, store);
	}

	/**
	 * One bounded page of open outputs for a token. The response carries
	 * {@code hasMore} and {@code nextOffset}.
	 */
	public GetOutputsResponse getOpenAllOutputsResponse(String tokenid, int offset, int count,
			BlockStoreInterface store) throws BlockStoreException, UTXOProviderException {
		int safeOffset = Math.max(0, offset);
		int safeCount = Math.max(1, Math.min(count, OUTPUT_PAGE_MAX));
		List<UTXO> fetched = store.getOpenAllOutputs(tokenid, safeOffset, safeCount + 1);
		boolean hasMore = fetched.size() > safeCount;
		List<UTXO> page = hasMore ? fetched.subList(0, safeCount) : fetched;
		GetOutputsResponse response = GetOutputsResponse.create(page, getTokename(page, store));
		response.setHasMore(hasMore);
		response.setNextOffset((long) safeOffset + page.size());
		return response;
	}

	public GetOutputsResponse getAccountOutputs(Set<byte[]> pubKeyHashs, BlockStoreInterface store)
			throws BlockStoreException {
		List<UTXO> outputs = new ArrayList<>();
		List<TransactionOutput> transactionOutputs = this.calculateAllSpendCandidatesFromUTXOProvider(pubKeyHashs,
				store);
		// Do not present an outpoint as spendable when it is already consumed
		// by a PENDING mempool transaction: a wallet that builds several
		// payments back-to-back must select a different UTXO each time instead
		// of re-submitting the same one (which the mempool guard rejects as a
		// double-spend).
		Set<TransactionOutPoint> spentPending = mempoolService.getSpentOutpoints();
		Set<String> spentPendingKeys = new HashSet<>(spentPending.size() * 2);
		for (TransactionOutPoint op : spentPending) {
			spentPendingKeys.add(op.getTxHash().toString() + ":" + op.getIndex());
		}
		for (TransactionOutput transactionOutput : transactionOutputs) {
			FreeStandingTransactionOutput freeStandingTransactionOutput = (FreeStandingTransactionOutput) transactionOutput;
			UTXO utxo = freeStandingTransactionOutput.getUTXO();
			if (spentPendingKeys.contains(utxo.getTxHash().toString() + ":" + utxo.getIndex())) {
				continue;
			}
			outputs.add(utxo);
		}
		return GetOutputsResponse.create(outputs, getTokename(outputs, store));
	}

	public GetOutputsResponse getOutputsHistory(String fromaddress, String toaddress, Long starttime, Long endtime,
			BlockStoreInterface store) throws Exception {
		List<UTXO> outputs = new ArrayList<>();
		// no check valid adress
		if ((fromaddress != null && !fromaddress.isEmpty() && checkValidAddress(fromaddress))
				|| (toaddress != null && !toaddress.isEmpty() && checkValidAddress(toaddress))) {
			outputs = store.getOutputsHistory(fromaddress, toaddress, starttime, endtime);
		}
		return GetOutputsResponse.create(filterToken(outputs), getTokename(outputs, store));
	}

	public AbstractResponse getOutputsWithHexStr(String hexStr, BlockStoreInterface store) throws BlockStoreException {
		UTXO output = getStoredOutputsWithHexStr(hexStr, store);
		return OutputsDetailsResponse.create(output);
	}

	private UTXO getStoredOutputsWithHexStr(String hexStr, BlockStoreInterface store) throws BlockStoreException {
		String[] strs = hexStr.split(":");
		byte[] hash = Utils.HEX.decode(strs[0]);
		long outputindex = Long.parseLong(strs[1]);
        return store.getOutputsWithHexStr(hash, outputindex);
	}

	public Map<String, Token> getTokename(List<UTXO> outxos, BlockStoreInterface store) throws BlockStoreException {
		Set<String> tokenids = new HashSet<>();
		for (UTXO d : outxos) {
			tokenids.add(d.getTokenId());

		}
		Map<String, Token> re = new HashMap<>();
		if (!tokenids.isEmpty()) {
			List<Token> tokens = store.getTokensList(tokenids);
			for (Token t : tokens) {
				re.put(t.getTokenid(), t);
			}
		}
		return re;
	}

	public Map<String, Token> getTokenameByCoin(List<Coin> coins, BlockStoreInterface store) throws BlockStoreException {
		Set<String> tokenids = new HashSet<>();
		for (Coin d : coins) {
			tokenids.add(d.getTokenHex());

		}
		Map<String, Token> re = new HashMap<>();
		if (!tokenids.isEmpty()) {
			List<Token> tokens = store.getTokensList(tokenids);
			for (Token t : tokens) {
				re.put(t.getTokenid(), t);
			}
		}
		return re;
	}

	public boolean checkValidAddress(String address) {
		try {
			if (address != null) {
				address = address.trim();
				Address.fromBase58(networkParameters, address);
				return true;
			} else {
				return false;
			}

		} catch (AddressFormatException e1) {

			return false;
		}
	}
}
