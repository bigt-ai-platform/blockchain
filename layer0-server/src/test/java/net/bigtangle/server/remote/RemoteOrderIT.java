package net.bigtangle.server.remote;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtangle.core.Block;
import net.bigtangle.core.Coin;
import net.bigtangle.core.OrderRecord;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Side;
import net.bigtangle.core.Token;
import net.bigtangle.core.TokenType;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.pq.PQConstants;
import net.bigtangle.exception.InsufficientMoneyException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.ReqCmd;
import net.bigtangle.response.OrderdataResponse;
import net.bigtangle.utils.Json;
import net.bigtangle.utils.OkHttp3Util;
import net.bigtangle.wallet.FreeStandingTransactionOutput;
import net.bigtangle.wallet.Wallet;

/**
 * Restored from layer0-mcmc RemoteOrderTests (removed with the MCMC module):
 * L1-order is a fully separated chain. Order operations (token creation for
 * trading, funding, buy/sell orders, matching) all happen on the L1-order
 * server; Layer 0 only handles payment + token creation for the L0 chain.
 */
public class RemoteOrderIT extends RemoteTestBase {

    private static final Logger log = LoggerFactory.getLogger(RemoteOrderIT.class);

    // Load knobs, set as JVM properties on the mvn command line (see
    // helper/prod/prodorderloop.sh / helper/prod/prodtest.sh EXTRA_ARGS).
    // order.amount/order.price are the fixed base values; each run trades ONE
    // random value inside ±jitterPct% of the base (one draw per run, so both
    // sides stay matchable and every buyer can still be asserted exactly).
    static final int ORDER_COUNT = Math.max(1, Integer.getInteger("order.count", 1));
    static final long ORDER_AMOUNT = Math.max(1, Long.getLong("order.amount", 100L));
    static final long ORDER_PRICE = Math.max(1, Long.getLong("order.price", 1000L));
    static final int ORDER_AMOUNT_JITTER_PCT = Math.max(0, Integer.getInteger("order.amountJitterPct", 20));
    static final int ORDER_PRICE_JITTER_PCT = Math.max(0, Integer.getInteger("order.priceJitterPct", 10));
    // The order test no longer mints a fresh "tradetoken" every run. It trades
    // the yuan token (issuer = the fixed seed 0x03 key, the same key family as
    // RemoteFromAddressIT) and creates it on the order chain only once; later
    // runs detect it and reuse it. Mint more of the SAME token if the sell side
    // needs more supply.
    static final String ORDER_TOKEN_NAME = System.getProperty("order.tokenName", "yuan");
    static final BigInteger ORDER_TOKEN_SUPPLY = new BigInteger(
            System.getProperty("order.tokenSupply", "100000000"));
    // Stagger between consecutive order submissions. The L1 micro-batcher
    // (service.schedule.microbatchrate, 100ms) packs every ORDER_OPEN tx it
    // drains into ONE block, but a block only survives solidity / only yields an
    // order record for its FIRST tx (ServiceBaseCheck.checkFullOrderOpenSolidity
    // and ServiceBaseConnect.connectOrder both look at transactions.get(0)).
    // Two order txs in the same micro-batch window are therefore lost, so
    // submissions must be spaced further apart than the batch rate.
    static final int ORDER_STAGGER_MS = Math.max(0, Integer.getInteger("order.staggerMs", 1000));

    public RemoteOrderIT() {
        // All operations run against the L1-order server.
        contextRoot = l1Url;
    }

