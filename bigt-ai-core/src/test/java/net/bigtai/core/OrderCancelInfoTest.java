package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import net.bigtai.crypto.pq.PQConstants;

class OrderCancelInfoTest {

    private static final Sha256Hash TARGET = Sha256Hash.of("order-cancel-target".getBytes(StandardCharsets.UTF_8));

    @Test
    void committedAuthorizationRoundTrips() {
        byte[] signer = new byte[] { 5, 6, 7 };
        byte[] authorization = new byte[] { 8, 9 };
        OrderCancelInfo parsed = new OrderCancelInfo()
                .parseChecked(new OrderCancelInfo(TARGET, signer, authorization).toByteArray());
        assertEquals(TARGET, parsed.getBlockHash());
        assertArrayEquals(signer, parsed.getSignerPubKey());
        assertArrayEquals(authorization, parsed.getAuthorization());
    }

    @Test
    void legacyTargetOnlyPayloadStillParses() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            dos.write(TARGET.getBytes());
        }
        OrderCancelInfo parsed = new OrderCancelInfo().parseChecked(baos.toByteArray());
        assertEquals(TARGET, parsed.getBlockHash());
        assertNull(parsed.getSignerPubKey());
        assertNull(parsed.getAuthorization());
    }

    @Test
    void oversizedDeclaredLengthIsRejectedBeforeAllocation() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            dos.write(TARGET.getBytes());
            dos.writeBoolean(true); // hasAuthorization
            dos.writeBoolean(true); // field present
            dos.writeInt(PQConstants.MAX_KEY_BUNDLE_BYTES + 1);
        }
        assertThrows(RuntimeException.class, () -> new OrderCancelInfo().parseChecked(baos.toByteArray()));
    }
}
