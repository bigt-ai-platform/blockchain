package net.bigtangle.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.Address;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Utils;
import net.bigtangle.params.TestParams;

public class RegistrationProofTest {

    @Test
    public void signatureBindsAddressCallbackAndNonce() {
        PQKey key = PQKey.createNewMLDSA();
        String pubkey = key.getPublicKeyAsHex();
        String canonical = RegistrationProof.canonicalRegister("1TestAddress", null,
                "https://merchant.example/wh", List.of("payment.finalized"), "FINALIZED",
                "nonce-12345678", 1700000000L);
        String signature = Utils.HEX.encode(
                key.sign(RegistrationProof.hash(canonical)).serialize());

        assertTrue(RegistrationProof.verify(pubkey, signature, canonical));
        // Any field change invalidates the proof.
        String tampered = canonical.replace("https://merchant.example/wh", "https://evil.example/wh");
        assertFalse(RegistrationProof.verify(pubkey, signature, tampered));
        String tamperedNonce = canonical.replace("nonce-12345678", "nonce-87654321");
        assertFalse(RegistrationProof.verify(pubkey, signature, tamperedNonce));
    }

    @Test
    public void pubkeyControlsDerivedAddress() {
        PQKey key = PQKey.createNewMLDSA();
        TestParams params = new TestParams();
        String derived = RegistrationProof.addressOf(params, key.getPublicKeyAsHex());
        String expected = Address.fromHash160(params, Utils.sha256hash160(key.getPubKey())).toBase58();
        assertEquals(expected, derived);
    }

    @Test
    public void canonicalEventsAreSortedAndDeduplicated() {
        assertEquals("payment.finalized",
                RegistrationProof.canonicalEvents(List.of("payment.finalized")));
        assertEquals("a,b", RegistrationProof.canonicalEvents(List.of("b", "a", "b")));
        assertEquals("payment.finalized", RegistrationProof.canonicalEvents(List.of()));
    }

    @Test
    public void canonicalMessageIsStable() {
        String canonical = RegistrationProof.canonicalRegister("addr", null, "https://example.com/wh",
                List.of("payment.finalized"), "FINALIZED", "nonce-12345678", 1700000000L);
        assertEquals("""
                bigtangle-notify-register:v1
                address=addr
                txHash=
                callbackUrl=https://example.com/wh
                events=payment.finalized
                finality=FINALIZED
                nonce=nonce-12345678
                timestamp=1700000000""", canonical);
        assertEquals(64, RegistrationProof.hash(canonical).toString().length());
    }
}
