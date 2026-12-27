/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
/*
 * Copyright 2013 Google Inc.
 * Copyright 2014 Andreas Schildbach
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.bigtai.wallet;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.params.KeyParameter;

import com.google.common.math.LongMath;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.ECKey;
import net.bigtai.core.ContractEventCancelInfo;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.EVMTransactionInfo;
import net.bigtai.core.DataClassName;
import net.bigtai.core.Key;
import net.bigtai.core.KeyValue;
import net.bigtai.core.PQKey;
import net.bigtai.core.MemoInfo;
import net.bigtai.core.MultiSign;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.MultiSignBy;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.TokenType;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserSettingDataInfo;
import net.bigtai.core.Utils;
import net.bigtai.crypto.DeterministicKey;
import net.bigtai.crypto.ECIESCoder;
import net.bigtai.crypto.TransactionSignature;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.exception.InsufficientMoneyException;
import net.bigtai.exception.NoDataException;
import net.bigtai.exception.NoTokenException;
import net.bigtai.exception.VerificationException.InvalidTransactionDataException;
import net.bigtai.exception.VerificationException.OrderImpossibleException;
import net.bigtai.exception.VerificationException.OrderWithRemainderException;
import net.bigtai.ordermatch.MatchLastdayResult;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.pool.server.ServerPool;
import net.bigtai.response.GetDomainTokenResponse;
import net.bigtai.response.GetOutputsResponse;
import net.bigtai.response.GetTokensResponse;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.response.MultiSignResponse;
import net.bigtai.response.OrderTickerResponse;
import net.bigtai.response.OutputsDetailsResponse;
import net.bigtai.response.PermissionedAddressesResponse;
import net.bigtai.response.TokenIndexResponse;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.signers.LocalTransactionSigner;
import net.bigtai.utils.Json;
import net.bigtai.utils.MonetaryFormat;
import net.bigtai.utils.OkHttp3Util;

/**
 * <p>
 * A Wallet  provide service for blocks and transactions
 * that send and receive value from those keys. Using these, it is able to
 * create new transactions that spend the recorded transactions, and this is the
 * fundamental operation of the protocol.
 * </p>
 * 
 * <p>
 * Wallets can be serialized using protocol buffers.
 * </p>
 */

public class Wallet extends WalletBase {

	private static final Logger log = LoggerFactory.getLogger(Wallet.class);

	// Outpoints this wallet has already spent in unconfirmed submissions ("txHash:index").
	// Token/contract blocks are submitted via signToken (not submitTransaction), so the
	// server's mempool pending set does not cover their embedded fee spends; a back-to-back
	// operation would otherwise re-select the same UTXO and be rejected as a double-spend.
	private final java.util.Set<String> pendingSpentKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();

	// Outputs this wallet created as change. Fee refinement after signing may
	// only reduce these, never a recipient or escrow output that merely
	// happens to be the last BIG output.
	private final Map<Transaction, java.util.Set<TransactionOutput>> feeChangeOutputs =
			Collections.synchronizedMap(new java.util.IdentityHashMap<>());
 
	/**
	 * Creates a wallet that tracks payments to and from the HD key hierarchy rooted
	 * by the given watching key. A watching key corresponds to account zero in the
	 * recommended BIP32 key hierarchy.
	 */
	public static Wallet fromKeys(NetworkParameters params, List<? extends Key> keys) {
		for (Key key : keys)
			checkArgument(!(key instanceof DeterministicKey));

		KeyChainGroup group = new KeyChainGroup(params);
		group.importKeys(keys);
		return new Wallet(params, group);
	}

	public Wallet(NetworkParameters params) {
		this(params, new KeyChainGroup(params), null);
	}

	/*
	 * Creates a wallet containing a given set of keys. All further keys will be
	 * derived from the oldest key.
	 */
	public static Wallet fromKeys(NetworkParameters params, Key key) {

		return fromKeys(params, key, null);
	}

	public static Wallet fromKeys(NetworkParameters params, Key key, String url) {

		checkArgument(!(key instanceof DeterministicKey));
		List<Key> keys = new ArrayList<>();
		keys.add(key);
		KeyChainGroup group = new KeyChainGroup(params);
		group.importKeys(keys);
		return new Wallet(params, group, url);
	}

	public Wallet(NetworkParameters params, KeyChainGroup keyChainGroup) {
		this(params, keyChainGroup, null);
	}

	private Wallet(NetworkParameters params, KeyChainGroup keyChainGroup, String url) {

		this.params = params;
		this.keyChainGroup = checkNotNull(keyChainGroup);
		if (params.getId().equals(NetworkParameters.ID_UNITTESTNET))
			this.keyChainGroup.setLookaheadSize(5); // Cut down excess
													// computation for unit
													// tests.
		// If this keyChainGroup was created fresh just now (new wallet), make
		// HD so a backup can be made immediately
		// without having to call current/freshReceiveKey. If there are already
		// keys in the chain of any kind then
		// we're probably being deserialized so leave things alone: the API user
		// can upgrade later.
		if (this.keyChainGroup.numKeys() == 0)
			this.keyChainGroup.createAndActivateNewHDChain();

		signers = new ArrayList<>();
		addTransactionSigner(new LocalTransactionSigner());
		if (url == null) {
			this.serverPool = new ServerPool(params);
		} else {
			setServerURL(url);
		}
	}

 
	/**
	 * Wallet-side fee estimate from the SAME pure policy consensus uses.
	 * Legacy/flat chains keep Coin.FEE_DEFAULT. An active schedule charges the
	 * base fee plus extra-output weight; overpaying is safe because the
	 * protocol never refunds, while underpaying would reject the transaction.
	 */
	public Coin estimateNetworkFee(Transaction tx) {
		if (params != null && params.isFeeScheduleActive()) {
			net.bigtai.core.FeeSchedule schedule = params.getFeeSchedule();
			java.math.BigInteger fee = java.math.BigInteger.valueOf(schedule.getBaseFee());
			if (tx != null) {
				try {
					fee = fee.max(net.bigtai.core.TransactionFeePolicy
							.requiredFee(tx, schedule));
				} catch (RuntimeException unsignedOrIncomplete) {
					// base fee is the conservative floor for an unsigned draft
				}
			}
			return new Coin(fee, NetworkParameters.BIGT_AI_TOKENID);
		}
		return Coin.FEE_DEFAULT;
	}

	/** Expected fee for a transaction that will carry {@code outputCount} outputs. */
	private Coin networkFeeForOutputs(int outputCount) {
		if (params != null && params.isFeeScheduleActive()) {
			net.bigtai.core.FeeSchedule schedule = params.getFeeSchedule();
			long extraOutputs = Math.max(0, outputCount - 1);
			java.math.BigInteger extra = net.bigtai.core.TransactionFeePolicy.weightFee(
					net.bigtai.core.FeeSchedule.EXTRA_OUTPUT_WEIGHT * extraOutputs,
					schedule.getFeeRatePerKb());
			return new Coin(java.math.BigInteger.valueOf(schedule.getBaseFee()).add(extra),
					NetworkParameters.BIGT_AI_TOKENID);
		}
		return Coin.FEE_DEFAULT;
	}

	/** Fee for a data/action transaction that may create one change output. */
	private Coin networkFeeForTransactionWithChange(Transaction tx) {
		if (params != null && params.isFeeScheduleActive()) {
			Coin floor = networkFeeForOutputs(2);
			Coin estimated = estimateNetworkFee(tx);
			return floor.getValue().compareTo(estimated.getValue()) >= 0 ? floor : estimated;
		}
		return Coin.FEE_DEFAULT;
	}

	private Coin networkFee() {
		return networkFeeForOutputs(1);
	}

	private void markFeeChange(Transaction tx, TransactionOutput out) {
		if (tx == null || out == null) {
			return;
		}
		synchronized (feeChangeOutputs) {
			feeChangeOutputs.computeIfAbsent(tx, k -> Collections.newSetFromMap(
					new java.util.IdentityHashMap<>())).add(out);
		}
	}

	private TransactionOutput addFeeChangeOutput(Transaction tx, Coin value, Key beneficiary) {
		TransactionOutput out = tx.addOutput(value, beneficiary);
		markFeeChange(tx, out);
		return out;
	}

	private TransactionOutput addFeeChangeOutput(Transaction tx, TransactionOutput out) {
		TransactionOutput added = tx.addOutput(out);
		markFeeChange(tx, added);
		return added;
	}

	private boolean isFeeChangeOutput(Transaction tx, TransactionOutput out) {
		if (tx == null || out == null) {
			return false;
		}
		synchronized (feeChangeOutputs) {
			java.util.Set<TransactionOutput> changes = feeChangeOutputs.get(tx);
			return changes != null && changes.contains(out);
		}
	}

	private void clearFeeChangeOutputs(Transaction tx) {
		if (tx != null) {
			synchronized (feeChangeOutputs) {
				feeChangeOutputs.remove(tx);
			}
		}
	}

	/** Wallet-side declared BIG escrow for ORDER/CONTRACT actions. */
	private java.math.BigInteger walletDeclaredEscrow(Transaction tx, java.math.BigInteger netBurn) {
		if (params == null || !params.orderSettlementChain() || tx == null || tx.getData() == null
				|| !params.isHardeningActive(0L)) {
			return java.math.BigInteger.ZERO;
		}
		try {
			String dc = tx.getDataClassName();
			if ("OrderOpen".equals(dc)) {
				net.bigtai.core.OrderOpenInfo info =
						new net.bigtai.core.OrderOpenInfo().parseChecked(tx.getData());
				if (info.getVersion() == 1) {
					return java.math.BigInteger.ZERO;
				}
				if (NetworkParameters.BIGT_AI_TOKENID_STRING.equals(info.getOfferTokenid())
						&& info.getOfferValue() != null) {
					return info.getOfferValue().max(java.math.BigInteger.ZERO);
				}
			} else if ("ContractEventInfo".equals(dc)) {
				net.bigtai.core.ContractEventInfo info =
						new net.bigtai.core.ContractEventInfo().parseChecked(tx.getData());
				if (NetworkParameters.BIGT_AI_TOKENID_STRING.equals(info.getOfferTokenid())
						&& info.getOfferValue() != null) {
					return info.getOfferValue().max(java.math.BigInteger.ZERO);
				}
			}
		} catch (Exception ignore) {
			// malformed payload is rejected by consensus validation
		}
		return java.math.BigInteger.ZERO;
	}

