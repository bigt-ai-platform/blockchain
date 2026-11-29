package net.bigtai.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

/**
 * End-to-end sender test against a loopback HTTP server: headers, body bytes,
 * HMAC, status handling and retry classification.
 */
public class WebhookSenderTest {

    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    public void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    public void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    public void deliversSignedPayload() throws Exception {
        AtomicReference<String> receivedBody = new AtomicReference<>();
        AtomicReference<String> receivedSignature = new AtomicReference<>();
        AtomicReference<String> receivedEventId = new AtomicReference<>();
        server.createContext("/hook", exchange -> {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            receivedBody.set(new String(raw, StandardCharsets.UTF_8));
            receivedSignature.set(exchange.getRequestHeaders().getFirst("X-Bigtangle-Signature"));
            receivedEventId.set(exchange.getRequestHeaders().getFirst("X-Bigtangle-Event-Id"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        WebhookSigner signer = new WebhookSigner("master");
        WebhookSender sender = new WebhookSender(props(), new SsrfGuard(true, true), signer);
        String secret = signer.deriveSecret("sub_test");
        byte[] payload = "{\"hello\":\"world\"}".getBytes(StandardCharsets.UTF_8);

        WebhookSender.Result result = sender.send(baseUrl + "/hook", secret, "evt_1", "L0", 1, payload);

        assertTrue(result.delivered());
        assertEquals("{\"hello\":\"world\"}", receivedBody.get());
        assertEquals("evt_1", receivedEventId.get());
        long timestamp = timestampOf(receivedSignature.get());
        assertTrue(WebhookSigner.verify(secret, receivedSignature.get(), timestamp, payload, 300, timestamp));
    }

    @Test
    public void deliversUnsignedPayloadWhenSigningDisabled() throws Exception {
        AtomicReference<String> receivedBody = new AtomicReference<>();
        AtomicReference<String> receivedSignature = new AtomicReference<>();
        server.createContext("/unsigned", exchange -> {
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            receivedSignature.set(exchange.getRequestHeaders().getFirst("X-Bigtangle-Signature"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        WebhookSigner signer = new WebhookSigner("");
        WebhookSender sender = new WebhookSender(props(), new SsrfGuard(true, true), signer);
        byte[] payload = "{\"hello\":\"world\"}".getBytes(StandardCharsets.UTF_8);

        WebhookSender.Result result = sender.send(baseUrl + "/unsigned", null, "evt_u", "L0", 1, payload);

        assertTrue(result.delivered());
        assertEquals("{\"hello\":\"world\"}", receivedBody.get());
        assertNull(receivedSignature.get(), "unsigned mode must not emit a signature header");
    }

    @Test
    public void classifiesRetryableAndPermanentFailures() {
        server.createContext("/retry", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.createContext("/bad", exchange -> {
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
        });

        WebhookSigner signer = new WebhookSigner("master");
        WebhookSender sender = new WebhookSender(props(), new SsrfGuard(true, true), signer);
        String secret = signer.deriveSecret("sub_test");
        byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);

        WebhookSender.Result retry = sender.send(baseUrl + "/retry", secret, "evt_r", "L0", 1, payload);
        assertFalse(retry.delivered());
        assertTrue(retry.retryable());
        assertEquals(500, retry.statusCode());

        WebhookSender.Result bad = sender.send(baseUrl + "/bad", secret, "evt_b", "L0", 1, payload);
        assertFalse(bad.delivered());
        assertFalse(bad.retryable());
        assertEquals(400, bad.statusCode());
    }

    @Test
    public void rejectsPrivateDestinationWhenNotExplicitlyAllowed() {
        WebhookSigner signer = new WebhookSigner("master");
        WebhookSender sender = new WebhookSender(props(), new SsrfGuard(true, false), signer);
        WebhookSender.Result result = sender.send(baseUrl + "/hook", signer.deriveSecret("sub_test"),
                "evt_x", "L0", 1, "{}".getBytes(StandardCharsets.UTF_8));
        assertFalse(result.delivered());
        assertFalse(result.retryable(), "an SSRF rejection is permanent");
    }

    private static NotifyProperties props() {
        NotifyProperties props = new NotifyProperties();
        props.setAllowHttpCallbacks(true);
        props.setAllowPrivateNetworks(true);
        props.setConnectTimeoutMs(2000);
        props.setReadTimeoutMs(2000);
        return props;
    }

    private static long timestampOf(String header) {
        int start = header.indexOf("t=") + 2;
        int end = header.indexOf(',');
        return Long.parseLong(header.substring(start, end));
    }
}
