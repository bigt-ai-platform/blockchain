package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Regression tests for findings 1 and 3 (2026-12-25 bridge review):
 * burn exclusion must skip rows already settled locally, verify only rows
 * matching a waiting burn, cache verdicts, treat a failed proof fetch as
 * UNKNOWN (holding back only that burn) and isolate an unresolved burn after
 * bounded retries; each L0 endpoint also gets its own scan budget.
 */
class BurnAnchorVerdictRegressionTest {

    private static final String TOKEN_HEX =
            "abababababababababababababababababababababababababababababababab";
    private static final String VAULT_REF =
            "1111111111111111111111111111111111111111111111111111111111111111:0";

    private static final class FakeStore {
        final Map<Sha256Hash, Block> blocks = new LinkedHashMap<>();
        final Set<Sha256Hash> confirmed = new HashSet<>();
        final List<AnchorRecord> anchors = new ArrayList<>();

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "get":
                                return blocks.get(args[0]);
                            case "isBlockConfirmed":
                                return confirmed.contains(args[0]);
                            case "getBlocksInChainlengthInterval":
                                return new ArrayList<>(blocks.keySet());
                            case "getAllAnchors":
                                return new ArrayList<>(anchors);
                            default:
                                if (method.getReturnType() == boolean.class) {
                                    return false;
                                }
                                if (method.getReturnType() == long.class) {
                                    return -1L;
                                }
                                if (method.getReturnType() == int.class) {
                                    return 0;
                                }
                                return null;
                        }
                    });
        }
    }

    private static String recipient(TestParams params) {
        return Address.fromHash160(params, PQKey.createNew().getPubKeyHash()).toBase58();
    }

    private static Block burnBlock(TestParams params, String tag, String recipient,
            long amount) throws Exception {
        Block block = Block.setBlock7(params,
                Sha256Hash.of((tag + "-prev").getBytes()),
                Sha256Hash.of((tag + "-branch").getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        tx.setData(new BridgeBurnInfo(params.getChainId(), VAULT_REF, recipient, amount,
                TOKEN_HEX).toBytes());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static AnchorRecord claimRow(TestParams params, String chainId, Sha256Hash blockHash,
            String tag, long amount, String recipient, boolean confirmed) throws Exception {
        AnchorRecord record = new AnchorRecord(chainId,
                Sha256Hash.of((tag + "-head").getBytes()), 10L,
                Sha256Hash.of((tag + "-root").getBytes()), "sig", blockHash, confirmed);
        record.setBurnJson(AnchorBurnList.toJson(List.of(
                new LayerAnchor.AnchorBurn(VAULT_REF, recipient, amount, TOKEN_HEX))));
        return record;
    }

    private static TestParams lightClientParams() {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        byte[] pubkey = new byte[32];
        pubkey[0] = 1;
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(pubkey, BigInteger.ONE)));
        params.setBridgeBootstrapStates(Map.of(params.getChainId(),
                "0:" + Sha256Hash.of("l0-genesis".getBytes()) + ":"
                        + Utils.HEX.encode(set.toByteArray())));
        return params;
    }

    private static AnchorService service(TestParams params, AnchorConfiguration config)
            throws Exception {
        AnchorService service = new AnchorService();
        Field network = AnchorService.class.getDeclaredField("networkParameters");
        network.setAccessible(true);
        network.set(service, params);
        Field anchor = AnchorService.class.getDeclaredField("anchorConfiguration");
        anchor.setAccessible(true);
        anchor.set(service, config);
        return service;
    }

    private static List<LayerAnchor.AnchorBurn> collect(AnchorService service,
            BlockStoreInterface store) throws Exception {
        Method collect = AnchorService.class.getDeclaredMethod("collectConfirmedBurns",
                BlockStoreInterface.class, long.class);
        collect.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<LayerAnchor.AnchorBurn> burns =
                (List<LayerAnchor.AnchorBurn>) collect.invoke(service, store, 10L);
        return burns;
    }

    private static HttpServer server(String path, byte[] json, AtomicInteger requests)
            throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (requests != null) {
                requests.incrementAndGet();
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static String base(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void fiftySettledBurnAnchorsDoNotBlockTheNextBurn() throws Exception {
        TestParams params = lightClientParams();
        FakeStore fake = new FakeStore();
        List<AnchorRecord> l0Rows = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            String recipient = recipient(params);
            long amount = 1000L + i;
            Sha256Hash anchorBlock = Sha256Hash.of(("settled-anchor-" + i).getBytes());
            AnchorRecord local = claimRow(params, params.getChainId(), anchorBlock,
                    "settled-" + i, amount, recipient, true);
            fake.anchors.add(local);
            l0Rows.add(local);
        }
        String newRecipient = recipient(params);
        Block newBurn = burnBlock(params, "new-burn", newRecipient, 5000L);
        fake.blocks.put(newBurn.getHash(), newBurn);
        fake.confirmed.add(newBurn.getHash());

        AtomicInteger proofRequests = new AtomicInteger();
        byte[] anchorsJson = Json.jsonmapper().writeValueAsBytes(l0Rows);
        HttpServer l0 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        l0.createContext("/" + ReqCmd.getAnchors.name(), exchange -> respond(exchange, anchorsJson));
        l0.createContext("/" + ReqCmd.getBridgeProof.name(), exchange -> {
            proofRequests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        l0.start();
        try {
            AnchorConfiguration config = new AnchorConfiguration();
            config.setL0Urls(List.of(base(l0)));
            AnchorService service = service(params, config);

            List<LayerAnchor.AnchorBurn> burns = collect(service, fake.proxy());

            assertEquals(1, burns.size(), "only the new burn must be anchored");
            assertEquals(5000L, burns.get(0).getAmount());
            assertEquals(newRecipient, burns.get(0).getRecipient());
            assertEquals(0, proofRequests.get(),
                    "rows already settled locally (and unrelated rows) must not be re-verified");
        } finally {
            l0.stop(0);
        }
    }

    @Test
    void nineFakeConfirmedRowsFromOneEndpointDoNotExhaustVerificationInEitherOrder()
            throws Exception {
        TestParams params = lightClientParams();
        List<AnchorRecord> fakeRows = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            fakeRows.add(claimRow(params, params.getChainId(),
                    Sha256Hash.of(("fake-anchor-" + i).getBytes()), "fake-" + i,
                    7000L + i, recipient(params), true));
        }
        byte[] fakeJson = Json.jsonmapper().writeValueAsBytes(fakeRows);
        byte[] emptyJson = Json.jsonmapper().writeValueAsBytes(List.of());
        HttpServer fake = server("/" + ReqCmd.getAnchors.name(), fakeJson, null);
        HttpServer honest = server("/" + ReqCmd.getAnchors.name(), emptyJson, null);
        try {
            for (List<String> urls : List.of(
                    List.of(base(fake), base(honest)),
                    List.of(base(honest), base(fake)))) {
                FakeStore store = new FakeStore();
                String recipient = recipient(params);
                Block burn = burnBlock(params, "honest-burn", recipient, 4321L);
                store.blocks.put(burn.getHash(), burn);
                store.confirmed.add(burn.getHash());
                AnchorConfiguration config = new AnchorConfiguration();
                config.setL0Urls(urls);
                AnchorService service = service(params, config);

                List<LayerAnchor.AnchorBurn> burns = collect(service, store.proxy());

                assertEquals(1, burns.size(),
                        "nine unrelated fake burn rows must not exhaust the verification budget "
                                + "or hide the honest burn (order " + urls + ")");
                assertEquals(4321L, burns.get(0).getAmount());
            }
        } finally {
            fake.stop(0);
            honest.stop(0);
        }
    }

    @Test
    void proofTimeoutReturnsUnknownAndHoldsBackOnlyTheAffectedBurn() throws Exception {
        TestParams params = lightClientParams();
        FakeStore fake = new FakeStore();
        String recipient1 = recipient(params);
        String recipient2 = recipient(params);
        Block burn1 = burnBlock(params, "unknown-burn", recipient1, 1001L);
        Block burn2 = burnBlock(params, "honest-other", recipient2, 2002L);
        fake.blocks.put(burn1.getHash(), burn1);
        fake.blocks.put(burn2.getHash(), burn2);
        fake.confirmed.add(burn1.getHash());
        fake.confirmed.add(burn2.getHash());

        Sha256Hash claimedBlock = Sha256Hash.of("claimed-anchor".getBytes());
        AnchorRecord claim = claimRow(params, params.getChainId(), claimedBlock, "claim",
                1001L, recipient1, true);
        byte[] anchorsJson = Json.jsonmapper().writeValueAsBytes(List.of(claim));
        AtomicInteger proofRequests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/" + ReqCmd.getAnchors.name(), exchange -> respond(exchange,
                anchorsJson));
        server.createContext("/" + ReqCmd.getBridgeProof.name(), exchange -> {
            exchange.getRequestBody().readAllBytes();
            int request = proofRequests.incrementAndGet();
            try {
                if (request == 1) {
                    // Longer than the bounded per-endpoint proof timeout (3s).
                    Thread.sleep(4_000L);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            try {
                exchange.sendResponseHeaders(404, -1);
            } catch (Exception ignored) {
                // client already timed out
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            AnchorConfiguration config = new AnchorConfiguration();
            config.setL0Urls(List.of(base(server)));
            AnchorService service = service(params, config);

            L0AnchorVerdict verdict = service.verifyL0AnchorRecord(claim,
                    List.of(base(server)), fake.proxy());
            assertEquals(L0AnchorVerdict.UNKNOWN, verdict,
                    "a timed-out proof fetch must be UNKNOWN, not DISPROVED");

            List<LayerAnchor.AnchorBurn> burns = collect(service, fake.proxy());
            assertEquals(1, burns.size(),
                    "only the UNKNOWN burn is held back; the other burn still anchors");
            assertEquals(2002L, burns.get(0).getAmount());
            assertTrue(proofRequests.get() >= 1);
            assertNotNull(claimedBlock);
        } finally {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, byte[] json) throws java.io.IOException {
        exchange.getRequestBody().readAllBytes();
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, json.length);
        exchange.getResponseBody().write(json);
        exchange.close();
    }
}
