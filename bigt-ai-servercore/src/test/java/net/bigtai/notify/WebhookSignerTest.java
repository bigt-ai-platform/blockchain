package net.bigtai.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

public class WebhookSignerTest {

    private static final byte[] BODY = "{\"hello\":\"world\"}".getBytes(StandardCharsets.UTF_8);

    @Test
    public void deterministicSecretAndSignature() {
        WebhookSigner signer = new WebhookSigner("master");
        String secret = signer.deriveSecret("sub_test");
        // Vector computed independently with Python hmac/hashlib.
        assertEquals("d5ebd35e4c57c6694d9877e79c9d7eb9ce86b0e3659242b3e03a856d29d3ec36", secret);
        String header = signer.signatureHeader(secret, 1234567890L, BODY);
        assertEquals("t=1234567890,v1=ed40a506d1759b6817a1933a126a0a2d361028c68529b0a38178f175fcecede1",
                header);
        assertTrue(WebhookSigner.verify(secret, header, 1234567890L, BODY, 300, 1234567890L));
    }

    @Test
    public void rejectsTamperedBodyAndStaleTimestamp() {
        WebhookSigner signer = new WebhookSigner("master");
        String secret = signer.deriveSecret("sub_test");
        String header = signer.signatureHeader(secret, 1234567890L, BODY);
        assertFalse(WebhookSigner.verify(secret,
                header, 1234567890L, "{\"hello\":\"world!\"}".getBytes(StandardCharsets.UTF_8), 300,
                1234567890L));
        assertFalse(WebhookSigner.verify(secret, header, 1234567890L, BODY, 300, 1234567890L + 301));
        assertFalse(WebhookSigner.verify("different-secret", header, 1234567890L, BODY, 300, 1234567890L));
    }

    @Test
    public void blankMasterKeyDisablesSigning() {
        WebhookSigner signer = new WebhookSigner("");
        assertFalse(signer.isEnabled());
        assertNull(signer.deriveSecret("sub_test"));
        assertNull(signer.signatureHeader("secret", 1234567890L, BODY));

        WebhookSigner nullKey = new WebhookSigner(null);
        assertFalse(nullKey.isEnabled());
        assertNull(nullKey.deriveSecret("sub_test"));
    }

    @Test
    public void explicitUnsignedModeIgnoresConfiguredKey() {
        WebhookSigner signer = new WebhookSigner("master", false);
        assertFalse(signer.isEnabled());
        assertNull(signer.deriveSecret("sub_test"));
        assertNull(signer.signatureHeader("secret", 1234567890L, BODY));
    }

    @Test
    public void requireSignatureRejectsBlankMasterKey() {
        NotifyProperties props = new NotifyProperties();
        props.setRequireSignature(true);
        assertThrows(IllegalArgumentException.class,
                () -> new NotificationAutoConfiguration().webhookSigner(props));
    }
}
