/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/

package net.bigtai.layer0.service;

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

import net.bigtai.core.Address;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.AddressFormatException;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.UTXOProviderException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.GetBalancesResponse;
import net.bigtai.response.GetOutputsResponse;
import net.bigtai.response.OutputsDetailsResponse;
import net.bigtai.core.FilterToken;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;
import net.bigtai.wallet.FreeStandingTransactionOutput;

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
	private net.bigtai.server.service.MempoolService mempoolService;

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

	/**
	 * Review fix: bounded, stable-cursor balance page for a set of address
	 * hashes. Rows are ordered by (transactionHash, outputIndex); the cursor is
	 * exclusive. {@code hasMore} / next cursor are returned so a client never
	 * loses outputs past a per-poll work limit.
	 */
	public GetBalancesResponse getAccountBalanceInfoPage(Set<byte[]> pubKeyHashs,
			Sha256Hash afterTxHash, long afterIndex, int limit, BlockStoreInterface store)
			throws BlockStoreException {
		GetBalancesResponse response = new GetBalancesResponse();
		response.setOutputs(new ArrayList<>());
		response.setHasMore(false);
		if (pubKeyHashs == null || pubKeyHashs.isEmpty() || limit <= 0) {
			return response;
		}
		int pageLimit = Math.min(limit, OUTPUT_PAGE_MAX);
		List<Address> addresses = new ArrayList<>(pubKeyHashs.size());
		for (byte[] key : pubKeyHashs) {
			addresses.add(Address.fromHash160(networkParameters, key));
		}
		List<UTXO> rawRows;
		try {
			rawRows = store.getOpenTransactionOutputs(addresses, afterTxHash, afterIndex,
					pageLimit + 1);
		} catch (UTXOProviderException e) {
			throw new BlockStoreException(e);
		}
		if (rawRows == null) {
			rawRows = new ArrayList<>();
		}
		boolean hasMore = rawRows.size() > pageLimit;
		List<UTXO> page = hasMore ? new ArrayList<>(rawRows.subList(0, pageLimit))
				: new ArrayList<>(rawRows);
		if (!page.isEmpty()) {
			UTXO last = page.get(page.size() - 1);
			if (last != null && last.getTxHash() != null) {
				response.setNextTxHash(last.getTxHash().toString());
				response.setNextIndex(last.getIndex());
			}
		}
		response.setHasMore(hasMore);

		List<UTXO> outputs = new ArrayList<>();
		Map<String, Coin> values = new HashMap<>();
		for (UTXO output : page) {
			if (output == null || output.isSpent() || !output.isConfirmed()) {
				continue;
			}
			if (output.isSpendPending()
					&& (System.currentTimeMillis() - output.getSpendPendingTime())
							<= SPEND_PENDING_TIMEOUT_MS) {
				continue;
			}
			outputs.add(output);
			Coin v = output.getValue();
			if (v == null) {
				continue;
			}
			if (values.containsKey(v.getTokenHex())) {
				values.put(v.getTokenHex(), values.get(v.getTokenHex()).add(v));
			} else {
				values.put(v.getTokenHex(), v);
			}
		}
		List<Coin> tokens = new ArrayList<>(values.values());
		response.setBalance(tokens);
		response.setOutputs(filterToken(outputs));
		response.setTokennames(getTokename(outputs, store));
		return response;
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
	 * {@code hasMore} and {@code nextOffset}; a request can no longer amplify
	 * a tiny body into a multi-megabyte dump.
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