    @Test
    public void testOrderMatching() throws Exception {
        final int orderCount = ORDER_COUNT;
        // One random draw per run: both sides trade the same amount/price, so
        // the matcher still pairs them 1:1 and every buyer can be asserted
        // exactly. The next run draws fresh values inside the same base ±%.
        final long orderAmount = jitter(ORDER_AMOUNT, ORDER_AMOUNT_JITTER_PCT);
        final long orderPrice = jitter(ORDER_PRICE, ORDER_PRICE_JITTER_PCT);
        final BigInteger orderCost = BigInteger.valueOf(orderPrice).multiply(BigInteger.valueOf(orderAmount));
        log.info("Order load: {} order(s)/side, amount={} price={} (bases {} / {}, jitter {}% / {}%)",
                orderCount, orderAmount, orderPrice, ORDER_AMOUNT, ORDER_PRICE,
                ORDER_AMOUNT_JITTER_PCT, ORDER_PRICE_JITTER_PCT);

        // 1. The issuer is the FIXED yuan key (seed 0x03), so every run trades
        // the SAME token instead of minting a fresh "tradetoken". One buyer key
        // per buy order; each buyer gets its own confirmed BC UTXO so all buys
        // can be fired concurrently instead of waiting for change between them.
        PQKey issuer = yuanKey();
        final String tokenId = yuanTokenPub;
        List<PQKey> buyerKeys = new ArrayList<>();
        for (int i = 0; i < orderCount; i++)
            buyerKeys.add(PQKey.createNew());

        // 2. Fund the buyers with BC, and the fixed issuer only when its balance
        // no longer covers the sell-side fees (it earns BC from every match and
        // keeps it across runs). One split transaction funds everyone; if the
        // server rejects the multi-output tx, fall back to one pay per wallet.
        BigInteger buyerFunds = orderCost.add(Coin.FEE_DEFAULT.getValue().multiply(BigInteger.valueOf(100)));
        BigInteger issuerMargin = Coin.FEE_DEFAULT.getValue().multiply(BigInteger.valueOf(500));
        List<PQKey> recipients = new ArrayList<>();
        List<BigInteger> values = new ArrayList<>();
        final boolean fundIssuer = totalBc(issuer).compareTo(issuerMargin) < 0;
        if (fundIssuer) {
            recipients.add(issuer);
            values.add(issuerMargin);
        }
        for (PQKey buyerKey : buyerKeys) {
            recipients.add(buyerKey);
            values.add(buyerFunds);
        }
        try {
            payBigSplit(recipients, values);
        } catch (Exception e) {
            log.warn("split funding failed ({}), falling back to one pay per wallet", e.toString());
            if (fundIssuer)
                payBigTo(issuer, issuerMargin, null);
            for (PQKey buyerKey : buyerKeys)
                payBigTo(buyerKey, buyerFunds, null);
        }

        // Verify issuer and every buyer have confirmed BC
        for (PQKey key : allKeys(issuer, buyerKeys)) {
            waitForConfirmedBc(key);
            log.info("funded {} = {}", key.toAddress(networkParameters).toHex(), totalBc(key));
        }
        log.info("Issuer and {} buyer wallet(s) funded with BC", buyerKeys.size());

        // 3. Reuse the yuan token on the order chain: create it once when
        // missing, and only mint more of the SAME token when the sell side
        // needs more supply. The chain's token list never grows per run.
        ensureOrderToken(issuer, tokenId, orderAmount * orderCount);

        HashMap<String, Object> requestParam = new HashMap<>();

        // 4. Sell orders. They are sequential on purpose: each sell burns part
        // of the issuer's single token UTXO, so the token change has to confirm
        // before the next sell can be built (placeSell waits for that).
        Wallet issuerWallet = Wallet.fromKeys(networkParameters, issuer, contextRoot);
        BigInteger issuerBaseline = totalBc(issuer);
        log.info("Issuer BC before trading: {}", issuerBaseline);
        for (int i = 0; i < orderCount; i++) {
            placeSell(issuerWallet, tokenId, requestParam, i + 1, orderCount, orderAmount, orderPrice);
        }

        // 5. Verify the sell orders are open via L1 order API. The chain is
        // shared and long-lived, so only THIS test's token orders are relevant —
        // a stale order for another token would otherwise keep the global book
        // non-empty and fail the "all matched" assertion below regardless of
        // this trade.
        boolean sellsOpen = waitFor(
                () -> ordersForToken(requestParam, tokenId).size() >= orderCount, 90);
        List<OrderRecord> openSells = ordersForToken(requestParam, tokenId);
        log.info("Sell orders confirmed: {} open (expect {})", openSells.size(), orderCount);
        assertTrue(sellsOpen, "All " + orderCount + " sell orders should be open before placing buys");

        // 6. Place the matching buy orders CONCURRENTLY: one thread per buyer
        // wallet, each spending its own confirmed BC UTXO, so the matcher sees
        // the whole buy side arrive at once. Submissions are staggered by
        // ORDER_STAGGER_MS so no two ORDER_OPEN txs share a micro-batch window
        // (see ORDER_STAGGER_MS).
        List<Wallet> buyerWallets = new ArrayList<>();
        for (PQKey buyerKey : buyerKeys)
            buyerWallets.add(Wallet.fromKeys(networkParameters, buyerKey, contextRoot));
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(orderCount, 8));
        List<Future<?>> buyFutures = new ArrayList<>();
        for (int i = 0; i < orderCount; i++) {
            final PQKey buyerKey = buyerKeys.get(i);
            final Wallet buyerWallet = buyerWallets.get(i);
            final int idx = i + 1;
            final int staggerMs = i * ORDER_STAGGER_MS;
            buyFutures.add(pool.submit(() -> {
                if (staggerMs > 0)
                    Thread.sleep(staggerMs);
                log.info("Buy {}/{}: {} {} @ price {} (staggered {} ms)", idx, orderCount, orderAmount, ORDER_TOKEN_NAME,
                        orderPrice, staggerMs);
                placeBuy(buyerKey, buyerWallet, tokenId, orderAmount, orderPrice, idx, orderCount);
                return null;
            }));
        }
        for (Future<?> future : buyFutures)
            future.get(10, TimeUnit.MINUTES);
        pool.shutdown();