	/**
	 * Attach a funded BIG fee input (and change) to a token/action transaction
	 * when the v1 schedule is active, so every transaction pays its own fee.
	 * Legacy flat chains return false and keep the separate fee tx flow.
	 * A token-only wallet with no BIG fee input fails explicitly with the
	 * required BIG amount and sponsor guidance.
	 */
	private boolean attachBigFee(Transaction tx, KeyParameter aesKey,
			List<FreeStandingTransactionOutput> coinList) throws InsufficientMoneyException {
		if (params == null || !params.isFeeScheduleActive() || !Boolean.TRUE.equals(getFee())) {
			return false;
		}
		net.bigtai.core.FeeSchedule schedule = params.getFeeSchedule();
		java.math.BigInteger required;
		try {
			required = net.bigtai.core.TransactionFeePolicy.analyze(tx, schedule).requiredFee();
		} catch (RuntimeException unsignedOrIncomplete) {
			required = java.math.BigInteger.valueOf(schedule.getBaseFee());
		}
		java.math.BigInteger bigIn = java.math.BigInteger.ZERO;
		if (tx.getInputs() != null) {
			for (TransactionInput in : tx.getInputs()) {
				TransactionOutput connected = in.getConnectedOutput();
				if (connected != null && connected.getValue() != null && connected.getValue().isBIG()) {
					bigIn = bigIn.add(connected.getValue().getValue());
				}
			}
		}
		java.math.BigInteger bigOut = java.math.BigInteger.ZERO;
		if (tx.getOutputs() != null) {
			for (TransactionOutput out : tx.getOutputs()) {
				if (out.getValue().isBIG()) {
					bigOut = bigOut.add(out.getValue().getValue());
				}
			}
		}
		java.math.BigInteger rawSurplus = bigIn.subtract(bigOut);
		java.math.BigInteger escrow = walletDeclaredEscrow(tx, rawSurplus);
		java.math.BigInteger existingSurplus = rawSurplus.subtract(escrow)
				.max(java.math.BigInteger.ZERO);
		java.math.BigInteger needed = required.subtract(existingSurplus).max(java.math.BigInteger.ZERO);
		// Cancel actions are deliberately output-free; they cannot carry a BIG
		// change output. Any excess of the chosen fee input is fee overpayment
		// (accepted by the fee market) rather than change.
		final boolean allowChange = !("OrderCancelInfo".equals(tx.getDataClassName())
				|| "ContractEventCancelInfo".equals(tx.getDataClassName()));
		java.util.Set<String> used = new java.util.HashSet<>();
		if (tx.getInputs() != null) {
			for (TransactionInput in : tx.getInputs()) {
				net.bigtai.core.TransactionOutPoint op = in.getOutpoint();
				if (op != null) {
					used.add(op.getTxHash().toString() + ":" + op.getIndex());
				}
			}
		}
		java.util.List<FreeStandingTransactionOutput> bigCandidates =
				new java.util.ArrayList<>(filterTokenid(NetworkParameters.BIGT_AI_TOKENID, coinList));
		if (!allowChange) {
			bigCandidates.sort(java.util.Comparator.comparing(
					(FreeStandingTransactionOutput c) -> c.getValue() == null
							? java.math.BigInteger.ZERO : c.getValue().getValue()));
		}
		if (needed.signum() > 0) {
			// The BIG change output this method may add is itself an extra
			// output only when the transaction already has an output (e.g. a
			// token payment). Fund it up front so a tight input cannot leave the
			// final transaction below the required fee.
			long existingOutputs = tx.getOutputs() == null ? 0L : tx.getOutputs().size();
			if (allowChange && existingOutputs > 0) {
				needed = needed.add(net.bigtai.core.TransactionFeePolicy.weightFee(
						net.bigtai.core.FeeSchedule.EXTRA_OUTPUT_WEIGHT,
						schedule.getFeeRatePerKb()));
			}
			java.math.BigInteger added = java.math.BigInteger.ZERO;
			FreeStandingTransactionOutput lastUsed = null;
			for (FreeStandingTransactionOutput candidate : bigCandidates) {
				if (candidate.getValue() == null || !candidate.getValue().isBIG()
						|| candidate.getUTXO() == null) {
					continue;
				}
				String key = candidate.getUTXO().getTxHash().toString() + ":"
						+ candidate.getUTXO().getIndex();
				if (used.contains(key) || pendingSpentKeys.contains(key)) {
					continue;
				}
				tx.addInput(candidate.getUTXO().getBlockHash(), candidate);
				used.add(key);
				added = added.add(candidate.getValue().getValue());
				lastUsed = candidate;
				if (added.compareTo(needed) >= 0) {
					break;
				}
			}
			if (added.compareTo(needed) < 0) {
				throw new InsufficientMoneyException("token/action transaction requires BIG network fee "
						+ required + " (missing BIG fee input " + needed.subtract(added)
						+ "); fund a BIG fee input or use an approved fee sponsor");
			}
			java.math.BigInteger change = added.subtract(needed);
			if (allowChange && change.signum() > 0 && lastUsed != null) {
				byte[] script = lastUsed.getUTXO().getScript() == null ? new byte[0]
						: lastUsed.getUTXO().getScript().getProgram();
				addFeeChangeOutput(tx, new TransactionOutput(params, tx, new Coin(change,
						NetworkParameters.BIGT_AI_TOKENID), script));
			}
		}
		signTransaction(tx, aesKey);
		if (!allowChange) {
			// Output-free actions cannot use change to close a post-signature
			// weight-fee gap, so add another BIG input and re-sign until the
			// final signed weight is covered.
			boolean covered = false;
			for (int attempt = 0; attempt < 32; attempt++) {
				java.math.BigInteger signedRequired;
				try {
					signedRequired = net.bigtai.core.TransactionFeePolicy
							.analyze(tx, schedule).requiredFee();
				} catch (RuntimeException malformed) {
					signedRequired = required;
				}
				java.math.BigInteger signedIn = java.math.BigInteger.ZERO;
				if (tx.getInputs() != null) {
					for (TransactionInput in : tx.getInputs()) {
						TransactionOutput connected = in.getConnectedOutput();
						if (connected != null && connected.getValue() != null
								&& connected.getValue().isBIG()) {
							signedIn = signedIn.add(connected.getValue().getValue());
						}
					}
				}
				java.math.BigInteger signedOut = java.math.BigInteger.ZERO;
				if (tx.getOutputs() != null) {
					for (TransactionOutput out : tx.getOutputs()) {
						if (out.getValue().isBIG()) {
							signedOut = signedOut.add(out.getValue().getValue());
						}
					}
				}
				java.math.BigInteger signedRaw = signedIn.subtract(signedOut);
				java.math.BigInteger signedEscrow = walletDeclaredEscrow(tx, signedRaw);
				java.math.BigInteger signedSurplus = signedRaw.subtract(signedEscrow)
						.max(java.math.BigInteger.ZERO);
				if (signedSurplus.compareTo(signedRequired) >= 0) {
					covered = true;
					break;
				}
				FreeStandingTransactionOutput next = null;
				for (FreeStandingTransactionOutput candidate : bigCandidates) {
					if (candidate.getValue() == null || !candidate.getValue().isBIG()
							|| candidate.getUTXO() == null) {
						continue;
					}
					String key = candidate.getUTXO().getTxHash().toString() + ":"
							+ candidate.getUTXO().getIndex();
					if (!used.contains(key) && !pendingSpentKeys.contains(key)) {
						next = candidate;
						break;
					}
				}
				if (next == null) {
					throw new InsufficientMoneyException("output-free action requires BIG network fee "
							+ signedRequired + " but only " + signedSurplus
							+ " is funded; fund a larger BIG fee input or use an approved fee sponsor");
				}
				tx.addInput(next.getUTXO().getBlockHash(), next);
				used.add(next.getUTXO().getTxHash().toString() + ":"
						+ next.getUTXO().getIndex());
				signTransaction(tx, aesKey);
			}
			if (!covered) {
				// The last added input has not been re-checked yet; verify the
				// final signed envelope as a loop exit condition.
				java.math.BigInteger finalRequired;
				try {
					finalRequired = net.bigtai.core.TransactionFeePolicy
							.analyze(tx, schedule).requiredFee();
				} catch (RuntimeException malformed) {
					finalRequired = required;
				}
				java.math.BigInteger finalIn = java.math.BigInteger.ZERO;
				if (tx.getInputs() != null) {
					for (TransactionInput in : tx.getInputs()) {
						TransactionOutput connected = in.getConnectedOutput();
						if (connected != null && connected.getValue() != null
								&& connected.getValue().isBIG()) {
							finalIn = finalIn.add(connected.getValue().getValue());
						}
					}
				}
				java.math.BigInteger finalOut = java.math.BigInteger.ZERO;
				if (tx.getOutputs() != null) {
					for (TransactionOutput out : tx.getOutputs()) {
						if (out.getValue().isBIG()) {
							finalOut = finalOut.add(out.getValue().getValue());
						}
					}
				}
				java.math.BigInteger finalRaw = finalIn.subtract(finalOut);
				java.math.BigInteger finalSurplus = finalRaw
						.subtract(walletDeclaredEscrow(tx, finalRaw))
						.max(java.math.BigInteger.ZERO);
				if (finalSurplus.compareTo(finalRequired) < 0) {
					throw new InsufficientMoneyException(
							"output-free action could not cover its final signed BIG fee: required "
									+ finalRequired + ", funded " + finalSurplus);
				}
			}
		}
		return true;
	}

	@Override
	public void signTransaction(Transaction tx, KeyParameter aesKey, MissingSigsMode missingSigsMode) {
		super.signTransaction(tx, aesKey, missingSigsMode);
		adjustFeeAfterSigning(tx, aesKey, missingSigsMode);
	}

	/**
	 * After signing, the full PQ signature bytes are known; re-check the pure
	 * policy on the actual signed transaction and reduce a change output if the
	 * conservative pre-sign estimate was below the exact required weight fee.
	 */
	private void adjustFeeAfterSigning(Transaction tx, KeyParameter aesKey,
			MissingSigsMode missingSigsMode) {
		if (params == null || !params.isFeeScheduleActive() || !Boolean.TRUE.equals(getFee())) {
			return;
		}
		try {
			net.bigtai.core.FeeSchedule schedule = params.getFeeSchedule();
			for (int attempt = 0; attempt < 2; attempt++) {
				net.bigtai.core.TransactionFeePolicy.Breakdown b =
						net.bigtai.core.TransactionFeePolicy.analyze(tx, schedule);
				java.math.BigInteger bigIn = java.math.BigInteger.ZERO;
				if (tx.getInputs() != null) {
					for (TransactionInput in : tx.getInputs()) {
						TransactionOutput connected = in.getConnectedOutput();
						if (connected == null || connected.getValue() == null) {
							return; // cannot prove surplus; leave wallet estimate
						}
						if (connected.getValue().isBIG()) {
							bigIn = bigIn.add(connected.getValue().getValue());
						}
					}
				}
				java.math.BigInteger bigOut = java.math.BigInteger.ZERO;
				if (tx.getOutputs() != null) {
					for (TransactionOutput out : tx.getOutputs()) {
						if (out.getValue().isBIG()) {
							bigOut = bigOut.add(out.getValue().getValue());
						}
					}
				}
				java.math.BigInteger rawSurplus = bigIn.subtract(bigOut);
				java.math.BigInteger escrow = walletDeclaredEscrow(tx, rawSurplus);
				java.math.BigInteger surplus = rawSurplus.subtract(escrow);
				if (surplus.compareTo(b.requiredFee()) >= 0) {
					return;
				}
				if (tx.getOutputs() == null || tx.getOutputs().isEmpty()) {
					return;
				}
				java.math.BigInteger deficit = b.requiredFee().subtract(surplus);
				TransactionOutput change = null;
				for (int i = tx.getOutputs().size() - 1; i >= 0; i--) {
					TransactionOutput candidate = tx.getOutputs().get(i);
					if (isFeeChangeOutput(tx, candidate)
							&& candidate.getValue().isBIG()
							&& candidate.getValue().getValue().compareTo(deficit) > 0) {
						change = candidate;
						break;
					}
				}
				if (change == null) {
					return;
				}
				change.setValue(new Coin(change.getValue().getValue().subtract(deficit),
						change.getValue().getTokenid()));
				tx.resetHash();
				super.signTransaction(tx, aesKey, missingSigsMode);
			}
		} catch (RuntimeException ignore) {
			// Best-effort wallet refinement; consensus still validates the tx.
		}
	}

	// All Spend Candidates as List<TransactionOutput>
	public List<FreeStandingTransactionOutput> calculateAllSpendCandidates(KeyParameter aesKey, boolean multisigns)
			throws IOException {

		List<FreeStandingTransactionOutput> candidates = new ArrayList<>();
		for (UTXO output : calculateAllSpendCandidatesUTXO(aesKey, multisigns)) {
			candidates.add(new FreeStandingTransactionOutput(this.params, output));
		}
		return candidates;

	}

	/*
	 * spendpending has timeout for 5 minute return false, if there is spendpending
	 * and timeout not
	 */
	public boolean checkSpendpending(UTXO output) {
		if (output.isSpendPending()) {
			return (System.currentTimeMillis() - output.getSpendPendingTime()) > SPENTPENDINGTIMEOUT;
		}
		return true;

	}

	/** Record the outpoints a submitted tx spends so a back-to-back operation does
	 *  not re-select them (the server rejects such re-submissions as a double-spend). */
	private void markSpentInputs(Transaction tx) {
		if (tx == null || tx.getInputs() == null) {
			return;
		}
		for (TransactionInput in : tx.getInputs()) {
			net.bigtai.core.TransactionOutPoint op = in.getOutpoint();
			if (op == null) {
				continue;
			}
			pendingSpentKeys.add(op.getTxHash().toString() + ":" + op.getIndex());
		}
	}

	/**
	 * Forget the outpoints recorded as spent by unconfirmed submissions.
	 *
	 * <p>The pending set exists to prevent a back-to-back submission from
	 * re-selecting an outpoint the server's mempool does not track yet. It is
	 * only valid for the chain state that produced it: after the server store is
	 * reset/replaced (test fixtures, or a reconnecting wallet pointed at a fresh
	 * node) the recorded outpoints are spendable again. Without this the wallet
	 * silently filters out every real output and fails with
	 * {@code InsufficientMoneyException}.
	 */
	public void clearPendingSpentInputs() {
		pendingSpentKeys.clear();
	}

	// All Spend Candidates as List<UTXO>
	public List<UTXO> calculateAllSpendCandidatesUTXO(KeyParameter aesKey, boolean multisigns) throws IOException {

		List<UTXO> candidates = new ArrayList<>();
		List<String> pubKeyHashs = new ArrayList<>();
		for (Key ecKey : walletKeysAll(aesKey)) {
			pubKeyHashs.add(Utils.HEX.encode(ecKey.getPubKeyHash()));
		}
		byte[] response = OkHttp3Util.post(getServerURL() + ReqCmd.getOutputs.name(),
				Json.jsonmapper().writeValueAsString(pubKeyHashs).getBytes(StandardCharsets.UTF_8));
		GetOutputsResponse getOutputsResponse = Json.jsonmapper().readValue(response, GetOutputsResponse.class);
		for (UTXO output : getOutputsResponse.getOutputs()) {
			// Skip outpoints this wallet already spent in an unconfirmed submission
			// (including fee spends inside signToken-submitted blocks).
			if (pendingSpentKeys.contains(output.getTxHash().toString() + ":" + output.getIndex())) {
				continue;
			}
			if (checkSpendpending(output)) {
				if (multisigns) {
					candidates.add(output);
				} else {
					if (!output.isMultiSig()) {
						candidates.add(output);
					}
				}
			}
		}
		Collections.shuffle(candidates);
		return candidates;

	}


	

