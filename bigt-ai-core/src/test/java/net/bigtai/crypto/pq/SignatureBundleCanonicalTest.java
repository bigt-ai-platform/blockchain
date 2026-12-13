package net.bigtai.crypto.pq;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 2026-12-22 review item 2: the proposer signature bundle must be canonically
 * encoded. Trailing bytes or a duplicate algorithm entry changed the beacon
 * hash while the proposer commitment (which zeroes the signature) still
 * verified.
 */
class SignatureBundleCanonicalTest {

    private SignatureBundle bundle() {
        List<SignatureBundle.Entry> entries = new ArrayList<>();
        entries.add(new SignatureBundle.Entry(1, new byte[] { 1, 2, 3 }));
        return new SignatureBundle(PQConstants.BUNDLE_VERSION, entries);
    }

    @Test
    void aCanonicalBundleRoundTrips() {
        SignatureBundle original = bundle();
        assertEquals(original, SignatureBundle.deserialize(original.serialize()));
    }

    @Test
    void trailingBytesAreRejected() {
        byte[] bytes = bundle().serialize();
        byte[] padded = java.util.Arrays.copyOf(bytes, bytes.length + 1);
        assertThrows(IllegalArgumentException.class, () -> SignatureBundle.deserialize(padded));
    }

    @Test
    void aDuplicateAlgorithmIsRejected() {
        SignatureBundle.Entry entry = new SignatureBundle.Entry(1, new byte[] { 9 });
        SignatureBundle duplicate = new SignatureBundle(PQConstants.BUNDLE_VERSION,
                List.of(entry, entry));
        assertThrows(IllegalArgumentException.class,
                () -> SignatureBundle.deserialize(duplicate.serialize()));
    }
}
