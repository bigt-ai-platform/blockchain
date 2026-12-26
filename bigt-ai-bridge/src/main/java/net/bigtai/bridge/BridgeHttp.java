package net.bigtai.bridge;

import java.io.IOException;
import java.util.List;

import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;

/**
 * HTTP client for the binary bridge endpoints ({@code getBridgeState},
 * {@code getBridgeProof}, {@code getBridgeUpdate}).
 *
 * <p>The server writes these with
 * {@code BaseDispatcherController.outPointBinaryArray}, i.e. a JSON envelope
 * {@code {"dataHex":"<hex>"}} rather than raw bytes. Feeding that envelope to
 * the binary parsers fails, so every caller must decode {@code dataHex}. This
 * helper centralizes the contract and the per-endpoint failover: it uses the
 * {@code String} overload of {@link OkHttp3Util#post(String[], String)}, which
 * reads {@code dataHex} back into the raw bytes, and moves to the next L0 base
 * URL when an endpoint errors or answers without data.</p>
 */
public final class BridgeHttp {

    /** Finding 6 (2026-12-26 review): bounded retries with backoff on HTTP 429. */
    static final int MAX_RATE_LIMIT_RETRIES = 2;
    static final long RATE_LIMIT_BACKOFF_MS = 100L;

    private BridgeHttp() {
    }

    private static boolean isRateLimited(Throwable error) {
        return error instanceof net.bigtai.exception.ServerErrorException server
                && server.getCode() == 429;
    }

