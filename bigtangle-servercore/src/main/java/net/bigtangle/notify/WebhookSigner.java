package net.bigtangle.notify;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import net.bigtangle.core.Utils;

/**
 * HMAC-SHA256 webhook signing.
 *
 * <p>Per-subscription secrets are derived, never stored:
 * {@code secret = base64url(HMAC-SHA256(masterKey, subscriptionId))}. The
 * sender signs {@code "<unix-seconds>.<raw-body>"} and emits
 * {@code X-Bigtangle-Signature: t=<unix-seconds>,v1=<hex>}. Receivers must
 * verify with a constant-time comparison, reject timestamps outside their
 * tolerance, and deduplicate on the event id (delivery is at-least-once).
 *
 * <p>HMAC authenticates and integrity-protects the body; it does not encrypt
 * it. HTTPS is mandatory for callback URLs (see {@link SsrfGuard}).
 */
public final class WebhookSigner {

    private static final String ALGORITHM = "HmacSHA256";

    private final byte[] masterKey;

    public WebhookSigner(String masterKey) {
        if (masterKey == null || masterKey.isBlank()) {
            throw new IllegalArgumentException(
                    "notify.hmac-master-key is required when notifications are enabled");
        }
        this.masterKey = masterKey.getBytes(StandardCharsets.UTF_8);
    }

    /** Deterministic per-subscription secret; returned to the client once at registration. */
    public String deriveSecret(String subscriptionId) {
        return Utils.HEX.encode(hmac(masterKey, subscriptionId.getBytes(StandardCharsets.UTF_8)));
    }

    /** {@code t=<seconds>,v1=<hex hmac_sha256(secret, t + "." + body)>} */
    public String signatureHeader(String secret, long timestampSeconds, byte[] body) {
        byte[] key = secret.getBytes(StandardCharsets.UTF_8);
        byte[] prefix = (timestampSeconds + ".").getBytes(StandardCharsets.UTF_8);
        byte[] signed = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, signed, 0, prefix.length);
        System.arraycopy(body, 0, signed, prefix.length, body.length);
        return "t=" + timestampSeconds + ",v1=" + Utils.HEX.encode(hmac(key, signed));
    }

    /** Reference verifier for receivers/tests. Constant-time on the digest. */
    public static boolean verify(String secret, String header, long timestampSeconds, byte[] body,
            long toleranceSeconds, long nowSeconds) {
        if (header == null || nowSeconds - timestampSeconds > toleranceSeconds
                || timestampSeconds - nowSeconds > toleranceSeconds) {
            return false;
        }
        String expected = "t=" + timestampSeconds + ",v1="
                + Utils.HEX.encode(hmac(secret.getBytes(StandardCharsets.UTF_8), signedBytes(timestampSeconds, body)));
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                header.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] signedBytes(long timestampSeconds, byte[] body) {
        byte[] prefix = (timestampSeconds + ".").getBytes(StandardCharsets.UTF_8);
        byte[] signed = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, signed, 0, prefix.length);
        System.arraycopy(body, 0, signed, prefix.length, body.length);
        return signed;
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key, ALGORITHM));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    public static String newEventId() {
        return "evt_" + UUID.randomUUID().toString().replace("-", "");
    }
}
