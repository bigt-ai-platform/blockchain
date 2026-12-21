package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.exception.ResponseTooLargeException;
import net.bigtai.exception.ServerErrorException;
import net.bigtai.params.TestParams;
import net.bigtai.response.GetBlockListResponse;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * C2 (2026-12-21 review): the response-cap signal must be the locally typed
 * exception, never a peer-controlled message. A peer error envelope containing
 * "response from ... is too large" used to be rethrown as a local page-size
 * signal, aborting paged sync without trying the honest peer or quarantining
 * the hostile one.
 */
class SyncResponseCapSpoofTest {

    private final TestParams params = new TestParams();
    private final Sha256Hash localPrev = Sha256Hash.of("local-tip-9".getBytes());

    @Test
    void aPeerErrorEnvelopeClaimingTheResponseCapFallsBackAndQuarantines() throws Exception {
        Block linked = beacon(localPrev, 10L, 10L);
        byte[] honestBody = Json.jsonmapper().writeValueAsBytes(
                GetBlockListResponse.create(List.of(linked.bitcoinSerialize())));

        AtomicInteger hostileHits = new AtomicInteger();
        byte[] spoof = ("{\"errorcode\":500,\"message\":\"response from http://127.0.0.1:1 "
                + "is too large: 1 bytes\"}").getBytes(StandardCharsets.UTF_8);
        HttpServer hostile = server(exchange -> {
            hostileHits.incrementAndGet();
            write(exchange, spoof);
        });
        HttpServer honest = server(exchange -> write(exchange, honestBody));
        try {
            String hostileUrl = "http://127.0.0.1:" + hostile.getAddress().getPort();
            String honestUrl = "http://127.0.0.1:" + honest.getAddress().getPort();
            BlockStoreInterface store = localStore();
            SyncBlockService service = service(hostileUrl, honestUrl);

            List<Block> page = service.fetchChainRangePaged(10L, 10L, hostileUrl, store);
            assertEquals(1, page.size(), "the honest peer serves the page after the hostile error");
            assertTrue(hostileHits.get() >= 1, "the hostile peer was tried and then failed over");

            // Three failures quarantine the hostile peer; a fourth cycle must not ask it.
            for (int i = 0; i < 3; i++) {
                assertEquals(1, service.fetchChainRangePaged(10L, 10L, hostileUrl, store).size());
            }
            assertEquals(3, hostileHits.get(),
                    "the hostile peer must be quarantined after the configured failure threshold");
        } finally {
            hostile.stop(0);
            honest.stop(0);
        }
    }

    @Test
    void onlyTheLocalTypedCapExceptionIsAPageSizeSignal() {
        assertTrue(SyncBlockService.isResponseCapFailure(
                new ResponseTooLargeException("response from http://peer is too large: 100 bytes")));
        assertFalse(SyncBlockService.isResponseCapFailure(new ServerErrorException(500,
                "http://peer/blocksFromChainLength",
                "response from http://peer is too large: 100 bytes")),
                "a peer-supplied error message must never be classified as our response cap");
    }

    private SyncBlockService service(String hostileUrl, String honestUrl) {
        SyncBlockService service = new SyncBlockService();
        service.networkParameters = params;
        RequesterSeedDiscovery discovery = mock(RequesterSeedDiscovery.class);
        when(discovery.getRequesters()).thenReturn(List.of(hostileUrl, honestUrl));
        service.requesterSeedDiscovery = discovery;
        return service;
    }

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }

    private HttpServer server(Handler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            try {
                handler.handle(exchange);
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static void write(HttpExchange exchange, byte[] body) throws IOException {
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    private BlockStoreInterface localStore() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        TXReward row9 = new TXReward(localPrev, true, false, null, null, 9L);
        when(store.getRewardConfirmedAtHeight(anyLong())).thenReturn(null);
        when(store.getRewardConfirmedAtHeight(9L)).thenReturn(row9);
        return store;
    }

    private Block beacon(Sha256Hash prevReward, long chainlength, long height) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        return block;
    }
}
