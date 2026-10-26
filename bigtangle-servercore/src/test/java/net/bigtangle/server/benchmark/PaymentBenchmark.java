package net.bigtangle.server.benchmark;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtangle.core.Address;
import net.bigtangle.core.Coin;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.UTXO;
import net.bigtangle.response.GetOutputsResponse;
import net.bigtangle.core.Utils;
import net.bigtangle.layer0.params.Layer0TestParams;
import net.bigtangle.params.MainNetParams;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.utils.Json;
import net.bigtangle.utils.OkHttp3Util;
import net.bigtangle.wallet.Wallet;

/**
 * PoS-era payment throughput benchmark (HTTP to a live {@code layer0-server}).
 *
 * <p>Each client needs one large UTXO. The old {@code /fundAddresses} faucet
 * has been removed, so the benchmark funds its clients by PAYING them from an
 * already-funded source wallet ({@code -Dbenchmark.sourceSeed}, default the
 * shared test key 0x01), then each client submits a batched multi-recipient
 * payment through the mempool ({@code Wallet.payToList} →
 * {@code /submitTransaction}).
 *
 * <p>Run (see {@code helper/fulltest/benchmark.sh}):
 * <pre>
 * mvn test-compile -pl bigtangle-servercore -q
 * mvn exec:java -pl bigtangle-servercore -Dexec.classpathScope=test \
 *   -Dexec.mainClass=net.bigtangle.server.benchmark.PaymentBenchmark \
 *   -Dexec.args="http://localhost:8081/" \
 *   -Dbenchmark.clients=30 -Dbenchmark.payments=2000
 * </pre>
 */
public class PaymentBenchmark {

    private static final Logger log = LoggerFactory.getLogger(PaymentBenchmark.class);

    public static void main(String[] args) throws Exception {
        String serverUrl = args.length > 0 ? args[0] : "http://localhost:8081/";
        int clients = Integer.parseInt(System.getProperty("benchmark.clients", "30"));
        int paymentsPerClient = Integer.parseInt(System.getProperty("benchmark.payments", "2000"));

        NetworkParameters params = "main".equals(System.getProperty("benchmark.net", "test"))
                ? MainNetParams.get() : new Layer0TestParams();
        log.info("Server: {}", serverUrl);

        List<PQKey> clientKeys = new ArrayList<>();
        for (int i = 0; i < clients; i++) {
            clientKeys.add(PQKey.createNew());
        }
        List<PQKey> recipients = new ArrayList<>();
        for (int i = 0; i < clients; i++) {
            recipients.add(PQKey.createNew());
        }

        // Pre-fund each client with one large UTXO to avoid per-payment UTXO
        // contention: paid from a funded source wallet (the faucet is gone),
        // then wait until every client output is confirmed and spendable.
        String apiUrl = serverUrl.endsWith("/") ? serverUrl : serverUrl + "/";
        long utxoValue = paymentsPerClient + Coin.FEE_DEFAULT.getValue().longValue() * 2;
        fundClients(apiUrl, params, clientKeys, utxoValue);
        awaitFundedClients(apiUrl, params, clientKeys, utxoValue, clients);
        log.info("Funding done");

        List<Wallet> wallets = new ArrayList<>();
        for (PQKey key : clientKeys) {
            wallets.add(Wallet.fromKeys(params, key, apiUrl));
        }

        AtomicInteger ok = new AtomicInteger(0);
        AtomicInteger fail = new AtomicInteger(0);
        AtomicLong totalNs = new AtomicLong(0);

        ExecutorService pool = Executors.newFixedThreadPool(clients);
        @SuppressWarnings("unchecked")
        CompletableFuture<Void>[] futures = new CompletableFuture[clients];

        long wallStart = System.nanoTime();
        for (int c = 0; c < clients; c++) {
            final int clientId = c;
            Wallet w = wallets.get(c);
            futures[c] = CompletableFuture.runAsync(() -> {
                try {
                    long start = System.nanoTime();
                    HashMap<String, BigInteger> pmt = new HashMap<>();
                    for (int p = 0; p < paymentsPerClient; p++) {
                        pmt.put(Address
                                .fromHash160(params, recipients.get((clientId + p) % clients).getPubKeyHash())
                                .toBase58(), BigInteger.ONE);
                    }
                    w.payToList(null, pmt, NetworkParameters.BIGTANGLE_TOKENID, "bench");
                    totalNs.addAndGet(System.nanoTime() - start);
                    ok.addAndGet(paymentsPerClient);
                } catch (Exception e) {
                    log.warn("client {} payment failed: {}", clientId, e.toString());
                    fail.addAndGet(paymentsPerClient);
                }
            }, pool);
        }
        CompletableFuture.allOf(futures).get(10, TimeUnit.MINUTES);
        pool.shutdownNow();

        long wallMs = (System.nanoTime() - wallStart) / 1_000_000;
        double tps = wallMs > 0 ? (double) ok.get() / wallMs * 1000 : 0;
        double avg = ok.get() > 0 ? (double) totalNs.get() / ok.get() / 1_000_000 : 0;

        log.info("");
        log.info("==============================================");
        log.info("Server:     {}", serverUrl);
        log.info("Clients:    {}", clients);
        log.info("Payments/client: {}", paymentsPerClient);
        log.info("Total:      {} payments (OK {}, fail {})",
                clients * paymentsPerClient, ok.get(), fail.get());
        log.info("Wall time:  {} ms", wallMs);
        log.info("Avg latency: {} ms", (long) avg);
        log.info("Throughput:  {} tx/s", (long) tps);
        log.info("==============================================");
        System.exit(ok.get() > 0 ? 0 : 1);
    }

