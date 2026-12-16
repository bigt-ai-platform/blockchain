package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.response.GetBlockListResponse;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;
import net.bigtai.utils.Json;

/**
 * Phase 1 regression: sync must prove a response is the requested block and has
 * a valid header before admission, and a peer's chain identity is tri-state.
 */
class SyncFetchVerificationTest {

    private final NetworkParameters params = new TestParams();

    private Block plainBlock(String tag) {
        Block b = Block.setBlock7(params, Sha256Hash.of(("prev-" + tag).getBytes()),
                Sha256Hash.of(("branch-" + tag).getBytes()),
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        return b;
    }

    private static String hex(byte[] bytes) {
        return Utils.HEX.encode(bytes);
    }

    private SyncBlockService service(String peer, BlockStoreService blockgraph) {
        SyncBlockService service = new SyncBlockService();
        service.networkParameters = params;
        service.blockgraph = blockgraph;
        RequesterSeedDiscovery discovery = mock(RequesterSeedDiscovery.class);
        when(discovery.getRequesters()).thenReturn(List.of(peer));
        service.requesterSeedDiscovery = discovery;
        StoreService storeService = mock(StoreService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        try {
            when(storeService.getStore()).thenReturn(store);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        set(service, "storeService", storeService);
        return service;
    }

    private HttpServer server(int status, byte[] body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> write(exchange, status, body));
        server.start();
        return server;
    }

    private static void write(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getRequestBody().readAllBytes();
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static String blockResponse(Block block) throws Exception {
        return Json.jsonmapper().writeValueAsString(
                Map.of("dataHex", hex(block.bitcoinSerialize())));
    }

    @Test
    void directFetchRejectsAValidButDifferentBlockWithoutStoringIt() throws Exception {
        Block requested = plainBlock("requested");
        Block different = plainBlock("different");
        HttpServer peer = server(200, blockResponse(different).getBytes(StandardCharsets.UTF_8));
        try {
            String url = "http://127.0.0.1:" + peer.getAddress().getPort();
            BlockStoreService blockgraph = mock(BlockStoreService.class);
            SyncBlockService service = service(url, blockgraph);
            BlockStoreInterface store = mock(BlockStoreInterface.class);

            SyncBlockService.BadPeerResponseException failure = assertThrows(
                    SyncBlockService.BadPeerResponseException.class,
                    () -> service.requestBlock(requested.getHash(), store));
            assertTrue(failure.getMessage().contains("bad peer response"),
                    failure.getMessage());
            verify(blockgraph, never()).addFromSync(any(), anyBoolean(), any());
        } finally {
            peer.stop(0);
        }
    }

    @Test
    void directFetchAcceptsTheMatchingHeaderValidBlock() throws Exception {
        Block requested = plainBlock("matched");
        HttpServer peer = server(200, blockResponse(requested).getBytes(StandardCharsets.UTF_8));
        try {
            String url = "http://127.0.0.1:" + peer.getAddress().getPort();
            BlockStoreService blockgraph = mock(BlockStoreService.class);
            SyncBlockService service = service(url, blockgraph);
            BlockStoreInterface store = mock(BlockStoreInterface.class);

            byte[] returned = service.requestBlock(requested.getHash(), store);
            assertEquals(requested.getHash(),
                    params.getDefaultSerializer().makeBlock(returned).getHash());
            verify(blockgraph).addFromSync(any(Block.class), anyBoolean(), any());
        } finally {
            peer.stop(0);
        }
    }

    @Test
    void directFetchRejectsAnInvalidHeaderEvenWhenTheHashMatches() throws Exception {
        Block bad = plainBlock("future");
        bad.setTime(System.currentTimeMillis() / 1000L + 10 * 60 * 60L);
        HttpServer peer = server(200, blockResponse(bad).getBytes(StandardCharsets.UTF_8));
        try {
            String url = "http://127.0.0.1:" + peer.getAddress().getPort();
            BlockStoreService blockgraph = mock(BlockStoreService.class);
            SyncBlockService service = service(url, blockgraph);
            BlockStoreInterface store = mock(BlockStoreInterface.class);

            assertThrows(SyncBlockService.BadPeerResponseException.class,
                    () -> service.requestBlock(bad.getHash(), store));
            verify(blockgraph, never()).addFromSync(any(), anyBoolean(), any());
        } finally {
            peer.stop(0);
        }
    }

    @Test
    void batchFetchUsesTheSameIdentityAndHeaderGate() throws Exception {
        Block requested = plainBlock("batch-requested");
        Block different = plainBlock("batch-different");
        byte[] body = Json.jsonmapper().writeValueAsBytes(
                GetBlockListResponse.create(List.of(different.bitcoinSerialize())));
        HttpServer peer = server(200, body);
        try {
            String url = "http://127.0.0.1:" + peer.getAddress().getPort();
            BlockStoreService blockgraph = mock(BlockStoreService.class);
            SyncBlockService service = service(url, blockgraph);
            BlockStoreInterface store = mock(BlockStoreInterface.class);
            Method batch = SyncBlockService.class.getDeclaredMethod("requestBlocksByHashes",
                    Set.class, BlockStoreInterface.class);
            batch.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<Sha256Hash, Block> fetched = (Map<Sha256Hash, Block>) batch.invoke(service,
                    Set.of(requested.getHash()), store);
            assertTrue(fetched.isEmpty(), "mismatched batch block must not be accepted");
            verify(blockgraph, never()).addFromSync(any(), anyBoolean(), any());
        } finally {
            peer.stop(0);
        }
    }

    @Test
    void directFetchTreatsEmptyOrMissingPayloadAsBadPeerResponse() throws Exception {
        Block requested = plainBlock("empty-payload");
        for (byte[] body : List.of(
                new byte[0],
                "{}".getBytes(StandardCharsets.UTF_8),
                "{\"dataHex\":\"\"}".getBytes(StandardCharsets.UTF_8))) {
            HttpServer peer = server(200, body);
            try {
                String url = "http://127.0.0.1:" + peer.getAddress().getPort();
                BlockStoreService blockgraph = mock(BlockStoreService.class);
                SyncBlockService service = service(url, blockgraph);
                BlockStoreInterface store = mock(BlockStoreInterface.class);
                assertThrows(SyncBlockService.BadPeerResponseException.class,
                        () -> service.requestBlock(requested.getHash(), store),
                        "malformed/empty payload must not look like block absence");
                verify(blockgraph, never()).addFromSync(any(), anyBoolean(), any());
            } finally {
                peer.stop(0);
            }
        }
    }

    @Test
    void notFoundClassificationUsesTypedCodesNotUrlOrMessageText() throws Exception {
        Block requested = plainBlock("typed-error");
        byte[] serverError = "{\"errorcode\":500,\"message\":\"block not found 404\"}"
                .getBytes(StandardCharsets.UTF_8);
        HttpServer peer = server(500, serverError);
        try {
            // URL itself contains 404; only the typed HTTP status matters.
            String url = "http://127.0.0.1:" + peer.getAddress().getPort() + "/404";
            BlockStoreService blockgraph = mock(BlockStoreService.class);
            SyncBlockService service = service(url, blockgraph);
            BlockStoreInterface store = mock(BlockStoreInterface.class);

            assertThrows(SyncBlockService.BadPeerResponseException.class,
                    () -> service.requestBlock(requested.getHash(), store),
                    "a 500 with 'block not found' text is a bad peer response, not absence");
            assertEquals(SyncBlockService.ChainIdentity.UNKNOWN,
                    service.remoteChainIdentity(url),
                    "a 500 from a URL containing 404 must not be cached as a different chain");
            assertEquals(SyncBlockService.ChainIdentity.UNKNOWN,
                    service.remoteChainIdentity(url));
            verify(blockgraph, never()).addFromSync(any(), anyBoolean(), any());
        } finally {
            peer.stop(0);
        }

        HttpServer jsonError = server(200, serverError);
        try {
            String url = "http://127.0.0.1:" + jsonError.getAddress().getPort();
            SyncBlockService service = service(url, mock(BlockStoreService.class));
            assertThrows(SyncBlockService.BadPeerResponseException.class,
                    () -> service.requestBlock(requested.getHash(), mock(BlockStoreInterface.class)));
            assertEquals(SyncBlockService.ChainIdentity.UNKNOWN,
                    service.remoteChainIdentity(url));
        } finally {
            jsonError.stop(0);
        }

        // A typed 404 remains "not found": null block, and DIFFERENT chain.
        HttpServer explicit404 = server(200,
                "{\"errorcode\":404,\"message\":\"block not found\"}".getBytes(StandardCharsets.UTF_8));
        try {
            String url = "http://127.0.0.1:" + explicit404.getAddress().getPort();
            SyncBlockService service = service(url, mock(BlockStoreService.class));
            assertNull(service.requestBlock(requested.getHash(), mock(BlockStoreInterface.class)));
            assertEquals(SyncBlockService.ChainIdentity.DIFFERENT,
                    service.remoteChainIdentity(url));
        } finally {
            explicit404.stop(0);
        }
    }

    @Test
    void chainIdentityIsTriStateAndOnlyValidatedGenesisIsSame() throws Exception {
        Block ourGenesis = UtilGeneseBlock.createGenesis(params);
        Block wrongGenesis = plainBlock("other-chain");
        byte[] validGenesisJson = blockResponse(ourGenesis).getBytes(StandardCharsets.UTF_8);
        byte[] wrongGenesisJson = blockResponse(wrongGenesis).getBytes(StandardCharsets.UTF_8);

        // Valid our genesis => SAME (and cached).
        HttpServer same = server(200, validGenesisJson);
        try {
            SyncBlockService service = service("http://127.0.0.1:" + same.getAddress().getPort(),
                    mock(BlockStoreService.class));
            assertEquals(SyncBlockService.ChainIdentity.SAME,
                    service.remoteChainIdentity("http://127.0.0.1:" + same.getAddress().getPort()));
        } finally {
            same.stop(0);
        }

        // Valid different genesis => DIFFERENT.
        HttpServer different = server(200, wrongGenesisJson);
        try {
            String url = "http://127.0.0.1:" + different.getAddress().getPort();
            SyncBlockService service = service(url, mock(BlockStoreService.class));
            assertEquals(SyncBlockService.ChainIdentity.DIFFERENT,
                    service.remoteChainIdentity(url));
        } finally {
            different.stop(0);
        }

        // 5xx, garbage and malformed block bytes => UNKNOWN (not cached as SAME).
        for (HttpServer bad : List.of(
                server(500, "{\"errorcode\":500}".getBytes(StandardCharsets.UTF_8)),
                server(200, "not-json".getBytes(StandardCharsets.UTF_8)),
                server(200, "{\"dataHex\":\"deadbeef\"}".getBytes(StandardCharsets.UTF_8)))) {
            try {
                String url = "http://127.0.0.1:" + bad.getAddress().getPort();
                SyncBlockService service = service(url, mock(BlockStoreService.class));
                assertEquals(SyncBlockService.ChainIdentity.UNKNOWN,
                        service.remoteChainIdentity(url));
                // Unknown is deliberately not cached; a second probe still asks.
                assertEquals(SyncBlockService.ChainIdentity.UNKNOWN,
                        service.remoteChainIdentity(url));
            } finally {
                bad.stop(0);
            }
        }
    }

    private static void set(Object target, String name, Object value) {
        try {
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