	public Block saveToken(TokenInfo tokenInfo, Coin basecoin, PQKey ownerKey, KeyParameter aesKey, byte[] pubKeyTo,
			MemoInfo memoInfo) throws Exception {
		final Token token = tokenInfo.getToken();

		if (Utils.isBlank(token.getDomainNameBlockHash()) && Utils.isBlank(tokenInfo.getToken().getDomainName())) {
			final String domainname = token.getDomainName();
			GetDomainTokenResponse getDomainBlockHashResponse = this.getDomainNameBlockHash(domainname);
			Token domainNameBlockHash = getDomainBlockHashResponse.getdomainNameToken();
			token.setDomainNameBlockHash(domainNameBlockHash.getBlockHashHex());
			token.setDomainName(domainNameBlockHash.getTokenname());
		}

		if (Utils.isBlank(token.getDomainNameBlockHash()) && !Utils.isBlank(tokenInfo.getToken().getDomainName())) {
			Token domain = getDomainNameBlockHash(tokenInfo.getToken().getDomainName()).getdomainNameToken();
			token.setDomainNameBlockHash(domain.getBlockHashHex());

		}

		List<MultiSignAddress> multiSignAddresses = tokenInfo.getMultiSignAddresses();
		PermissionedAddressesResponse permissionedAddressesResponse = this.getPrevTokenMultiSignAddressList(token);
		if (permissionedAddressesResponse != null && permissionedAddressesResponse.getMultiSignAddresses() != null
				&& !permissionedAddressesResponse.getMultiSignAddresses().isEmpty()) {
			if (Utils.isBlank(token.getDomainName())) {
				token.setDomainName(permissionedAddressesResponse.getDomainName());
			}

			for (MultiSignAddress multiSignAddress : permissionedAddressesResponse.getMultiSignAddresses()) {
				final String pubKeyHex = multiSignAddress.getPubKeyHex();
				final String tokenid = token.getTokenid();
				multiSignAddresses.add(new MultiSignAddress(tokenid, "", pubKeyHex, 0));
			}
			// tokenInfo.setMultiSignAddresses(multiSignAddresses);
		}

		// +1 for domain name or super domain
		token.setSignnumber(token.getSignnumber() + 1);
		Block block = fetchTipBlock();
		block.setBlockType(BlockType.BLOCKTYPE_TOKEN_CREATION);
		block.addCoinbaseTransaction(pubKeyTo, basecoin, tokenInfo, memoInfo);

		Transaction transaction = block.getTransactions().get(0);

		Sha256Hash sighash = transaction.getHash();

		SignatureBundle party1Signature = ownerKey.sign(sighash, aesKey);
		byte[] buf1 = party1Signature.serialize();

		List<MultiSignBy> multiSignBies = new ArrayList<>();
		MultiSignBy multiSignBy0 = new MultiSignBy();
		multiSignBy0.setTokenid(tokenInfo.getToken().getTokenid().trim());
		multiSignBy0.setTokenindex(0);
		multiSignBy0.setAddress(ownerKey.toAddress(params).toBase58());
		multiSignBy0.setPublickey(Utils.HEX.encode(ownerKey.getPubKey()));
		multiSignBy0.setSignature(Utils.HEX.encode(buf1));
		multiSignBies.add(multiSignBy0);
		MultiSignByRequest multiSignByRequest = MultiSignByRequest.create(multiSignBies);
		transaction.setDataSignature(Json.jsonmapper().writeValueAsBytes(multiSignByRequest));

		// add fee transaction
		if (getFee()) {
			block.addTransaction(feeTransaction(aesKey));
		}
		return adjustSolveAndSign(block);
	}

	private Block adjustSolveAndSign(Block block) throws IOException {
		// Fee / burn transactions inside a signToken-submitted block spend wallet
		// outpoints that the server's tx-mempool does not track; record them so a
		// subsequent operation does not re-select the same UTXO (double-spend).
		if (block.getTransactions() != null) {
			for (Transaction t : block.getTransactions()) {
				markSpentInputs(t);
			}
		}
		OkHttp3Util.post(getServerURL() + ReqCmd.signToken.name(), block.bitcoinSerialize());
		return block;
	}

	// pay the BIGT_AI_TOKENID from the list HashMap<String, Long>
	// giveMoneyResult of
	// address and amount and return the remainder back to fromkey.

	public Transaction payMoneyToECKeyList(KeyParameter aesKey, HashMap<String, BigInteger> giveMoneyResult, String memo)
			throws IOException, InsufficientMoneyException {

		return payMoneyToECKeyList(aesKey, giveMoneyResult, NetworkParameters.BIGT_AI_TOKENID, memo,
				calculateAllSpendCandidates(aesKey, false));
	}

	public Transaction payMoneyToECKeyList(KeyParameter aesKey, HashMap<String, BigInteger> giveMoneyResult, byte[] tokenid,
			String memo) throws IOException, InsufficientMoneyException {

		return payMoneyToECKeyList(aesKey, giveMoneyResult, tokenid, memo, calculateAllSpendCandidates(aesKey, false));
	}

	public Transaction payMoneyToECKeyList(KeyParameter aesKey, HashMap<String, BigInteger> giveMoneyResult, String memo,
			List<FreeStandingTransactionOutput> coinList) throws IOException, InsufficientMoneyException {

		return payMoneyToECKeyList(aesKey, giveMoneyResult, NetworkParameters.BIGT_AI_TOKENID, memo, coinList);
	}

	public Transaction payMoneyToECKeyList(KeyParameter aesKey, HashMap<String, BigInteger> giveMoneyResult, byte[] tokenid,
			String memo, List<FreeStandingTransactionOutput> coinList)
			throws IOException, InsufficientMoneyException {
		try {
			return payToList(aesKey, giveMoneyResult, tokenid, memo, filterTokenid(tokenid, coinList));
		} catch (InsufficientMoneyException e) {
			log.debug(" InsufficientMoneyException  {} ", giveMoneyResult);
		}
		BigInteger requested = BigInteger.ZERO;
		for (BigInteger value : giveMoneyResult.values()) {
			requested = requested.add(value);
		}
		BigInteger available = sumOutputValues(coinList);
		BigInteger deficit = requested.subtract(available);
		String tokenHex = Utils.HEX.encode(tokenid);
		String info = "token=" + tokenHex + " requested=" + requested + " available=" + available + " deficit="
				+ deficit + " recipients=" + giveMoneyResult.size();
		logInsufficientMoney("payMoneyToECKeyList", info, aesKey, coinList);
		throw new InsufficientMoneyException("InsufficientMoneyException " + giveMoneyResult);
	}

	// pay the tokenid from the list HashMap<String, Long> giveMoneyResult of
	// address and amount and return the remainder back to fromkey.
	public Transaction payToList(KeyParameter aesKey, HashMap<String, BigInteger> giveMoneyResult, byte[] tokenid,
			String memo) throws IOException, InsufficientMoneyException {
		return payToList(aesKey, giveMoneyResult, tokenid, memo, calculateAllSpendCandidates(aesKey, false));
	}

	public List<Transaction> payFromList(KeyParameter aesKey, String destination, Coin amount, MemoInfo memo)
			throws IOException, InsufficientMoneyException {
		return payFromList(aesKey, destination, amount, memo, calculateAllSpendCandidates(aesKey, false));
	}

	public List<Transaction> payFromList(KeyParameter aesKey, String destination, Coin amount, MemoInfo memo,
			List<FreeStandingTransactionOutput> coinList) throws IOException, InsufficientMoneyException {
		return payFromList(aesKey, destination, amount, memo, coinList,
				NetworkParameters.TARGET_MAX_BLOCKS_IN_REWARD / 4);
	}

	private List<Transaction> payFromList(KeyParameter aesKey, String destination, Coin amount, MemoInfo memo,
			List<FreeStandingTransactionOutput> coinList, int split) throws IOException, InsufficientMoneyException {

		List<FreeStandingTransactionOutput> coinTokenList = filterTokenid(amount.getTokenid(), coinList);

		Coin sum = sum(coinTokenList);
		if (sum.compareTo(amount) < 0) {
			Coin deficit = amount.subtract(sum);
			String info = "token=" + Utils.HEX.encode(amount.getTokenid()) + " required=" + amount + " available="
					+ sum + " deficit=" + deficit + " destination=" + destination;
			logInsufficientMoney("payFromList", info, aesKey, coinTokenList);
			throw new InsufficientMoneyException("to pay " + amount + " account sum: " + sum);
		}
		List<List<FreeStandingTransactionOutput>> parts = chopped(coinTokenList, split);

		List<Transaction> re = new ArrayList<>();
		Coin payAmount = amount;
		for (List<FreeStandingTransactionOutput> part : parts) {
			Coin canPay = sum(part);
			Transaction tx = payFromListNoSplit(aesKey, destination, payAmount, memo, part);
			re.add(tx);
			if (canPay.compareTo(payAmount) >= 0) {
				break;
			}
			payAmount = payAmount.subtract(canPay);
		}

		for (Transaction tx : re) {
			boolean feeAttached = !amount.isBIG() && attachBigFee(tx, aesKey, coinList);
			submitTransaction(tx);
			if (getFee() && !amount.isBIG() && !feeAttached) {
				submitTransaction(feeTransaction(aesKey, coinList));
			}
		}
		return re;
	}

	public Coin sum(List<FreeStandingTransactionOutput> coinList) {
		Coin sum = new Coin(0, coinList.get(0).getValue().getTokenid());
		for (FreeStandingTransactionOutput u : coinList) {
			sum = u.getValue().add(sum);
		}
		return sum;
	}

	// List<UTXO> coinList may not pay the amount, the rest to be paid is
	// restAmount
	private Transaction payFromListNoSplit(KeyParameter aesKey, String destination, Coin amount, MemoInfo memo,
			List<FreeStandingTransactionOutput> coinList) throws InsufficientMoneyException {

		return payFromListNoSplitTransaction(aesKey, destination, amount, memo, coinList);

	}

	private Transaction payFromListNoSplitTransaction(KeyParameter aesKey, String destination, Coin amount,
			MemoInfo memo, List<FreeStandingTransactionOutput> coinList) throws InsufficientMoneyException {
		Transaction multispent = new Transaction(params);
		multispent.setMemo(memo);
		multispent.addOutput(amount, Address.fromBase58(params, destination));
		Coin restAmount = amount.negate();
		Key beneficiary = null;
		if (getFee() && amount.isBIG()) {
			restAmount = restAmount.add(networkFeeForOutputs(2).negate());
		}

		List<FreeStandingTransactionOutput> coinTokenList = filterTokenid(restAmount.getTokenid(), coinList);

		for (FreeStandingTransactionOutput spendableOutput : coinTokenList) {

			beneficiary = getECKey(aesKey, spendableOutput.getUTXO().getAddress());
			restAmount = spendableOutput.getValue().add(restAmount);
			multispent.addInput(spendableOutput.getUTXO().getBlockHash(), spendableOutput);
			if (!restAmount.isNegative()) {
				if (restAmount.isPositive()) {
					addFeeChangeOutput(multispent, restAmount, beneficiary);
				}
				break;
			}
		}
		if (beneficiary == null || restAmount.isNegative()) {
			Coin deficit = restAmount.isNegative() ? restAmount.negate() : restAmount;
			String info = "destination=" + destination + " requested=" + amount + " remaining=" + restAmount
					+ " deficit=" + deficit + " inputs=" + coinTokenList.size();
			logInsufficientMoney("payFromListNoSplitTransaction", info, aesKey, coinTokenList);
			throw new InsufficientMoneyException(amount + " outputs size= " + coinTokenList.size());
		}

		signTransaction(multispent, aesKey);
		return multispent;
	}

	public Transaction payToScript(KeyParameter aesKey, Coin amount, MemoInfo memo, Script script)
			throws InsufficientMoneyException, IOException {

		List<FreeStandingTransactionOutput> coinList = calculateAllSpendCandidates(aesKey, false);

		Transaction multispent = new Transaction(params);
		multispent.setMemo(memo);
		multispent.addOutput(amount, script);
		Coin restAmount = amount.negate();
		Key beneficiary = null;
		if (getFee() && amount.isBIG()) {
			restAmount = restAmount.add(networkFeeForOutputs(2).negate());
		}

		List<FreeStandingTransactionOutput> coinTokenList = filterTokenid(restAmount.getTokenid(), coinList);

		for (FreeStandingTransactionOutput spendableOutput : coinTokenList) {

			beneficiary = getECKey(aesKey, spendableOutput.getUTXO().getAddress());
			restAmount = spendableOutput.getValue().add(restAmount);
			multispent.addInput(spendableOutput.getUTXO().getBlockHash(), spendableOutput);
			if (!restAmount.isNegative()) {
				if (restAmount.isPositive()) {
					addFeeChangeOutput(multispent, restAmount, beneficiary);
				}
				break;
			}
		}
		if (beneficiary == null || restAmount.isNegative()) {
			Coin deficit = restAmount.isNegative() ? restAmount.negate() : restAmount;
			String info = "scriptPayment requested=" + amount + " remaining=" + restAmount + " deficit=" + deficit
					+ " memo=" + memo;
			logInsufficientMoney("payToScript", info, aesKey, coinTokenList);
			throw new InsufficientMoneyException(amount + " outputs size= " + coinTokenList.size());
		}

		signTransaction(multispent, aesKey);
		boolean feeAttached = !amount.isBIG() && attachBigFee(multispent, aesKey, coinList);

		submitTransaction(multispent);
		if (getFee() && !amount.isBIG() && !feeAttached) {
			submitTransaction(feeTransaction(aesKey, coinList));
		}
		return multispent;
	}

	// chops a list into non-view sublists of length L