        // All buys are in. The buy rows may never be observable as OPEN: the
        // beacon that confirms an ORDER_OPEN block also runs the matcher, so a
        // buy can be confirmed and matched (spent) in the same pass and vanish
        // before the next 2s poll — while the sells it consumed vanish with it.
        // Accept either state (all buys still open, or this token's book already
        // empty) and fail only when neither happened, which is what a lost buy
        // looks like: two ORDER_OPEN txs in one micro-batch block, and solidity /
        // connectOrder only ever handle transactions.get(0).
        boolean buysResolved = waitFor(
                () -> buyOrders(requestParam, tokenId) >= orderCount
                        || ordersForToken(requestParam, tokenId).isEmpty(),
                150);
        int arrivedBuys = buyOrders(requestParam, tokenId);
        List<OrderRecord> buySnapshot = ordersForToken(requestParam, tokenId);
        log.info("Buy orders visible in the book: {} of {} ({} order(s) still open for this token)",
                arrivedBuys, orderCount, buySnapshot.size());
        assertTrue(buysResolved, "Buy side neither became open nor matched: " + arrivedBuys + "/" + orderCount
                + " buy rows visible, " + buySnapshot.size() + " order(s) still open. Order txs sharing a "
                + "micro-batch block are lost: solidity/connectOrder only handle transactions.get(0).");

        // 7. Wait for order matching and verify THIS token's orders are gone
        OrderdataResponse ordersAfter = null;
        List<OrderRecord> remainingOrders = new ArrayList<>();
        int matchPolls = 120 + orderCount * 24;
        for (int i = 0; i < matchPolls; i++) {
            byte[] resp = OkHttp3Util.post(l1Url + ReqCmd.getOrders.name(),
                    Json.jsonmapper().writeValueAsString(requestParam).getBytes());
            ordersAfter = Json.jsonmapper().readValue(resp, OrderdataResponse.class);
            remainingOrders = ordersForToken(ordersAfter, tokenId);
            if (remainingOrders.isEmpty())
                break;
            Thread.sleep(2000);
        }
        assertTrue(remainingOrders.isEmpty(),
                "All " + orderCount + " order pair(s) for this token should be matched, " + remainingOrders.size()
                        + " still open");