    private static byte[] postWithRateLimitRetry(String url, String body, long timeoutMillis,
            long deadlineNanos) throws IOException {
        int retries = 0;
        while (true) {
            long effectiveTimeout = timeoutMillis;
            if (deadlineNanos != Long.MAX_VALUE) {
                long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                if (remainingMs <= 0) {
                    throw new IOException("bridge request deadline exceeded");
                }
                effectiveTimeout = timeoutMillis > 0
                        ? Math.min(timeoutMillis, remainingMs)
                        : remainingMs;
            }
            try {
                return effectiveTimeout > 0
                        ? OkHttp3Util.postAndGetBlock(url, body, Math.max(1L, effectiveTimeout))
                        : OkHttp3Util.postAndGetBlock(url, body);
            } catch (RuntimeException error) {
                if (!isRateLimited(error) || retries >= MAX_RATE_LIMIT_RETRIES) {
                    throw error;
                }
                long backoffMs = RATE_LIMIT_BACKOFF_MS * (1L << retries);
                retries++;
                if (deadlineNanos != Long.MAX_VALUE) {
                    long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                    if (remainingMs <= 0) {
                        throw new IOException(
                                "bridge request rate-limited until deadline", error);
                    }
                    backoffMs = Math.min(backoffMs, Math.max(1L, remainingMs));
                }
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("bridge request retry interrupted", interrupted);
                }
            }
        }
    }

    /**
     * POSTs {@code request} as JSON to {@code <base>/<reqCmd>} on each base URL
     * in order and returns the decoded binary payload of the first success.
     *
     * @throws IOException when every endpoint fails or returns no data
     */
    public static byte[] postBinary(List<String> bases, String reqCmd, Object request) throws IOException {
        return postBinary(bases, reqCmd, request, null);
    }

    /**
     * 2026-12-25 review: an endpoint that answers with non-empty garbage must
     * not stop failover. Each reply is decoded and passed to {@code verifier};
     * the first reply that verifies wins, otherwise the next endpoint is tried.
     */
    public static byte[] postBinary(List<String> bases, String reqCmd, Object request,
            java.util.function.Predicate<byte[]> verifier) throws IOException {
        return postBinary(bases, reqCmd, request, verifier, Long.MAX_VALUE);
    }

    /**
     * Review fix: bounded failover. {@code deadlineNanos} is an absolute
     * {@link System#nanoTime()} deadline. Each attempt gets at most
     * {@link #BOUNDED_ATTEMPT_TIMEOUT_MS} (and no more than the remaining
     * budget), and no endpoint is attempted after the deadline.
     */
    public static byte[] postBinary(List<String> bases, String reqCmd, Object request,
            java.util.function.Predicate<byte[]> verifier, long deadlineNanos)
            throws IOException {
        if (bases == null || bases.isEmpty()) {
            throw new IOException("no bridge endpoints configured for " + reqCmd);
        }
        boolean bounded = deadlineNanos != Long.MAX_VALUE;
        String body = Json.jsonmapper().writeValueAsString(request);
        Exception last = null;
        for (String base : bases) {
            if (bounded && System.nanoTime() >= deadlineNanos) {
                throw new IOException("bridge request " + reqCmd + " deadline exceeded");
            }
            try {
                // String overload: postAndGetBlock() decodes the dataHex envelope.
                String url = AnchorConfiguration.paths(List.of(base), reqCmd)[0];
                byte[] raw;
                if (bounded) {
                    raw = postWithRateLimitRetry(url, body, BOUNDED_ATTEMPT_TIMEOUT_MS,
                            deadlineNanos);
                } else {
                    raw = postWithRateLimitRetry(url, body, 0L, Long.MAX_VALUE);
                }
                if (raw != null && raw.length > 0) {
                    if (verifier == null || verifier.test(raw)) {
                        return raw;
                    }
                    last = new IOException("unverified bridge response from " + base + "/" + reqCmd);
                    continue;
                }
                last = new IOException("empty bridge response from " + base + "/" + reqCmd);
            } catch (Exception e) {
                last = e;
            }
        }
        throw new IOException("bridge request " + reqCmd + " failed: "
                + (last == null ? "no endpoint answered" : last.getMessage()), last);
    }

    /**
     * Per-endpoint bounded variant: every endpoint gets its own full timeout,
     * so a slow or hanging first endpoint cannot consume the time budget that
     * the honest second endpoint needs. Total time is bounded by
     * {@code endpoints * perEndpointTimeoutMillis}.
     */
    public static byte[] postBinaryPerEndpoint(List<String> bases, String reqCmd,
            Object request, java.util.function.Predicate<byte[]> verifier,
            long perEndpointTimeoutMillis) throws IOException {
        return postBinaryPerEndpoint(bases, reqCmd, request, verifier,
                perEndpointTimeoutMillis, Long.MAX_VALUE);
    }

    /**
     * Per-endpoint variant bounded by an overall poll deadline as well: each
     * endpoint still gets its own budget, but no endpoint attempt starts after
     * {@code deadlineNanos} and an attempt never runs past the remaining poll
     * budget. A {@code deadlineNanos} of {@link Long#MAX_VALUE} disables the
     * overall bound.
     */
    public static byte[] postBinaryPerEndpoint(List<String> bases, String reqCmd,
            Object request, java.util.function.Predicate<byte[]> verifier,
            long perEndpointTimeoutMillis, long deadlineNanos) throws IOException {
        if (bases == null || bases.isEmpty()) {
            throw new IOException("no bridge endpoints configured for " + reqCmd);
        }
        String body = Json.jsonmapper().writeValueAsString(request);
        long timeoutMs = Math.max(1L, perEndpointTimeoutMillis);
        boolean bounded = deadlineNanos != Long.MAX_VALUE;
        Exception last = null;
        for (String base : bases) {
            if (base == null || base.isBlank()) {
                continue;
            }
            try {
                String url = AnchorConfiguration.paths(List.of(base), reqCmd)[0];
                long attemptTimeoutMs = timeoutMs;
                if (bounded) {
                    long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                    if (remainingMs <= 0) {
                        throw new IOException("bridge request " + reqCmd + " deadline exceeded");
                    }
                    attemptTimeoutMs = Math.min(timeoutMs, Math.max(1L, remainingMs));
                }
                byte[] raw = postWithRateLimitRetry(url, body, attemptTimeoutMs,
                        bounded ? deadlineNanos : Long.MAX_VALUE);
                if (raw != null && raw.length > 0) {
                    if (verifier == null || verifier.test(raw)) {
                        return raw;
                    }
                    last = new IOException("unverified bridge response from " + base + "/" + reqCmd);
                    continue;
                }
                last = new IOException("empty bridge response from " + base + "/" + reqCmd);
            } catch (Exception e) {
                last = e;
            }
        }
        throw new IOException("bridge request " + reqCmd + " failed: "
                + (last == null ? "no endpoint answered" : last.getMessage()), last);
    }

    /** Upper bound for one bounded endpoint attempt (review fix). */
    public static final long BOUNDED_ATTEMPT_TIMEOUT_MS = 3_000L;
}
