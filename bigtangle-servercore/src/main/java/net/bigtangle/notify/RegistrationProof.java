package net.bigtangle.notify;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

import net.bigtangle.core.Address;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.pq.PQScriptUtils;
import net.bigtangle.params.NetworkParameters;

/**
 * Canonical signed messages for subscription management.
 *
 * <p>The client signs {@code Sha256Hash.of(canonical.getBytes(UTF_8))} with the
 * PQ key that controls the watched address, and sends the prefixed public key
 * plus the serialized {@code SignatureBundle}. The server verifies with the same
 * ML-DSA-87 path used by transactions ({@link PQScriptUtils#verifyPQ}), then
 * checks that the key actually controls the address.
 *
 * <p>Canonical strings are versioned and newline-separated so a field can never
 * be shifted into another field. Keep this class in sync with the client SDK.
 */
public final class RegistrationProof {

    private static final String REGISTER_PREFIX = "bigtangle-notify-register:v1";
    private static final String LIST_PREFIX = "bigtangle-notify-list:v1";
    private static final String DELETE_PREFIX = "bigtangle-notify-delete:v1";

    private RegistrationProof() {
    }

    public static String canonicalRegister(String address, String txHash, String callbackUrl,
            Collection<String> events, String finality, String nonce, long timestamp) {
        return REGISTER_PREFIX + "\n"
                + "address=" + nullToEmpty(address) + "\n"
                + "txHash=" + nullToEmpty(txHash) + "\n"
                + "callbackUrl=" + callbackUrl + "\n"
                + "events=" + canonicalEvents(events) + "\n"
                + "finality=" + finality + "\n"
                + "nonce=" + nonce + "\n"
                + "timestamp=" + timestamp;
    }

    public static String canonicalList(String nonce, long timestamp) {
        return LIST_PREFIX + "\n"
                + "nonce=" + nonce + "\n"
                + "timestamp=" + timestamp;
    }

    public static String canonicalDelete(String subscriptionId, String nonce, long timestamp) {
        return DELETE_PREFIX + "\n"
                + "subscriptionId=" + subscriptionId + "\n"
                + "nonce=" + nonce + "\n"
                + "timestamp=" + timestamp;
    }

    public static Sha256Hash hash(String canonical) {
        return Sha256Hash.of(canonical.getBytes(StandardCharsets.UTF_8));
    }

    /** Verifies a prefixed PQ public key + serialized SignatureBundle over a canonical message. */
    public static boolean verify(String pubkeyHex, String signatureHex, String canonical) {
        try {
            byte[] pubkey = Utils.HEX.decode(pubkeyHex);
            byte[] signature = Utils.HEX.decode(signatureHex);
            return PQScriptUtils.verifyPQ(pubkey, signature, hash(canonical));
        } catch (Exception e) {
            return false;
        }
    }

    /** Address that the supplied (prefixed) public key controls, in this chain's encoding. */
    public static String addressOf(NetworkParameters params, String pubkeyHex) {
        byte[] pubkey = Utils.HEX.decode(pubkeyHex);
        return Address.fromHash160(params, Utils.sha256hash160(pubkey)).toBase58();
    }

    public static String canonicalEvents(Collection<String> events) {
        if (events == null || events.isEmpty()) {
            return "payment.finalized";
        }
        return String.join(",", new TreeSet<>(events));
    }

    /** Parses the JSON {@code events} array without leaking Jackson into callers. */
    public static List<String> normalizeEvents(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof Collection<?> list) {
            for (Object o : list) {
                if (o != null) {
                    out.add(String.valueOf(o).trim());
                }
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split(",")) {
                out.add(part.trim());
            }
        }
        if (out.isEmpty()) {
            out.add("payment.finalized");
        }
        return out;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
