package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;

import net.bigtai.core.Utils;

import org.junit.jupiter.api.Test;

/**
 * Regression test for the light-client HTTP framing bug caught by the deployed
 * L0 + L1 bridge drill: the bridge binary endpoints answer with
 * {@code {"dataHex":"..."}} (BaseDispatcherController.outPointBinaryArray),
 * and feeding that envelope to BridgeProofBundle/BridgeLightClientUpdate.parse
 * failed silently. {@link BridgeHttp} must decode dataHex and fail over.
 */
class BridgeHttpTest {

    /** Minimal HTTP server that answers every request with one fixed body. */
    private static final class OneShotServer implements AutoCloseable {
        final ServerSocket socket;
        final AtomicInteger requests = new AtomicInteger();

        OneShotServer(String body) throws IOException {
            this(body, 0L);
        }

        OneShotServer(String body, long delayMillis) throws IOException {
            socket = new ServerSocket(0);
            Thread thread = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (Socket s = socket.accept()) {
                        requests.incrementAndGet();
                        BufferedReader in = new BufferedReader(
                                new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                        String line;
                        int contentLength = 0;
                        while ((line = in.readLine()) != null && !line.isEmpty()) {
                            if (line.toLowerCase().startsWith("content-length:")) {
                                contentLength = Integer.parseInt(line.split(":", 2)[1].trim());
                            }
                        }
                        for (int i = 0; i < contentLength; i++) {
                            if (in.read() < 0) {
                                break;
                            }
                        }
                        if (delayMillis > 0) {
                            try {
                                Thread.sleep(delayMillis);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
                        String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                + "Content-Length: " + payload.length + "\r\nConnection: close\r\n\r\n";
                        s.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
                        s.getOutputStream().write(payload);
                        s.getOutputStream().flush();
                    } catch (IOException ignored) {
                        // client closed or server shutting down
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        String base() {
            return "http://127.0.0.1:" + socket.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    @Test
    void decodesDataHexEnvelope() throws Exception {
        try (OneShotServer server = new OneShotServer("{\"dataHex\":\"deadbeef\"}")) {
            byte[] out = BridgeHttp.postBinary(List.of(server.base()), "getBridgeState",
                    Map.of("sourceChainId", "L0"));
            assertArrayEquals(new byte[] { (byte) 0xde, (byte) 0xad, (byte) 0xbe, (byte) 0xef }, out);
            assertEquals(1, server.requests.get());
        }
    }

    @Test
    void failsOverToNextEndpointWhenFirstErrors() throws Exception {
        try (OneShotServer bad = new OneShotServer("{\"errorcode\":404,\"message\":\"missing\"}");
                OneShotServer good = new OneShotServer("{\"dataHex\":\"00ff\"}")) {
            byte[] out = BridgeHttp.postBinary(List.of(bad.base(), good.base()), "getBridgeProof",
                    Map.of("fromEpoch", 0));
            assertArrayEquals(new byte[] { 0x00, (byte) 0xff }, out);
            assertTrue(bad.requests.get() >= 1);
            assertTrue(good.requests.get() >= 1);
        }
    }

    @Test
    void failsOverWhenFirstAnswersWithoutDataHex() throws Exception {
        try (OneShotServer empty = new OneShotServer("{\"result\":\"ok\"}");
                OneShotServer good = new OneShotServer("{\"dataHex\":\"cafe\"}")) {
            byte[] out = BridgeHttp.postBinary(List.of(empty.base(), good.base()), "getBridgeUpdate",
                    Map.of());
            assertArrayEquals(new byte[] { (byte) 0xca, (byte) 0xfe }, out);
        }
    }

    @Test
    void failsOverWhenFirstEndpointReturnsUsableButUnverifiedBytes() throws Exception {
        byte[] rejected = new byte[] { 0x01 };
        byte[] accepted = new byte[] { 0x02, 0x03 };
        try (OneShotServer bad = new OneShotServer("{\"dataHex\":\"01\"}");
                OneShotServer good = new OneShotServer("{\"dataHex\":\"0203\"}")) {
            byte[] out = BridgeHttp.postBinary(List.of(bad.base(), good.base()),
                    "getBridgeProof", Map.of(), reply -> java.util.Arrays.equals(reply, accepted));
            assertArrayEquals(accepted, out);
            assertTrue(bad.requests.get() >= 1, "first endpoint was tried");
            assertTrue(good.requests.get() >= 1, "a decodable but invalid reply must fail over");
            assertFalse(java.util.Arrays.equals(rejected, out));
        }
    }

    @Test
    void failsWhenEveryEndpointFails() throws Exception {
        try (OneShotServer bad = new OneShotServer("{\"errorcode\":500,\"message\":\"boom\"}")) {
            assertThrows(IOException.class, () -> BridgeHttp.postBinary(
                    List.of(bad.base()), "getBridgeUpdate", Map.of()));
        }
    }
    @Test
    void slowFirstEndpointDoesNotConsumeTheHonestEndpointTimeoutBudget() throws Exception {
        try (OneShotServer slow = new OneShotServer("{\"dataHex\":\"01\"}", 1_500L);
                OneShotServer good = new OneShotServer("{\"dataHex\":\"0203\"}")) {
            long start = System.nanoTime();
            byte[] out = BridgeHttp.postBinaryPerEndpoint(List.of(slow.base(), good.base()),
                    "getBridgeProof", Map.of(), null, 250L);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertArrayEquals(new byte[] { 0x02, 0x03 }, out,
                    "the honest second endpoint must still answer after the slow first one");
            assertTrue(slow.requests.get() >= 1, "the slow first endpoint was attempted");
            assertTrue(good.requests.get() >= 1, "the honest second endpoint was queried");
            assertTrue(elapsedMs < 1_400L,
                    "each endpoint has its own timeout instead of sharing one deadline: "
                            + elapsedMs + "ms");
        }
    }


    @Test
    void http429IsRetriedWithBackoffBeforeFailingOver() throws Exception {
        byte[] accepted = new byte[] { 0x0a, 0x0b };
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/getBridgeUpdate", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int call = calls.incrementAndGet();
            byte[] payload;
            int status;
            if (call <= BridgeHttp.MAX_RATE_LIMIT_RETRIES) {
                status = 429;
                payload = "{\"message\":\"rate-limited\"}".getBytes(StandardCharsets.UTF_8);
            } else {
                status = 200;
                payload = ("{\"dataHex\":\"" + Utils.HEX.encode(accepted) + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            byte[] out = BridgeHttp.postBinary(List.of(base), "getBridgeUpdate", Map.of(),
                    reply -> java.util.Arrays.equals(reply, accepted));
            assertArrayEquals(accepted, out,
                    "a 429 must be retried with backoff until the honest reply arrives");
            assertEquals(BridgeHttp.MAX_RATE_LIMIT_RETRIES + 1, calls.get(),
                    "retry count must stay bounded");
        } finally {
            server.stop(0);
        }
    }

}