    /** Poll until every client's funded output is confirmed (spending an unconfirmed one is rejected). */
    private static void awaitFundedClients(String base, NetworkParameters params, List<PQKey> clients,
            long amountSat, int expected) throws Exception {
        List<String> hashes = new ArrayList<>();
        for (PQKey k : clients) hashes.add(Utils.HEX.encode(k.getPubKeyHash()));
        long deadline = System.currentTimeMillis() + 10 * 60 * 1000L;
        int ready = 0;
        while (System.currentTimeMillis() < deadline) {
            ready = 0;
            byte[] resp = OkHttp3Util.postString(base + "getOutputs",
                    Json.jsonmapper().writeValueAsString(hashes));
            GetOutputsResponse gor = Json.jsonmapper().readValue(resp, GetOutputsResponse.class);
            Map<String, Boolean> seen = new HashMap<>();
            if (gor.getOutputs() != null) {
                for (UTXO u : gor.getOutputs()) {
                    if (u.isConfirmed() && u.getValue() != null
                            && u.getValue().getValue().longValue() == amountSat && u.getAddress() != null) {
                        seen.put(u.getAddress(), Boolean.TRUE);
                    }
                }
            }
            ready = seen.size();
            if (ready >= expected) return;
            log.info("  funded clients confirmed {}/{}", ready, expected);
            Thread.sleep(5000);
        }
        log.warn("only {}/{} client outputs confirmed before the benchmark started", ready, expected);
    }

    /** Confirmed, unspent BIG at the key, in satoshis. */
    private static long sourceBc(String base, NetworkParameters params, PQKey key) throws Exception {
        byte[] resp = OkHttp3Util.postString(base + "getOutputs",
                Json.jsonmapper().writeValueAsString(java.util.List.of(Utils.HEX.encode(key.getPubKeyHash()))));
        GetOutputsResponse gor = Json.jsonmapper().readValue(resp, GetOutputsResponse.class);
        long total = 0;
        if (gor.getOutputs() != null) {
            for (UTXO u : gor.getOutputs()) {
                if (u.getValue() != null && u.getValue().getTokenid() != null
                        && Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, u.getValue().getTokenid())) {
                    total += u.getValue().getValue().longValue();
                }
            }
        }
        return total;
    }

    /**
     * Fund each client with one UTXO by paying it from a funded source wallet.
     *
     * <p>The {@code /fundAddresses} faucet is gone and a deployed node cannot
     * mint coins for keys it has never seen, so the benchmark funds itself like
     * any client. Batched so one tx pays several clients; each batch waits for
     * the previous batch's change to confirm (the source has few UTXOs) and the
     * funded outputs must be CONFIRMED before a client spends one.
     */
    private static void fundClients(String base, NetworkParameters params, List<PQKey> clients, long amountSat)
            throws Exception {
        String seed = System.getProperty("benchmark.sourceSeed", "01".repeat(32));
        PQKey source = PQKey.fromPrivateKeyHex(seed);
        Wallet wallet = Wallet.fromKeys(params, source, base);
        long fee = Coin.FEE_DEFAULT.getValue().longValue();
        long need = amountSat * clients.size() + fee * 8;
        long deadline = System.currentTimeMillis() + 20 * 60 * 1000L;
        long have = sourceBc(base, params, source);
        while (have < need && System.currentTimeMillis() < deadline) {
            log.info("  waiting for the source wallet: {} / {} sat", have, need);
            Thread.sleep(5000);
            have = sourceBc(base, params, source);
        }
        if (have < need) {
            throw new IllegalStateException("source wallet " + Utils.HEX.encode(source.getPubKeyHash())
                    + " is underfunded: need " + need + " sat, has " + have
                    + " sat (-Dbenchmark.sourceSeed=<funded ML-DSA seed hex>)");
        }
        int batch = Math.max(1, Integer.getInteger("benchmark.fundBatch", 400));
        for (int from = 0; from < clients.size(); from += batch) {
            int to = Math.min(from + batch, clients.size());
            HashMap<String, BigInteger> pay = new LinkedHashMap<>();
            for (int i = from; i < to; i++) {
                pay.put(Address.fromHash160(params, clients.get(i).getPubKeyHash()).toBase58(),
                        BigInteger.valueOf(amountSat));
            }
            long chunkNeed = amountSat * pay.size() + fee;
            long chunkDeadline = System.currentTimeMillis() + 5 * 60 * 1000L;
            while (sourceBc(base, params, source) < chunkNeed && System.currentTimeMillis() < chunkDeadline) {
                Thread.sleep(3000);
            }
            wallet.payToList(null, pay, NetworkParameters.BIGTANGLE_TOKENID, "bench-fund");
            log.info("  funded clients {}-{} ({} x {} sat)", from, to - 1, pay.size(), amountSat);
            Thread.sleep(4000);
        }
    }
}