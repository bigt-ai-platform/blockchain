/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.server.service.base;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.math.LongMath;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.core.MemoInfo;
import net.bigtai.core.OrderCancel;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderFill;
import net.bigtai.core.OrderMath;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException.InvalidTransactionDataException;
import net.bigtai.exception.VerificationException.MissingDependencyException;
import net.bigtai.ordermatch.MatchResult;
import net.bigtai.ordermatch.OrderBookEvents;
import net.bigtai.ordermatch.TradePair;
import net.bigtai.ordermatch.OrderBookEvents.Event;
import net.bigtai.ordermatch.OrderBookEvents.Match;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.OrderMatchingResult;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.utils.OrderBook;
import net.bigtai.store.BlockStoreInterface;

public abstract class ServiceBaseOrder extends ServiceBase {

	private static final Logger logger = LoggerFactory.getLogger(ServiceBaseOrder.class);

	/**
	 * The accepted settlement set recorded for the beacon currently being
	 * confirmed. Order matching, virtual payout generation and prediction
	 * execution must all consume this one set; otherwise a deferred or
	 * already-confirmed event can still execute through a path that reads the
	 * beacon's full reference list.
	 */
	private final Map<Sha256Hash, Set<Sha256Hash>> acceptedSettlementReferences = new ConcurrentHashMap<>();

	private static final String SETTLEMENT_POS_SERVICE = "ordersettle";

	/**
	 * Compatibility no-op: the confirming beacon is now passed explicitly to
	 * the confirmation and veto methods instead of being stored on the thread.
	 */
	public void beginSettlement(Sha256Hash beacon) {
	}

	public void endSettlement() {
	}

	/**
	 * Amend the accepted set when a pre-confirm handler vetoes a referenced
	 * block. The persisted record must reflect the post-veto membership, not
	 * the candidate list saved before the handlers ran.
	 */
	public void settlementReferenceVetoed(Sha256Hash confirmingBeacon, Sha256Hash blockHash,
			BlockStoreInterface store) throws BlockStoreException {
		if (confirmingBeacon == null) {
			return;
		}
		Set<Sha256Hash> current = settlementReferences(confirmingBeacon, store);
		if (current == null || !current.contains(blockHash)) {
			return;
		}
		java.util.TreeSet<Sha256Hash> updated = new java.util.TreeSet<>(
				java.util.Comparator.comparing(Sha256Hash::toString));
		updated.addAll(current);
		updated.remove(blockHash);
		recordSettlementReferences(confirmingBeacon, updated, store);
	}

	/**
	 * Legacy direct-call overload for unit fixtures. Production confirmation
	 * always passes the confirming beacon explicitly so sibling/nested
	 * confirmations cannot affect each other.
	 */
	public void settlementReferenceVetoed(Sha256Hash blockHash, BlockStoreInterface store)
			throws BlockStoreException {
		Sha256Hash match = null;
		for (Map.Entry<Sha256Hash, Set<Sha256Hash>> entry : acceptedSettlementReferences.entrySet()) {
			if (entry.getValue() != null && entry.getValue().contains(blockHash)) {
				if (match != null) {
					return; // ambiguous without an explicit beacon
				}
				match = entry.getKey();
			}
		}
		if (match != null) {
			settlementReferenceVetoed(match, blockHash, store);
		}
	}

	/** Record the blocks this beacon accepts (excluding the beacon) in memory only. */
	public void recordSettlementReferences(Sha256Hash beacon, Collection<Sha256Hash> references) {
		acceptedSettlementReferences.put(beacon, sortedReferences(references));
	}

	/**
	 * Record the accepted set in memory and persist it under the beacon hash,
	 * so a rollback can recover the exact settlement decision after the
	 * in-memory context is gone.
	 */
	public void recordSettlementReferences(Sha256Hash beacon, Collection<Sha256Hash> references,
			BlockStoreInterface store) throws BlockStoreException {
		Set<Sha256Hash> sorted = sortedReferences(references);
		acceptedSettlementReferences.put(beacon, sorted);
		if (store != null && networkParameters != null && networkParameters.orderSettlementChain()) {
			store.savePosState(SETTLEMENT_POS_SERVICE, beacon.toString(), encodeReferences(sorted));
		}
	}

	/** The accepted set, or {@code null} when none is recorded for the beacon. */
	public Set<Sha256Hash> settlementReferences(Sha256Hash beacon) {
		return acceptedSettlementReferences.get(beacon);
	}

	/**
	 * The accepted set for a beacon, recovering the persisted decision when the
	 * in-memory context is gone (rollback after confirmation).
	 */
	public Set<Sha256Hash> settlementReferences(Sha256Hash beacon, BlockStoreInterface store)
			throws BlockStoreException {
		Set<Sha256Hash> recorded = acceptedSettlementReferences.get(beacon);
		if (recorded != null) {
			return recorded;
		}
		if (store == null || networkParameters == null || !networkParameters.orderSettlementChain()) {
			return null;
		}
		byte[] raw = store.getPosState(SETTLEMENT_POS_SERVICE, beacon.toString());
		if (raw == null) {
			return null;
		}
		if (raw.length % 32 != 0) {
			// A truncated record must never be used as a smaller settlement:
			// 31 bytes would otherwise look like an intentionally empty set.
			throw new BlockStoreException("truncated settlement record for " + beacon + ": " + raw.length
					+ " bytes (not a multiple of 32)");
		}
		Set<Sha256Hash> parsed = decodeReferences(raw);
		acceptedSettlementReferences.put(beacon, parsed);
		return parsed;
	}

	/** Drop the in-memory context; the persisted decision is kept for rollback. */
	public void clearSettlementReferences(Sha256Hash beacon) {
		acceptedSettlementReferences.remove(beacon);
	}

	private static Set<Sha256Hash> sortedReferences(Collection<Sha256Hash> references) {
		java.util.TreeSet<Sha256Hash> sorted = new java.util.TreeSet<>(
				java.util.Comparator.comparing(Sha256Hash::toString));
		sorted.addAll(references);
		return java.util.Collections.unmodifiableSet(new java.util.LinkedHashSet<>(sorted));
	}

	private static byte[] encodeReferences(Collection<Sha256Hash> references) {
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(references.size() * 32);
		for (Sha256Hash hash : references) {
			out.writeBytes(hash.getBytes());
		}
		return out.toByteArray();
	}