	/**
	 * Builds a block skeleton for client-side assembly (token creation etc).
	 * Parents come from the lightweight {@code getTips} command; the server
	 * re-parents onto fresh tips at accept time (signToken), so signatures —
	 * which cover only the transaction — stay valid.
	 */
	@SuppressWarnings("unchecked")
	private Block fetchTipBlock() throws IOException {
		HashMap<String, String> requestParam = new HashMap<>();
		HashMap<String, Object> resp = Json.jsonmapper().readValue(
				OkHttp3Util.postString(getServerURL() + ReqCmd.getTips.name(),
						Json.jsonmapper().writeValueAsString(requestParam)),
				HashMap.class);
		if (resp.get("text") == null) {
			// Diagnostic: an error/limit body has no text field — surface what
			// actually came back instead of an opaque NPE downstream.
			throw new IllegalStateException(
					"getTips response missing 'text', keys=" + resp.keySet() + " url=" + getServerURL());
		}
		@SuppressWarnings("unchecked")
		HashMap<String, Object> tips = Json.jsonmapper().readValue((String) resp.get("text"), HashMap.class);
		Sha256Hash prev = Sha256Hash.wrap((String) tips.get("prevBlockHash"));
		Sha256Hash branch = Sha256Hash.wrap((String) tips.get("prevBranchBlockHash"));
		long lastMiningRewardBlock = ((Number) tips.get("lastMiningRewardBlock")).longValue();
		Block skeleton = Block.setBlock7(params, prev, branch, BlockType.BLOCKTYPE_TRANSFER.name(), 0,
				lastMiningRewardBlock);
		skeleton.setHeight(((Number) tips.get("height")).longValue());
		return skeleton;
	}
	public static <T> List<List<T>> chopped(List<T> list, final int L) {
		List<List<T>> parts = new ArrayList<>();
		final int N = list.size();
		for (int i = 0; i < N; i += L) {
			parts.add(new ArrayList<>(list.subList(i, Math.min(N, i + L))));
		}
		return parts;
	}

	public Transaction payToList(KeyParameter aesKey, HashMap<String, BigInteger> giveMoneyResult, byte[] tokenid,
			String memo, List<FreeStandingTransactionOutput> coinList) throws IOException, InsufficientMoneyException {

		if (giveMoneyResult.isEmpty()) {
			return null;
		}
		Transaction multispent = payToListTransaction(aesKey, giveMoneyResult, tokenid, memo, coinList);
		boolean feeAttached = !Arrays.equals(NetworkParameters.BIGT_AI_TOKENID, tokenid)
				&& attachBigFee(multispent, aesKey, coinList);

		submitTransaction(multispent);
		if (getFee() && !Arrays.equals(NetworkParameters.BIGT_AI_TOKENID, tokenid) && !feeAttached) {
			submitTransaction(feeTransaction(aesKey, coinList));
		}
		return multispent;
	}

	public Transaction payToListTransaction(KeyParameter aesKey, HashMap<String, BigInteger> giveMoneyResult,
			byte[] tokenid, String memo, List<FreeStandingTransactionOutput> coinList)
			throws InsufficientMoneyException {
		Coin summe = Coin.valueOf(0, tokenid);
		Transaction multispent = new Transaction(params);
		multispent.setMemo(new MemoInfo(memo));
		for (Map.Entry<String, BigInteger> entry : giveMoneyResult.entrySet()) {
			Coin a = new Coin(entry.getValue(), tokenid);
			Address address = Address.fromBase58(params, entry.getKey());
			multispent.addOutput(a, address);
			summe = summe.add(a);
		}
		Coin amount = summe.negate();

		if (getFee() && amount.isBIG()) {
			amount = amount.add(networkFeeForOutputs(giveMoneyResult.size() + 1).negate());
		}

		Key beneficiary = null;
		// filter only for tokenid
		List<FreeStandingTransactionOutput> coinListTokenid = filterTokenid(tokenid, coinList);
		for (FreeStandingTransactionOutput spendableOutput : coinListTokenid) {
			beneficiary = getECKey(aesKey, spendableOutput.getUTXO().getAddress());
			amount = spendableOutput.getValue().add(amount);
			multispent.addInput(spendableOutput.getUTXO().getBlockHash(), spendableOutput);
			if (!amount.isNegative()) {
				addFeeChangeOutput(multispent, amount, beneficiary);
				break;
			}
		}
		if (beneficiary == null || amount.isNegative()) {
			Coin deficit = amount.isNegative() ? amount.negate() : amount;
			String info = "payToList total=" + summe + " remainder=" + amount + " deficit=" + deficit
					+ " recipients=" + giveMoneyResult.size();
			logInsufficientMoney("payToListTransaction", info, aesKey, coinListTokenid);
			throw new InsufficientMoneyException(summe + " outputs size= " + coinListTokenid.size());
		}

		signTransaction(multispent, aesKey);
		return multispent;
	}

	public Transaction feeTransaction(KeyParameter aesKey) throws InsufficientMoneyException, IOException {
		return feeTransaction(aesKey, calculateAllSpendCandidates(aesKey, false));
	}

	public Transaction feeTransaction(KeyParameter aesKey, List<FreeStandingTransactionOutput> coinList)
			throws InsufficientMoneyException {

		Transaction spent = new Transaction(params);
		spent.setMemo(new MemoInfo("fee"));
		// Protocol-required fee in BIG from the active policy (or legacy default).
		Coin feeCoin = networkFeeForOutputs(1);
		Coin amount = feeCoin.negate();
		Key beneficiary = null;
		// filter only for NetworkParameters.BIGT_AI_TOKENID
		List<FreeStandingTransactionOutput> coinListTokenid = filterTokenid(NetworkParameters.BIGT_AI_TOKENID,
				coinList);
		for (FreeStandingTransactionOutput spendableOutput : coinListTokenid) {
			// Never re-select an outpoint the main tx (or an earlier submission)
			// just spent — payContractMulti passes the same coinList snapshot to
			// both the main burn tx and this fee tx, so the fee must skip the
			// burned outpoint or the mempool rejects it as a double-spend.
			if (pendingSpentKeys.contains(
					spendableOutput.getUTXO().getTxHash().toString() + ":" + spendableOutput.getUTXO().getIndex())) {
				continue;
			}
			beneficiary = getECKey(aesKey, spendableOutput.getUTXO().getAddress());
			amount = spendableOutput.getValue().add(amount);
			spent.addInput(spendableOutput.getUTXO().getBlockHash(), spendableOutput);
			if (!amount.isNegative()) {
				addFeeChangeOutput(spent, amount, beneficiary);
				break;
			}
		}
		if (beneficiary == null || amount.isNegative()) {
			Coin deficit = amount.isNegative() ? amount.negate() : amount;
			String info = "feePayment required=" + feeCoin + " remainder=" + amount + " deficit=" + deficit;
			logInsufficientMoney("feeTransaction", info, aesKey, coinListTokenid);
			throw new InsufficientMoneyException(feeCoin + " outputs size= " + coinListTokenid.size());
		}

		signTransaction(spent, aesKey);
		return spent;
	}

	// check the token id is on the server
	// throw NoTokenException
	public Token checkTokenId(String tokenid) throws IOException, NoTokenException {
		HashMap<String, Object> requestParam = new HashMap<>();
		requestParam.put("tokenid", tokenid);
		byte[] resp = OkHttp3Util.postString(getServerURL() + ReqCmd.getTokenById.name(),
				Json.jsonmapper().writeValueAsString(requestParam));

		GetTokensResponse token = Json.jsonmapper().readValue(resp, GetTokensResponse.class);
		if (token.getTokens() == null || token.getTokens().isEmpty()) {
			throw new NoTokenException();
		}
		return token.getTokens().get(0);
	}

	public GetTokensResponse searchTokens(String name) throws IOException {
		HashMap<String, Object> requestParam = new HashMap<>();
		requestParam.put("name", name);
		byte[] resp = OkHttp3Util.postString(getServerURL() + ReqCmd.searchTokens.name(),
				Json.jsonmapper().writeValueAsString(requestParam));
		return Json.jsonmapper().readValue(resp, GetTokensResponse.class);
	}

	/*
	 * It must use BigInteger to calculation to avoid overflow. Order can handle
	 * only Long
	 */
	public BigInteger totalAmount(BigInteger price, BigInteger amount, int tokenDecimal, boolean allowRemainder) {

		BigInteger[] rearray = price.multiply(amount).divideAndRemainder(BigInteger.TEN.pow(tokenDecimal));
		BigInteger re = rearray[0];
		BigInteger remainder = rearray[1];
		if (remainder.compareTo(BigInteger.ZERO) > 0 && !allowRemainder) {
			// This remainder will cut
			throw new OrderWithRemainderException("Invalid price and quantity value with remainder " + remainder);
		}
		if (re.compareTo(BigInteger.ONE) < 0) {
			throw new InvalidTransactionDataException("Invalid target total value: " + re);
		}
		return re;
	}

	/*
	 * Buy order is defined as offervalue = targetValue * price / 10**targetDecimal
	 * offerToken=orderBaseToken
	 * 
	 */
	public Transaction buyOrder(KeyParameter aesKey, String targetTokenId, BigInteger buyPrice, BigInteger targetValue, Long validToTime,
			Long validFromTime, String orderBaseToken, boolean allowRemainder)
			throws IOException, InsufficientMoneyException, NoTokenException {
		Token targetToken = checkTokenId(targetTokenId);
		return buyOrder(aesKey, targetToken, buyPrice, targetValue, validToTime, validFromTime, orderBaseToken,
				allowRemainder);
	}

	public Transaction buyOrder(KeyParameter aesKey, Token targetToken, BigInteger buyPrice, BigInteger targetValue, Long validToTime,
			Long validFromTime, String orderBaseToken, boolean allowRemainder)
			throws IOException, InsufficientMoneyException, NoTokenException {

		if (targetToken.getTokenid().equals(orderBaseToken))
			throw new OrderImpossibleException("buy token is base token ");

		List<FreeStandingTransactionOutput> candidates = calculateAllSpendCandidates(aesKey, false);

		return buyOrder(aesKey, targetToken, buyPrice, targetValue, validToTime, validFromTime, orderBaseToken,
				allowRemainder, candidates);
	}

	public Transaction buyOrder(KeyParameter aesKey, Token targetToken, BigInteger buyPrice, BigInteger targetValue, Long validToTime,
			Long validFromTime, String orderBaseToken, boolean allowRemainder,
			List<FreeStandingTransactionOutput> candidates)
			throws IOException, InsufficientMoneyException, NoTokenException {

		return buyOrderDo(aesKey, targetToken, buyPrice, targetValue, validToTime, validFromTime, orderBaseToken,
				allowRemainder, candidates);
	}

	/**
	 * Convenience overload for amounts that fit a long. The payload, records and
	 * matcher are BigInteger; this only avoids callers boxing small amounts.
	 */
	public Transaction buyOrder(KeyParameter aesKey, String targetTokenId, long buyPrice, long targetValue,
			Long validToTime, Long validFromTime, String orderBaseToken, boolean allowRemainder)
			throws IOException, InsufficientMoneyException, NoTokenException {
		return buyOrder(aesKey, targetTokenId, BigInteger.valueOf(buyPrice), BigInteger.valueOf(targetValue),
				validToTime, validFromTime, orderBaseToken, allowRemainder);
	}

	public Transaction buyOrder(KeyParameter aesKey, Token targetToken, long buyPrice, long targetValue,
			Long validToTime, Long validFromTime, String orderBaseToken, boolean allowRemainder)
			throws IOException, InsufficientMoneyException, NoTokenException {
		return buyOrder(aesKey, targetToken, BigInteger.valueOf(buyPrice), BigInteger.valueOf(targetValue),
				validToTime, validFromTime, orderBaseToken, allowRemainder);
	}

	public Transaction buyOrder(KeyParameter aesKey, Token targetToken, long buyPrice, long targetValue,
			Long validToTime, Long validFromTime, String orderBaseToken, boolean allowRemainder,
			List<FreeStandingTransactionOutput> candidates)
			throws IOException, InsufficientMoneyException, NoTokenException {
		return buyOrder(aesKey, targetToken, BigInteger.valueOf(buyPrice), BigInteger.valueOf(targetValue),
				validToTime, validFromTime, orderBaseToken, allowRemainder, candidates);
	}

	public Transaction buyOrderDo(KeyParameter aesKey, Token targetToken, long buyPrice, long targetValue,
			Long validToTime, Long validFromTime, String orderBaseToken, boolean allowRemainder,
			List<FreeStandingTransactionOutput> candidates)
			throws IOException, InsufficientMoneyException, NoTokenException {
		return buyOrderDo(aesKey, targetToken, BigInteger.valueOf(buyPrice), BigInteger.valueOf(targetValue),
				validToTime, validFromTime, orderBaseToken, allowRemainder, candidates);
	}

