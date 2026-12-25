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

    private BridgeHttp() {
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
        if (bases == null || bases.isEmpty()) {
            throw new IOException("no bridge endpoints configured for " + reqCmd);
        }
        String body = Json.jsonmapper().writeValueAsString(request);
        Exception last = null;
        for (String base : bases) {
            try {
                // String overload: postAndGetBlock() decodes the dataHex envelope.
                byte[] raw = OkHttp3Util.post(
                        AnchorConfiguration.paths(List.of(base), reqCmd), body);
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
}