        // 8. Verify issuer received BC from the trades. The matcher's payout
        // output confirms on its own schedule AFTER the order book empties, so
        // poll (getBalance returns only confirmed outputs) instead of checking
        // immediately — otherwise the payout is still unconfirmed and the check
        // races the confirmation. The threshold is one order's proceeds above the
        // pre-trade baseline: fees for the sells nibble at the baseline, so at
        // least one matched order has to have paid out to clear it.
        BigInteger threshold = issuerBaseline.add(orderCost.divide(BigInteger.valueOf(2)));
        BigInteger issuerAfter = BigInteger.ZERO;
        boolean paidOut = false;
        for (int i = 0; i < 90 && !paidOut; i++) {
            issuerAfter = totalBc(issuer);
            paidOut = issuerAfter.compareTo(threshold) >= 0;
            if (!paidOut)
                Thread.sleep(2000);
        }
        log.info("Issuer BC after trading: {} (baseline {}, payout threshold {})",
                issuerAfter, issuerBaseline, threshold);
        assertTrue(paidOut, "Issuer should receive BC payout from the matched sell orders");

        // Every buyer must have ended up with the tokens it bought — the buy
        // side proving itself independently of the (racy) open-row observation.
        for (int i = 0; i < buyerKeys.size(); i++) {
            BigInteger held = tokenBalance(buyerKeys.get(i), tokenId);
            BigInteger heldBc = totalBc(buyerKeys.get(i));
            log.info("Buyer {}/{}: token {} (expect {}), BC {} (funded {})",
                    i + 1, buyerKeys.size(), held, orderAmount, heldBc, buyerFunds);
            for (UTXO u : getBalance(false, buyerKeys.get(i))) {
                if (Arrays.equals(Utils.HEX.decode(tokenId), u.getValue().getTokenid()))
                    log.info("  buyer {} token UTXO: value {} tx {} key {}", i + 1, u.getValue().getValue(),
                            u.getTxHash(), u.keyAsString());
            }
        }
        BigInteger issuerTokens = tokenBalance(issuer, tokenId);
        log.info("Issuer holding {} of the reusable {} token after trading", issuerTokens, ORDER_TOKEN_NAME);
        for (UTXO u : getBalance(false, issuer)) {
            if (Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, u.getValue().getTokenid()))
                log.info("  issuer BC UTXO: value {} tx {} key {}", u.getValue().getValue(), u.getTxHash(),
                        u.keyAsString());
        }
        for (int i = 0; i < buyerKeys.size(); i++) {
            BigInteger held = tokenBalance(buyerKeys.get(i), tokenId);
            assertTrue(held.equals(BigInteger.valueOf(orderAmount)),
                    "Buyer " + (i + 1) + "/" + buyerKeys.size() + " should hold " + orderAmount
                            + " of the bought token, holds " + held);
        }
        log.info("Buy/sell trade test completed successfully: {} order pair(s)", orderCount);
    }

    /** Base value ± {@code pct}%, never below 1. */
    private static long jitter(long base, int pct) {
        if (pct <= 0)
            return base;
        long span = Math.max(1L, base * pct / 100);
        return Math.max(1L, base - span + (long) (Math.random() * (2 * span + 1)));
    }

    /** The fixed yuan key (ML-DSA seed 0x03); issues the reusable order token. */
    private static PQKey yuanKey() {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 0x03);
        return PQKey.fromMLDSA(seed);
    }

    /**
     * Ensure the fixed order token exists on L1 and the issuer holds enough
     * CONFIRMED supply for this run's sells. Missing token → create it once
     * (name {@link #ORDER_TOKEN_NAME}, id {@link RemoteTestBase#yuanTokenPub});
     * low balance → mint more of the SAME token id. No new token per run.
     */
    private void ensureOrderToken(PQKey issuer, String tokenId, long needed) throws Exception {
        BigInteger need = BigInteger.valueOf(needed);
        Token token = getToken(tokenId);
        if (token == null) {
            Block block = createToken(issuer, ORDER_TOKEN_NAME, 0, "", "reusable order token",
                    ORDER_TOKEN_SUPPLY, true, null, TokenType.token.ordinal(), tokenId, wallet);
            assertNotNull(block, "createToken should return a block");
            Block signed = wallet.multiSign(tokenId, wallet.walletKeys(null).get(0), aesKey);
            if (signed != null)
                log.info("Token {} multi-signed", tokenId);
            for (int i = 0; i < 30; i++) {
                token = getToken(tokenId);
                if (token != null)
                    break;
                Thread.sleep(2000);
            }
            assertNotNull(token, "Token " + tokenId + " should exist after creation");
            log.info("Order token {} created once (supply {})", ORDER_TOKEN_NAME, ORDER_TOKEN_SUPPLY);
        } else {
            log.info("Reusing existing order token {} ({})", ORDER_TOKEN_NAME, token.getTokenname());
        }
        // Give a previous mint/confirmation a chance before minting again.
        BigInteger balance = tokenBalance(issuer, tokenId);
        for (int i = 0; i < 15 && balance.compareTo(need) < 0; i++) {
            Thread.sleep(2000);
            balance = tokenBalance(issuer, tokenId);
        }
        if (balance.compareTo(need) < 0) {
            BigInteger mint = need.add(ORDER_TOKEN_SUPPLY);
            log.info("Issuer holds {} of the {} tokens needed for this run - minting {} more of the same token",
                    balance, need, mint);
            createToken(issuer, ORDER_TOKEN_NAME, 0, "", "", mint, true, null,
                    TokenType.token.ordinal(), tokenId, wallet);
            wallet.multiSign(tokenId, wallet.walletKeys(null).get(0), aesKey);
        }
        boolean hasToken = false;
        for (int i = 0; i < 90; i++) {
            if (tokenBalance(issuer, tokenId).compareTo(need) >= 0) {
                hasToken = true;
                break;
            }
            Thread.sleep(2000);
        }
        assertTrue(hasToken, "Issuer should hold at least " + need + " confirmed " + ORDER_TOKEN_NAME + " tokens");
    }

    /** Issuer plus every buyer key, for the funding confirmation checks. */
    private static List<PQKey> allKeys(PQKey issuer, List<PQKey> buyerKeys) {
        List<PQKey> keys = new ArrayList<>();
        keys.add(issuer);
        keys.addAll(buyerKeys);
        return keys;
    }

    /** Confirmed BC total of a single key. */
    private BigInteger totalBc(PQKey key) throws Exception {
        BigInteger sum = BigInteger.ZERO;
        for (UTXO u : getBalance(false, key)) {
            if (Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, u.getValue().getTokenid()))
                sum = sum.add(u.getValue().getValue());
        }
        return sum;
    }

    /** Confirmed balance of one specific token for a single key. */
    private BigInteger tokenBalance(PQKey key, String tokenId) throws Exception {
        byte[] token = Utils.HEX.decode(tokenId);
        BigInteger sum = BigInteger.ZERO;
        for (UTXO u : getBalance(false, key)) {
            if (Arrays.equals(token, u.getValue().getTokenid()))
                sum = sum.add(u.getValue().getValue());
        }
        return sum;
    }

    /** A condition that may talk to the server, so it can throw. */
    @FunctionalInterface
    private interface Check {
        boolean ok() throws Exception;
    }

    /** Poll {@code check} every 2s, up to {@code attempts} times. */
    private boolean waitFor(Check check, int attempts) throws Exception {
        for (int i = 0; i < attempts; i++) {
            if (check.ok())
                return true;
            Thread.sleep(2000);
        }
        return false;
    }

    /** Orders of the current book that involve {@code tokenId}. */
    private List<OrderRecord> ordersForToken(HashMap<String, Object> requestParam, String tokenId) throws Exception {
        byte[] resp = OkHttp3Util.post(l1Url + ReqCmd.getOrders.name(),
                Json.jsonmapper().writeValueAsString(requestParam).getBytes());
        return ordersForToken(Json.jsonmapper().readValue(resp, OrderdataResponse.class), tokenId);
    }

    /**
     * Place one sell order, retrying until it is visible in the order book.
     * The retry is safe: an {@link InsufficientMoneyException} before
     * {@code submitOrder} means nothing was sent, and if the sell itself went
     * through while only its fee tx failed, the order count grows and we stop.
     */
    private void placeSell(Wallet issuerWallet, String tokenId, HashMap<String, Object> requestParam, int idx,
            int total, long amount, long price) throws Exception {
        for (int attempt = 1; attempt <= 5; attempt++) {
            awaitSellable(issuerWallet, tokenId, amount);
            int before = ordersForToken(requestParam, tokenId).size();
            log.info("Sell {}/{}: {} @ price {} (open before={}, attempt {})",
                    idx, total, amount, price, before, attempt);
            try {
                Transaction sellTx = issuerWallet.sellOrder(aesKey, tokenId, price, amount, null, null,
                        NetworkParameters.BIGTANGLE_TOKENID_STRING, true);
                log.info("Sell {}/{} submitted: tx {}", idx, total, sellTx.getHash());
            } catch (InsufficientMoneyException e) {
                log.warn("Sell {}/{} rejected on attempt {}: {}", idx, total, attempt, e.toString());
            }
            if (waitFor(() -> ordersForToken(requestParam, tokenId).size() > before, 60))
                return;
        }
        throw new AssertionError("Sell order " + idx + "/" + total + " never showed up in the order book");
    }

    /**
     * Wait until the issuer can actually fund a sell: a spendable (confirmed,
     * not spend-pending) token UTXO for {@code amount} plus a BC UTXO for the
     * order fee. Mirrors the candidates {@code sellOrder} will pick from.
     */
    private void awaitSellable(Wallet issuerWallet, String tokenId, long amount) throws Exception {
        BigInteger needed = BigInteger.valueOf(amount);
        for (int i = 0; i < 90; i++) {
            BigInteger tokens = BigInteger.ZERO;
            BigInteger bc = BigInteger.ZERO;
            for (FreeStandingTransactionOutput candidate : issuerWallet.calculateAllSpendCandidates(null, false)) {
                if (tokenId.equals(candidate.getUTXO().getTokenId()))
                    tokens = tokens.add(candidate.getValue().getValue());
                else if (Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, candidate.getUTXO().getTokenidBuf()))
                    bc = bc.add(candidate.getValue().getValue());
            }
            if (tokens.compareTo(needed) >= 0 && bc.compareTo(Coin.FEE_DEFAULT.getValue()) >= 0)
                return;
            Thread.sleep(2000);
        }
        log.warn("awaitSellable: issuer still lacks a spendable token/BC UTXO for {}", amount);
    }

    /**
     * Submit one buy order, retrying while the buyer UTXO is not spendable yet.
     * Safe to retry: {@code buyOrder} only submits after the inputs were
     * selected, so an {@link InsufficientMoneyException} means nothing was sent.
     * Whether the orders really became orders is checked once for the whole buy
     * side by the caller — a per-buy check would be fooled by a sibling buy
     * appearing first.
     */
    private void placeBuy(PQKey buyerKey, Wallet buyerWallet, String tokenId, long amount, long price, int idx,
            int total) throws Exception {
        for (int attempt = 1; attempt <= 60; attempt++) {
            try {
                Transaction buyTx = buyerWallet.buyOrder(aesKey, tokenId, price, amount, null, null,
                        NetworkParameters.BIGTANGLE_TOKENID_STRING, false);
                log.info("Buy {}/{} submitted: tx {} (buyer {})", idx, total, buyTx.getHash(),
                        buyerKey.toAddress(networkParameters).toHex());
                return;
            } catch (InsufficientMoneyException e) {
                log.warn("Buy {}/{} rejected on attempt {}: {}", idx, total, attempt, e.toString());
                Thread.sleep(2000);
            }
        }
        throw new AssertionError("Buy " + idx + "/" + total + " was never accepted (buyer out of BC)");
    }

    /** Open BUY orders for this token (the sells are counted separately). */
    private int buyOrders(HashMap<String, Object> requestParam, String tokenId) throws Exception {
        int count = 0;
        for (OrderRecord order : ordersForToken(requestParam, tokenId)) {
            if (order.getSide() == Side.BUY)
                count++;
        }
        return count;
    }

    /**
     * Fund several keys in ONE transaction so a single confirmation covers all
     * of them (the original {@link RemoteTestBase#payBigTo} funds one wallet per
     * transaction, which costs one confirmation each under load). Same shape:
     * inputs until covered, one output per recipient, remainder back to the
     * wallet key.
     */
    private void payBigSplit(List<PQKey> beneficiaries, List<BigInteger> values) throws Exception {
        BigInteger sendTotal = BigInteger.ZERO;
        for (BigInteger value : values)
            sendTotal = sendTotal.add(value);
        List<FreeStandingTransactionOutput> bigUtxos = new ArrayList<>();
        for (FreeStandingTransactionOutput candidate : wallet.calculateAllSpendCandidates(null, false)) {
            if (Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, candidate.getUTXO().getTokenidBuf()))
                bigUtxos.add(candidate);
        }
        Coin need = new Coin(sendTotal, NetworkParameters.BIGTANGLE_TOKENID);
        Transaction tx = new Transaction(networkParameters);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        Coin total = Coin.valueOf(0, NetworkParameters.BIGTANGLE_TOKENID);
        for (FreeStandingTransactionOutput candidate : bigUtxos) {
            tx.addInput(candidate.getUTXO().getBlockHash(), candidate);
            tx.getInputs().get(tx.getInputs().size() - 1).getOutpoint().connectedOutput = candidate;
            total = total.add(candidate.getValue());
            if (total.subtract(need).subtract(Coin.FEE_DEFAULT).getValue().signum() >= 0)
                break;
        }
        Coin change = total.subtract(need).subtract(Coin.FEE_DEFAULT);
        if (change.getValue().signum() < 0)
            throw new InsufficientMoneyException(need + " outputs size= " + bigUtxos.size());
        for (int i = 0; i < beneficiaries.size(); i++) {
            tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx,
                    new Coin(values.get(i), NetworkParameters.BIGTANGLE_TOKENID), beneficiaries.get(i)));
        }
        if (change.getValue().signum() > 0) {
            tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, change,
                    wallet.walletKeys(null).get(0)));
        }
        wallet.signTransaction(tx, null);
        wallet.submitTransaction(tx);
        log.info("Split funding tx sent: {} recipient(s), total {}", beneficiaries.size(), sendTotal);
    }

    /** Orders that involve THIS token as either side (shared, long-lived chain). */
    private static List<OrderRecord> ordersForToken(OrderdataResponse resp, String tokenId) {
        List<OrderRecord> out = new ArrayList<>();
        if (resp == null || resp.getAllOrdersSorted() == null)
            return out;
        for (OrderRecord o : resp.getAllOrdersSorted()) {
            if (tokenId.equals(o.getOfferTokenid()) || tokenId.equals(o.getTargetTokenid()))
                out.add(o);
        }
        return out;
    }

    private Token getToken(String idcom) throws Exception {
        try {
            return wallet.checkTokenId(idcom);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The L1-order server inherits {@code getOutputsHistory} from
     * BaseDispatcherController (same as Layer 0). It must return a valid
     * outputs history for an address with optional from/to date filters instead
     * of an unknown-command error.
     */
    @Test
    public void testGetOutputsHistoryOnL1() throws Exception {
        PQKey key = PQKey.createNew();
        HashMap<String, Object> params = new HashMap<>();
        params.put("fromaddress", "");
        params.put("toaddress", key.toAddress(networkParameters).toHex());
        params.put("starttime", null);
        params.put("endtime", null);

        byte[] response = OkHttp3Util.postString(contextRoot + ReqCmd.getOutputsHistory.name(),
                Json.jsonmapper().writeValueAsString(params));

        net.bigtangle.response.GetBalancesResponse balancesResponse = Json.jsonmapper().readValue(response,
                net.bigtangle.response.GetBalancesResponse.class);
        assertNotNull(balancesResponse.getOutputs(),
                "getOutputsHistory on L1 must return an outputs list (not an error)");
        log.info("getOutputsHistory on L1 returned {} outputs", balancesResponse.getOutputs().size());
    }
}