	public Transaction buyOrderDo(KeyParameter aesKey, Token targetToken, BigInteger buyPrice, BigInteger targetValue, Long validToTime,
			Long validFromTime, String orderBaseToken, boolean allowRemainder,
			List<FreeStandingTransactionOutput> candidates)
			throws IOException, InsufficientMoneyException, NoTokenException {

		if (targetToken.getTokenid().equals(orderBaseToken))
			throw new OrderImpossibleException("buy token is base token ");
		Integer priceshift = params.getOrderPriceShift(orderBaseToken);
		// Burn orderBaseToken to buy
		Coin toBePaid = new Coin(
				totalAmount(buyPrice, targetValue,
						targetToken.getDecimals() + priceshift, allowRemainder),
				Utils.HEX.decode(orderBaseToken)).negate();
		if (getFee() && NetworkParameters.BIGT_AI_TOKENID_STRING.equals(orderBaseToken)) {
			toBePaid = toBePaid.add(networkFeeForOutputs(1).negate());
		}
		Transaction tx = new Transaction(params);

		Key beneficiary = null;

		for (FreeStandingTransactionOutput spendableOutput : candidates) {
			if (orderBaseToken.equals(spendableOutput.getUTXO().getTokenId())) {
				beneficiary = getECKey(aesKey, spendableOutput.getUTXO().getAddress());
				toBePaid = spendableOutput.getValue().add(toBePaid);
				tx.addInput(spendableOutput.getUTXO().getBlockHash(), spendableOutput);
				if (!toBePaid.isNegative()) {
					addFeeChangeOutput(tx, toBePaid, beneficiary);
					break;
				}
			}
		}
		if (beneficiary == null || toBePaid.isNegative()) {
			byte[] baseTokenId = Utils.HEX.decode(orderBaseToken);
			List<FreeStandingTransactionOutput> spendableCandidates = candidates == null ? Collections.emptyList()
					: candidates;
			List<FreeStandingTransactionOutput> baseOutputs = filterTokenid(baseTokenId, spendableCandidates);
			Coin requiredAmount = toBePaid.negate();
			Coin availableCoin = sumOutputs(baseTokenId, baseOutputs);
			Coin deficitCoin = requiredAmount.subtract(availableCoin);
			String info = "orderBaseToken=" + orderBaseToken + " required=" + requiredAmount + " available="
					+ availableCoin + " deficit=" + deficitCoin + " price=" + buyPrice + " targetValue="
					+ targetValue;
			logInsufficientMoney("buyOrderDo", info, aesKey, baseOutputs);
			throw new InsufficientMoneyException(orderBaseToken);
		}

		OrderOpenInfo info = new OrderOpenInfo(targetValue, targetToken.getTokenid(),
				beneficiary.getPubKey(), validToTime, validFromTime, Side.BUY,
				beneficiary.toAddressString(params), orderBaseToken, buyPrice,
				totalAmount(buyPrice, targetValue, targetToken.getDecimals() + priceshift,
						allowRemainder),
				orderBaseToken);
		tx.setData(info.toByteArray());
		tx.setDataClassName("OrderOpen");
		boolean feeAttached = !NetworkParameters.BIGT_AI_TOKENID_STRING.equals(orderBaseToken)
				&& attachBigFee(tx, aesKey, candidates);
		if (!feeAttached) {
			signTransaction(tx, aesKey);
		}

		submitOrder(tx);
		if (getFee() && !NetworkParameters.BIGT_AI_TOKENID_STRING.equals(orderBaseToken) && !feeAttached) {
			submitTransaction(feeTransaction(aesKey, candidates));
		}
		return tx;
	}

	/*
	 * Sell Order is defined as targetvalue = offervalue * price / 10**offerDecimal
	 * targetToken=orderBaseToken
	 */
	public Transaction sellOrder(KeyParameter aesKey, String offerTokenId, BigInteger sellPrice, BigInteger offervalue, Long validToTime,
			Long validFromTime, String orderBaseToken, boolean allowRemainder)
			throws IOException, NoTokenException, InsufficientMoneyException {
		Token t = checkTokenId(offerTokenId);
		return sellOrder(aesKey, t, sellPrice, offervalue, validToTime, validFromTime, orderBaseToken, allowRemainder);
	}

	public Transaction sellOrder(KeyParameter aesKey, Token t, BigInteger sellPrice, BigInteger offervalue, Long validToTime,
			Long validFromTime, String orderBaseToken, boolean allowRemainder)
			throws IOException, InsufficientMoneyException {
		if (t.getTokenid().equals(orderBaseToken))
			throw new OrderImpossibleException("sell token is not allowed as base token ");

		List<FreeStandingTransactionOutput> candidates = calculateAllSpendCandidates(aesKey, false);

		return sellOrder(aesKey, t, sellPrice, offervalue, validToTime, validFromTime, orderBaseToken, allowRemainder,
				candidates);
	}

	public Transaction sellOrder(KeyParameter aesKey, Token t, BigInteger sellPrice, BigInteger offervalue, Long validToTime,
			Long validFromTime, String orderBaseToken, boolean allowRemainder,
			List<FreeStandingTransactionOutput> candidates)
			throws IOException, InsufficientMoneyException {
		return sellOrderDo(aesKey, t, sellPrice, offervalue, validToTime, validFromTime, orderBaseToken, allowRemainder,
				candidates);
	}

	/** Convenience overload for amounts that fit a long; see {@link #buyOrder}. */
	public Transaction sellOrder(KeyParameter aesKey, String offerTokenId, long sellPrice, long offervalue,
			Long validToTime, Long validFromTime, String orderBaseToken, boolean allowRemainder)
			throws IOException, NoTokenException, InsufficientMoneyException {
		return sellOrder(aesKey, offerTokenId, BigInteger.valueOf(sellPrice), BigInteger.valueOf(offervalue),
				validToTime, validFromTime, orderBaseToken, allowRemainder);
	}

	public Transaction sellOrder(KeyParameter aesKey, Token t, long sellPrice, long offervalue, Long validToTime,
			Long validFromTime, String orderBaseToken, boolean allowRemainder)
			throws IOException, InsufficientMoneyException {
		return sellOrder(aesKey, t, BigInteger.valueOf(sellPrice), BigInteger.valueOf(offervalue), validToTime,
				validFromTime, orderBaseToken, allowRemainder);
	}

	public Transaction sellOrder(KeyParameter aesKey, Token t, long sellPrice, long offervalue, Long validToTime,
			Long validFromTime, String orderBaseToken, boolean allowRemainder,
			List<FreeStandingTransactionOutput> candidates)
			throws IOException, InsufficientMoneyException {
		return sellOrder(aesKey, t, BigInteger.valueOf(sellPrice), BigInteger.valueOf(offervalue), validToTime,
				validFromTime, orderBaseToken, allowRemainder, candidates);
	}

	public Transaction sellOrderDo(KeyParameter aesKey, Token t, long sellPrice, long offervalue, Long validToTime,
			Long validFromTime, String orderBaseToken, boolean allowRemainder,
			List<FreeStandingTransactionOutput> candidates) throws IOException, InsufficientMoneyException {
		return sellOrderDo(aesKey, t, BigInteger.valueOf(sellPrice), BigInteger.valueOf(offervalue), validToTime,
				validFromTime, orderBaseToken, allowRemainder, candidates);
	}

	public Transaction sellOrderDo(KeyParameter aesKey, Token t, BigInteger sellPrice, BigInteger offervalue, Long validToTime,
			Long validFromTime, String orderBaseToken, boolean allowRemainder,
			List<FreeStandingTransactionOutput> candidates) throws IOException, InsufficientMoneyException {
		if (t.getTokenid().equals(orderBaseToken))
			throw new OrderImpossibleException("sell token is not allowed as base token ");
		Integer priceshift = params.getOrderPriceShift(orderBaseToken);
		// Burn tokens to sell
		Coin myCoin = new Coin(offervalue, t.getTokenid()).negate();

		if (getFee() && NetworkParameters.BIGT_AI_TOKENID_STRING.equals(t.getTokenid())) {
			myCoin = myCoin.add(networkFeeForOutputs(1).negate());
		}

		Transaction tx = new Transaction(params);

		Key beneficiary = null;
		for (FreeStandingTransactionOutput spendableOutput : candidates) {
			if (t.getTokenid().equals(spendableOutput.getUTXO().getTokenId())) {
				beneficiary = getECKey(aesKey, spendableOutput.getUTXO().getAddress());
				myCoin = spendableOutput.getValue().add(myCoin);
				tx.addInput(spendableOutput.getUTXO().getBlockHash(), spendableOutput);
				if (!myCoin.isNegative()) {
					addFeeChangeOutput(tx, myCoin, beneficiary);
					break;
				}
			}
		}
		if (beneficiary == null || myCoin.isNegative()) {
			byte[] sellTokenBytes = Utils.HEX.decode(t.getTokenid());
			List<FreeStandingTransactionOutput> spendableCandidates = candidates == null ? Collections.emptyList()
					: candidates;
			List<FreeStandingTransactionOutput> sellOutputs = filterTokenid(sellTokenBytes, spendableCandidates);
			Coin requiredAmount = new Coin(offervalue, t.getTokenid());
			if (getFee() && NetworkParameters.BIGT_AI_TOKENID_STRING.equals(t.getTokenid())) {
				requiredAmount = requiredAmount.add(networkFeeForOutputs(1));
			}
			Coin availableCoin = sumOutputs(sellTokenBytes, sellOutputs);
			Coin deficitCoin = requiredAmount.subtract(availableCoin);
			String info = "sellToken=" + t.getTokenid() + " required=" + requiredAmount + " available="
					+ availableCoin + " deficit=" + deficitCoin + " price=" + sellPrice + " offervalue="
					+ offervalue;
			logInsufficientMoney("sellOrderDo", info, aesKey, sellOutputs);
			throw new InsufficientMoneyException("");
		}
		// get the base token
		BigInteger targetvalue = totalAmount(sellPrice, offervalue,
				t.getDecimals() + priceshift, allowRemainder);

		OrderOpenInfo info = new OrderOpenInfo(targetvalue, orderBaseToken, beneficiary.getPubKey(),
				validToTime, validFromTime, Side.SELL, beneficiary.toAddressString(params), orderBaseToken,
				sellPrice, offervalue, t.getTokenid());
		tx.setData(info.toByteArray());
		tx.setDataClassName("OrderOpen");
		boolean feeAttached = !NetworkParameters.BIGT_AI_TOKENID_STRING.equals(t.getTokenid())
				&& attachBigFee(tx, aesKey, candidates);
		if (!feeAttached) {
			signTransaction(tx, aesKey);
		}

		submitOrder(tx);
		if (getFee() && !NetworkParameters.BIGT_AI_TOKENID_STRING.equals(t.getTokenid()) && !feeAttached) {
			submitTransaction(feeTransaction(aesKey, candidates));
		}
		return tx;
	}

	public Transaction cancelOrder(Sha256Hash orderblockhash, KeyParameter aesKey, String address)
			throws IOException, InsufficientMoneyException, NoDataException {
		PQKey legitimatingKey = null;
		for (Key k : walletPQKeys(aesKey)) {
			if (!(k instanceof PQKey)) continue;
			PQKey ecKey = (PQKey) k;
			if (address.equals(ecKey.toAddressString(params))) {
				legitimatingKey = ecKey;
				break;
			}
		}
		if (legitimatingKey == null) {
			throw new NoDataException(" no keys ");
		}
		// The committed authorization is part of the data/hash under the
		// hardened ORDER rule. The legacy dataSignature over the tx hash is
		// still written so pre-activation validators accept the same block.
		SignatureBundle authorization = legitimatingKey.sign(
				OrderCancelInfo.authorizationHash(orderblockhash), null);
		Transaction tx = new Transaction(params);
		OrderCancelInfo info = new OrderCancelInfo(orderblockhash, legitimatingKey.getPubKey(),
				authorization.serialize());
		tx.setData(info.toByteArray());
		tx.setDataClassName("OrderCancelInfo");
		List<FreeStandingTransactionOutput> feeCandidates = getFee()
				? calculateAllSpendCandidates(aesKey, false) : Collections.emptyList();
		if (params != null && params.isFeeScheduleActive() && getFee()) {
			// The legacy tx-hash dataSignature is serialized into the
			// transaction and therefore counts toward fee weight. Seed its
			// fixed signature length before attachBigFee computes the fee; the
			// real signature replaces these bytes below.
			tx.setDataSignature(legitimatingKey.sign(Sha256Hash.ZERO_HASH, null).serialize());
		}
		boolean feeAttached = attachBigFee(tx, aesKey, feeCandidates);

		Sha256Hash sighash1 = tx.getHash();
		SignatureBundle party1Signature = legitimatingKey.sign(sighash1, null);
		byte[] buf1 = party1Signature.serialize();
		tx.setDataSignature(buf1);
		if (feeAttached) {
			// Signature preimages include dataSignature; re-sign the BIG fee
			// input after attaching the authorization signature.
			signTransaction(tx, aesKey);
		}

		submitOrder(tx);
		if (getFee() && !feeAttached)
			submitTransaction(feeTransaction(aesKey, feeCandidates));
		return tx;

	}

	public Transaction contractEventCancel(Sha256Hash eventblockhash, KeyParameter aesKey, String address)
			throws IOException, InsufficientMoneyException, NoDataException {
		PQKey legitimatingKey = null;
		for (Key k : walletPQKeys(aesKey)) {
			if (!(k instanceof PQKey)) continue;
			PQKey ecKey = (PQKey) k;
			if (address.equals(ecKey.toAddressString(params))) {
				legitimatingKey = ecKey;
				break;
			}
		}
		if (legitimatingKey == null) {
			throw new NoDataException(" no keys ");
		}
		// Make an order op. The owner authorization is part of the transaction
		// data so the block hash commits to the exact bytes the consensus
		// handler verifies; dataSignature alone is excluded from the tx hash.
		Transaction tx = new Transaction(params);
		Sha256Hash authorizationHash = ContractEventCancelInfo.authorizationHash(eventblockhash);
		SignatureBundle authorization = legitimatingKey.sign(authorizationHash, null);
		ContractEventCancelInfo info = new ContractEventCancelInfo(eventblockhash,
				legitimatingKey.getPubKey(), authorization.serialize());
		tx.setData(info.toByteArray());
		tx.setDataClassName("ContractEventCancelInfo");
		tx.setDataSignature(authorization.serialize());
		List<FreeStandingTransactionOutput> feeCandidates = getFee()
				? calculateAllSpendCandidates(aesKey, false) : Collections.emptyList();
		boolean feeAttached = attachBigFee(tx, aesKey, feeCandidates);

		submitTransaction(tx);
		if (getFee() && !feeAttached)
			submitTransaction(feeTransaction(aesKey, feeCandidates));
		return tx;

	}

	public Transaction payContract(KeyParameter aesKey, String tokenId, BigInteger payAmount, Long validToTime,
			Long validFromTime, String contractTokenid)
			throws IOException, InsufficientMoneyException, NoTokenException {
		return payContract(aesKey, tokenId, payAmount, validToTime, validFromTime, contractTokenid, "");
	}

