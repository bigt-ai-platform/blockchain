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

class ContractEventCancelInfoTest {

    private static final Sha256Hash TARGET = Sha256Hash.of("cancel-target".getBytes(StandardCharsets.UTF_8));

    @Test
    void committedAuthorizationRoundTrips() {
        byte[] signer = new byte[] { 1, 2, 3, 4 };
        byte[] authorization = new byte[] { 9, 8, 7 };
        ContractEventCancelInfo parsed = new ContractEventCancelInfo()
                .parseChecked(new ContractEventCancelInfo(TARGET, signer, authorization).toByteArray());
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
        ContractEventCancelInfo parsed = new ContractEventCancelInfo().parseChecked(baos.toByteArray());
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
            dos.writeInt(PQConstants.MAX_SIGNATURE_BUNDLE_BYTES + 1);
        }
        assertThrows(RuntimeException.class,
                () -> new ContractEventCancelInfo().parseChecked(baos.toByteArray()));
    }

    @Test
    void declaredLengthBeyondTheRemainingPayloadIsRejected() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            dos.write(TARGET.getBytes());
            dos.writeBoolean(true); // hasAuthorization
            dos.writeBoolean(true); // field present
            dos.writeInt(100);
            dos.write(new byte[] { 1, 2, 3 });
        }
        assertThrows(RuntimeException.class,
                () -> new ContractEventCancelInfo().parseChecked(baos.toByteArray()));
    }
}
