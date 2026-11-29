package net.bigtai.notify;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Delivers one callback, signed when {@code notify.require-signature=true}.
 *
 * <p>Deliberately does NOT reuse {@code OkHttp3Util}: that client installs a
 * trust-all {@code X509TrustManager} and a permissive hostname verifier, which
 * would make every payment callback MITM-able. This client keeps the default
 * trust store, disables redirects, bounds every timeout, and validates the
 * destination with {@link SsrfGuard} both before the call and at connect time.
 *
 * <p>The response body is never parsed or trusted; only the status code drives
 * retry policy.
 */
public class WebhookSender {

    private static final Logger log = LoggerFactory.getLogger(WebhookSender.class);
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient client;
    private final SsrfGuard ssrf;
    private final WebhookSigner signer;
    private final NotifyProperties props;

    public WebhookSender(NotifyProperties props, SsrfGuard ssrf, WebhookSigner signer) {
        this.props = props;
        this.ssrf = ssrf;
        this.signer = signer;
        long connect = Math.max(500, props.getConnectTimeoutMs());
        long read = Math.max(500, props.getReadTimeoutMs());
        this.client = new OkHttpClient.Builder()
                .connectTimeout(connect, TimeUnit.MILLISECONDS)
                .readTimeout(read, TimeUnit.MILLISECONDS)
                .writeTimeout(read, TimeUnit.MILLISECONDS)
                .callTimeout(connect + read, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(new SsrfGuard.SafeDns(ssrf))
                .build();
    }

    public Result send(String callbackUrl, String secret, String eventId, String chain, int attempt,
            byte[] body) {
        try {
            // Re-validate on every attempt: DNS may have changed since registration.
            ssrf.validate(callbackUrl);
            long timestamp = Instant.now().getEpochSecond();
            String signature = signer.signatureHeader(secret, timestamp, body);
            Request.Builder builder = new Request.Builder()
                    .url(callbackUrl)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("User-Agent", props.getUserAgent())
                    .header("X-Bigtangle-Event-Id", eventId)
                    .header("X-Bigtangle-Delivery-Attempt", String.valueOf(attempt))
                    .header("X-Bigtangle-Chain", chain == null ? "" : chain);
            if (signature != null) {
                builder.header("X-Bigtangle-Signature", signature);
            }
            Request request = builder
                    .post(RequestBody.create(JSON, body))
                    .build();
            try (Response response = client.newCall(request).execute()) {
                int code = response.code();
                if (response.body() != null) {
                    response.body().close();
                }
                boolean delivered = code >= 200 && code < 300;
                boolean retryable = code == 408 || code == 429 || code >= 500;
                if (!delivered) {
                    log.debug("webhook {} returned HTTP {}", eventId, code);
                }
                return new Result(delivered, retryable, code, delivered ? null : "HTTP " + code);
            }
        } catch (InvalidCallbackUrlException e) {
            // Permanent: the destination violates the egress policy.
            log.warn("webhook {} rejected by SSRF policy: {}", eventId, e.getMessage());
            return new Result(false, false, 0, e.getMessage());
        } catch (IOException e) {
            log.debug("webhook {} transport failure: {}", eventId, e.toString());
            return new Result(false, true, 0, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    public record Result(boolean delivered, boolean retryable, int statusCode, String error) {
    }
}