	/**
	 * {@code offerSystem} carries engine-specific action JSON (e.g. the
	 * prediction-market {@code {"action":"split"}} payload); empty for engines
	 * that do not use it.
	 */
	public Transaction payContract(KeyParameter aesKey, String tokenId, BigInteger payAmount, Long validToTime,
			Long validFromTime, String contractTokenid, String offerSystem)
			throws IOException, InsufficientMoneyException, NoTokenException {

		Coin amount = new Coin(payAmount, tokenId).negate();

		if (getFee() && NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenId)) {
			amount = amount.add(networkFeeForOutputs(1).negate());
		}

		Transaction tx = new Transaction(params);
		List<FreeStandingTransactionOutput> coinList = calculateAllSpendCandidates(aesKey, false);
		Key beneficiary = null;
		for (FreeStandingTransactionOutput spendableOutput : filterTokenid(amount.getTokenid(), coinList)) {

			beneficiary = getECKey(aesKey, spendableOutput.getUTXO().getAddress());
			amount = spendableOutput.getValue().add(amount);
			tx.addInput(spendableOutput.getUTXO().getBlockHash(), spendableOutput);
			if (!amount.isNegative()) {
				addFeeChangeOutput(tx, amount, beneficiary);
				break;
			}
		}
		if (beneficiary == null || amount.isNegative()) {
			Coin deficit = amount.isNegative() ? amount.negate() : amount;
			String info = "payContract token=" + tokenId + " required=" + deficit + " remainder=" + amount
					+ " outputs=" + coinList.size();
			logInsufficientMoney("payContract", info, aesKey, coinList);
			throw new InsufficientMoneyException(amount + " outputs size= " + coinList.size());

		}

