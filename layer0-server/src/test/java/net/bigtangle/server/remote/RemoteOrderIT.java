package net.bigtangle.server.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;

import net.bigtangle.core.Address;
import net.bigtangle.core.Block;
import net.bigtangle.core.Coin;
import net.bigtangle.core.OrderRecord;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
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
import net.bigtangle.response.GetBalancesResponse;
import net.bigtangle.response.OrderdataResponse;
import net.bigtangle.response.TokenIndexResponse;
import net.bigtangle.script.Script;
import net.bigtangle.script.ScriptBuilder;
import net.bigtangle.utils.Json;
import net.bigtangle.utils.OkHttp3Util;
import net.bigtangle.wallet.FreeStandingTransactionOutput;
import net.bigtangle.wallet.Wallet;

/**
 * Restored from layer0-mcmc RemoteOrderTests (removed with the MCMC module):
 * L1-order is a fully separated chain. Order operations (token creation for
 * trading, funding, buy/sell orders, matching) all happen on the L1-order
 * server; production Layer 0 handles payment/settlement (no token issuance),
 * while this harness may still mint L0 fixture tokens.
 * testUsdtNvidiaTrade covers a mixed-origin pair: USDT is issued on L0 and
 * pegged into L1, while NVIDIA is issued natively on L1 and traded against it.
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
    // a fixed CNY quote token (issuer = the fixed seed 0x05 key) and creates it
    // on the order chain only once; later runs detect it and reuse it. Mint
    // more of the SAME token if the sell side needs more supply. The former
    // "yuan" token (seed 0x03, RemoteTestBase#yuanTokenPub) is deliberately
    // left alone: RemoteFromAddressIT already issues 人民币 at that id, so
    // renaming the token in place would never take effect on a chain that
    // already carries it (and would inherit its decimals 2).
    // NOT 0x03 (yuan in RemoteFromAddressIT) and NOT 0x04 (remote.sh's L0/L1
    // PoS validator key): those ids are already taken by the harness.
    static final byte QUOTE_KEY_SEED = (byte) Math.max(1, Math.min(255,
            Integer.getInteger("order.quoteSeed", 5)));
    static final String ORDER_TOKEN_NAME = System.getProperty("order.tokenName", "CNY");
    static final BigInteger ORDER_TOKEN_SUPPLY = new BigInteger(
            System.getProperty("order.tokenSupply", "100000000"));
    // The CNY-based pairs: every one of these is traded with CNY as the quote
    // (orderBaseToken = CNY), so the pair (token, CNY) exists on the L1 book.
    // Fixed seeds 0x06.. keep the token ids stable across runs; the issuer of
    // pair i is the only seller for that pair.
    static final String[] PAIR_TOKEN_NAMES = System.getProperty("order.pairTokens",
            "USD,BTC,ETH,Nvidia,Apple,BYD").split("\\s*,\\s*");
    static final byte PAIR_KEY_SEED_BASE = 0x06;
    // prodorderloop.sh runs this whole class against a deployed node; the pair
    // test can be switched off there with -Dorder.cnyPairs=false.
    static final boolean CNY_PAIRS_ENABLED = !"false"
            .equalsIgnoreCase(System.getProperty("order.cnyPairs", "true"));
    // Real Binance market data for the pair tokens: spot ticker first, USDⓈ-M
    // futures for the equity pairs (NVDA/AAPL/BYD are not spot markets on
    // Binance), then a recorded snapshot (2026-10-04) so the test still runs
    // offline. Prices are per whole token and are used as the CNY-side order
    // price - the test only needs real numbers, never a live feed.
    // Per token override: -Dorder.price.BTC=12345, force snapshot: -Dorder.binanceLive=false
    static final Map<String, String[]> BINANCE_TICKERS = new LinkedHashMap<>();
    static final Map<String, String> BINANCE_SNAPSHOT = new LinkedHashMap<>();
    static {
        BINANCE_TICKERS.put("USD", new String[] {
                "https://api.binance.com/api/v3/ticker/price?symbol=USDCUSDT" });
        BINANCE_TICKERS.put("BTC", new String[] {
                "https://api.binance.com/api/v3/ticker/price?symbol=BTCUSD",
                "https://api.binance.com/api/v3/ticker/price?symbol=BTCUSDT" });
        BINANCE_TICKERS.put("ETH", new String[] {
                "https://api.binance.com/api/v3/ticker/price?symbol=ETHUSD",
                "https://api.binance.com/api/v3/ticker/price?symbol=ETHUSDT" });
        BINANCE_TICKERS.put("Nvidia", new String[] {
                "https://fapi.binance.com/fapi/v1/ticker/price?symbol=NVDAUSDT" });
        BINANCE_TICKERS.put("Apple", new String[] {
                "https://fapi.binance.com/fapi/v1/ticker/price?symbol=AAPLUSDT" });
        BINANCE_TICKERS.put("BYD", new String[] {
                "https://fapi.binance.com/fapi/v1/ticker/price?symbol=BYDUSDT" });
        BINANCE_SNAPSHOT.put("USD", "1.0001");
        BINANCE_SNAPSHOT.put("BTC", "85326.65");
        BINANCE_SNAPSHOT.put("ETH", "2696.75");
        BINANCE_SNAPSHOT.put("Nvidia", "234.75");
        BINANCE_SNAPSHOT.put("Apple", "333.38");
        BINANCE_SNAPSHOT.put("BYD", "9.43");
    }
    private static final HttpClient BINANCE_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4)).build();

    // Stagger between consecutive order submissions. The L1 micro-batcher
    // (service.schedule.microbatchrate, 100ms) packs every ORDER_OPEN tx it
    // drains into ONE block, but a block only survives solidity / only yields an
    // order record for its FIRST tx (ServiceBaseCheck.checkFullOrderOpenSolidity
    // and ServiceBaseConnect.connectOrder both look at transactions.get(0)).
    // Two order txs in the same micro-batch window are therefore lost, so
    // submissions must be spaced further apart than the batch rate.
    static final int ORDER_STAGGER_MS = Math.max(0, Integer.getInteger("order.staggerMs", 1000));

    // USDT is issued on L0; NVIDIA is issued on L1-order. The test pegs the
    // USDT quote into L1 (wrapped 1:1 by the bridge) and trades a native L1
    // NVIDIA token against it. Both tokens need 6 decimals so the USD price is
    // representable in the order's fixed-point scale.
    static final byte USDT_KEY_SEED = (byte) Math.max(1, Math.min(255,
            Integer.getInteger("order.usdtSeed", 20)));
    static final String USDT_NAME = System.getProperty("order.usdtName", "USDT");
    static final int USDT_DECIMALS = Math.max(0, Integer.getInteger("order.usdtDecimals", 6));
    static final long USDT_PEG_IN = Math.max(1, Long.getLong("order.usdtPegIn", 1_000_000_000L));
    static final byte NVIDIA_KEY_SEED = (byte) Math.max(1, Math.min(255,
            Integer.getInteger("order.nvidiaSeed", 32)));
    static final String NVIDIA_NAME = System.getProperty("order.nvidiaName", "Nvidia");
    static final int NVIDIA_DECIMALS = Math.max(0, Integer.getInteger("order.nvidiaDecimals", 6));
    static final long NVIDIA_AMOUNT = Math.max(1, Long.getLong("order.nvidiaAmount", 1_000_000L));
    static final double NVIDIA_PRICE = Double.parseDouble(System.getProperty("order.nvidiaPrice", "234.75"));
    // BIG/USDT uses the same L0-issued USDT quote and sells native L1 BIG
    // (token id "bc") against it. Opt in: the seller has to peg BIG in from L0.
    static final byte BIG_USDT_SELLER_SEED = (byte) Math.max(1, Math.min(255,
            Integer.getInteger("order.bigSellerSeed", 14)));
    static final long BIG_USDT_AMOUNT = Math.max(1, Long.getLong("order.bigAmount", 1_000_000L));
    static final double BIG_USDT_PRICE = Double.parseDouble(System.getProperty("order.bigPrice", "0.001"));
    // L1-order mints no BIG at genesis, so a small L0 peg-in funds the sellers'
    // order/token fees. BIG is not the traded asset.
    static final long BIG_PEG_IN_SAT = Math.max(1_000L, Long.getLong("order.bigPegInSat", 10_000_000L));
    // L0 genesis/funding key. Seed 0x01 is the genesis wallet on TestParams;
    // MainNet genesis is a 2-of-3 ceremony multisig, so point this at a funded
    // distribution key when running against prod.
    static final byte FUND_KEY_SEED = (byte) Math.max(1, Math.min(255,
            Integer.getInteger("order.fundSeed", 1)));
    // The bridge vault is configured per L0 node; on prod eu1 has no
    // getBridgeInfo, so point this at the node with the active vault (eu2)
    // when server.url is eu1.
    static final String BRIDGE_L0_URL = slash(System.getProperty("bridge.l0Url",
            System.getProperty("server.url", "http://localhost:8089/")));
    static final int BRIDGE_TIMEOUT_SEC = Math.max(120, Integer.getInteger("bridge.timeoutSec", 1200));
    // Seed 0x03 (the yuan wallet) holds 8x50M-sat L0 UTXOs on the prod chain,
    // unlike the seed 0x01 wallet's many small change outputs, so the funding
    // transaction needs one input and fits the single peg-in output.
    static final byte BRIDGE_FUNDER_SEED = 0x03;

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

        // 1. The issuer is the FIXED CNY key (seed 0x05), so every run trades
        // the SAME token instead of minting a fresh "tradetoken". One buyer key
        // per buy order; each buyer gets its own confirmed BC UTXO so all buys
        // can be fired concurrently instead of waiting for change between them.
        // This pair is CNY/BC: the issuer offers CNY for BC and the buyers pay
        // BC (the CNY-based pairs are covered by testCnyBasedTradePairs).
        PQKey issuer = cnyKey();
        final String tokenId = cnyTokenPub();
        final String baseToken = NetworkParameters.BIGTANGLE_TOKENID_STRING;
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
        if (totalBc(issuer).compareTo(issuerMargin) < 0) {
            recipients.add(issuer);
            values.add(issuerMargin);
        }
        for (PQKey buyerKey : buyerKeys) {
            recipients.add(buyerKey);
            values.add(buyerFunds);
        }
        fundBc(recipients, values);

        // Verify issuer and every buyer have confirmed BC
        for (PQKey key : allKeys(issuer, buyerKeys)) {
            waitForConfirmedBc(key);
            log.info("funded {} = {}", key.toAddress(networkParameters).toHex(), totalBc(key));
        }
        log.info("Issuer and {} buyer wallet(s) funded with BC", buyerKeys.size());

        // 3. Reuse the CNY token on the order chain: create it once when
        // missing, and only mint more of the SAME token when the sell side
        // needs more supply. The chain's token list never grows per run.
        ensureOrderToken(issuer, tokenId, ORDER_TOKEN_NAME, orderAmount * orderCount);

        HashMap<String, Object> requestParam = new HashMap<>();

        // 4. Sell orders. They are sequential on purpose: each sell burns part
        // of the issuer's single token UTXO, so the token change has to confirm
        // before the next sell can be built (placeSell waits for that).
        Wallet issuerWallet = Wallet.fromKeys(networkParameters, issuer, contextRoot);
        BigInteger issuerBaseline = totalBc(issuer);
        log.info("Issuer BC before trading: {}", issuerBaseline);
        for (int i = 0; i < orderCount; i++) {
            placeSell(issuerWallet, tokenId, baseToken, requestParam, i + 1, orderCount, orderAmount, orderPrice);
        }

        // 5. Verify the sell orders are open via L1 order API. The chain is
        // shared and long-lived, so only THIS pair's orders are relevant —
        // a stale order for another pair would otherwise keep the global book
        // non-empty and fail the "all matched" assertion below regardless of
        // this trade.
        boolean sellsOpen = waitFor(
                () -> ordersForPair(requestParam, tokenId, baseToken).size() >= orderCount, 90);
        List<OrderRecord> openSells = ordersForPair(requestParam, tokenId, baseToken);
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
                placeBuy(buyerKey, buyerWallet, tokenId, baseToken, orderAmount, orderPrice, idx, orderCount);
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
                () -> buyOrders(requestParam, tokenId, baseToken) >= orderCount
                        || ordersForPair(requestParam, tokenId, baseToken).isEmpty(),
                150);
        int arrivedBuys = buyOrders(requestParam, tokenId, baseToken);
        List<OrderRecord> buySnapshot = ordersForPair(requestParam, tokenId, baseToken);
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
            remainingOrders = ordersForPair(ordersAfter, tokenId, baseToken);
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

    /**
     * Create the CNY-based trade pairs with REAL Binance market data: for every
     * pair token (USD, BTC, ETH, Nvidia, Apple, BYD) the token's fixed issuer
     * offers it for CNY and the CNY issuer buys it with CNY, so each pair
     * (token, CNY) exists on the L1 order book AND clears. Prices come from
     * Binance (see {@link #binancePrice}); skip with -Dorder.cnyPairs=false
     * because prodorderloop.sh runs this whole class against a deployed node.
     */
    @Test
    public void testCnyBasedTradePairs() throws Exception {
        if (!CNY_PAIRS_ENABLED) {
            log.info("Quote-pair test skipped (-Dorder.cnyPairs=false)");
            return;
        }
        final int pairCount = PAIR_TOKEN_NAMES.length;
        final long amount = jitter(ORDER_AMOUNT, ORDER_AMOUNT_JITTER_PCT);
        final String cnyId = cnyTokenPub();
        final PQKey cnyIssuer = cnyKey();
        final Wallet cnyWallet = Wallet.fromKeys(networkParameters, cnyIssuer, contextRoot);

        List<PQKey> pairIssuers = new ArrayList<>();
        List<String> pairTokenIds = new ArrayList<>();
        for (int i = 0; i < pairCount; i++) {
            pairIssuers.add(pairKey(i));
            pairTokenIds.add(pairTokenId(i));
        }

        // 1. Real Binance prices, one fetch per pair token.
        double[] prices = new double[pairCount];
        for (int i = 0; i < pairCount; i++)
            prices[i] = binancePrice(PAIR_TOKEN_NAMES[i]);

        // 2. Create the fixed tokens once (the chain's token list never grows
        //    per run), THEN derive the exact order prices: the price scale is
        //    tokenDecimals + priceShift(base = CNY), and a buy is submitted
        //    with allowRemainder=false, so the raw price is rounded up until
        //    price*amount divides exactly.
        for (int i = 0; i < pairCount; i++)
            createOrderTokenIfMissing(pairIssuers.get(i), pairTokenIds.get(i), PAIR_TOKEN_NAMES[i]);
        createOrderTokenIfMissing(cnyIssuer, cnyId, ORDER_TOKEN_NAME);

        long[] rawPrices = new long[pairCount];
        BigInteger[] costs = new BigInteger[pairCount];
        BigInteger cnyNeeded = BigInteger.ZERO;
        for (int i = 0; i < pairCount; i++) {
            int scale = getToken(pairTokenIds.get(i)).getDecimals()
                    + networkParameters.getOrderPriceShift(cnyId);
            rawPrices[i] = rawPrice(prices[i], amount, scale);
            costs[i] = totalCost(rawPrices[i], amount, scale);
            cnyNeeded = cnyNeeded.add(costs[i]);
            log.info("Pair {}/{}: {} price {} {} -> raw price {} (scale {}), cost {} {} for {}",
                    i + 1, pairCount, PAIR_TOKEN_NAMES[i], prices[i], ORDER_TOKEN_NAME,
                    rawPrices[i], scale, costs[i], ORDER_TOKEN_NAME, amount);
        }

        // 3. The seller of each pair holds its own token, the CNY issuer holds
        //    the quote currency that buys all of them.
        for (int i = 0; i < pairCount; i++)
            ensureSupply(pairIssuers.get(i), pairTokenIds.get(i), PAIR_TOKEN_NAMES[i], amount);
        ensureSupply(cnyIssuer, cnyId, ORDER_TOKEN_NAME, cnyNeeded.longValueExact());

        // 4. BC margin for every wallet that submits an order: both sides pay
        //    the order fee in BC (only a BC quote has the fee waived).
        BigInteger margin = Coin.FEE_DEFAULT.getValue().multiply(BigInteger.valueOf(500));
        List<PQKey> recipients = new ArrayList<>();
        List<BigInteger> values = new ArrayList<>();
        for (PQKey key : pairIssuers) {
            if (totalBc(key).compareTo(margin) < 0) {
                recipients.add(key);
                values.add(margin);
            }
        }
        if (totalBc(cnyIssuer).compareTo(margin) < 0) {
            recipients.add(cnyIssuer);
            values.add(margin);
        }
        fundBc(recipients, values);
        for (PQKey key : allKeys(cnyIssuer, pairIssuers))
            waitForConfirmedBc(key);
        log.info("{} issuer and {} pair seller(s) funded with BC", ORDER_TOKEN_NAME, pairCount);

        HashMap<String, Object> requestParam = new HashMap<>();

        // 5. One pair at a time; each submission is spaced by ORDER_STAGGER_MS
        //    so no two ORDER_OPEN txs share a micro-batch block (see the
        //    constant) - the matcher only ever handles transactions.get(0).
        for (int i = 0; i < pairCount; i++) {
            final String name = PAIR_TOKEN_NAMES[i];
            final String tokenId = pairTokenIds.get(i);
            final PQKey seller = pairIssuers.get(i);
            final Wallet sellerWallet = Wallet.fromKeys(networkParameters, seller, contextRoot);
            final long price = rawPrices[i];
            final BigInteger cost = costs[i];
            final BigInteger sellerCnyBaseline = tokenBalance(seller, cnyId);
            final BigInteger buyerXBaseline = tokenBalance(cnyIssuer, tokenId);
            // Resting orders of this pair from an earlier, interrupted run: the
            // book only has to fall back to them, the balance checks below are
            // what prove OUR orders matched.
            final int stale = ordersForPair(requestParam, tokenId, cnyId).size();

            Thread.sleep(ORDER_STAGGER_MS);
            placeSell(sellerWallet, tokenId, cnyId, requestParam, i + 1, pairCount, amount, price);

            awaitSpendable(cnyWallet, cnyId, cost);
            Thread.sleep(ORDER_STAGGER_MS);
            placeBuy(cnyIssuer, cnyWallet, tokenId, cnyId, amount, price, i + 1, pairCount);

            assertTrue(waitFor(() -> ordersForPair(requestParam, tokenId, cnyId).size() <= stale, 120),
                    "Pair " + name + "/" + ORDER_TOKEN_NAME + " should match: "
                            + ordersForPair(requestParam, tokenId, cnyId).size() + " order(s) open, "
                            + stale + " were already resting");

            // The matcher's payout confirms on its own schedule AFTER the book
            // empties, so poll instead of checking immediately.
            BigInteger threshold = sellerCnyBaseline.add(cost.divide(BigInteger.valueOf(2)));
            assertTrue(waitFor(() -> tokenBalance(cnyIssuer, tokenId)
                    .compareTo(buyerXBaseline.add(BigInteger.valueOf(amount))) >= 0, 90),
                    ORDER_TOKEN_NAME + " issuer should buy " + amount + " " + name + " for the pair, holds "
                            + tokenBalance(cnyIssuer, tokenId) + " (baseline " + buyerXBaseline + ")");
            assertTrue(waitFor(() -> tokenBalance(seller, cnyId).compareTo(threshold) >= 0, 90),
                    name + " seller should receive " + cost + " " + ORDER_TOKEN_NAME + " for the pair, holds "
                            + tokenBalance(seller, cnyId) + " (baseline " + sellerCnyBaseline + ")");
            log.info("Pair {}/{} {} matched: {} {} for {} {}, seller {} {} -> {}",
                    i + 1, pairCount, name, amount, name, prices[i], ORDER_TOKEN_NAME,
                    ORDER_TOKEN_NAME, sellerCnyBaseline, tokenBalance(seller, cnyId));
        }
        log.info("All {} {}-based trade pairs created and matched", pairCount, ORDER_TOKEN_NAME);
    }

    /**
     * Mixed-origin market: USDT is created on L0 and wrapped 1:1 into L1 by the
     * bridge; NVIDIA is created natively on L1-order. The L1 seller offers
     * NVIDIA for USDT and the L0 USDT issuer buys it back. Opt-in because the
     * peg-in MOVES FUNDS and waits for L0 finality:
     *   -Dorder.usdtNvidia=true -Dbridge.l0Url=https://eu2.bigtangle.org/
     */
    @Test
    @EnabledIfSystemProperty(named = "order.usdtNvidia", matches = "true")
    public void testUsdtNvidiaTrade() throws Exception {
        final PQKey usdtIssuer = fixedKey(USDT_KEY_SEED);
        final String usdtId = pqKeyHex(USDT_KEY_SEED);
        final PQKey seller = fixedKey(NVIDIA_KEY_SEED);
        final String nvidiaId = pqKeyHex(NVIDIA_KEY_SEED);

        int scale = NVIDIA_DECIMALS + networkParameters.getOrderPriceShift(usdtId);
        long raw = rawPrice(NVIDIA_PRICE, NVIDIA_AMOUNT, scale);
        BigInteger cost = totalCost(raw, NVIDIA_AMOUNT, scale);
        long usdtDeposit = Math.max(USDT_PEG_IN, cost.longValueExact() + 1);
        log.info("{}/{}: {} sat {} ({} {}) @ {} USDT -> raw price {} (scale {}), cost {} USDT base units",
                NVIDIA_NAME, USDT_NAME, NVIDIA_AMOUNT, NVIDIA_NAME,
                BigDecimal.valueOf(NVIDIA_AMOUNT, NVIDIA_DECIMALS), NVIDIA_NAME, NVIDIA_PRICE, raw, scale, cost);

        // USDT is created on L0, then the bridge mints the same token id on L1
        // to the buyer. The wrapped USDT pays for the NVIDIA buy.
        createL0UsdtIfMissing(usdtIssuer, usdtId, usdtDeposit);
        Token l0Usdt = getTokenAt(BRIDGE_L0_URL, usdtId);
        assertNotNull(l0Usdt, USDT_NAME + " token " + usdtId + " should be created on L0");
        assertEquals(USDT_DECIMALS, l0Usdt.getDecimals(),
                USDT_NAME + " L0 decimals must be " + USDT_DECIMALS);
        ensureL1Usdt(usdtIssuer, usdtId, cost);

        // L1-order mints no BIG, so the seller still needs a small BIG peg-in
        // for the token-creation and order fees. BIG is only the fee asset here.
        BigInteger margin = Coin.FEE_DEFAULT.getValue().multiply(BigInteger.valueOf(500));
        ensureL1Big(seller, margin.add(Coin.FEE_DEFAULT.getValue().multiply(BigInteger.valueOf(3))));
        Wallet sellerWallet = Wallet.fromKeys(networkParameters, seller, contextRoot);

        // NVIDIA is a native L1 token, created on the order chain.
        createOrderTokenIfMissing(seller, nvidiaId, NVIDIA_NAME, NVIDIA_DECIMALS, sellerWallet);
        Token nvidia = getToken(nvidiaId);
        assertNotNull(nvidia, NVIDIA_NAME + " token " + nvidiaId + " should exist on L1");
        assertEquals(NVIDIA_DECIMALS, nvidia.getDecimals(),
                NVIDIA_NAME + " decimals must be " + NVIDIA_DECIMALS + " for the USDT price scale");

        if (totalBc(usdtIssuer).compareTo(margin) < 0) {
            payBigTo(sellerWallet, usdtIssuer, margin, null);
        }
        waitForConfirmedBc(usdtIssuer);
        assertTrue(tokenBalance(usdtIssuer, usdtId).compareTo(cost) >= 0,
                USDT_NAME + " buyer should hold at least " + cost + " wrapped base units, holds "
                        + tokenBalance(usdtIssuer, usdtId));

        Wallet buyerWallet = Wallet.fromKeys(networkParameters, usdtIssuer, contextRoot);
        HashMap<String, Object> requestParam = new HashMap<>();
        int stale = ordersForPair(requestParam, nvidiaId, usdtId).size();
        BigInteger sellerUsdtBaseline = tokenBalance(seller, usdtId);
        BigInteger buyerNvidiaBaseline = tokenBalance(usdtIssuer, nvidiaId);
        log.info("{}/{} baselines: seller USDT {}, buyer NVIDIA {}, {} stale order(s)",
                NVIDIA_NAME, USDT_NAME, sellerUsdtBaseline, buyerNvidiaBaseline, stale);

        // Rest the native L1 NVIDIA sell, then submit the wrapped-USDT buy.
        placeSell(sellerWallet, nvidiaId, usdtId, requestParam, 1, 1, NVIDIA_AMOUNT, raw);
        assertTrue(waitFor(() -> ordersForPair(requestParam, nvidiaId, usdtId).size() > stale, 90),
                NVIDIA_NAME + "/" + USDT_NAME + " sell should be open before the buy");
        awaitSpendable(buyerWallet, usdtId, cost);
        Thread.sleep(ORDER_STAGGER_MS);
        placeBuy(usdtIssuer, buyerWallet, nvidiaId, usdtId, NVIDIA_AMOUNT, raw, 1, 1);

        assertTrue(waitFor(() -> ordersForPair(requestParam, nvidiaId, usdtId).size() <= stale, 180),
                NVIDIA_NAME + "/" + USDT_NAME + " order should match, still open: "
                        + ordersForPair(requestParam, nvidiaId, usdtId).size() + " (stale " + stale + ")");
        assertTrue(waitFor(() -> tokenBalance(usdtIssuer, nvidiaId)
                .compareTo(buyerNvidiaBaseline.add(BigInteger.valueOf(NVIDIA_AMOUNT))) >= 0, 90),
                USDT_NAME + " buyer should receive " + NVIDIA_AMOUNT + " sat " + NVIDIA_NAME + ", holds "
                        + tokenBalance(usdtIssuer, nvidiaId) + " (baseline " + buyerNvidiaBaseline + ")");
        assertTrue(waitFor(() -> tokenBalance(seller, usdtId)
                .compareTo(sellerUsdtBaseline.add(cost)) >= 0, 90),
                NVIDIA_NAME + " seller should receive " + cost + " " + USDT_NAME + " base units, holds "
                        + tokenBalance(seller, usdtId) + " (baseline " + sellerUsdtBaseline + ")");
        log.info("{}/{} matched: seller USDT {} -> {}, buyer NVIDIA {} -> {}", NVIDIA_NAME, USDT_NAME,
                sellerUsdtBaseline, tokenBalance(seller, usdtId), buyerNvidiaBaseline,
                tokenBalance(usdtIssuer, nvidiaId));
    }

    /**
     * Opt-in BIG/USDT market: USDT is the same L0-issued quote used by
     * {@link #testUsdtNvidiaTrade}, while the offer is native L1 BIG ("bc").
     * L1 mints no BIG, so the seller pegs its trade size in from L0 first.
     */
    @Test
    @EnabledIfSystemProperty(named = "order.bigUsdt", matches = "true")
    public void testBigUsdtTrade() throws Exception {
        final PQKey usdtIssuer = fixedKey(USDT_KEY_SEED);
        final String usdtId = pqKeyHex(USDT_KEY_SEED);
        final PQKey seller = fixedKey(BIG_USDT_SELLER_SEED);
        final String bigId = NetworkParameters.BIGTANGLE_TOKENID_STRING;
        final int bigDecimals = NetworkParameters.BIGTANGLE_DECIMAL;

        int scale = bigDecimals + networkParameters.getOrderPriceShift(usdtId);
        long raw = rawPrice(BIG_USDT_PRICE, BIG_USDT_AMOUNT, scale);
        BigInteger cost = totalCost(raw, BIG_USDT_AMOUNT, scale);
        long usdtDeposit = Math.max(USDT_PEG_IN, cost.longValueExact() + 1);
        log.info("BIG/{}: {} sat BIG ({} BIG) @ {} USDT -> raw price {} (scale {}), cost {} USDT base units",
                USDT_NAME, BIG_USDT_AMOUNT, BigDecimal.valueOf(BIG_USDT_AMOUNT, bigDecimals),
                BIG_USDT_PRICE, raw, scale, cost);

        createL0UsdtIfMissing(usdtIssuer, usdtId, usdtDeposit);
        Token l0Usdt = getTokenAt(BRIDGE_L0_URL, usdtId);
        assertNotNull(l0Usdt, USDT_NAME + " token " + usdtId + " should be created on L0");
        assertEquals(USDT_DECIMALS, l0Usdt.getDecimals(),
                USDT_NAME + " L0 decimals must be " + USDT_DECIMALS);
        ensureL1Usdt(usdtIssuer, usdtId, cost);

        // The seller needs the BIG it sells plus one order fee and a margin for
        // the quote-side funding. L1 has no genesis BIG, so peg it in from L0.
        BigInteger margin = Coin.FEE_DEFAULT.getValue().multiply(BigInteger.valueOf(500));
        ensureL1Big(seller, BigInteger.valueOf(BIG_USDT_AMOUNT)
                .add(Coin.FEE_DEFAULT.getValue()).add(margin));
        Wallet sellerWallet = Wallet.fromKeys(networkParameters, seller, contextRoot);

        if (totalBc(usdtIssuer).compareTo(margin) < 0) {
            payBigTo(sellerWallet, usdtIssuer, margin, null);
        }
        waitForConfirmedBc(usdtIssuer);
        assertTrue(tokenBalance(usdtIssuer, usdtId).compareTo(cost) >= 0,
                USDT_NAME + " buyer should hold at least " + cost + " wrapped base units, holds "
                        + tokenBalance(usdtIssuer, usdtId));

        Wallet buyerWallet = Wallet.fromKeys(networkParameters, usdtIssuer, contextRoot);
        HashMap<String, Object> requestParam = new HashMap<>();
        int stale = ordersForPair(requestParam, bigId, usdtId).size();
        BigInteger sellerUsdtBaseline = tokenBalance(seller, usdtId);
        BigInteger buyerBigBaseline = totalBc(usdtIssuer);
        log.info("BIG/{} baselines: seller USDT {}, buyer BIG {}, {} stale order(s)",
                USDT_NAME, sellerUsdtBaseline, buyerBigBaseline, stale);

        placeSell(sellerWallet, bigId, usdtId, requestParam, 1, 1, BIG_USDT_AMOUNT, raw);
        assertTrue(waitFor(() -> ordersForPair(requestParam, bigId, usdtId).size() > stale, 90),
                "BIG/" + USDT_NAME + " sell should be open before the buy");
        awaitSpendable(buyerWallet, usdtId, cost);
        Thread.sleep(ORDER_STAGGER_MS);
        placeBuy(usdtIssuer, buyerWallet, bigId, usdtId, BIG_USDT_AMOUNT, raw, 1, 1);

        assertTrue(waitFor(() -> ordersForPair(requestParam, bigId, usdtId).size() <= stale, 180),
                "BIG/" + USDT_NAME + " order should match, still open: "
                        + ordersForPair(requestParam, bigId, usdtId).size() + " (stale " + stale + ")");
        // The BIG buyer pays the order fee from the BIG it receives, so the net
        // increase is one FEE_DEFAULT below the offered amount.
        BigInteger buyerBigExpected = buyerBigBaseline.add(BigInteger.valueOf(BIG_USDT_AMOUNT))
                .subtract(Coin.FEE_DEFAULT.getValue());
        assertTrue(waitFor(() -> totalBc(usdtIssuer).compareTo(buyerBigExpected) >= 0, 90),
                USDT_NAME + " buyer should receive " + BIG_USDT_AMOUNT + " sat BIG net of the "
                        + Coin.FEE_DEFAULT.getValue() + " sat order fee, holds "
                        + totalBc(usdtIssuer) + " (baseline " + buyerBigBaseline + ")");
        assertTrue(waitFor(() -> tokenBalance(seller, usdtId)
                .compareTo(sellerUsdtBaseline.add(cost)) >= 0, 90),
                "BIG seller should receive " + cost + " " + USDT_NAME + " base units, holds "
                        + tokenBalance(seller, usdtId) + " (baseline " + sellerUsdtBaseline + ")");
        log.info("BIG/{} matched: seller USDT {} -> {}, buyer BIG {} -> {}", USDT_NAME,
                sellerUsdtBaseline, tokenBalance(seller, usdtId), buyerBigBaseline,
                totalBc(usdtIssuer));
    }

    /**
     * Fund the L0 bridge/fee key from the L0 genesis wallet (seed 0x01) when it
     * is short. Test runs must not depend on the funder key retaining change.
     */
    private void ensureL0FunderBig(BigInteger needed) throws Exception {
        PQKey funder = fixedKey(BRIDGE_FUNDER_SEED);
        BigInteger have = bigAt(BRIDGE_L0_URL, funder);
        if (have.compareTo(needed) >= 0)
            return;
        BigInteger send = needed.subtract(have).add(Coin.FEE_DEFAULT.getValue());
        log.info("L0 funder {} holds {} sat BIG, funding {} sat from genesis key 0x{}",
                funder.getPublicKeyAsHex().substring(0, 12), have, send,
                String.format("%02x", FUND_KEY_SEED));
        Wallet genesis = Wallet.fromKeys(networkParameters, fixedKey(FUND_KEY_SEED), BRIDGE_L0_URL);
        payBigTo(genesis, funder, send, null);
        waitForConfirmedBigAt(BRIDGE_L0_URL, funder, needed.longValueExact());
        assertTrue(bigAt(BRIDGE_L0_URL, funder).compareTo(needed) >= 0,
                "L0 genesis did not fund the bridge fee wallet to " + needed + ", holds "
                        + bigAt(BRIDGE_L0_URL, funder));
    }

    /** Ensure the default L1 fee wallet has BIG, pegging it in from L0 genesis if needed. */
    private void ensureL1WalletBig(BigInteger needed) throws Exception {
        ensureL1Big(fixedKey((byte) 0x01), needed.add(Coin.FEE_DEFAULT.getValue().multiply(BigInteger.valueOf(100))));
    }

    /**
     * Ensure the seller holds {@code needed} sat of BIG on L1. L1 mints no BIG
     * at genesis, so a short balance is topped up by a real L0 peg-in of
     * {@link #BIG_PEG_IN_SAT}; a sufficient balance is reused across runs.
     */
    private void ensureL1Big(PQKey seller, BigInteger needed) throws Exception {
        BigInteger balance = totalBc(seller);
        if (balance.compareTo(needed) >= 0) {
            log.info("BIG seller already holds {} sat on L1 (need {}), reusing it", balance, needed);
            return;
        }
        long pegIn = Math.max(BIG_PEG_IN_SAT, needed.longValueExact());
        log.info("BIG seller holds {} sat on L1 (need {}), pegging in {} sat from L0 at {}", balance, needed, pegIn,
                BRIDGE_L0_URL);
        pegInBigFromL0(seller, pegIn);
        BigInteger minted = BigInteger.ZERO;
        for (int i = 0; i < BRIDGE_TIMEOUT_SEC / 2; i++) {
            minted = totalBc(seller);
            if (minted.compareTo(needed) >= 0)
                break;
            if (i > 0 && i % 30 == 0)
                log.info("still waiting for the L1 BIG mint: {} / {} sat ({}s)", minted, needed, i * 2);
            Thread.sleep(2000);
        }
        assertTrue(minted.compareTo(needed) >= 0,
                "L1 did not mint the BIG peg-in: " + minted + " < " + needed + " sat");
        // getBalances.confirmed only means the mint is on the main chain. The
        // token-creation fee check needs the fee input's block to be SOLID,
        // and the mint lands at the tip, so submitting immediately is rejected.
        int soliditySec = Integer.getInteger("order.bigMintSoliditySec", 180);
        if (soliditySec > 0) {
            log.info("waiting {}s for the L1 peg-in mint to solidify before creating the token", soliditySec);
            Thread.sleep(soliditySec * 1000L);
        }
    }

    /**
     * Create the USDT token on L0 (never on L1) and ensure the issuer holds at
     * least {@code supply} base units there for the wrapped peg-in.
     */
    private void createL0UsdtIfMissing(PQKey issuer, String tokenId, long supply) throws Exception {
        ensureL0FunderBig(Coin.FEE_DEFAULT.getValue().multiply(BigInteger.valueOf(100)));
        Wallet l0 = Wallet.fromKeys(networkParameters, fixedKey(BRIDGE_FUNDER_SEED), BRIDGE_L0_URL);
        Token token = getTokenAt(BRIDGE_L0_URL, tokenId);
        if (token != null && !tokenIndexedAt(l0, tokenId)) {
            throw new IllegalStateException("Token " + USDT_NAME + " at " + tokenId
                    + " exists only in the L0 token store without a solid token-index block; use a different"
                    + " -Dorder.usdtSeed");
        }
        if (token == null) {
            log.info("Creating {} on L0 at {} (supply {}, decimals {})", USDT_NAME, BRIDGE_L0_URL,
                    supply, USDT_DECIMALS);
            Block block = createToken(issuer, USDT_NAME, USDT_DECIMALS, "", "USDT issued on L0",
                    BigInteger.valueOf(supply), true, null, TokenType.token.ordinal(), tokenId, l0);
            assertNotNull(block, "createToken should return an L0 USDT block");
            l0.multiSign(tokenId, fixedKey((byte) 0x01), aesKey);
            for (int i = 0; i < 300; i++) {
                token = getTokenAt(BRIDGE_L0_URL, tokenId);
                if (token != null && tokenIndexedAt(l0, tokenId))
                    break;
                Thread.sleep(2000);
            }
            assertNotNull(token, USDT_NAME + " should exist on L0 after creation");
            assertTrue(tokenIndexedAt(l0, tokenId),
                    USDT_NAME + " has no solid L0 token-index block after creation");
        } else {
            assertEquals(USDT_DECIMALS, token.getDecimals(),
                    "Existing L0 " + USDT_NAME + " has decimals " + token.getDecimals());
        }

        BigInteger need = BigInteger.valueOf(supply);
        BigInteger balance = tokenBalanceAt(BRIDGE_L0_URL, issuer, tokenId);
        if (balance.compareTo(need) < 0) {
            BigInteger mint = need.subtract(balance);
            log.info("Issuer holds {} of {} on L0 - minting {} more before the peg-in", balance, USDT_NAME, mint);
            createToken(issuer, USDT_NAME, USDT_DECIMALS, "", "USDT issued on L0", mint, true, null,
                    TokenType.token.ordinal(), tokenId, l0);
            l0.multiSign(tokenId, fixedKey((byte) 0x01), aesKey);
        }
        for (int i = 0; i < 300 && tokenBalanceAt(BRIDGE_L0_URL, issuer, tokenId).compareTo(need) < 0; i++)
            Thread.sleep(2000);
        assertTrue(tokenBalanceAt(BRIDGE_L0_URL, issuer, tokenId).compareTo(need) >= 0,
                "L0 issuer should hold at least " + need + " " + USDT_NAME + ", holds "
                        + tokenBalanceAt(BRIDGE_L0_URL, issuer, tokenId));
    }

    /** Wrap enough L0 USDT into L1 for the quote side of the trade. */
    private void ensureL1Usdt(PQKey buyer, String tokenId, BigInteger needed) throws Exception {
        BigInteger have = tokenBalanceAt(contextRoot, buyer, tokenId);
        if (have.compareTo(needed) >= 0) {
            log.info("{} buyer already holds {} wrapped base units on L1 (need {}), reusing them",
                    USDT_NAME, have, needed);
            return;
        }
        long minimum = Math.max(USDT_PEG_IN, needed.longValueExact());
        UTXO source = smallestTokenUtxoAtLeast(BRIDGE_L0_URL, buyer, tokenId, minimum);
        assertNotNull(source, "L0 " + USDT_NAME + " issuer has no confirmed UTXO >= " + minimum
                + ", holds " + tokenBalanceAt(BRIDGE_L0_URL, buyer, tokenId));
        pegInTokenFromL0(buyer, buyer, source);
        BigInteger minted = BigInteger.ZERO;
        for (int i = 0; i < BRIDGE_TIMEOUT_SEC / 2; i++) {
            minted = tokenBalanceAt(contextRoot, buyer, tokenId);
            if (minted.compareTo(needed) >= 0)
                break;
            if (i > 0 && i % 30 == 0)
                log.info("still waiting for the L1 {} mint: {} / {} ({}s)", USDT_NAME, minted, needed, i * 2);
            Thread.sleep(2000);
        }
        assertTrue(minted.compareTo(needed) >= 0,
                "L1 did not mint the " + USDT_NAME + " peg-in: " + minted + " < " + needed);
    }

    /**
     * Lock an exact L0 token UTXO in the bridge vault for {@code beneficiary}
     * on L1. The bridge mints the same token id 1:1 on L1.
     */
    private void pegInTokenFromL0(PQKey owner, PQKey beneficiary, UTXO source) throws Exception {
        Map<?, ?> info = Json.jsonmapper().readValue(
                OkHttp3Util.post(BRIDGE_L0_URL + ReqCmd.getBridgeInfo.name(),
                        "{}".getBytes(StandardCharsets.UTF_8)),
                Map.class);
        assertEquals(Boolean.TRUE, info.get("active"),
                "L0 bridge is not active at " + BRIDGE_L0_URL + " (getBridgeInfo: " + info + ")");
        String vaultScriptHex = String.valueOf(info.get("vaultScriptHex"));
        assertTrue(vaultScriptHex.matches("[0-9a-fA-F]+"),
                "L0 getBridgeInfo returned no vaultScriptHex: " + info);

        byte[] beneficiaryHash = Utils.sha256hash160(beneficiary.getPubKey());
        String l1Address = Address.fromHash160(networkParameters, beneficiaryHash).toBase58();
        Transaction tx = new Transaction(networkParameters);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        tx.setToAddressInSubtangle(beneficiaryHash);
        tx.setDataClassName("PegInInfo");
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", "ordermatch")));
        FreeStandingTransactionOutput co = new FreeStandingTransactionOutput(networkParameters, source);
        tx.addInput(source.getBlockHash(), co);
        tx.getInputs().get(0).getOutpoint().connectedOutput = co;
        tx.addOutput(source.getValue(), new Script(Utils.HEX.decode(vaultScriptHex)));
        Sha256Hash sighash = tx.hashForSignature(0, source.getScript().getProgram(),
                Transaction.SigHash.ALL, false);
        tx.getInputs().get(0).setScriptSig(ScriptBuilder.createInputScriptForPQ(owner.sign(sighash), owner));

        byte[] resp = OkHttp3Util.post(BRIDGE_L0_URL + ReqCmd.processPegIn.name(), tx.bitcoinSerialize());
        String respText = new String(resp, StandardCharsets.UTF_8);
        Map<?, ?> result = Json.jsonmapper().readValue(respText, Map.class);
        Object code = result.get("errorcode");
        assertTrue(code == null || (code instanceof Number
                        && (((Number) code).intValue() == 0 || ((Number) code).intValue() == 100)),
                "processPegIn failed: " + respText);
        log.info("{} peg-in submitted: txid={} amount={} -> L1 {} (ordermatch)",
                USDT_NAME, tx.getHashAsString(), source.getValue(), l1Address);
    }

    /**
     * Fund the seller on L0 with exactly {@code amountSat}, then lock that UTXO
     * in the bridge vault with PegInInfo{chainId=ordermatch}. The L1
     * PegInWatcher mints the same amount to the seller's L1 address.
     */
    private void pegInBigFromL0(PQKey seller, long amountSat) throws Exception {
        Map<?, ?> info = Json.jsonmapper().readValue(
                OkHttp3Util.post(BRIDGE_L0_URL + ReqCmd.getBridgeInfo.name(),
                        "{}".getBytes(StandardCharsets.UTF_8)),
                Map.class);
        assertEquals(Boolean.TRUE, info.get("active"),
                "L0 bridge is not active at " + BRIDGE_L0_URL + " (getBridgeInfo: " + info + ")");
        String vaultScriptHex = String.valueOf(info.get("vaultScriptHex"));
        assertTrue(vaultScriptHex.matches("[0-9a-fA-F]+"),
                "L0 getBridgeInfo returned no vaultScriptHex: " + info);

        // The yuan wallet's 50M-sat UTXOs keep the funding tx to one input;
        // processPegIn requires exactly one input and one output. Refill it
        // from genesis so the test survives a drained funder across runs.
        ensureL0FunderBig(BigInteger.valueOf(amountSat).add(Coin.FEE_DEFAULT.getValue().multiply(BigInteger.valueOf(100))));
        Wallet l0 = Wallet.fromKeys(networkParameters, fixedKey(BRIDGE_FUNDER_SEED), BRIDGE_L0_URL);
        payBigTo(l0, seller, BigInteger.valueOf(amountSat), null);
        waitForConfirmedBigAt(BRIDGE_L0_URL, seller, amountSat);
        UTXO source = smallestBigUtxoAtLeast(BRIDGE_L0_URL, seller, amountSat);
        assertNotNull(source, "seller has no confirmed L0 BIG UTXO >= " + amountSat);
        log.info("L0 peg-in source {}:{} = {}", source.getBlockHash(), source.getIndex(), source.getValue());

        byte[] beneficiary = Utils.sha256hash160(seller.getPubKey());
        String l1Address = Address.fromHash160(networkParameters, beneficiary).toBase58();
        Transaction tx = new Transaction(networkParameters);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        tx.setToAddressInSubtangle(beneficiary);
        tx.setDataClassName("PegInInfo");
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", "ordermatch")));
        FreeStandingTransactionOutput co = new FreeStandingTransactionOutput(networkParameters, source);
        tx.addInput(source.getBlockHash(), co);
        tx.getInputs().get(0).getOutpoint().connectedOutput = co;
        tx.addOutput(source.getValue(), new Script(Utils.HEX.decode(vaultScriptHex)));
        Sha256Hash sighash = tx.hashForSignature(0, source.getScript().getProgram(),
                Transaction.SigHash.ALL, false);
        tx.getInputs().get(0).setScriptSig(ScriptBuilder.createInputScriptForPQ(seller.sign(sighash), seller));

        byte[] resp = OkHttp3Util.post(BRIDGE_L0_URL + ReqCmd.processPegIn.name(), tx.bitcoinSerialize());
        String respText = new String(resp, StandardCharsets.UTF_8);
        Map<?, ?> result = Json.jsonmapper().readValue(respText, Map.class);
        Object code = result.get("errorcode");
        assertTrue(code == null || (code instanceof Number
                        && (((Number) code).intValue() == 0 || ((Number) code).intValue() == 100)),
                "processPegIn failed: " + respText);
        log.info("Peg-in submitted: txid={} amount={} sat -> L1 {} (ordermatch)", tx.getHashAsString(),
                source.getValue(), l1Address);
    }

    /** Confirmed BIG total of a key on an arbitrary chain. */
    private BigInteger bigAt(String url, PQKey key) throws Exception {
        BigInteger sum = BigInteger.ZERO;
        for (UTXO u : balanceAt(url, key)) {
            if (Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, u.getValue().getTokenid()))
                sum = sum.add(u.getValue().getValue());
        }
        return sum;
    }

    /** Confirmed UTXOs of a key on an arbitrary chain. */
    private List<UTXO> balanceAt(String url, PQKey key) throws Exception {
        String body = Json.jsonmapper().writeValueAsString(
                List.of(Utils.HEX.encode(Utils.sha256hash160(key.getPubKey()))));
        byte[] resp = OkHttp3Util.post(url + ReqCmd.getBalances.name(), body.getBytes(StandardCharsets.UTF_8));
        GetBalancesResponse balances = Json.jsonmapper().readValue(resp, GetBalancesResponse.class);
        return balances.getOutputs() == null ? List.of() : balances.getOutputs();
    }

    /** Poll until the key has at least {@code min} confirmed BIG on {@code url}. */
    private void waitForConfirmedBigAt(String url, PQKey key, long min) throws Exception {
        for (int i = 0; i < 60; i++) {
            if (bigAt(url, key).compareTo(BigInteger.valueOf(min)) >= 0)
                return;
            Thread.sleep(2000);
        }
        log.warn("waitForConfirmedBigAt: no confirmed BIG >= {} for {} after timeout", min,
                key.toAddress(networkParameters));
    }

    /** Smallest confirmed BIG UTXO >= {@code min} on {@code url}, or null. */
    private UTXO smallestBigUtxoAtLeast(String url, PQKey key, long min) throws Exception {
        UTXO best = null;
        BigInteger threshold = BigInteger.valueOf(min);
        for (UTXO u : balanceAt(url, key)) {
            if (!Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, u.getValue().getTokenid()))
                continue;
            BigInteger value = u.getValue().getValue();
            if (value.compareTo(threshold) < 0)
                continue;
            if (best == null || value.compareTo(best.getValue().getValue()) < 0)
                best = u;
        }
        return best;
    }

    /** Smallest confirmed UTXO of {@code tokenId} >= {@code min} on {@code url}, or null. */
    private UTXO smallestTokenUtxoAtLeast(String url, PQKey key, String tokenId, long min) throws Exception {
        UTXO best = null;
        byte[] token = Utils.HEX.decode(tokenId);
        BigInteger threshold = BigInteger.valueOf(min);
        for (UTXO u : balanceAt(url, key)) {
            if (!Arrays.equals(token, u.getValue().getTokenid()))
                continue;
            BigInteger value = u.getValue().getValue();
            if (value.compareTo(threshold) < 0)
                continue;
            if (best == null || value.compareTo(best.getValue().getValue()) < 0)
                best = u;
        }
        return best;
    }

    /** Append the trailing slash the server URLs expect. */
    private static String slash(String url) {
        return url.endsWith("/") ? url : url + "/";
    }

    /**
     * Real Binance market price for a pair token: the spot ticker first, the
     * USDⓈ-M futures ticker for the equity pairs (Nvidia / Apple / BYD are not
     * spot markets on Binance), then the recorded snapshot (2026-10-04) so the
     * test still runs without internet. Binance lists no CNY/CNH market, so
     * the USD ticker value is used directly as this chain's own CNY book
     * number: prices are quoted per whole token and only feed matching.
     * Override: -Dorder.price.BTC=12345 - force snapshot: -Dorder.binanceLive=false
     */
    private static double binancePrice(String name) {
        String override = System.getProperty("order.price." + name);
        if (override != null) {
            double value = Double.parseDouble(override);
            log.info("Price for {} taken from -Dorder.price.{}: {}", name, name, value);
            return value;
        }
        String[] tickers = BINANCE_TICKERS.get(name);
        if (tickers != null && Boolean.parseBoolean(System.getProperty("order.binanceLive", "true"))) {
            for (String url : tickers) {
                Double price = httpGetPrice(url);
                if (price != null) {
                    log.info("Binance price for {}: {} ({})", name, price, url);
                    return price;
                }
            }
        }
        String snapshot = BINANCE_SNAPSHOT.get(name);
        if (snapshot == null)
            throw new AssertionError("No Binance market and no snapshot for pair token " + name);
        double value = Double.parseDouble(snapshot);
        log.warn("Binance unreachable for {} - using the recorded snapshot price {}", name, value);
        return value;
    }

    /** One Binance ticker request; {@code null} when the market does not answer. */
    private static Double httpGetPrice(String url) {
        try {
            HttpResponse<String> response = BINANCE_HTTP.send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(6)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200)
                return null;
            JsonNode price = Json.jsonmapper().readTree(response.body()).get("price");
            if (price == null || !price.isTextual())
                return null;
            double value = Double.parseDouble(price.asText());
            return value > 0 ? value : null;
        } catch (Exception e) {
            log.debug("Binance ticker {} failed: {}", url, e.toString());
            return null;
        }
    }

    /**
     * The raw order price for {@code displayPrice} (per whole token, quoted in
     * the base token) at the order's price scale =
     * tokenDecimals + priceShift(base). Rounded UP to the step that keeps
     * price*amount exactly divisible, because buyOrder is submitted with
     * allowRemainder=false and rejects a remainder.
     */
    private static long rawPrice(double displayPrice, long amount, int scale) {
        BigInteger factor = BigInteger.TEN.pow(scale);
        long step = factor.divide(BigInteger.valueOf(gcd(amount, factor.longValue()))).longValueExact();
        long raw = BigDecimal.valueOf(displayPrice).movePointRight(scale)
                .setScale(0, RoundingMode.HALF_UP).longValueExact();
        if (raw < 1)
            raw = 1;
        long remainder = raw % step;
        if (remainder != 0)
            raw += step - remainder;
        return raw;
    }

    /** The order's cost, price*amount / 10^scale, exactly as the wallet computes it. */
    private static BigInteger totalCost(long price, long amount, int scale) {
        return BigInteger.valueOf(price).multiply(BigInteger.valueOf(amount)).divide(BigInteger.TEN.pow(scale));
    }

    /**
     * Leave a two-sided Nvidia/USDT book open (maker mode, opt-in). Unlike the
     * trade test, this does NOT submit the matching counter-order: it places a
     * sell above and a buy below the current price, then asserts both are in
     * the book. Run through e2e/prod-maker.sh.
     */
    @Test
    @EnabledIfSystemProperty(named = "order.maker", matches = "true")
    public void testMakerOrders() throws Exception {
        int pairIndex = java.util.Arrays.asList(PAIR_TOKEN_NAMES).indexOf("Nvidia");
        if (pairIndex < 0) {
            throw new IllegalArgumentException("ORDER_PAIR_TOKENS must contain Nvidia for maker mode");
        }
        PQKey seller = pairKey(pairIndex);
        String tokenId = pairTokenId(pairIndex);
        PQKey quote = cnyKey();
        String quoteId = cnyTokenPub();
        createOrderTokenIfMissing(seller, tokenId, "Nvidia");
        createOrderTokenIfMissing(quote, quoteId, ORDER_TOKEN_NAME);

        long amount = Math.max(1, Long.getLong("order.makerAmount", 10L));
        double mid = Double.parseDouble(System.getProperty("order.makerPrice", "220"));
        double spread = Math.max(0.01, Double.parseDouble(System.getProperty("order.makerSpread", "2")));
        int scale = getToken(tokenId).getDecimals() + networkParameters.getOrderPriceShift(quoteId);
        long sellRaw = rawPrice(mid, amount, scale);
        long buyRaw = rawPrice(Math.max(0.01, mid - spread), amount, scale);
        BigInteger cost = totalCost(sellRaw, amount, scale);

        ensureSupply(seller, tokenId, "Nvidia", amount);
        ensureSupply(quote, quoteId, ORDER_TOKEN_NAME, cost.longValueExact());
        BigInteger margin = Coin.FEE_DEFAULT.getValue().multiply(BigInteger.valueOf(500));
        List<PQKey> recipients = new ArrayList<>();
        List<BigInteger> values = new ArrayList<>();
        if (totalBc(seller).compareTo(margin) < 0) { recipients.add(seller); values.add(margin); }
        if (totalBc(quote).compareTo(margin) < 0) { recipients.add(quote); values.add(margin); }
        fundBc(recipients, values);
        waitForConfirmedBc(seller);
        waitForConfirmedBc(quote);

        HashMap<String, Object> requestParam = new HashMap<>();
        Wallet sellerWallet = Wallet.fromKeys(networkParameters, seller, contextRoot);
        Wallet quoteWallet = Wallet.fromKeys(networkParameters, quote, contextRoot);
        log.info("Maker book: sell {} Nvidia @ {} USDT, buy @ {} USDT (raw {}/{}, scale {})",
                amount, mid, Math.max(0.01, mid - spread), sellRaw, buyRaw, scale);
        placeSell(sellerWallet, tokenId, quoteId, requestParam, 1, 1, amount, sellRaw);
        awaitSpendable(quoteWallet, quoteId, cost);
        placeBuy(quote, quoteWallet, tokenId, quoteId, amount, buyRaw, 1, 1);

        // The buy's order row can land a moment after submitTransaction
        // returns; poll the pair book instead of sampling once.
        assertTrue(waitFor(() -> ordersForPair(requestParam, tokenId, quoteId).size() >= 2, 30),
                "expected a resting sell and buy, found "
                        + ordersForPair(requestParam, tokenId, quoteId).size());
        log.info("Maker book open orders: {}", ordersForPair(requestParam, tokenId, quoteId).size());
    }

    private static long gcd(long a, long b) {
        while (b != 0) {
            long t = a % b;
            a = b;
            b = t;
        }
        return Math.abs(a);
    }

    /** Base value ± {@code pct}%, never below 1. */
    private static long jitter(long base, int pct) {
        if (pct <= 0)
            return base;
        long span = Math.max(1L, base * pct / 100);
        return Math.max(1L, base - span + (long) (Math.random() * (2 * span + 1)));
    }

    /** A fixed key (ML-DSA seed {@code seed}), so ids and issuers are stable across runs. */
    private static PQKey fixedKey(byte seed) {
        byte[] seedBytes = new byte[32];
        Arrays.fill(seedBytes, seed);
        return PQKey.fromMLDSA(seedBytes);
    }

    /** The CNY quote token's issuer (ML-DSA seed 0x05). */
    private static PQKey cnyKey() {
        return fixedKey(QUOTE_KEY_SEED);
    }

    /** The CNY quote token id (issuer pubkey), minted once and reused. */
    private static String cnyTokenPub() {
        return pqKeyHex(QUOTE_KEY_SEED);
    }

    /** Issuer of pair token {@code i} (fixed seed 0x06 + i). */
    private static PQKey pairKey(int i) {
        return fixedKey((byte) (PAIR_KEY_SEED_BASE + i));
    }

    /** Id of pair token {@code i} (issuer pubkey), minted once and reused. */
    private static String pairTokenId(int i) {
        return pqKeyHex((byte) (PAIR_KEY_SEED_BASE + i));
    }

    /**
     * Ensure the fixed order token exists on L1 and the issuer holds enough
     * CONFIRMED supply for this run's sells. Missing token → create it once
     * (name {@code name}); low balance → mint more of the SAME token id. No new
     * token per run.
     */
    private void ensureOrderToken(PQKey issuer, String tokenId, String name, long needed) throws Exception {
        createOrderTokenIfMissing(issuer, tokenId, name);
        ensureSupply(issuer, tokenId, name, needed);
    }

    /** Create the fixed order token once when it is missing on the order chain. */
    private void createOrderTokenIfMissing(PQKey issuer, String tokenId, String name) throws Exception {
        createOrderTokenIfMissing(issuer, tokenId, name, 0);
    }

    /**
     * Same as above with an explicit decimals value. The decimals of an
     * existing token are immutable (ServiceBaseCheck rejects a reissuance that
     * changes them), so reuse only when the on-chain value matches.
     */
    private void createOrderTokenIfMissing(PQKey issuer, String tokenId, String name, int decimals)
            throws Exception {
        createOrderTokenIfMissing(issuer, tokenId, name, decimals, wallet);
    }

    /**
     * Same as above, but the fee transaction is paid from {@code feeWallet}
     * instead of the shared default wallet. Tests that already hold a fresh
     * chain UTXO (e.g. a peg-in mint) use this to avoid re-spending a UTXO
     * consumed by an unconfirmed order/batch block.
     */
    private void createOrderTokenIfMissing(PQKey issuer, String tokenId, String name, int decimals,
            Wallet feeWallet) throws Exception {
        if (feeWallet == wallet)
            ensureL1WalletBig(Coin.FEE_DEFAULT.getValue().multiply(BigInteger.valueOf(500)));
        Token token = getToken(tokenId);
        if (token != null && !tokenIndexed(tokenId)) {
            // getTokenById also returns tokens whose creation block is only
            // queued in the multi-sign store. Such a token has no supply and is
            // not usable; re-creating the same id would only race the pending
            // block, so require a fresh seed instead.
            throw new IllegalStateException("Token " + name + " at " + tokenId
                    + " exists only in the token store but has no solid token-index block hash"
                    + " (pending/ghost token creation). Use a different seed (-Dorder.usdtSeed) or wait for"
                    + " the L1 node to confirm the pending token block.");
        }
        if (token == null) {
            Block block = createToken(issuer, name, decimals, "", "reusable order token",
                    ORDER_TOKEN_SUPPLY, true, null, TokenType.token.ordinal(), tokenId, feeWallet);
            assertNotNull(block, "createToken should return a block");
            // The issuer signed at createToken time; the PENDING multisign is
            // the domain key (walletKeys[0]), which is what makes the block solid.
            Block signed = wallet.multiSign(tokenId, wallet.walletKeys(null).get(0), aesKey);
            if (signed != null)
                log.info("Token {} multi-signed", tokenId);
            // A token is only usable once its creation block is solid enough
            // for the token index to carry a block hash. On the live order
            // chain this can take minutes; the old 60s wait raced it.
            for (int i = 0; i < 300; i++) {
                token = getToken(tokenId);
                if (token != null && tokenIndexed(tokenId))
                    break;
                Thread.sleep(2000);
            }
            assertNotNull(token, "Token " + tokenId + " should exist after creation");
            assertTrue(tokenIndexed(tokenId),
                    "Token " + tokenId + " has no solid token-index block hash after creation; "
                            + "the L1 order node has not attached the token-creation block");
            log.info("Order token {} created once (supply {}, decimals {})", name, ORDER_TOKEN_SUPPLY, decimals);
        } else {
            assertEquals(decimals, token.getDecimals(),
                    "Existing token " + name + " at " + tokenId + " has decimals " + token.getDecimals()
                            + ", expected " + decimals + "; choose a different seed");
            log.info("Reusing existing order token {} ({}, decimals {})", name, token.getTokenname(),
                    token.getDecimals());
        }
    }

    /** Make sure the issuer holds at least {@code needed} CONFIRMED units of the token. */
    private void ensureSupply(PQKey issuer, String tokenId, String name, long needed) throws Exception {
        ensureSupply(issuer, tokenId, name, needed, wallet);
    }

    /**
     * Same as above, but a reissuance fee is paid from {@code feeWallet}
     * (e.g. the BIG seller's fresh peg-in change).
     */
    private void ensureSupply(PQKey issuer, String tokenId, String name, long needed, Wallet feeWallet)
            throws Exception {
        BigInteger need = BigInteger.valueOf(needed);
        // Give a previous mint/confirmation a chance before minting again.
        BigInteger balance = tokenBalance(issuer, tokenId);
        for (int i = 0; i < 15 && balance.compareTo(need) < 0; i++) {
            Thread.sleep(2000);
            balance = tokenBalance(issuer, tokenId);
        }
        if (balance.compareTo(need) < 0) {
            BigInteger mint = need.add(ORDER_TOKEN_SUPPLY);
            Token existing = getToken(tokenId);
            // A reissuance must repeat the token's decimals exactly.
            int decimals = existing == null ? 0 : existing.getDecimals();
            log.info("Issuer holds {} of the {} tokens needed for this run - minting {} more of the same token",
                    balance, need, mint);
            createToken(issuer, name, decimals, "", "", mint, true, null,
                    TokenType.token.ordinal(), tokenId, feeWallet);
            wallet.multiSign(tokenId, wallet.walletKeys(null).get(0), aesKey);
        }
        boolean hasToken = false;
        for (int i = 0; i < 300; i++) {
            if (tokenBalance(issuer, tokenId).compareTo(need) >= 0) {
                hasToken = true;
                break;
            }
            Thread.sleep(2000);
        }
        assertTrue(hasToken, "Issuer should hold at least " + need + " confirmed " + name + " tokens");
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

    /** Confirmed balance of one specific token for a single key on L1. */
    private BigInteger tokenBalance(PQKey key, String tokenId) throws Exception {
        return tokenBalanceAt(contextRoot, key, tokenId);
    }

    /** Confirmed balance of one specific token for a single key on {@code url}. */
    private BigInteger tokenBalanceAt(String url, PQKey key, String tokenId) throws Exception {
        byte[] token = Utils.HEX.decode(tokenId);
        BigInteger sum = BigInteger.ZERO;
        for (UTXO u : balanceAt(url, key)) {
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

    /** Open orders of exactly the pair (tokenA, tokenB) in the current book. */
    private List<OrderRecord> ordersForPair(HashMap<String, Object> requestParam, String tokenA, String tokenB)
            throws Exception {
        byte[] resp = OkHttp3Util.post(l1Url + ReqCmd.getOrders.name(),
                Json.jsonmapper().writeValueAsString(requestParam).getBytes());
        return ordersForPair(Json.jsonmapper().readValue(resp, OrderdataResponse.class), tokenA, tokenB);
    }

    /**
     * Place one sell order, retrying until it is visible in the order book.
     * The retry is safe: an {@link InsufficientMoneyException} before
     * {@code submitOrder} means nothing was sent, and if the sell itself went
     * through while only its fee tx failed, the order count grows and we stop.
     */
    private void placeSell(Wallet issuerWallet, String tokenId, String baseToken,
            HashMap<String, Object> requestParam, int idx, int total, long amount, long price) throws Exception {
        final int stale = ordersForPair(requestParam, tokenId, baseToken).size();
        for (int attempt = 1; attempt <= 5; attempt++) {
            awaitSpendable(issuerWallet, tokenId, BigInteger.valueOf(amount));
            // A late confirmation from an earlier attempt may already be open:
            // never submit a second sell for the same order - the single buy
            // would fill the first one and leave the duplicate resting.
            if (ordersForPair(requestParam, tokenId, baseToken).size() > stale)
                return;
            log.info("Sell {}/{}: {} {} for {} @ price {} (open={}, stale={}, attempt {})",
                    idx, total, amount, tokenId, baseToken, price,
                    ordersForPair(requestParam, tokenId, baseToken).size(), stale, attempt);
            try {
                Transaction sellTx = issuerWallet.sellOrder(aesKey, tokenId, price, amount, null, null,
                        baseToken, true);
                log.info("Sell {}/{} submitted: tx {}", idx, total, sellTx.getHash());
            } catch (InsufficientMoneyException e) {
                log.warn("Sell {}/{} rejected on attempt {}: {}", idx, total, attempt, e.toString());
            }
            if (waitFor(() -> ordersForPair(requestParam, tokenId, baseToken).size() > stale, 60))
                return;
        }
        throw new AssertionError("Sell order " + idx + "/" + total + " never showed up in the order book");
    }

    /**
     * Wait until the wallet can actually fund an order: a spendable
     * (confirmed, not spend-pending) UTXO of {@code needed} of {@code tokenId}
     * plus a BC UTXO for the order fee. Mirrors the candidates
     * {@code sellOrder}/{@code buyOrder} will pick from.
     */
    private void awaitSpendable(Wallet w, String tokenId, BigInteger needed) throws Exception {
        // A BIG offer pays the order fee from the same BIG UTXO it sells; every
        // other offer needs a separate BC UTXO for the fee transaction.
        boolean bigOffer = NetworkParameters.BIGTANGLE_TOKENID_STRING.equals(tokenId);
        BigInteger tokenNeed = bigOffer ? needed.add(Coin.FEE_DEFAULT.getValue()) : needed;
        for (int i = 0; i < 90; i++) {
            BigInteger tokens = BigInteger.ZERO;
            BigInteger bc = BigInteger.ZERO;
            for (FreeStandingTransactionOutput candidate : w.calculateAllSpendCandidates(null, false)) {
                if (tokenId.equals(candidate.getUTXO().getTokenId()))
                    tokens = tokens.add(candidate.getValue().getValue());
                else if (Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, candidate.getUTXO().getTokenidBuf()))
                    bc = bc.add(candidate.getValue().getValue());
            }
            if (tokens.compareTo(tokenNeed) >= 0
                    && (bigOffer || bc.compareTo(Coin.FEE_DEFAULT.getValue()) >= 0))
                return;
            Thread.sleep(2000);
        }
        log.warn("awaitSpendable: wallet still lacks a spendable {} ({}{}) / BC UTXO", tokenId, needed,
                bigOffer ? " + fee" : "");
    }

    /**
     * Submit one buy order, retrying while the buyer UTXO is not spendable yet.
     * Safe to retry: {@code buyOrder} only submits after the inputs were
     * selected, so an {@link InsufficientMoneyException} means nothing was sent.
     * Whether the orders really became orders is checked once for the whole buy
     * side by the caller — a per-buy check would be fooled by a sibling buy
     * appearing first.
     */
    private void placeBuy(PQKey buyerKey, Wallet buyerWallet, String tokenId, String baseToken, long amount,
            long price, int idx, int total) throws Exception {
        for (int attempt = 1; attempt <= 60; attempt++) {
            try {
                Transaction buyTx = buyerWallet.buyOrder(aesKey, tokenId, price, amount, null, null,
                        baseToken, false);
                log.info("Buy {}/{}: {} {} for {} @ price {} submitted: tx {} (buyer {})",
                        idx, total, amount, tokenId, baseToken, price, buyTx.getHash(),
                        buyerKey.toAddress(networkParameters).toHex());
                return;
            } catch (InsufficientMoneyException e) {
                log.warn("Buy {}/{} rejected on attempt {}: {}", idx, total, attempt, e.toString());
                Thread.sleep(2000);
            }
        }
        throw new AssertionError("Buy " + idx + "/" + total + " was never accepted (buyer out of " + baseToken + ")");
    }

    /** Open BUY orders of exactly this pair (the sells are counted separately). */
    private int buyOrders(HashMap<String, Object> requestParam, String tokenId, String baseToken) throws Exception {
        int count = 0;
        for (OrderRecord order : ordersForPair(requestParam, tokenId, baseToken)) {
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
        ensureL1WalletBig(sendTotal);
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

    /**
     * Open orders of exactly the pair (tokenA, tokenB) - either orientation
     * (offer/target) - on the shared, long-lived chain. Filtering by BOTH ids
     * is what keeps another pair's resting order out of this test's assertions.
     */
    private static List<OrderRecord> ordersForPair(OrderdataResponse resp, String tokenA, String tokenB) {
        List<OrderRecord> out = new ArrayList<>();
        if (resp == null || resp.getAllOrdersSorted() == null)
            return out;
        for (OrderRecord o : resp.getAllOrdersSorted()) {
            String offer = o.getOfferTokenid();
            String target = o.getTargetTokenid();
            if ((tokenA.equals(offer) && tokenB.equals(target)) || (tokenB.equals(offer) && tokenA.equals(target)))
                out.add(o);
        }
        return out;
    }

    /**
     * Fund several keys with BC: one split transaction so a single confirmation
     * covers all of them, falling back to one {@link RemoteTestBase#payBigTo}
     * per wallet when the server rejects the multi-output tx.
     */
    private void fundBc(List<PQKey> recipients, List<BigInteger> values) {
        if (recipients.isEmpty())
            return;
        try {
            payBigSplit(recipients, values);
        } catch (Exception e) {
            log.warn("split funding failed ({}), falling back to one pay per wallet", e.toString());
            for (int i = 0; i < recipients.size(); i++) {
                try {
                    payBigTo(recipients.get(i), values.get(i), null);
                } catch (Exception inner) {
                    log.warn("payBigTo {} failed: {}", i + 1, inner.toString());
                }
            }
        }
    }

    private Token getToken(String idcom) throws Exception {
        try {
            return wallet.checkTokenId(idcom);
        } catch (Exception e) {
            return null;
        }
    }

    /** Token metadata from an explicit chain (L0 vs L1). */
    private Token getTokenAt(String url, String idcom) throws Exception {
        try {
            return Wallet.fromKeys(networkParameters, fixedKey((byte) 0x01), url).checkTokenId(idcom);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * True once the token index carries the creation block hash. getTokenById
     * alone is not enough: it also exposes tokens whose creation block is still
     * only queued for multi-sign and which therefore have no spendable supply.
     */
    private boolean tokenIndexed(String tokenId) throws Exception {
        return tokenIndexedAt(wallet, tokenId);
    }

    private boolean tokenIndexedAt(Wallet w, String tokenId) throws Exception {
        TokenIndexResponse index = w.getServerCalTokenIndex(tokenId);
        return index != null && index.getBlockhash() != null;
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
