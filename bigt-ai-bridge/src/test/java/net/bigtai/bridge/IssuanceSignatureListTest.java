package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.crypto.pq.PQScriptUtils;

/**
 * Unit test for the M-of-N issuance signature container (threshold issuance,
 * {@link L1CrosstangleHandler#encodeSignatureList}/{@code decodeSignatureList}).
 * No database required.
 */
public class IssuanceSignatureListTest {

    @Test
    public void testSignatureListRoundTrip() throws Exception {
        PQKey k1 = PQKey.createNew();
        PQKey k2 = PQKey.createNew();
        Sha256Hash msg = Sha256Hash.of("issuance".getBytes());

        List<byte[]> sigs = List.of(k1.sign(msg).serialize(), k2.sign(msg).serialize());
        byte[] container = L1CrosstangleHandler.encodeSignatureList(sigs);
        List<byte[]> decoded = L1CrosstangleHandler.decodeSignatureList(container);

        assertEquals(2, decoded.size(), "container must round-trip the exact signature count");
        assertTrue(PQScriptUtils.verifyPQ(k1.getPublicKeyBytes(), decoded.get(0), msg));
        assertTrue(PQScriptUtils.verifyPQ(k2.getPublicKeyBytes(), decoded.get(1), msg));
        // A non-signer key must not verify against either signature.
        PQKey other = PQKey.createNew();
        assertFalse(PQScriptUtils.verifyPQ(other.getPublicKeyBytes(), decoded.get(0), msg));
        assertFalse(PQScriptUtils.verifyPQ(other.getPublicKeyBytes(), decoded.get(1), msg));
    }

    @Test
    public void testDecodeRejectsMalformedContainer() {
        assertThrows(Exception.class, () -> L1CrosstangleHandler.decodeSignatureList(new byte[] { 0, 0, 0, 2, 0 }));
    }

    /**
     * M3 (2026-12-23 review): the count and per-signature lengths are
     * attacker-chosen ints. Decoding must reject negative/oversized/truncated
     * containers without allocating in proportion to them.
     */
    @Test
    public void testDecodeRejectsUnboundedAndTruncatedContainers() throws Exception {
        assertThrows(Exception.class,
                () -> L1CrosstangleHandler.decodeSignatureList(container(-1)),
                "negative signature count must be rejected");
        assertThrows(Exception.class,
                () -> L1CrosstangleHandler.decodeSignatureList(container(Integer.MAX_VALUE)),
                "an attacker-chosen huge count must be rejected before allocation");
        assertThrows(Exception.class,
                () -> L1CrosstangleHandler.decodeSignatureList(container(1, Integer.MAX_VALUE)),
                "an attacker-chosen huge signature length must be rejected before allocation");
        assertThrows(Exception.class,
                () -> L1CrosstangleHandler.decodeSignatureList(container(1, 10)),
                "a truncated signature body must be rejected");
        java.io.ByteArrayOutputStream many = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream manyOut = new java.io.DataOutputStream(many);
        manyOut.writeInt(65);
        for (int i = 0; i < 65; i++) {
            manyOut.writeInt(0);
        }
        manyOut.flush();
        assertThrows(Exception.class,
                () -> L1CrosstangleHandler.decodeSignatureList(many.toByteArray()),
                "a count above the hard cap must be rejected");
        assertThrows(Exception.class,
                () -> L1CrosstangleHandler.decodeSignatureList(null),
                "a null container must be rejected");
    }

    private static byte[] container(int... ints) throws Exception {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream out = new java.io.DataOutputStream(baos);
        for (int value : ints) {
            out.writeInt(value);
        }
        out.flush();
        return baos.toByteArray();
    }
}