		ContractEventInfo info = new ContractEventInfo(contractTokenid, payAmount, tokenId,
				beneficiary.toAddressString(params), validToTime, validFromTime, offerSystem);
		tx.setData(info.toByteArray());
		tx.setDataClassName("ContractEventInfo");
		boolean feeAttached = !NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenId)
				&& attachBigFee(tx, aesKey, coinList);
		if (!feeAttached) {
			signTransaction(tx, aesKey);
		}

		submitTransaction(tx);
		if (getFee() && !NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenId) && !feeAttached) {
			submitTransaction(feeTransaction(aesKey, coinList));
		}
		return tx;
	}

	/**
	 * Contract event that burns a fixed amount of EACH listed token (the
	 * prediction market's {@code create} / {@code merge} burn two share tokens
	 * in one block). {@code burnAmounts} is tokenid -> amount; every amount is
	 * consumed as inputs with change returned per token. {@code offerValue} /
	 * {@code offerTokenid} carry a representative single amount for the
	 * ContractEventRecord (engine state is recomputed from the actual burns).
	 */
	public Transaction payContractMulti(KeyParameter aesKey, Map<String, BigInteger> burnAmounts,
			String offerTokenid, BigInteger offerValue, Long validToTime, Long validFromTime,
			String contractTokenid, String offerSystem)
			throws IOException, InsufficientMoneyException, NoTokenException {

		Transaction tx = new Transaction(params);
		List<FreeStandingTransactionOutput> coinList = calculateAllSpendCandidates(aesKey, false);
		Key beneficiary = null;
		Map<String, BigInteger> remaining = new LinkedHashMap<>(burnAmounts);
		for (FreeStandingTransactionOutput spendableOutput : coinList) {
			String tok = Utils.HEX.encode(spendableOutput.getUTXO().getTokenidBuf());
			BigInteger need = remaining.get(tok);
			if (need == null || need.signum() <= 0) continue;
			if (beneficiary == null) {
				beneficiary = getECKey(aesKey, spendableOutput.getUTXO().getAddress());
			}
			BigInteger take = spendableOutput.getValue().getValue().min(need);
			if (take.signum() <= 0) continue;
			tx.addInput(spendableOutput.getUTXO().getBlockHash(), spendableOutput);
			Coin change = spendableOutput.getValue().subtract(new Coin(take, spendableOutput.getUTXO().getTokenidBuf()));
			if (change.getValue().signum() > 0) {
				addFeeChangeOutput(tx, change, beneficiary);
			}
			remaining.put(tok, need.subtract(take));
		}
		for (Map.Entry<String, BigInteger> e : remaining.entrySet()) {
			if (e.getValue().signum() > 0) {
				throw new InsufficientMoneyException(
						"payContractMulti token=" + e.getKey() + " missing=" + e.getValue());
			}
		}
		if (beneficiary == null) {
			throw new InsufficientMoneyException("payContractMulti: nothing to spend");
		}

		ContractEventInfo info = new ContractEventInfo(contractTokenid, offerValue, offerTokenid,
				beneficiary.toAddressString(params), validToTime, validFromTime, offerSystem);
		tx.setData(info.toByteArray());
		tx.setDataClassName("ContractEventInfo");
		boolean feeAttached = attachBigFee(tx, aesKey, coinList);
		if (!feeAttached) {
			signTransaction(tx, aesKey);
		}

		submitTransaction(tx);
		if (getFee() && !feeAttached) {
			submitTransaction(feeTransaction(aesKey, coinList));
		}
		return tx;
	}

	/**
	 * Builds, signs and submits an EVM transaction block (deposit / call /
	 * deploy / withdraw) on a Layer-1 contract chain. The transaction inputs
	 * spend {@code value} of {@code tokenId} from this wallet and produce a
	 * change output, so the burned amount matches the EVM {@code value}.
	 */
	public Transaction evmTransaction(KeyParameter aesKey, EVMTransactionInfo info, String tokenId, BigInteger value)
			throws IOException, InsufficientMoneyException, NoTokenException {

		Coin amount = new Coin(value, tokenId).negate();

		if (getFee() && NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenId)) {
			amount = amount.add(networkFeeForOutputs(1).negate());
		}

		Transaction tx = new Transaction(params);
		List<FreeStandingTransactionOutput> coinList = calculateAllSpendCandidates(aesKey, false);
		Key beneficiary = null;
		for (FreeStandingTransactionOutput spendableOutput : filterTokenid(Utils.HEX.decode(tokenId), coinList)) {

			beneficiary = getECKey(aesKey, spendableOutput.getUTXO().getAddress());
			amount = spendableOutput.getValue().add(amount);
			tx.addInput(spendableOutput.getUTXO().getBlockHash(), spendableOutput);
			if (!amount.isNegative()) {
				addFeeChangeOutput(tx, amount, beneficiary);
				break;
			}
		}
		if (beneficiary == null || amount.isNegative()) {
			Coin deficit = amount.isNegative() ? amount.negate() : amount;
			String infoStr = "evmTransaction token=" + tokenId + " required=" + deficit + " remainder=" + amount
					+ " outputs=" + coinList.size();
			logInsufficientMoney("evmTransaction", infoStr, aesKey, coinList);
			throw new InsufficientMoneyException(amount + " outputs size= " + coinList.size());
		}

		info.setFromAddress(beneficiary.toAddressString(params));
		tx.setData(info.toByteArray());
		tx.setDataClassName("EVMTransactionInfo");
		boolean feeAttached = !NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenId)
				&& attachBigFee(tx, aesKey, coinList);
		if (!feeAttached) {
			signTransaction(tx, aesKey);
		}

		submitTransaction(tx);
		if (getFee() && !NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenId) && !feeAttached) {
			submitTransaction(feeTransaction(aesKey, coinList));
		}
		return tx;
	}

	public void submitTransaction(Transaction tx) throws IOException {
		markSpentInputs(tx);
		try {
			OkHttp3Util.post(getServerURL() + ReqCmd.submitTransaction.name(), tx.bitcoinSerialize());
		} catch (ConnectException e) {
			this.serverPool.removeServer(getServerURL());
			throw e;
		}
		clearFeeChangeOutputs(tx);
	}

	/**
	 * Submits a buy/sell/cancel order strictly as a transaction into the typed
	 * mempool. No block is created or confirmed here — block assembly happens
	 * later from the mempool, grouped by transaction type (OrderOpen /
	 * OrderCancelInfo). Mirrors payment submission ({@link #submitTransaction}).
	 *
	 * @throws IllegalArgumentException if the transaction is not an order
	 */
	public void submitOrder(Transaction tx) throws IOException {
		String dataClassName = tx.getDataClassName();
		if (!"OrderOpen".equals(dataClassName) && !"OrderCancelInfo".equals(dataClassName)) {
			throw new IllegalArgumentException("Not an order transaction: " + dataClassName);
		}
		submitTransaction(tx);
	}



	private List<FreeStandingTransactionOutput> filterTokenid(byte[] tokenid, List<FreeStandingTransactionOutput> l) {
		List<FreeStandingTransactionOutput> re = new ArrayList<>();
		for (FreeStandingTransactionOutput u : l) {
			if (Arrays.equals(u.getValue().getTokenid(), tokenid)) {
				re.add(u);
			}
		}
		return re;
	}

	private void logInsufficientMoney(String context, String deficitInfo, KeyParameter aesKey,
			List<FreeStandingTransactionOutput> outputs) {
		log.info("[{}] insufficient money -> {}", context, deficitInfo);
		logOutputDetails(outputs);
		logWalletKeys(aesKey);
	}

	private void logOutputDetails(List<FreeStandingTransactionOutput> outputs) {
		if (outputs == null) {
			log.info("Spendable outputs snapshot unavailable");
			return;
		}
		log.info("Spendable outputs count: {}", outputs.size());
		for (FreeStandingTransactionOutput output : outputs) {
			log.info("Output summary -> blockHash:{} value:{} token:{} address:{}",
					output.getUTXO().getBlockHash(), output.getValue(), output.getUTXO().getTokenId(),
					output.getUTXO().getAddress());
		}
	}

	private void logWalletKeys(KeyParameter aesKey) {
		try {
			List<Key> keys = walletKeysAll(aesKey);
			if (keys == null || keys.isEmpty()) {
				log.info("Wallet keys unavailable (no keys returned)");
				return;
			}
			for (Key ecKey : keys) {
				log.info("Wallet key: {}", ecKey.toAddressString(params));
			}
		} catch (Exception e) {
			log.info("Wallet keys unavailable ({})", e.getMessage());
		}
	}

	private BigInteger sumOutputValues(List<FreeStandingTransactionOutput> outputs) {
		BigInteger total = BigInteger.ZERO;
		if (outputs == null) {
			return total;
		}
		for (FreeStandingTransactionOutput output : outputs) {
			total = total.add(output.getValue().getValue());
		}
		return total;
	}

	private Coin sumOutputs(byte[] tokenid, List<FreeStandingTransactionOutput> outputs) {
		Coin total = Coin.valueOf(0, tokenid);
		if (outputs == null) {
			return total;
		}
		for (FreeStandingTransactionOutput output : outputs) {
			total = output.getValue().add(total);
		}
		return total;
	}

	public Transaction paySubtangle(KeyParameter aesKey, String outputStr, Key connectKey, Address toAddressInSubtangle,
			Coin coin, Address address) throws IOException {

		HashMap<String, Object> requestParam = new HashMap<>();
		requestParam.put("hexStr", outputStr);
		byte[] resp = OkHttp3Util.postString(getServerURL() + ReqCmd.getOutputByKey.name(),
				Json.jsonmapper().writeValueAsString(requestParam));

		OutputsDetailsResponse outputsDetailsResponse = Json.jsonmapper().readValue(resp, OutputsDetailsResponse.class);
		UTXO findOutput = outputsDetailsResponse.getOutputs();

		TransactionOutput spendableOutput = new FreeStandingTransactionOutput(params, findOutput);
		Transaction transaction = new Transaction(params);

		transaction.addOutput(coin, address);

		transaction.setToAddressInSubtangle(toAddressInSubtangle.getHash160());

		TransactionInput input = transaction.addInput(findOutput.getBlockHash(), spendableOutput);
		Sha256Hash sighash = transaction.hashForSignature(0, spendableOutput.getScriptBytes(), Transaction.SigHash.ALL,
				false);

		TransactionSignature tsrecsig;
		if (connectKey instanceof DeterministicKey)
			tsrecsig = ((DeterministicKey) connectKey).ecSign(sighash, aesKey);
		else
			tsrecsig = ((ECKey) connectKey).sign(sighash, aesKey);
		Script inputScript = ScriptBuilder.createInputScript(tsrecsig);
		input.setScriptSig(inputScript);

		submitTransaction(transaction);
		return transaction;
	}

	public Key getECKey(KeyParameter aesKey, String address) {

		List<Key> keys = walletKeysAll(aesKey);
		for (Key ecKey : keys) {
			if (address.equals(ecKey.toAddressString(params))) {
				return ecKey;
			}
			// Try base58-encoded hash160 (matching Address.fromHash160().toBase58())
			if (address.equals(Address.fromHash160(params, ecKey.getPubKeyHash()).toBase58())) {
				return ecKey;
			}
		}
		throw new RuntimeException("no key in wallet is found for this address " + address);
	}

	public List<Transaction> pay(KeyParameter aesKey, String destination, Coin amount, String memo)
			throws IOException, InsufficientMoneyException {

		return payFromList(aesKey, destination, amount, new MemoInfo(memo));
	}

	public List<Transaction> pay(KeyParameter aesKey, Address destination, Coin amount, String memo)
			throws IOException, InsufficientMoneyException {

		return payFromList(aesKey, destination.toString(), amount, new MemoInfo(memo));
	}

	public List<Transaction> pay(KeyParameter aesKey, String destination, Coin amount, MemoInfo memo)
			throws IOException, InsufficientMoneyException {

		return payFromList(aesKey, destination, amount, memo);
	}

	/**
	 * Pays to a key (EC or PQ). This is the primary migration path: an ECKey
	 * wallet can send directly to a PQKey, and vice versa.
	 */
	public List<Transaction> pay(KeyParameter aesKey, Key destination, Coin amount, MemoInfo memo)
			throws IOException, InsufficientMoneyException {

		Transaction tx = payToKey(aesKey, destination, amount, memo);
		if (tx == null)
			return Collections.emptyList();
		List<FreeStandingTransactionOutput> feeCandidates = getFee()
				? calculateAllSpendCandidates(aesKey, false) : Collections.emptyList();
		boolean feeAttached = !amount.isBIG() && attachBigFee(tx, aesKey, feeCandidates);
		submitTransaction(tx);
		if (getFee() && !amount.isBIG() && !feeAttached) {
			submitTransaction(feeTransaction(aesKey, feeCandidates));
		}
		return Collections.singletonList(tx);
	}

	public List<Transaction> pay(KeyParameter aesKey, Key destination, Coin amount, String memo)
			throws IOException, InsufficientMoneyException {

		return pay(aesKey, destination, amount, new MemoInfo(memo));
	}

	public Transaction createTransaction(KeyParameter aesKey, String destination, Coin amount, MemoInfo memo)
			throws IOException, InsufficientMoneyException {

		return payFromListNoSplitTransaction(aesKey, destination, amount, memo,
				calculateAllSpendCandidates(aesKey, false));
	}

	public Transaction createTransaction(KeyParameter aesKey, List<FreeStandingTransactionOutput> candidates,
			String destination, Coin amount, String memo) throws InsufficientMoneyException {

		return payFromListNoSplitTransaction(aesKey, destination, amount, new MemoInfo(memo), candidates);
	}

	public Transaction createTransaction(KeyParameter aesKey, List<FreeStandingTransactionOutput> candidates,
			Address destination, Coin amount, String memo) throws InsufficientMoneyException {

		return payFromListNoSplitTransaction(aesKey, destination.toString(), amount, new MemoInfo(memo), candidates);
	}

	/**
	 * Creates a single transaction paying {@code amount} to the given key (EC or
	 * PQ) from the wallet's spend candidates. Mirrors
	 * {@link #payFromListNoSplitTransaction(KeyParameter, String, Coin, MemoInfo, List)}
	 * but resolves the destination to a key instead of a base58 address string.
	 */
	public Transaction payToKey(KeyParameter aesKey, Key destination, Coin amount, MemoInfo memo)
			throws InsufficientMoneyException, IOException {
		return payToKey(aesKey, destination, amount, memo, calculateAllSpendCandidates(aesKey, false));
	}

	public Transaction payToKey(KeyParameter aesKey, Key destination, Coin amount, MemoInfo memo,
			List<FreeStandingTransactionOutput> coinList) throws InsufficientMoneyException {
		Transaction tx = new Transaction(params);
		tx.setMemo(memo);
		tx.addOutput(amount, destination);
		Coin restAmount = amount.negate();
		Key beneficiary = null;
		if (getFee() && amount.isBIG()) {
			restAmount = restAmount.add(networkFeeForOutputs(2).negate());
		}

		List<FreeStandingTransactionOutput> coinTokenList = filterTokenid(restAmount.getTokenid(), coinList);

		for (FreeStandingTransactionOutput spendableOutput : coinTokenList) {
			beneficiary = getECKey(aesKey, spendableOutput.getUTXO().getAddress());
			restAmount = spendableOutput.getValue().add(restAmount);
			tx.addInput(spendableOutput.getUTXO().getBlockHash(), spendableOutput);
			if (!restAmount.isNegative()) {
				if (restAmount.isPositive()) {
					addFeeChangeOutput(tx, restAmount, beneficiary);
				}
				break;
			}
		}
		if (beneficiary == null || restAmount.isNegative()) {
			Coin deficit = restAmount.isNegative() ? restAmount.negate() : restAmount;
			String info = "destination key payment requested=" + amount + " remaining=" + restAmount
					+ " deficit=" + deficit + " inputs=" + coinTokenList.size();
			logInsufficientMoney("payToKey", info, aesKey, coinTokenList);
			throw new InsufficientMoneyException(amount + " outputs size= " + coinTokenList.size());
		}

		signTransaction(tx, aesKey);
		return tx;
	}

	public Transaction payTransaction(List<Transaction> txs) throws IOException {
		for (Transaction tx : txs) {
			submitTransaction(tx);
		}
		return txs.isEmpty() ? null : txs.get(0);
	}

	/*
	 * pay all small coins in a wallet to one destination. This destination can be
	 * in same wallet.
	 */
	public List<Transaction> payPartsToOne(KeyParameter aesKey, String destination, byte[] tokenid, String memo)
			throws IOException, InsufficientMoneyException {

		return payPartsToOne(aesKey, destination, tokenid, memo, BigInteger.ZERO);
	}

	/*
	 * pay all small coins in a wallet to one destination. This destination can be
	 * in same wallet.
	 */
	public List<Transaction> payPartsToOne(KeyParameter aesKey, String destination, byte[] tokenid, String memo,
			BigInteger low) throws IOException, InsufficientMoneyException {

		List<UTXO> l = calculateAllSpendCandidatesUTXO(aesKey, false);
		Coin summe = Coin.valueOf(0, tokenid);
		int size = 0;
		for (UTXO u : l) {
			if (Arrays.equals(u.getValue().getTokenid(), tokenid)
					&& size < NetworkParameters.MAX_DEFAULT_BLOCK_SIZE / 10000) {
				if (low.signum() == 0 || (low.signum() > 0 && u.getValue().getValue().compareTo(low) > 0)) {
					summe = summe.add(u.getValue());
					size += 1;
				}
			}
		}
		//
		if (getFee() && Arrays.equals(NetworkParameters.BIGT_AI_TOKENID, tokenid)) {
			summe = summe.subtract(networkFeeForOutputs(2));
		}
		return pay(aesKey, destination, summe, new MemoInfo(memo));
	}

	public Transaction saveUserdata(PQKey userKey, Transaction transaction, boolean encrypt, KeyParameter aesKey)
			throws IOException, InsufficientMoneyException, InvalidCipherTextException {

		List<FreeStandingTransactionOutput> feeCandidates = Collections.emptyList();
		boolean feeAttached = false;
		if (params != null && params.isFeeScheduleActive() && Boolean.TRUE.equals(getFee())) {
			feeCandidates = calculateAllSpendCandidates(aesKey, false);
			feeAttached = attachBigFee(transaction, aesKey, feeCandidates);
		}
		Sha256Hash sighash = transaction.getHash();
		SignatureBundle party1Signature = userKey.sign(sighash);
		byte[] buf1 = party1Signature.serialize();

		List<MultiSignBy> multiSignBies = new ArrayList<>();
		MultiSignBy multiSignBy0 = new MultiSignBy();
		multiSignBy0.setAddress(userKey.toAddress(params).toBase58());
		multiSignBy0.setPublickey(Utils.HEX.encode(userKey.getPubKey()));
		multiSignBy0.setSignature(Utils.HEX.encode(buf1));
		multiSignBies.add(multiSignBy0);
		transaction.setDataSignature(Json.jsonmapper().writeValueAsBytes(multiSignBies));
		if (feeAttached) {
			// Input signatures cover dataSignature: attach it before the final
			// BIG fee-input signature.
			signTransaction(transaction, aesKey);
		}

		submitTransaction(transaction);
		if (getFee() && !feeAttached) {
			// Legacy/fee-free path keeps the historical separate fee transaction.
			submitTransaction(feeTransaction(aesKey));
		}
		return transaction;
	}

	public UserSettingDataInfo getUserSettingDataInfo(PQKey userKey, boolean encrypt)
			throws IOException, InvalidCipherTextException {
		HashMap<String, String> requestParam0 = new HashMap<>();
		requestParam0.put("dataclassname", DataClassName.UserSettingDataInfo.name());
		requestParam0.put("pubKey", Utils.HEX.encode(userKey.getPubKey()));
		byte[] buf = OkHttp3Util.postAndGetBlock(getServerURL() + ReqCmd.getUserData.name(),
				Json.jsonmapper().writeValueAsString(requestParam0));
		UserSettingDataInfo userSettingDataInfo = null;
		if (buf != null && buf.length > 0) {
			userSettingDataInfo = new UserSettingDataInfo().parse(buf);

		}
		return userSettingDataInfo;

	}

	
	public void publishDomainName(PQKey ownerKey, String tokenid, String tokenname, KeyParameter aesKey,
			String description) throws Exception {
		GetDomainTokenResponse getDomainBlockHashResponse = this.getDomainNameBlockHash(tokenname);
		Token domainName = getDomainBlockHashResponse.getdomainNameToken();

		List<PQKey> walletKeys = new ArrayList<>();
		walletKeys.add(ownerKey);

		final int signnumber = walletKeys.size();
		this.publishDomainName(walletKeys, ownerKey, tokenid, tokenname, domainName, aesKey, description, signnumber);
	}

	public void publishDomainName(List<PQKey> signKeys, PQKey ownerKey, String tokenid, String tokenname,
			KeyParameter aesKey, String description) throws Exception {
		GetDomainTokenResponse getDomainBlockHashResponse = this.getDomainNameBlockHash(tokenname);
		Token domainNameBlockHash = getDomainBlockHashResponse.getdomainNameToken();
		final int signnumber = signKeys.size();
		this.publishDomainName(signKeys, ownerKey, tokenid, tokenname, domainNameBlockHash, aesKey, description,
				signnumber);
	}

	public void publishDomainName(List<PQKey> multiSigns, PQKey ownerKey, String tokenid, String tokenname,
			Token domainNameBlockHash, KeyParameter aesKey, String description, int signnumber) throws Exception {

		TokenIndexResponse tokenIndexResponse = this.getServerCalTokenIndex(tokenid);

		long tokenindex_ = tokenIndexResponse.getTokenindex();

		Token tokens = Token.buildDomainnameTokenInfo(true, tokenIndexResponse.getBlockhash(), tokenid, tokenname,
				description, signnumber, tokenindex_, false, domainNameBlockHash.getTokenname(),
				domainNameBlockHash.getBlockHashHex());
		TokenInfo tokenInfo = new TokenInfo();
		tokenInfo.setToken(tokens);

		List<MultiSignAddress> multiSignAddresses = new ArrayList<>();
		tokenInfo.setMultiSignAddresses(multiSignAddresses);

		for (PQKey ecKey : multiSigns) {
			multiSignAddresses.add(new MultiSignAddress(tokenid, "", ecKey.getPublicKeyAsHex()));
		}

		saveToken(tokenInfo, Coin.valueOf(1, tokenid), ownerKey, aesKey, ownerKey.getPubKey(),
				new MemoInfo("publishDomainName"));

	}

	public TokenIndexResponse getServerCalTokenIndex(String tokenid) throws Exception {
		HashMap<String, String> requestParam = new HashMap<>();
		requestParam.put("tokenid", tokenid);
		byte[] resp = OkHttp3Util.postString(getServerURL() + ReqCmd.getTokenIndex.name(),
				Json.jsonmapper().writeValueAsString(requestParam));
		return Json.jsonmapper().readValue(resp, TokenIndexResponse.class);
	}

	public PermissionedAddressesResponse getPrevTokenMultiSignAddressList(Token token) throws Exception {
		HashMap<String, String> requestParam = new HashMap<>();
		requestParam.put("domainNameBlockHash", token.getDomainNameBlockHash());
		byte[] resp = OkHttp3Util.postString(getServerURL() + ReqCmd.getTokenPermissionedAddresses.name(),
				Json.jsonmapper().writeValueAsString(requestParam));
		return Json.jsonmapper().readValue(resp, PermissionedAddressesResponse.class);
	}

	public GetDomainTokenResponse getDomainNameBlockHash(String domainname) throws Exception {
		return getDomainNameBlockHash(domainname, "");
	}

	public GetDomainTokenResponse getDomainNameBlockHash(String domainname, String token) throws Exception {
		HashMap<String, String> requestParam = new HashMap<>();
		requestParam.put("domainname", domainname);
		requestParam.put("token", token);
		byte[] resp = OkHttp3Util.postString(getServerURL() + ReqCmd.getDomainNameBlockHash.name(),
				Json.jsonmapper().writeValueAsString(requestParam));
		return Json.jsonmapper().readValue(resp, GetDomainTokenResponse.class);
	}

	public Block multiSign(final String tokenid, PQKey outKey, KeyParameter aesKey) throws Exception {
		HashMap<String, Object> requestParam = new HashMap<>();

		String address = outKey.toAddress(params).toBase58();
		requestParam.put("address", address);
		requestParam.put("tokenid", tokenid);
		byte[] resp = OkHttp3Util.postString(getServerURL() + ReqCmd.getTokenSignByAddress.name(),
				Json.jsonmapper().writeValueAsString(requestParam));

		MultiSignResponse multiSignResponse = Json.jsonmapper().readValue(resp, MultiSignResponse.class);
		if (multiSignResponse.getMultiSigns() == null || multiSignResponse.getMultiSigns().isEmpty())
			return null;
		MultiSign multiSign = multiSignResponse.getMultiSigns().get(0);

		byte[] payloadBytes = Utils.HEX.decode(multiSign.getBlockhashHex());
		Block block = params.getDefaultSerializer().makeBlock(payloadBytes);
		// replace block prototype if it is too too old

		Transaction transaction = block.getTransactions().get(0);

		List<MultiSignBy> multiSignBies;
		if (transaction.getDataSignature() == null) {
			multiSignBies = new ArrayList<>();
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
		multiSignBy0.setAddress(outKey.toAddress(params).toBase58());
		multiSignBy0.setPublickey(Utils.HEX.encode(outKey.getPubKey()));
		multiSignBy0.setSignature(Utils.HEX.encode(buf1));
		multiSignBies.add(multiSignBy0);
		MultiSignByRequest multiSignByRequest = MultiSignByRequest.create(multiSignBies);
		transaction.setDataSignature(Json.jsonmapper().writeValueAsBytes(multiSignByRequest));

		return adjustSolveAndSign(checkBlockPrototype(block));
	}

	private Block checkBlockPrototype(Block oldBlock) throws IOException {

		int time = 60 * 60 * 8;
		if (System.currentTimeMillis() / 1000 - oldBlock.getTimeSeconds() > time) {
			Block block = fetchTipBlock();
			block.setBlockType(oldBlock.getBlockType());
			for (Transaction transaction : oldBlock.getTransactions()) {
				block.addTransaction(transaction);
			}
			return block;
		} else {
			return oldBlock;
		}
	}

	public Long calc(long m, long factor, long d) {
		return BigInteger.valueOf(m).multiply(BigInteger.valueOf(factor)).divide(BigInteger.valueOf(d)).longValue();
	}


	/**
	 * Create or reissue a native stablecoin token (Track B) with the metadata
	 * the consensus policy checks. The caller still supplies the token id
	 * (issuer key), amount, domain and multi-sign address set.
	 */
	public Block createStablecoinToken(PQKey key, String domainname, boolean increment, Token token,
			List<MultiSignAddress> addresses, byte[] pubkeyTo, MemoInfo memoInfo,
			String issuer, String profile, String jurisdiction, String allowlistDomain,
			String reserveAttestation) throws Exception {
		token.setTokentype(TokenType.currency.ordinal());
		if (token.getDecimals() <= 0) {
			token.setDecimals(2);
		}
		TokenKeyValues values = token.getTokenKeyValues();
		if (values == null) {
			values = new TokenKeyValues();
			token.setTokenKeyValues(values);
		}
		putKeyValue(values, "asset.class", "stablecoin");
		putKeyValue(values, "asset.schema", "1");
		putKeyValue(values, "asset.currency", "HKD");
		putKeyValue(values, "asset.decimals", String.valueOf(token.getDecimals()));
		putKeyValue(values, "asset.issuer", issuer);
		putKeyValue(values, "asset.profile", profile);
		putKeyValue(values, "asset.jurisdiction", jurisdiction);
		putKeyValue(values, "asset.allowlistDomain", allowlistDomain == null ? "" : allowlistDomain);
		putKeyValue(values, "asset.reserveAttestation",
				reserveAttestation == null ? "" : reserveAttestation);
		return createToken(key, domainname, increment, token, addresses, pubkeyTo, memoInfo);
	}

	private static void putKeyValue(TokenKeyValues values, String key, String value) {
		if (values.getKeyvalues() != null) {
			for (KeyValue kv : values.getKeyvalues()) {
				if (kv != null && key.equals(kv.getKey())) {
					kv.setValue(value);
					return;
				}
			}
		}
		KeyValue kv = new KeyValue();
		kv.setKey(key);
		kv.setValue(value);
		values.addKeyvalue(kv);
	}

	public Block createToken(PQKey key, String domainname, boolean increment, Token token,
			List<MultiSignAddress> addresses, byte[] pubkeyTo, MemoInfo memoInfo) throws Exception {
		Token domain = getDomainNameBlockHash(domainname, "token").getdomainNameToken();
		token.setDomainName(domain.getTokenname());
		token.setDomainNameBlockHash(domain.getBlockHashHex());

		String tokenid = token.getTokenid();
		// key.getPublicKeyAsHex();

		HashMap<String, String> requestParam00 = new HashMap<>();
		requestParam00.put("tokenid", tokenid);
		byte[] resp2 = OkHttp3Util.postString(getServerURL() + ReqCmd.getTokenIndex.name(),
				Json.jsonmapper().writeValueAsString(requestParam00));
		TokenIndexResponse tokenIndexResponse = Json.jsonmapper().readValue(resp2, TokenIndexResponse.class);

		token.setTokenindex(tokenIndexResponse.getTokenindex());
		token.setPrevblockhash(tokenIndexResponse.getBlockhash());
		token.setTokenstop(!increment);
		TokenInfo tokenInfo = new TokenInfo();
		// tokens.setTokentype(TokenBlockType.currency.ordinal());
		tokenInfo.setToken(token);
		tokenInfo.setMultiSignAddresses(addresses);
        return saveToken(tokenInfo, new Coin(token.getAmount(), tokenid), key, null, pubkeyTo, memoInfo);
	}

	/**
	 * Build a signed stablecoin-policy transaction. The transaction is
	 * intentionally input/output-free; submit it through the normal
	 * {@code submitTransaction} path and the mempool will classify it as a
	 * {@code BLOCKTYPE_STABLECOIN_POLICY} block.
	 *
	 * <p>This adds one signature. For an M-of-N issuer authority, merge the
	 * remaining {@link MultiSignBy} entries into the request before submitting.</p>
	 */
	public Transaction createStablecoinPolicyTransaction(net.bigtai.core.StablecoinPolicy policy,
			PQKey key, KeyParameter aesKey) throws Exception {
		return createStablecoinPolicyTransaction(policy, key, aesKey, params.getChainId());
	}

	/**
	 * @param chainId the chain the policy is issued for. Normally
	 *            {@code params.getChainId()}; a cross-chain client (for example
	 *            a test wallet built on {@code TestParams}) must pass the
	 *            server chain's id so the authority signature verifies.
	 */
	public Transaction createStablecoinPolicyTransaction(net.bigtai.core.StablecoinPolicy policy,
			PQKey key, KeyParameter aesKey, String chainId) throws Exception {
		Transaction tx = new Transaction(params);
		tx.setDataClassName(net.bigtai.core.StablecoinPolicy.DATA_CLASS_NAME);
		tx.setData(policy.toByteArray());

		// Policy blocks are not fee-exempt: pay the normal BIG fee in the same
		// transaction (a policy block carries exactly one transaction). The
		// fee is deliberately outside the issuer's signature, so the issuer can
		// sign first and any funded wallet can pay.
		Coin actionFee = networkFeeForTransactionWithChange(tx);
		if (actionFee.signum() > 0) {
			Coin missing = new Coin(actionFee.getValue(), NetworkParameters.BIGT_AI_TOKENID);
			List<FreeStandingTransactionOutput> coinList = filterTokenid(NetworkParameters.BIGT_AI_TOKENID,
					calculateAllSpendCandidates(aesKey, false));
			for (FreeStandingTransactionOutput co : coinList) {
				if (missing.signum() <= 0) {
					break;
				}
				tx.addInput(co.getUTXO().getBlockHash(), co);
				tx.getInputs().get(tx.getInputs().size() - 1).getOutpoint().connectedOutput = co;
				Coin value = co.getValue();
				if (value.compareTo(missing) >= 0) {
					Coin change = value.subtract(missing);
					if (change.getValue().signum() > 0) {
						addFeeChangeOutput(tx, change, getECKey(aesKey, co.getUTXO().getAddress()));
					}
					missing = new Coin(java.math.BigInteger.ZERO, NetworkParameters.BIGT_AI_TOKENID);
				} else {
					missing = missing.subtract(value);
				}
			}
			if (missing.signum() > 0) {
				throw new InsufficientMoneyException("stablecoin policy fee: " + missing);
			}
		}

		// Authority signature covers the policy payload + chain id, NOT the
		// transaction hash: adding the fee (or any input/output) must not
		// invalidate an already-signed policy.
		Sha256Hash sighash = net.bigtai.core.StablecoinPolicy.signingHash(chainId, policy);
		SignatureBundle signature = key.sign(sighash, aesKey);

		MultiSignBy multiSignBy = new MultiSignBy();
		multiSignBy.setTokenid(policy.getTokenid());
		multiSignBy.setTokenindex(0);
		multiSignBy.setAddress(key.toAddress(params).toBase58());
		multiSignBy.setPublickey(Utils.HEX.encode(key.getPubKey()));
		multiSignBy.setSignature(Utils.HEX.encode(signature.serialize()));
		tx.setDataSignature(Json.jsonmapper().writeValueAsBytes(
				MultiSignByRequest.create(List.of(multiSignBy))));

		// Sign the fee inputs LAST so the input signatures cover the final
		// serialized transaction (including dataSignature).
		if (actionFee.signum() > 0) {
			signTransaction(tx, aesKey);
		}
		return tx;
	}

	/**
	 * Build a signed {@code BLOCKTYPE_SECURITY_ACTION} transaction. The
	 * transaction pays the normal BIG fee and carries the issuer/trustee
	 * signature over the action payload + chain id. For an M-of-N authority,
	 * merge the remaining {@link MultiSignBy} entries before submitting.
	 */
	public Transaction createSecurityActionTransaction(net.bigtai.core.SecurityActionInfo action,
			PQKey key, KeyParameter aesKey) throws Exception {
		return createSecurityActionTransaction(action, key, aesKey, params.getChainId());
	}

	public Transaction createSecurityActionTransaction(net.bigtai.core.SecurityActionInfo action,
			PQKey key, KeyParameter aesKey, String chainId) throws Exception {
		Transaction tx = new Transaction(params);
		tx.setDataClassName(net.bigtai.core.SecurityActionInfo.DATA_CLASS_NAME);
		tx.setData(action.toByteArray());

		Coin actionFee = networkFeeForTransactionWithChange(tx);
		if (actionFee.signum() > 0) {
			Coin missing = new Coin(actionFee.getValue(), NetworkParameters.BIGT_AI_TOKENID);
			List<FreeStandingTransactionOutput> coinList = filterTokenid(NetworkParameters.BIGT_AI_TOKENID,
					calculateAllSpendCandidates(aesKey, false));
			for (FreeStandingTransactionOutput co : coinList) {
				if (missing.signum() <= 0) {
					break;
				}
				tx.addInput(co.getUTXO().getBlockHash(), co);
				tx.getInputs().get(tx.getInputs().size() - 1).getOutpoint().connectedOutput = co;
				Coin value = co.getValue();
				if (value.compareTo(missing) >= 0) {
					Coin change = value.subtract(missing);
					if (change.getValue().signum() > 0) {
						addFeeChangeOutput(tx, change, getECKey(aesKey, co.getUTXO().getAddress()));
					}
					missing = new Coin(java.math.BigInteger.ZERO, NetworkParameters.BIGT_AI_TOKENID);
				} else {
					missing = missing.subtract(value);
				}
			}
			if (missing.signum() > 0) {
				throw new InsufficientMoneyException("security action fee: " + missing);
			}
		}

		Sha256Hash sighash = net.bigtai.core.SecurityActionInfo.signingHash(chainId, action);
		SignatureBundle signature = key.sign(sighash, aesKey);
		MultiSignBy multiSignBy = new MultiSignBy();
		multiSignBy.setTokenid(action.getTokenId());
		multiSignBy.setTokenindex(0);
		multiSignBy.setAddress(key.toAddress(params).toBase58());
		multiSignBy.setPublickey(Utils.HEX.encode(key.getPubKey()));
		multiSignBy.setSignature(Utils.HEX.encode(signature.serialize()));
		tx.setDataSignature(Json.jsonmapper().writeValueAsBytes(
				MultiSignByRequest.create(List.of(multiSignBy))));

		if (actionFee.signum() > 0) {
			signTransaction(tx, aesKey);
		}
		return tx;
	}

	public Block getBlock(String hashHex) throws IOException {

		Map<String, Object> requestParam = new HashMap<>();
		requestParam.put("hashHex", hashHex);

		byte[] data = OkHttp3Util.postAndGetBlock(getServerURL() + ReqCmd.getBlockByHash.name(),
				Json.jsonmapper().writeValueAsString(requestParam));
		return params.getDefaultSerializer().makeBlock(data);
	}

	public BigDecimal getLastPrice(String tokenid, String basetoken) throws IOException, NoDataException {
		List<String> tokenids = new ArrayList<>();
		tokenids.add(tokenid);
		HashMap<String, Object> requestParam = new HashMap<>();
		requestParam.put("tokenids", tokenids);
		requestParam.put("count", 1);
		requestParam.put("basetoken", basetoken);
		byte[] response0 = OkHttp3Util.post(getServerURL() + ReqCmd.getOrdersTicker.name(),
				Json.jsonmapper().writeValueAsString(requestParam).getBytes());
		OrderTickerResponse orderTickerResponse = Json.jsonmapper().readValue(response0, OrderTickerResponse.class);
		if (orderTickerResponse != null && !orderTickerResponse.getTickers().isEmpty()) {
			MatchLastdayResult matchResult = orderTickerResponse.getTickers().get(0);
			Token base = orderTickerResponse.getTokennames().get(matchResult.getBasetokenid());
			Integer priceshift = params.getOrderPriceShift(matchResult.getBasetokenid());
			// price is in orderbasetoken
			String price = MonetaryFormat.FIAT.noCode().format(matchResult.getPrice(), base.getDecimals() + priceshift);
			return new BigDecimal(price);
		}
		throw new NoDataException("tokenid=" + tokenid + " basetoken=" + basetoken);
	}

}