	private static Set<Sha256Hash> decodeReferences(byte[] raw) {
		java.util.LinkedHashSet<Sha256Hash> refs = new java.util.LinkedHashSet<>();
		for (int offset = 0; offset + 32 <= raw.length; offset += 32) {
			refs.add(Sha256Hash.wrap(java.util.Arrays.copyOfRange(raw, offset, offset + 32)));
		}
		return refs;
	}

	public ServiceBaseOrder(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper) {
		super(serverConfiguration, networkParameters, cacheBlockService,jsonmapper);

	} 

	protected ServiceBaseOrder(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper,
			net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry sharedHandlerRegistry) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper, sharedHandlerRegistry);
	}

	public void addMatchingEvents(OrderMatchingResult orderMatchingResult, String transactionHash, long matchBlockTime,
			BlockStoreInterface store) throws BlockStoreException {
		addMatchingEvents(orderMatchingResult, transactionHash, matchBlockTime, null, null, store);
	}

	/**
	 * Confirm-time matching write that also records the confirming block owner
	 * for the additive {@code matching.blockhash}/{@code chainlength} columns
	 * (R18/A.6). The owner is nullable for callers that do not know it.
	 */
	public void addMatchingEvents(OrderMatchingResult orderMatchingResult, String transactionHash, long matchBlockTime,
			byte[] blockhash, Long chainlength, BlockStoreInterface store) throws BlockStoreException {
		// collect the spend order volumes and ticker to write to database
		List<MatchResult> matchResultList = new ArrayList<MatchResult>();
		try {
			for (Entry<TradePair, List<Event>> entry : orderMatchingResult.getTokenId2Events().entrySet()) {
				for (Event event : entry.getValue()) {
					if (event instanceof Match) {
						MatchResult f = new MatchResult(transactionHash, entry.getKey().getOrderToken(),
								entry.getKey().getOrderBaseToken(), ((OrderBookEvents.Match) event).price,
								((OrderBookEvents.Match) event).executedQuantity, matchBlockTime);
						f.setBlockhash(blockhash);
						f.setChainlength(chainlength);
						matchResultList.add(f);

					}
				}
			}
			if (!matchResultList.isEmpty())
				store.insertMatchingEvent(matchResultList);

		} catch (Exception e) {
			// this is analysis data and is not consensus relevant
		}
	}

	/*
	 * Buy order is defined by given targetValue=buy amount, targetToken=buytoken
	 * 
	 * offervalue = targetValue * price / 10**targetDecimal price= offervalue *
	 * 10**targetDecimal/targetValue offerToken=orderBaseToken
	 * 
	 */
	/*
	 * Sell Order is defined by given offerValue= sell amount, offentoken=sellToken
	 * 
	 * targetvalue = offervalue * price / 10**offerDecimal
	 * targetToken=orderBaseToken
	 */


	protected void insertIntoOrderBooks(OrderRecord o, TreeMap<TradePair, OrderBook> orderBooks,
			ArrayList<OrderRecord> orderId2Order, long orderId, BlockStoreInterface blockStore) throws BlockStoreException {

		Side side = o.getSide();
		// must be in in base unit ;

		BigInteger price = o.getPrice();
		if (price == null || price.signum() <= 0)
			logger.warn(" price is wrong " + price);
		// throw new RuntimeException(" price is wrong " +price);
		String tradetokenId = o.getOfferTokenid().equals(o.getOrderBaseToken()) ? o.getTargetTokenid()
				: o.getOfferTokenid();

		BigInteger size = o.getOfferTokenid().equals(o.getOrderBaseToken()) ? o.getTargetValue() : o.getOfferValue();

		TradePair tokenPaar = new TradePair(tradetokenId, o.getOrderBaseToken());

		OrderBook orderBook = orderBooks.get(tokenPaar);
		if (orderBook == null) {
			orderBook = new OrderBook(new OrderBookEvents());
			orderBooks.put(tokenPaar, orderBook);
		}
		orderId2Order.add(o);
		// The seller's base leg is scaled by the incoming order's token
		// decimals (the same value settlement uses). Let the book reject a
		// candidate fill BEFORE it mutates either side: a fill that rounds the
		// base leg to zero must leave the resting quantity available for a
		// later, larger order that can pay for it.
		Integer priceShift = networkParameters.getOrderPriceShift(o.getOrderBaseToken());
		int sellerScale = o.getTokenDecimals() + (priceShift == null ? 0 : priceShift);
		orderBook.enter(orderId, side, price, size,
				(executionPrice, quantity) -> OrderMath.movesBase(executionPrice, quantity, sellerScale));
	}

	/**
	 * Deterministically execute the order matching algorithm on this block.
	 * 
	 * @return new consumed orders, virtual order matching tx and newly generated
	 *         remaining MODIFIED order book
	 * @throws BlockStoreException
	 */
	public OrderMatchingResult generateOrderMatching(Block rewardBlock, BlockStoreInterface blockStore)
			throws BlockStoreException {

		RewardInfo rewardInfo = new RewardInfo().parseChecked(rewardBlock.getTransactions().get(0).getData());

		return generateOrderMatching(rewardBlock, rewardInfo, blockStore);
	}

	public OrderMatchingResult generateOrderMatching(Block rewardBlock, BlockStoreInterface blockStore,
			ReferenceVerdicts.Result referenceVerdict) throws BlockStoreException {
		RewardInfo rewardInfo = new RewardInfo().parseChecked(rewardBlock.getTransactions().get(0).getData());
		return generateOrderMatching(rewardBlock, rewardInfo, blockStore, referenceVerdict);
	}

	public OrderMatchingResult generateOrderMatching(Block block, RewardInfo rewardInfo, BlockStoreInterface blockStore)
			throws BlockStoreException {
		return generateOrderMatching(block, rewardInfo, blockStore, null);
	}

	/**
	 * Branch-verdict variant: the matcher consumes the confirming beacon's
	 * accepted references and branch veto set instead of consulting this
	 * node's local {@code solid} parking flags.
	 */
	public OrderMatchingResult generateOrderMatching(Block block, RewardInfo rewardInfo,
			BlockStoreInterface blockStore, ReferenceVerdicts.Result referenceVerdict)
			throws BlockStoreException {
		TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts = new TreeMap<>();

		// Get previous order matching block
		Sha256Hash prevHash = rewardInfo.getPrevRewardHash();
		// C-2: the effective beacon height is parent + 1, the same value the
		// confirm path uses, so policy and funding are evaluated at one height.
		long parentChainlength = blockStore.getRewardChainLength(rewardInfo.getPrevRewardHash());
		final long beaconChainlength = parentChainlength >= 0
				? parentChainlength + 1
				: rewardInfo.getChainlength();
		// Settle the same bounded, deterministic set the confirmation settles,
		// and the same one virtual payout generation used. An order only enters
		// it when its funding was confirmed by an EARLIER beacon, so a funding
		// veto later in this confirmation pass cannot invalidate a virtual
		// payout that was already written. A chain with no order book keeps the
		// full reference set, exactly as before the L1 rule existed.
		Set<Sha256Hash> collectedBlocks;
		Set<Sha256Hash> recorded = settlementReferences(block.getHash(), blockStore);
		if (recorded != null) {
			// Confirmation recorded the exact accepted set before any block was
			// confirmed. Use it instead of recomputing against the mutated state.
			collectedBlocks = new java.util.LinkedHashSet<>(recorded);
		} else if (referenceVerdict != null) {
			collectedBlocks = new java.util.LinkedHashSet<>(referenceVerdict.accepted());
		} else if (networkParameters.orderSettlementChain()) {
			collectedBlocks = new java.util.LinkedHashSet<>(
					SettlementReferences.select(rewardInfo.getBlocks(), blockStore, beaconChainlength,
							rewardInfo.getPrevRewardHash()));
		} else {
			collectedBlocks = rewardInfo.getBlocks();
		}
		Set<Sha256Hash> branchVetoed = new HashSet<>();
		if (referenceVerdict != null) {
			branchVetoed.addAll(referenceVerdict.vetoed());
			branchVetoed.addAll(referenceVerdict.branchVetoed());
		}
		final Block prevMatchingBlock = getBlock(prevHash, blockStore);

		// Deterministic randomization
		byte[] randomness = Utils.xor(block.getPrevBlockHash().getBytes(), block.getPrevBranchBlockHash().getBytes());

		// Collect all orders approved by this block in the interval
		List<OrderCancelInfo> cancels = new ArrayList<>();
		Map<Sha256Hash, OrderRecord> sortedNewOrders = new TreeMap<>(
				Comparator.comparing(hash -> Sha256Hash.wrap(Utils.xor(((Sha256Hash) hash).getBytes(), randomness))));
		final boolean moneyFormat = networkParameters.isMoneyFormatActive(beaconChainlength);
		final long policyLimit = beaconChainlength - StablecoinPolicySupport.policyDelay(networkParameters);
		final boolean hardenedPayout = networkParameters.isHardeningActive(beaconChainlength);
		HashMap<Sha256Hash, OrderRecord> remainingOrders = blockStore.getOrderMatchingIssuedOrders(prevHash);
		// A version-3 order is invalid below the money-format height. The
		// confirmation veto rejects such blocks, but an unconfirmed row can
		// still reach this matcher or be carried forward, so apply the same
		// eligibility decision to the matching set.
		for (Iterator<Entry<Sha256Hash, OrderRecord>> it = remainingOrders.entrySet().iterator(); it.hasNext();) {
			if (!orderFormatEligible(it.next().getValue(), moneyFormat, blockStore)) {
				it.remove();
			}
		}
		Set<OrderRecord> toBeSpentOrders = new HashSet<>();
		Set<OrderRecord> cancelledOrders = new HashSet<>();
		for (OrderRecord r : remainingOrders.values()) {
			toBeSpentOrders.add(OrderRecord.cloneOrderRecord(r));
		}
		collectOrdersWithCancel(block, collectedBlocks, cancels, sortedNewOrders, toBeSpentOrders, blockStore,
				moneyFormat, policyLimit, hardenedPayout, remainingOrders.keySet(), beaconChainlength,
				prevHash, branchVetoed, referenceVerdict);
		// sort order for execute in deterministic randomness
		Map<Sha256Hash, OrderRecord> sortedOldOrders = new TreeMap<>(
				Comparator.comparing(hash -> Sha256Hash.wrap(Utils.xor(((Sha256Hash) hash).getBytes(), randomness))));
		sortedOldOrders.putAll(remainingOrders);
		remainingOrders.putAll(sortedNewOrders);

		// Issue timeout cancels, set issuing order blockhash
		setIssuingBlockHash(block, remainingOrders);
		timeoutOrdersToCancelled(block, remainingOrders, cancelledOrders);
		cancelOrderstoCancelled(cancels, remainingOrders, cancelledOrders);

		// A blocked/paused beneficiary must not be refunded either. Dropping the
		// cancel keeps the order (and its funds) locked until the address is
		// unblocked; paying it would move value through the policy.
		for (Iterator<OrderRecord> it = cancelledOrders.iterator(); it.hasNext();) {
			OrderRecord o = it.next();
			boolean eligible;
			if (hardenedPayout) {
				// A store error must abort the whole calculation: treating it as
				// "eligible" pays a refund that a validator whose read succeeded
				// omits, which splits consensus on the virtual transaction, not
				// just on a log line.
				eligible = stablecoinOrderEligible(o, policyLimit, blockStore, true, prevHash);
			} else {
				try {
					eligible = stablecoinOrderEligible(o, policyLimit, blockStore, false, prevHash);
				} catch (BlockStoreException e) {
					// Pre-hardening result: keep the order locked (drop the
					// cancel) instead of paying a refund on a failed lookup.
					eligible = false;
				}
			}
			if (!eligible)
				it.remove();
		}

		// Remove the now cancelled orders from rest of orders
		for (OrderRecord c : cancelledOrders) {
			remainingOrders.remove(c.getBlockHash());
			sortedOldOrders.remove(c.getBlockHash());
			sortedNewOrders.remove(c.getBlockHash());
		}

		// Add to proceeds all cancelled orders going back to the beneficiary
		payoutCancelledOrders(payouts, cancelledOrders);

		// From all orders and ops, begin order matching algorithm by filling
		// order books
		int orderId = 0;
		ArrayList<OrderRecord> orderId2Order = new ArrayList<>();
		TreeMap<TradePair, OrderBook> orderBooks = new TreeMap<TradePair, OrderBook>();

		// Add old orders first without not valid yet
		for (OrderRecord o : sortedOldOrders.values()) {
			if (o.isValidYet(block.getTimeSeconds()) && o.isValidYet(prevMatchingBlock.getTimeSeconds())
					&& stablecoinOrderEligible(o, policyLimit, blockStore, hardenedPayout, prevHash))
				insertIntoOrderBooks(o, orderBooks, orderId2Order, orderId++, blockStore);
		}

		// Now orders not valid before but valid now
		for (OrderRecord o : sortedOldOrders.values()) {
			if (o.isValidYet(block.getTimeSeconds()) && !o.isValidYet(prevMatchingBlock.getTimeSeconds())
					&& stablecoinOrderEligible(o, policyLimit, blockStore, hardenedPayout, prevHash))
				insertIntoOrderBooks(o, orderBooks, orderId2Order, orderId++, blockStore);
		}

		// Now new orders that are valid yet
		for (OrderRecord o : sortedNewOrders.values()) {
			if (o.isValidYet(block.getTimeSeconds())
					&& stablecoinOrderEligible(o, policyLimit, blockStore, hardenedPayout, prevHash))
				insertIntoOrderBooks(o, orderBooks, orderId2Order, orderId++, blockStore);
		}

		// Collect and process all matching events
		Map<TradePair, List<Event>> tokenId2Events = new HashMap<>();
		for (Entry<TradePair, OrderBook> orderBook : orderBooks.entrySet()) {
			processOrderBook(payouts, remainingOrders, orderId2Order, tokenId2Events, orderBook);
		}

		for (OrderRecord o : remainingOrders.values()) {
			o.setDefault();
		}

		assertPayoutConservation(toBeSpentOrders, remainingOrders.values(), payouts,
				networkParameters.orderSettlementChain() && hardenedPayout);

		// Make deterministic tx with proceeds
		Transaction tx = createOrderPayoutTransaction(block, payouts);
		// logger.debug(tx.toString());
		return new OrderMatchingResult(toBeSpentOrders, tx, remainingOrders.values(), tokenId2Events);
	}

	protected void collectOrdersWithCancel(Block block, Set<Sha256Hash> collectedBlocks, List<OrderCancelInfo> cancels,
			Map<Sha256Hash, OrderRecord> newOrders, Set<OrderRecord> toBeSpentOrders, BlockStoreInterface blockStore,
			boolean moneyFormat, long policyLimit, boolean hardenedPayout, Set<Sha256Hash> liveOrderBlocks,
			long beaconChainlength)
			throws BlockStoreException {
		collectOrdersWithCancel(block, collectedBlocks, cancels, newOrders, toBeSpentOrders, blockStore,
				moneyFormat, policyLimit, hardenedPayout, liveOrderBlocks, beaconChainlength, null, null);
	}

	protected void collectOrdersWithCancel(Block block, Set<Sha256Hash> collectedBlocks, List<OrderCancelInfo> cancels,
			Map<Sha256Hash, OrderRecord> newOrders, Set<OrderRecord> toBeSpentOrders, BlockStoreInterface blockStore,
			boolean moneyFormat, long policyLimit, boolean hardenedPayout, Set<Sha256Hash> liveOrderBlocks,
			long beaconChainlength, Sha256Hash branchAnchor, Set<Sha256Hash> branchVetoed)
			throws BlockStoreException {
		collectOrdersWithCancel(block, collectedBlocks, cancels, newOrders, toBeSpentOrders, blockStore,
				moneyFormat, policyLimit, hardenedPayout, liveOrderBlocks, beaconChainlength, branchAnchor,
				branchVetoed, null);
	}

	protected void collectOrdersWithCancel(Block block, Set<Sha256Hash> collectedBlocks, List<OrderCancelInfo> cancels,
			Map<Sha256Hash, OrderRecord> newOrders, Set<OrderRecord> toBeSpentOrders, BlockStoreInterface blockStore,
			boolean moneyFormat, long policyLimit, boolean hardenedPayout, Set<Sha256Hash> liveOrderBlocks,
			long beaconChainlength, Sha256Hash branchAnchor, Set<Sha256Hash> branchVetoed,
			ReferenceVerdicts.Result branchVerdict)
			throws BlockStoreException {
		final boolean singletonOrderActions = networkParameters.orderSettlementChain()
				&& networkParameters.isHardeningActive(beaconChainlength);
		for (Sha256Hash bHash : collectedBlocks) {
			// Membership in the accepted set and branch vetoes come from the
			// shared branch verdict, never this node's local solid parking.
			if (branchVetoed != null && branchVetoed.contains(bHash)) {
				continue;
			}
			BlockWrap b = getBlockWrap(bHash, blockStore);
			if (b == null)
				throw new MissingDependencyException();
			if (singletonOrderActions
					&& (b.getBlock().getBlockType() == BlockType.BLOCKTYPE_ORDER_OPEN
							|| b.getBlock().getBlockType() == BlockType.BLOCKTYPE_ORDER_CANCEL)
					&& b.getBlock().getTransactions().size() != 1) {
				// Confirmation's hardened pre-check vetoes this block. Never let
				// the matcher read tx zero and write a fill/refund before that
				// veto, especially when the block was admitted below activation
				// and settles now.
				continue;
			}
			if (b.getBlock().getBlockType() == BlockType.BLOCKTYPE_ORDER_OPEN) {
				// A previously settled order must never be processed as new.
				// Confirmation may remove an already-confirmed block after its
				// spent-input check while the matcher still sees it in the
				// reference set; re-reading the ORIGINAL record here would add
				// a stale (or already paid) order back to newOrders and
				// toBeSpentOrders. Two independent facts identify that case,
				// and both are stable across confirmation of this beacon's
				// references (only the beacon's own matching writes them):
				//   - the order is still resting, so it is already carried by
				//     the previous beacon (liveOrderBlocks);
				//   - the order was matched/refunded by an EARLIER beacon, so
				//     its original row is spent by a different beacon. A row
				//     spent by the beacon currently being undone must still be
				//     processed: unconfirmation regenerates this very match to
				//     restore it.
				if (liveOrderBlocks.contains(b.getBlock().getHash())) {
					continue;
				}
				// Admission eligibility BEFORE the order enters either
				// collection: a vetoed open must not be carried into the next
				// beacon (where a later policy change could match or refund it).
				// Confirmation applies the same decision to the same block.
				if (!newOrderAdmissible(b.getBlock(), moneyFormat, policyLimit, hardenedPayout, blockStore,
						branchAnchor, branchVetoed)) {
					continue;
				}
				OrderRecord order = blockStore.getOrder(b.getBlock().getHash(), Sha256Hash.ZERO_HASH);
				// One idempotent path repairs the generic output rows, missing
				// handler state AND stale consensus-visible derived fields
				// (decimals/offer/price). It always runs on the confirming
				// branch's truth: the branch verdict overlay when available,
				// otherwise the supplied branch anchor. A type that requires a
				// registered handler is never a silent no-op.
				BlockStoreInterface connectStore = branchVerdict == null ? blockStore
						: ReferenceVerdicts.branchViewForVerdict(blockStore, branchVerdict, branchAnchor);
				ensureConnected(b.getBlock(), connectStore, branchAnchor);
				order = blockStore.getOrder(b.getBlock().getHash(), Sha256Hash.ZERO_HASH);
				if (order == null && networkParameters.orderSettlementChain()) {
					throw new BlockStoreException("ORDER_OPEN block " + b.getBlock().getHash()
							+ " was not connected: missing type-specific connect handler or order row");
				}
				if (order != null && !settledByAnotherBeacon(order, block.getHash())
						&& orderFormatEligible(order, moneyFormat, blockStore)) {
					newOrders.put(b.getBlock().getHash(), OrderRecord.cloneOrderRecord(order));
					toBeSpentOrders.add(order);
				}
			} else if (b.getBlock().getBlockType() == BlockType.BLOCKTYPE_ORDER_CANCEL) {
				// The confirmation pre-check vetoes a cancellation block whose
				// movement is policy-controlled (OrderCancelHandler). Applying
				// the same decision here is essential: a vetoed cancel must not
				// refund the resting order even though its block is in this
				// beacon's reference set. Shared predicate, one verdict.
				if (!StablecoinPolicySupport.orderCancelEligible(b.getBlock(), networkParameters, blockStore,
						policyLimit, branchAnchor)) {
					continue;
				}
				if (!orderCancelAuthorized(b.getBlock(), blockStore, hardenedPayout)) {
					// The hardened confirmation pre-check rejects this cancel;
					// applying it here would write a refund the confirmation
					// then recomputes without. One verdict in both places.
					continue;
				}
				OrderCancelInfo info = new OrderCancelInfo()
						.parseChecked(b.getBlock().getTransactions().get(0).getData());
				cancels.add(info);
			}
		}
		// A cancellation may have confirmed in an earlier beacon while its
		// funded order was deferred (inputless cancellation vs. pending
		// funding). When that order is finally admitted, its target is not in
		// this beacon's cancel list, so consult the persisted confirmed
		// cancellations. This is a hardened rule: below the activation height
		// the historical matcher result is preserved, and L0 is unchanged.
		if (hardenedPayout && networkParameters.orderSettlementChain() && !newOrders.isEmpty()) {
			Sha256Hash cancelAnchor = branchAnchor;
			if (cancelAnchor == null && block != null
					&& block.getBlockType() == BlockType.BLOCKTYPE_BEACON
					&& block.getTransactions() != null && !block.getTransactions().isEmpty()
					&& block.getTransactions().get(0).getData() != null) {
				try {
					RewardInfo ri = new RewardInfo()
							.parseChecked(block.getTransactions().get(0).getData());
					if (ri != null) {
						cancelAnchor = ri.getPrevRewardHash();
					}
				} catch (Exception ignored) {
					cancelAnchor = null;
				}
			}
			HashSet<String> orderHashes = new HashSet<>();
			for (Sha256Hash h : newOrders.keySet()) {
				orderHashes.add(h.toString());
			}
			for (OrderCancel cancel : blockStore.getOrderCancelByOrderBlockHash(orderHashes)) {
				if (cancelAnchor == null) {
					throw new net.bigtai.server.data.TransientCheckException(
							"order cancellation confirmation anchor is unavailable for "
									+ cancel.getBlockHash());
				}
				long confirmedChainlength;
				try {
					confirmedChainlength = SettlementReferences.confirmationChainlengthOnAncestry(
							cancel.getBlockHash(), cancelAnchor, blockStore);
				} catch (MissingDependencyException e) {
					throw new net.bigtai.server.data.TransientCheckException(
							"order cancellation confirmation ancestry is unavailable for "
									+ cancel.getBlockHash(), e);
				}
				if (confirmedChainlength < 0
						|| !networkParameters.isHardeningActive(confirmedChainlength)) {
					// A cancellation confirmed below activation does not carry
					// forward and acquire the hardened authorization rule.
					continue;
				}
				BlockWrap cancelBlock = getBlockWrap(cancel.getBlockHash(), blockStore);
				if (cancelBlock == null) {
					throw new net.bigtai.exception.VerificationException.MissingDependencyException(
							"order cancellation block unavailable " + cancel.getBlockHash());
				}
				if (orderCancelAuthorized(cancelBlock.getBlock(), blockStore, true)) {
					cancels.add(new OrderCancelInfo(cancel.getOrderBlockHash()));
				}
			}
		}
	}

	/**
	 * The same authorization verdict the hardened/legacy pre-confirm applies.
	 * Delegates to the shared helper so the matcher and confirmation cannot
	 * disagree, including on a missing target order (retryable).
	 */
	protected boolean orderCancelAuthorized(Block cancelBlock, BlockStoreInterface blockStore, boolean hardened)
			throws BlockStoreException {
		return OrderCancelAuthorization.isAuthorized(cancelBlock, blockStore, hardened);
	}

	/**
	 * A row spent by an earlier beacon is already settled; a row spent by the
	 * beacon being matched may be the one unconfirmation is about to restore.
	 */
	private static boolean settledByAnotherBeacon(OrderRecord order, Sha256Hash beacon) {
		return order.isSpent() && !beacon.equals(order.getSpenderBlockHash());
	}

	/**
	 * A version-3 (fixed-width money) order is only eligible from the money
	 * format activation height. Below it, drop it from the matching set instead
	 * of matching or carrying it forward. No read happens once the format is
	 * active.
	 */
	private boolean orderFormatEligible(OrderRecord order, boolean moneyFormat, BlockStoreInterface blockStore)
			throws BlockStoreException {
		if (moneyFormat) {
			return true;
		}
		Block orderBlock = getBlock(order.getBlockHash(), blockStore);
		if (orderBlock == null) {
			// Missing history: fetch/retry instead of silently shrinking the
			// book relative to a peer that still has the block.
			throw new MissingDependencyException();
		}
		if (orderBlock.getTransactions().isEmpty() || orderBlock.getTransactions().get(0).getData() == null) {
			return false;
		}
		try {
			net.bigtai.core.OrderOpenInfo info = new net.bigtai.core.OrderOpenInfo()
					.parseChecked(orderBlock.getTransactions().get(0).getData());
			return info.getVersion() < 3;
		} catch (RuntimeException e) {
			return false;
		}
	}

	public Set<Sha256Hash> getOrderRecordHash(Set<OrderRecord> orders) {
		Set<Sha256Hash> hashs = new HashSet<>();
		for (OrderRecord o : orders) {
			hashs.add(o.getBlockHash());
		}
		return hashs;
	}

	/**
	 * Hardened (L1 order-settlement) conservation invariant. The order payout
	 * transaction has a synthetic input and therefore no UTXO-level value
	 * check, so a matching bug could otherwise mint or burn tokens. This
	 * independently verifies, per token, that the proceeds equal the value
	 * removed from order escrow (escrowed orders minus still-open remaining
	 * orders). Truncation dust is never allowed to stay behind on this path:
	 * every debited unit is either paid or still escrowed.
	 */
	protected static void assertPayoutConservation(Collection<OrderRecord> escrowedOrders,
			Collection<OrderRecord> remainingOrders, TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts) {
		assertPayoutConservation(escrowedOrders, remainingOrders, payouts, true);
	}

	/**
	 * @param exact true for the hardened L1 settlement rule (equality per
	 *            token); false preserves the historical predicate used by L0
	 *            and by pre-activation replay, which allowed truncation dust
	 *            (paid may be less than escrow removed) but never minting.
	 */
	protected static void assertPayoutConservation(Collection<OrderRecord> escrowedOrders,
			Collection<OrderRecord> remainingOrders, TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts,
			boolean exact) {
		Map<String, BigInteger> escrowDelta = new HashMap<>();
		for (OrderRecord o : escrowedOrders)
			escrowDelta.merge(o.getOfferTokenid(), o.getOfferValue(), BigInteger::add);
		for (OrderRecord o : remainingOrders)
			escrowDelta.merge(o.getOfferTokenid(), o.getOfferValue(), BigInteger::subtract);

		Map<String, BigInteger> paid = new HashMap<>();
		for (TreeMap<String, BigInteger> byToken : payouts.values())
			for (Entry<String, BigInteger> e : byToken.entrySet())
				paid.merge(e.getKey(), e.getValue(), BigInteger::add);

		if (!exact) {
			// Historical predicate: proceeds may not exceed the escrow they
			// came from. Truncation dust staying behind was accepted, so L0 and
			// below-activation replay keep their original verdict.
			for (Entry<String, BigInteger> e : paid.entrySet()) {
				BigInteger available = escrowDelta.getOrDefault(e.getKey(), BigInteger.ZERO);
				if (e.getValue().compareTo(available) > 0)
					throw new InvalidTransactionDataException("Order payout conservation violated for token "
							+ e.getKey() + ": paid " + e.getValue() + " > escrowed " + available);
			}
			return;
		}

		java.util.Set<String> tokens = new java.util.HashSet<>(escrowDelta.keySet());
		tokens.addAll(paid.keySet());
		for (String token : tokens) {
			BigInteger expected = escrowDelta.getOrDefault(token, BigInteger.ZERO);
			BigInteger actual = paid.getOrDefault(token, BigInteger.ZERO);
			if (!actual.equals(expected))
				throw new InvalidTransactionDataException("Order payout conservation violated for token " + token
						+ ": paid " + actual + " but escrow removed " + expected);
		}
	}

	/**
	 * Matching-side eligibility. Must be the SAME decision as the confirmation
	 * pre-check ({@link net.bigtai.server.stablecoin.StablecoinPolicySupport#orderOpenEligible}):
	 * the whole order-open transaction (funding input owners + outputs) and the
	 * beneficiary. Loading the order block is only needed when a policy is in
	 * force for one of its tokens.
	 */
	private boolean stablecoinOrderEligible(OrderRecord order, long policyLimit, BlockStoreInterface blockStore,
			boolean hardenedPayout) throws BlockStoreException {
		return stablecoinOrderEligible(order, policyLimit, blockStore, hardenedPayout, null);
	}

	private boolean stablecoinOrderEligible(OrderRecord order, long policyLimit, BlockStoreInterface blockStore,
			boolean hardenedPayout, Sha256Hash branchAnchor) throws BlockStoreException {
		// A resting order's funding is already committed and was checked when it
		// was admitted. Re-reading the order block and its funding inputs here
		// made the verdict depend on local history retention (a pruned spent UTXO
		// is silently skipped by the transfer check). Only the payout-side facts
		// are evaluated per beacon.
		return StablecoinPolicySupport.orderPayoutEligible(order.getOfferTokenid(), order.getTargetTokenid(),
				order.getBeneficiaryPubKey(), networkParameters, blockStore, policyLimit, hardenedPayout,
				branchAnchor);
	}

	/**
	 * Admission decision for a newly referenced order-open block: format gate
	 * plus the shared policy decision on the block itself, before any order
	 * record is created or added to the matching set.
	 */
	private boolean newOrderAdmissible(Block orderBlock, boolean moneyFormat, long policyLimit,
			boolean hardenedPayout, BlockStoreInterface blockStore, Sha256Hash branchAnchor,
			Set<Sha256Hash> branchVetoed) throws BlockStoreException {
		if (orderBlock.getTransactions().isEmpty() || orderBlock.getTransactions().get(0).getData() == null) {
			return false;
		}
		net.bigtai.core.OrderOpenInfo info;
		try {
			info = new net.bigtai.core.OrderOpenInfo().parseChecked(orderBlock.getTransactions().get(0).getData());
		} catch (RuntimeException e) {
			return false;
		}
		if (!moneyFormat && info.getVersion() >= 3) {
			return false;
		}
		// The same funding verdict the confirmation pre-check applies: an order
		// whose funding block was vetoed in this pass must not enter matching.
		// Without this, confirmation rejects the order while the matcher still
		// pays it out — the two paths must agree on the value that funds it.
		if (OrderFundingSupport.spendsVetoedFunding(orderBlock, blockStore, branchVetoed)) {
			return false;
		}
		return StablecoinPolicySupport.orderOpenEligible(orderBlock, info.getOfferTokenid(),
				info.getTargetTokenid(), info.getBeneficiaryPubKey(), networkParameters, blockStore, policyLimit,
				hardenedPayout, branchAnchor);
	}

	protected Transaction createOrderPayoutTransaction(Block block,
			TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts) {
		Transaction tx = new Transaction(networkParameters);
		for (Entry<ByteBuffer, TreeMap<String, BigInteger>> payout : payouts.entrySet()) {
			byte[] beneficiaryPubKey = payout.getKey().array();

			for (Entry<String, BigInteger> tokenProceeds : payout.getValue().entrySet()) {
				String tokenId = tokenProceeds.getKey();
				BigInteger proceedsValue = tokenProceeds.getValue();

				if (proceedsValue.signum() != 0)
					tx.addOutput(new Coin(proceedsValue, tokenId),
							PQKey.fromPublicOnly(beneficiaryPubKey));
			}
		}

		// The coinbase input does not really need to be a valid signature
		TransactionInput input =   TransactionInput.fromScriptBytes(networkParameters, tx, Script
				.createInputScript(block.getPrevBlockHash().getBytes(), block.getPrevBranchBlockHash().getBytes()));
		tx.addInput(input);
		tx.setMemo(new MemoInfo("Order Payout"));

		return tx;
	}

	protected void processOrderBook(TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts,
			HashMap<Sha256Hash, OrderRecord> remainingOrders, ArrayList<OrderRecord> orderId2Order,
			Map<TradePair, List<Event>> tokenId2Events, Entry<TradePair, OrderBook> orderBook)
			throws BlockStoreException {
		String orderBaseToken = orderBook.getKey().getOrderBaseToken();

		List<Event> events = ((OrderBookEvents) orderBook.getValue().listener()).collect();

		for (Event event : events) {
			if (!(event instanceof Match))
				continue;

			Match matchEvent = (Match) event;
			OrderRecord restingOrder = orderId2Order.get(Integer.parseInt(matchEvent.restingOrderId));
			OrderRecord incomingOrder = orderId2Order.get(Integer.parseInt(matchEvent.incomingOrderId));
			byte[] restingPubKey = restingOrder.getBeneficiaryPubKey();
			byte[] incomingPubKey = incomingOrder.getBeneficiaryPubKey();

			// Now disburse proceeds accordingly
			BigInteger executedPrice = matchEvent.price;
			BigInteger executedAmount = matchEvent.executedQuantity;
			// if
			// (!orderBook.getKey().getOrderToken().equals(incomingOrder.getTargetTokenid()))

			if (matchEvent.incomingSide == Side.BUY) {
				processIncomingBuy(payouts, remainingOrders, orderBaseToken, restingOrder, incomingOrder, restingPubKey,
						incomingPubKey, executedPrice, executedAmount);
			} else {
				processIncomingSell(payouts, remainingOrders, orderBaseToken, restingOrder, incomingOrder,
						restingPubKey, incomingPubKey, executedPrice, executedAmount);

			}
		}
		tokenId2Events.put(orderBook.getKey(), events);
	}

	private void processIncomingSell(TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts,
			HashMap<Sha256Hash, OrderRecord> remainingOrders, String baseToken, OrderRecord restingOrder,
			OrderRecord incomingOrder, byte[] restingPubKey, byte[] incomingPubKey, BigInteger executedPrice,
			BigInteger executedAmount) {
		Integer priceshift = networkParameters.getOrderPriceShift(baseToken);
		// The resting order receives the tokens
		payout(payouts, restingPubKey, restingOrder.getTargetTokenid(), executedAmount);

		// The incoming order receives the base token according to the
		// resting price. The same amount is what its expectation is reduced by:
		// the target tracks actual proceeds, not the seller's limit.
		BigInteger sellerProceeds = totalAmount(executedAmount, executedPrice,
				incomingOrder.getTokenDecimals() + priceshift);
		payout(payouts, incomingPubKey, baseToken, sellerProceeds);

		OrderFill incoming = OrderFill.apply(Side.SELL, incomingOrder.getOfferValue(),
				incomingOrder.getTargetValue(), executedAmount, sellerProceeds);
		incomingOrder.setOfferValue(incoming.offerValue);
		incomingOrder.setTargetValue(incoming.targetValue);

		OrderFill resting = OrderFill.apply(Side.BUY, restingOrder.getOfferValue(), restingOrder.getTargetValue(),
				executedAmount,
				totalAmount(executedAmount, executedPrice, restingOrder.getTokenDecimals() + priceshift));
		// A completed bid returns its remaining base escrow (price improvement
		// or dust) instead of dropping it with the order.
		if (resting.refund.signum() > 0) {
			payout(payouts, restingPubKey, baseToken, resting.refund);
		}
		restingOrder.setOfferValue(resting.offerValue);
		restingOrder.setTargetValue(resting.targetValue);

		if (incoming.offerValue.signum() == 0) {
			remainingOrders.remove(incomingOrder.getBlockHash());
		}
		if (resting.targetValue.signum() == 0) {
			remainingOrders.remove(restingOrder.getBlockHash());
		}
	}

	private void processIncomingBuy(TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts,
			HashMap<Sha256Hash, OrderRecord> remainingOrders, String baseToken, OrderRecord restingOrder,
			OrderRecord incomingOrder, byte[] restingPubKey, byte[] incomingPubKey, BigInteger executedPrice,
			BigInteger executedAmount) {
		BigInteger incomingPrice = incomingOrder.getPrice();

		// The resting order receives the basetoken according to its price
		// resting is sell order
		Integer priceshift = networkParameters.getOrderPriceShift(baseToken);
		int scale = incomingOrder.getTokenDecimals() + priceshift;
		// Split the buyer's limit debit into the seller's proceeds and the
		// buyer's improvement by ROUNDED DIFFERENCE, not by rounding the price
		// gap separately: floor(limit) may exceed floor(exec) + floor(gap).
		OrderMath.BuyFill split = OrderMath.buyFill(executedAmount, executedPrice, incomingPrice, scale);
		payout(payouts, restingPubKey, baseToken, split.executionCost);
		if (split.improvement.signum() > 0) {
			payout(payouts, incomingPubKey, baseToken, split.improvement);
		}

		// The incoming order receives the tokens
		payout(payouts, incomingPubKey, incomingOrder.getTargetTokenid(), executedAmount);

		OrderFill resting = OrderFill.apply(Side.SELL, restingOrder.getOfferValue(),
				restingOrder.getTargetValue(), executedAmount, split.executionCost);
		restingOrder.setOfferValue(resting.offerValue);
		restingOrder.setTargetValue(resting.targetValue);

		OrderFill incoming = OrderFill.apply(Side.BUY, incomingOrder.getOfferValue(),
				incomingOrder.getTargetValue(), executedAmount, split.limitDebit);
		// A completed bid returns its remaining base escrow.
		if (incoming.refund.signum() > 0) {
			payout(payouts, incomingPubKey, baseToken, incoming.refund);
		}
		incomingOrder.setOfferValue(incoming.offerValue);
		incomingOrder.setTargetValue(incoming.targetValue);

		if (resting.offerValue.signum() == 0) {
			remainingOrders.remove(restingOrder.getBlockHash());
		}
		if (incoming.targetValue.signum() == 0) {
			remainingOrders.remove(incomingOrder.getBlockHash());
		}
	}

	/*
	 * Price is a bounded long tick; the amount is money (BigInteger), so the
	 * product is computed exactly and stays BigInteger.
	 */
	/** Reject a fill that would leave a negative remaining escrow/expectation. */
	private static BigInteger subtractEscrow(BigInteger current, BigInteger amount, String what) {
		BigInteger next = current.subtract(amount);
		if (next.signum() < 0) {
			throw new InvalidTransactionDataException(
					"fill leaves a negative " + what + ": " + next + " (escrow does not cover the limit price)");
		}
		return next;
	}

	public BigInteger totalAmount(BigInteger amount, BigInteger price, int tokenDecimal) {
		BigInteger re = OrderMath.matchedValue(price, amount, tokenDecimal);
		if (re.signum() < 0) {
			throw new InvalidTransactionDataException("Invalid target total value: " + re);
		}
		return re;
	}

	protected void payoutCancelledOrders(TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts,
			Set<OrderRecord> cancelledOrders) {
		for (OrderRecord o : cancelledOrders) {
			byte[] beneficiaryPubKey = o.getBeneficiaryPubKey();
			String offerTokenid = o.getOfferTokenid();
			BigInteger offerValue = o.getOfferValue();

			payout(payouts, beneficiaryPubKey, offerTokenid, offerValue);
		}
	}

	protected void payout(TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts, byte[] beneficiaryPubKey,
			String tokenid, BigInteger tokenValue) {
		TreeMap<String, BigInteger> proceeds = payouts.get(ByteBuffer.wrap(beneficiaryPubKey));
		if (proceeds == null) {
			proceeds = new TreeMap<>();
			payouts.put(ByteBuffer.wrap(beneficiaryPubKey), proceeds);
		}
		BigInteger offerTokenProceeds = proceeds.get(tokenid);
		if (offerTokenProceeds == null) {
			offerTokenProceeds = BigInteger.ZERO;
			proceeds.put(tokenid, offerTokenProceeds);
		}
		proceeds.put(tokenid, offerTokenProceeds.add(tokenValue));
	}

	protected void cancelOrderstoCancelled(List<OrderCancelInfo> cancels,
			HashMap<Sha256Hash, OrderRecord> remainingOrders, Set<OrderRecord> cancelledOrders) {
		for (OrderCancelInfo c : cancels) {
			if (remainingOrders.containsKey(c.getBlockHash())) {
				cancelledOrders.add(remainingOrders.get(c.getBlockHash()));
			}
		}
	}

	protected void setIssuingBlockHash(Block block, HashMap<Sha256Hash, OrderRecord> remainingOrders) {
		Iterator<Entry<Sha256Hash, OrderRecord>> it = remainingOrders.entrySet().iterator();
		while (it.hasNext()) {
			OrderRecord order = it.next().getValue();
			order.setIssuingMatcherBlockHash(block.getHash());
		}
	}

	protected void timeoutOrdersToCancelled(Block block, HashMap<Sha256Hash, OrderRecord> remainingOrders,
			Set<OrderRecord> cancelledOrders) {
		// Issue timeout cancels, set issuing order blockhash
		Iterator<Entry<Sha256Hash, OrderRecord>> it = remainingOrders.entrySet().iterator();
		while (it.hasNext()) {
			OrderRecord order = it.next().getValue();
			if (order.isTimeouted(block.getTimeSeconds())) {
				cancelledOrders.add(order);
			}
		}
	}

	protected void insertVirtualOrderRecords(Block block, Collection<OrderRecord> orders, BlockStoreInterface blockStore) {
		try {

			blockStore.insertOrder(orders);

		} catch (BlockStoreException e) {
			// Expected after reorgs
			logger.warn("Probably reinserting orders: ", e);
		}
	}
	public void removeMatchingEvents(Sha256Hash h, BlockStoreInterface store) throws BlockStoreException {
		store.deleteMatchingEvents(h.toString());
	}

	/**
	 * Calculates and inserts any virtual transaction outputs so dependees can
	 * become solid
	 *
	 * @param block
	 * @throws BlockStoreException
	 */
	public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface blockStore)
			throws BlockStoreException {

		// Only a beacon carries the virtual order-matching transaction. Every
		// other block type (including L1-only types) has nothing to calculate.
		if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
			return;
		}
		OrderMatchingResult matchingResult = generateOrderMatching(block, blockStore);
		Transaction tx = matchingResult.getOutputTx();
		insertVirtualUTXOs(block, tx, blockStore);
		insertVirtualOrderRecords(block, matchingResult.getRemainingOrders(), blockStore);
	}

}
