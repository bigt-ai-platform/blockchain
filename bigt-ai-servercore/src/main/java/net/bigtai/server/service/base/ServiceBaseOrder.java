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
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderMath;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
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

	public ServiceBaseOrder(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper) {
		super(serverConfiguration, networkParameters, cacheBlockService,jsonmapper);

	} 

	public void addMatchingEvents(OrderMatchingResult orderMatchingResult, String transactionHash, long matchBlockTime,
			BlockStoreInterface store) throws BlockStoreException {
		// collect the spend order volumes and ticker to write to database
		List<MatchResult> matchResultList = new ArrayList<MatchResult>();
		try {
			for (Entry<TradePair, List<Event>> entry : orderMatchingResult.getTokenId2Events().entrySet()) {
				for (Event event : entry.getValue()) {
					if (event instanceof Match) {
						MatchResult f = new MatchResult(transactionHash, entry.getKey().getOrderToken(),
								entry.getKey().getOrderBaseToken(), ((OrderBookEvents.Match) event).price,
								((OrderBookEvents.Match) event).executedQuantity, matchBlockTime);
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
		orderBook.enter(orderId, side, price, size);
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

	public OrderMatchingResult generateOrderMatching(Block block, RewardInfo rewardInfo, BlockStoreInterface blockStore)
			throws BlockStoreException {
		TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts = new TreeMap<>();

		// Get previous order matching block
		Sha256Hash prevHash = rewardInfo.getPrevRewardHash();
		Set<Sha256Hash> collectedBlocks = rewardInfo.getBlocks();
		final Block prevMatchingBlock = getBlock(prevHash, blockStore);

		// Deterministic randomization
		byte[] randomness = Utils.xor(block.getPrevBlockHash().getBytes(), block.getPrevBranchBlockHash().getBytes());

		// Collect all orders approved by this block in the interval
		List<OrderCancelInfo> cancels = new ArrayList<>();
		Map<Sha256Hash, OrderRecord> sortedNewOrders = new TreeMap<>(
				Comparator.comparing(hash -> Sha256Hash.wrap(Utils.xor(((Sha256Hash) hash).getBytes(), randomness))));
		final boolean moneyFormat = networkParameters.isMoneyFormatActive(rewardInfo.getChainlength());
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
				moneyFormat);
		// sort order for execute in deterministic randomness
		Map<Sha256Hash, OrderRecord> sortedOldOrders = new TreeMap<>(
				Comparator.comparing(hash -> Sha256Hash.wrap(Utils.xor(((Sha256Hash) hash).getBytes(), randomness))));
		sortedOldOrders.putAll(remainingOrders);
		remainingOrders.putAll(sortedNewOrders);

		// Issue timeout cancels, set issuing order blockhash
		setIssuingBlockHash(block, remainingOrders);
		timeoutOrdersToCancelled(block, remainingOrders, cancelledOrders);
		cancelOrderstoCancelled(cancels, remainingOrders, cancelledOrders);

		long policyLimit = rewardInfo.getChainlength() - StablecoinPolicySupport.policyDelay();
		final boolean hardenedPayout = networkParameters.isHardeningActive(rewardInfo.getChainlength());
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
				eligible = stablecoinOrderEligible(o, policyLimit, blockStore, true);
			} else {
				try {
					eligible = stablecoinOrderEligible(o, policyLimit, blockStore, false);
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
					&& stablecoinOrderEligible(o, policyLimit, blockStore, hardenedPayout))
				insertIntoOrderBooks(o, orderBooks, orderId2Order, orderId++, blockStore);
		}

		// Now orders not valid before but valid now
		for (OrderRecord o : sortedOldOrders.values()) {
			if (o.isValidYet(block.getTimeSeconds()) && !o.isValidYet(prevMatchingBlock.getTimeSeconds())
					&& stablecoinOrderEligible(o, policyLimit, blockStore, hardenedPayout))
				insertIntoOrderBooks(o, orderBooks, orderId2Order, orderId++, blockStore);
		}

		// Now new orders that are valid yet
		for (OrderRecord o : sortedNewOrders.values()) {
			if (o.isValidYet(block.getTimeSeconds())
					&& stablecoinOrderEligible(o, policyLimit, blockStore, hardenedPayout))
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

		assertPayoutConservation(toBeSpentOrders, remainingOrders.values(), payouts);

		// Make deterministic tx with proceeds
		Transaction tx = createOrderPayoutTransaction(block, payouts);
		// logger.debug(tx.toString());
		return new OrderMatchingResult(toBeSpentOrders, tx, remainingOrders.values(), tokenId2Events);
	}

	protected void collectOrdersWithCancel(Block block, Set<Sha256Hash> collectedBlocks, List<OrderCancelInfo> cancels,
			Map<Sha256Hash, OrderRecord> newOrders, Set<OrderRecord> toBeSpentOrders, BlockStoreInterface blockStore,
			boolean moneyFormat) throws BlockStoreException {
		for (Sha256Hash bHash : collectedBlocks) {
			BlockWrap b = getBlockWrap(bHash, blockStore);
			if (b == null)
				throw new MissingDependencyException();
			if (b.getBlock().getBlockType() == BlockType.BLOCKTYPE_ORDER_OPEN) {

				OrderRecord order = blockStore.getOrder(b.getBlock().getHash(), Sha256Hash.ZERO_HASH);
				// order is null, write it to
				if (order == null) {
					connectUTXOs(b.getBlock(), blockStore);
					connectTypeSpecificUTXOs(b.getBlock(), blockStore);
					order = blockStore.getOrder(b.getBlock().getHash(), Sha256Hash.ZERO_HASH);
				}
				if (order != null && orderFormatEligible(order, moneyFormat, blockStore)) {
					newOrders.put(b.getBlock().getHash(), OrderRecord.cloneOrderRecord(order));
					toBeSpentOrders.add(order);
				}
			} else if (b.getBlock().getBlockType() == BlockType.BLOCKTYPE_ORDER_CANCEL) {
				OrderCancelInfo info = new OrderCancelInfo()
						.parseChecked(b.getBlock().getTransactions().get(0).getData());
				cancels.add(info);
			}
		}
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
		if (orderBlock == null || orderBlock.getTransactions().isEmpty()
				|| orderBlock.getTransactions().get(0).getData() == null) {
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
	 * Defense-in-depth conservation invariant. The order payout transaction has a
	 * synthetic input and therefore no UTXO-level value check, so a matching bug
	 * could otherwise mint tokens. This independently verifies, per token, that
	 * the proceeds never exceed the value removed from order escrow (escrowed
	 * orders minus still-open remaining orders). Truncation dust is allowed to
	 * stay behind, hence the inequality rather than equality.
	 */
	protected static void assertPayoutConservation(Collection<OrderRecord> escrowedOrders,
			Collection<OrderRecord> remainingOrders, TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts) {
		Map<String, BigInteger> escrowDelta = new HashMap<>();
		for (OrderRecord o : escrowedOrders)
			escrowDelta.merge(o.getOfferTokenid(), o.getOfferValue(), BigInteger::add);
		for (OrderRecord o : remainingOrders)
			escrowDelta.merge(o.getOfferTokenid(), o.getOfferValue(), BigInteger::subtract);

		Map<String, BigInteger> paid = new HashMap<>();
		for (TreeMap<String, BigInteger> byToken : payouts.values())
			for (Entry<String, BigInteger> e : byToken.entrySet())
				paid.merge(e.getKey(), e.getValue(), BigInteger::add);

		for (Entry<String, BigInteger> e : paid.entrySet()) {
			BigInteger available = escrowDelta.getOrDefault(e.getKey(), BigInteger.ZERO);
			if (e.getValue().compareTo(available) > 0)
				throw new InvalidTransactionDataException("Order payout conservation violated for token " + e.getKey()
						+ ": paid " + e.getValue() + " > escrowed " + available);
		}
	}

	/**
	 * True when the order's beneficiary is eligible for both sides' tokens
	 * under the policy in force at the beacon's chainlength (non-BIG tokens
	 * only). Ineligible or paused orders are kept out of the order book, so
	 * their funds stay locked in the order instead of being paid or burned.
	 */
	private boolean stablecoinOrderEligible(OrderRecord order, long policyLimit,
			BlockStoreInterface blockStore, boolean hardenedPayout) throws BlockStoreException {
		if (order.getBeneficiaryPubKey() == null) {
			return true;
		}
		for (String tokenid : new String[] { order.getOfferTokenid(), order.getTargetTokenid() }) {
			if (tokenid == null || NetworkParameters.BIGT_AI_TOKENID_STRING.equals(tokenid)) {
				continue;
			}
			StablecoinPolicySupport.ActivePolicy active =
					StablecoinPolicySupport.activePolicy(blockStore, tokenid, policyLimit);
			if (active == null) {
				continue;
			}
			if (active.policy.isPaused() || !payoutEligible(active.policy, order.getBeneficiaryPubKey(), hardenedPayout)) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Policy verdict for the exact output {@link #createOrderPayoutTransaction}
	 * builds from this key.
	 *
	 * <p>A PQ key has two literal string encodings: the address derived from the
	 * payout script and the hex serialization of {@code PQAddress}
	 * ({@code toBase58()} returns hex for that type). Policies hash literal
	 * strings, so a denylist can contain either form. Before the hardening gate
	 * a rejection on the first form was retried with the second and the second
	 * verdict won — a listed address could be paid anyway. Hardened mode makes a
	 * rejection final: under a denylist the key is ineligible when <em>either</em>
	 * encoding is listed; under an allowlist it is eligible when either is
	 * listed (the historical permissive behaviour).</p>
	 */
	private boolean payoutEligible(StablecoinPolicy policy, byte[] pubkey, boolean hardenedPayout) {
		List<String> forms = new ArrayList<>(2);
		try {
			Script script = ScriptBuilder.createOutputScript(PQKey.fromPublicOnly(pubkey));
			Address address = script.getToAddress(networkParameters);
			if (address != null) {
				forms.add(address.toBase58());
			}
		} catch (Exception e) {
			// Not a pay-to-address script; the PQ encoding is still checked.
		}
		try {
			forms.add(PQKey.fromPublicOnly(pubkey).toAddress(networkParameters).toBase58());
		} catch (Exception e) {
			// No PQ encoding either; StablecoinPolicySupport fails closed.
		}
		return StablecoinPolicySupport.payoutEligible(policy, forms, hardenedPayout);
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
		BigInteger sellableAmount = incomingOrder.getOfferValue();
		BigInteger buyableAmount = restingOrder.getTargetValue();
		BigInteger incomingPrice = incomingOrder.getPrice();
		Integer priceshift = networkParameters.getOrderPriceShift(baseToken);
		// The resting order receives the tokens
		payout(payouts, restingPubKey, restingOrder.getTargetTokenid(), executedAmount);

		// The incoming order receives the base token according to the
		// resting price
		payout(payouts, incomingPubKey, baseToken,
				totalAmount(executedAmount, executedPrice, incomingOrder.getTokenDecimals() + priceshift));

		// Finally, the orders could be fulfilled now, so we can
		// remove them from the order list
		// Otherwise, we will make the orders smaller by the
		// executed amounts
		incomingOrder.setOfferValue(subtractEscrow(incomingOrder.getOfferValue(), executedAmount, "incoming offer"));
		incomingOrder.setTargetValue(subtractEscrow(incomingOrder.getTargetValue(),
				totalAmount(executedAmount, incomingPrice, incomingOrder.getTokenDecimals() + priceshift),
				"incoming target"));
		restingOrder.setOfferValue(subtractEscrow(restingOrder.getOfferValue(),
				totalAmount(executedAmount, executedPrice, restingOrder.getTokenDecimals() + priceshift),
				"resting offer"));
		restingOrder.setTargetValue(subtractEscrow(restingOrder.getTargetValue(), executedAmount, "resting target"));
		if (sellableAmount.compareTo(executedAmount) == 0) {
			remainingOrders.remove(incomingOrder.getBlockHash());
		}
		if (buyableAmount.compareTo(executedAmount) == 0) {
			remainingOrders.remove(restingOrder.getBlockHash());
		}
	}

	private void processIncomingBuy(TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts,
			HashMap<Sha256Hash, OrderRecord> remainingOrders, String baseToken, OrderRecord restingOrder,
			OrderRecord incomingOrder, byte[] restingPubKey, byte[] incomingPubKey, BigInteger executedPrice,
			BigInteger executedAmount) {
		BigInteger sellableAmount = restingOrder.getOfferValue();
		BigInteger buyableAmount = incomingOrder.getTargetValue();
		BigInteger incomingPrice = incomingOrder.getPrice();

		// The resting order receives the basetoken according to its price
		// resting is sell order
		Integer priceshift = networkParameters.getOrderPriceShift(baseToken);
		payout(payouts, restingPubKey, baseToken,
				totalAmount(executedAmount, executedPrice, restingOrder.getTokenDecimals() + priceshift));

		// The incoming order receives the tokens
		payout(payouts, incomingPubKey, incomingOrder.getTargetTokenid(), executedAmount);

		// The difference in price is returned to the incoming
		// beneficiary
		BigInteger priceDifference = subtractEscrow(incomingPrice, executedPrice, "price difference");
		payout(payouts, incomingPubKey, baseToken,
				totalAmount(executedAmount, priceDifference, incomingOrder.getTokenDecimals() + priceshift));

		// Finally, the orders could be fulfilled now, so we can
		// remove them from the order list
		restingOrder.setOfferValue(subtractEscrow(restingOrder.getOfferValue(), executedAmount, "resting offer"));
		restingOrder.setTargetValue(subtractEscrow(restingOrder.getTargetValue(),
				totalAmount(executedAmount, executedPrice, restingOrder.getTokenDecimals() + priceshift),
				"resting target"));
		incomingOrder.setOfferValue(subtractEscrow(incomingOrder.getOfferValue(),
				totalAmount(executedAmount, incomingPrice, incomingOrder.getTokenDecimals() + priceshift),
				"incoming offer"));
		incomingOrder.setTargetValue(subtractEscrow(incomingOrder.getTargetValue(), executedAmount, "incoming target"));
		if (sellableAmount.compareTo(executedAmount) == 0) {
			remainingOrders.remove(restingOrder.getBlockHash());
		}
		if (buyableAmount.compareTo(executedAmount) == 0) {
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
