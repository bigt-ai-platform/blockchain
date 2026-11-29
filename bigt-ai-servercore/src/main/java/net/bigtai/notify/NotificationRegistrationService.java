package net.bigtai.notify;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Address;
import net.bigtai.exception.AddressFormatException;
import net.bigtai.notify.model.FinalizedCheckpoint;
import net.bigtai.notify.model.NotificationSubscription;
import net.bigtai.params.NetworkParameters;

/**
 * Registration / list / delete for webhook subscriptions.
 *
 * <p>Registration is authenticated by a PQ signature over a canonical message
 * (see {@link RegistrationProof}) with the key that controls the watched
 * address. This is what stops a third party from silently watching someone
 * else's payment history, and stops an attacker from registering a victim's
 * callback URL to make the notifier POST to it.
 */
public class NotificationRegistrationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationRegistrationService.class);

    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]+");
    private static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_.:-]{8,128}");
    private static final Pattern TX_HASH = Pattern.compile("[0-9a-fA-F]{64}");
    private static final String PAYMENT_EVENT = "payment.finalized";
    private static final Set<String> TX_EVENTS = Set.of(
            PAYMENT_EVENT,
            "order.finalized",
            "p2p.finalized",
            "prediction.finalized");
    private static final String SUPPORTED_FINALITY = "FINALIZED";

    private final NotificationStore store;
    private final FinalityOracle finality;
    private final NotifyProperties props;
    private final WebhookSigner signer;
    private final SsrfGuard ssrf;
    private final NetworkParameters networkParameters;
    private final RateLimiter rateLimiter;

    public NotificationRegistrationService(NotificationStore store, FinalityOracle finality,
            NotifyProperties props, WebhookSigner signer, SsrfGuard ssrf,
            NetworkParameters networkParameters) {
        this.store = store;
        this.finality = finality;
        this.props = props;
        this.signer = signer;
        this.ssrf = ssrf;
        this.networkParameters = networkParameters;
        this.rateLimiter = new RateLimiter(props.getRegistrationPerMinutePerIp());
    }

    public Map<String, Object> register(Map<String, Object> body, String remoteIp) {
        if (!rateLimiter.allow(remoteIp)) {
            throw new NotificationException(429, "too many registrations from this address");
        }
        String address = normalizeAddress(string(body, "address"));
        String txHash = normalizeTxHash(string(body, "txHash"));
        if ((address == null) == (txHash == null)) {
            throw new NotificationException(400, "exactly one of address or txHash is required");
        }
        String tokenId = string(body, "tokenId");
        if (tokenId != null && tokenId.length() > 128) {
            throw new NotificationException(400, "tokenId is too long");
        }
        String callbackUrl = string(body, "callbackUrl");
        ssrf.validate(callbackUrl);

        List<String> events = RegistrationProof.normalizeEvents(body.get("events"));
        if (events.size() != 1 || !supportsTxEvent(events.get(0))) {
            throw new NotificationException(400,
                    "events must contain exactly one of " + String.join(", ", TX_EVENTS));
        }
        String event = events.get(0);
        if (address != null && !supportsAddressEvent(event)) {
            throw new NotificationException(400,
                    "address subscriptions support only " + PAYMENT_EVENT + "; use txHash for " + event);
        }
        String finalityLevel = string(body, "finality");
        finalityLevel = finalityLevel == null ? SUPPORTED_FINALITY : finalityLevel.toUpperCase(Locale.ROOT);
        if (!SUPPORTED_FINALITY.equals(finalityLevel)) {
            throw new NotificationException(400, "only FINALIZED callbacks are supported");
        }

        String pubkey = hex(body, "pubkey", 16384);
        String signature = hex(body, "signature", 32768);
        String nonce = string(body, "nonce");
        if (nonce == null || !NONCE.matcher(nonce).matches()) {
            throw new NotificationException(400, "nonce must be 8-128 characters of [A-Za-z0-9_.:-]");
        }
        long timestamp = longValue(body, "timestamp");
        long nowSeconds = System.currentTimeMillis() / 1000;
        long skew = Math.abs(nowSeconds - timestamp);
        if (skew > props.getRegistrationProofMaxSkewSeconds()) {
            throw new NotificationException(400, "timestamp is outside the accepted window");
        }

        String canonical = RegistrationProof.canonicalRegister(address, txHash, callbackUrl, events,
                finalityLevel, nonce, timestamp);
        if (!RegistrationProof.verify(pubkey, signature, canonical)) {
            throw new NotificationException(401, "invalid registration signature");
        }
        if (address != null) {
            String derived = RegistrationProof.addressOf(networkParameters, pubkey);
            if (!derived.equals(address)) {
                throw new NotificationException(403, "pubkey does not control the requested address");
            }
        }

        try {
            if (!store.useNonce(nonce, System.currentTimeMillis())) {
                throw new NotificationException(409, "nonce already used");
            }
            if (store.countActiveByPubkey(pubkey) >= props.getMaxSubscriptionsPerPubkey()) {
                throw new NotificationException(429, "too many subscriptions for this key");
            }
            if (address != null
                    && store.countActiveByAddress(address) >= props.getMaxSubscriptionsPerAddress()) {
                throw new NotificationException(429, "too many subscriptions for this address");
            }

            boolean includeHistory = boolValue(body, "includeHistory", props.isIncludeHistoryDefault());
            long cursor = 0;
            if (txHash == null && !includeHistory) {
                FinalizedCheckpoint checkpoint = finality.current();
                cursor = checkpoint == null ? 0 : checkpoint.chainLength();
            }
            String id = NotificationStore.newId("sub_");
            long now = System.currentTimeMillis();
            NotificationSubscription subscription = new NotificationSubscription();
            subscription.setId(id);
            subscription.setAddress(address);
            subscription.setTxHash(txHash);
            subscription.setTokenId(tokenId);
            subscription.setCallbackUrl(callbackUrl);
            subscription.setEvent(event);
            subscription.setFinality(SUPPORTED_FINALITY);
            subscription.setActive(true);
            subscription.setConsecutiveFailures(0);
            subscription.setCreatedTime(now);
            subscription.setLastScannedTime(now);
            subscription.setCursorChainLength(cursor);
            subscription.setCursorHash(null);
            subscription.setPubkey(pubkey);
            store.insertSubscription(subscription);

            log.info("notify: registered {} for {} finality={} txHash={}",
                    id, address == null ? txHash : maskAddress(address), SUPPORTED_FINALITY,
                    txHash == null ? "-" : txHash);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("subscriptionId", id);
            String secret = signer.deriveSecret(id);
            if (secret != null) {
                response.put("secret", secret);
            }
            response.put("signatureRequired", signer.isEnabled());
            response.put("event", event);
            response.put("finality", SUPPORTED_FINALITY);
            response.put("chain", props.getChain());
            response.put("cursorChainLength", cursor);
            return response;
        } catch (NotificationException e) {
            throw e;
        } catch (Exception e) {
            log.warn("notify registration failed: {}", e.toString());
            throw new NotificationException(500, "registration failed");
        }
    }

    public List<Map<String, Object>> list(Map<String, Object> body, String remoteIp) {
        if (!rateLimiter.allow(remoteIp)) {
            throw new NotificationException(429, "too many requests from this address");
        }
        String pubkey = hex(body, "pubkey", 16384);
        String nonce = string(body, "nonce");
        long timestamp = longValue(body, "timestamp");
        requireFreshNonce(nonce, timestamp);
        String canonical = RegistrationProof.canonicalList(nonce, timestamp);
        if (!RegistrationProof.verify(pubkey, hex(body, "signature", 32768), canonical)) {
            throw new NotificationException(401, "invalid list signature");
        }
        try {
            if (!store.useNonce(nonce, System.currentTimeMillis())) {
                throw new NotificationException(409, "nonce already used");
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (NotificationSubscription s : store.listByPubkey(pubkey)) {
                out.add(view(s));
            }
            return out;
        } catch (NotificationException e) {
            throw e;
        } catch (Exception e) {
            log.warn("notify list failed: {}", e.toString());
            throw new NotificationException(500, "list failed");
        }
    }

    public void delete(Map<String, Object> body, String remoteIp) {
        if (!rateLimiter.allow(remoteIp)) {
            throw new NotificationException(429, "too many requests from this address");
        }
        String subscriptionId = string(body, "subscriptionId");
        if (subscriptionId == null || subscriptionId.isBlank()) {
            throw new NotificationException(400, "subscriptionId is required");
        }
        String pubkey = hex(body, "pubkey", 16384);
        String nonce = string(body, "nonce");
        long timestamp = longValue(body, "timestamp");
        requireFreshNonce(nonce, timestamp);
        String canonical = RegistrationProof.canonicalDelete(subscriptionId, nonce, timestamp);
        if (!RegistrationProof.verify(pubkey, hex(body, "signature", 32768), canonical)) {
            throw new NotificationException(401, "invalid delete signature");
        }
        try {
            if (!store.useNonce(nonce, System.currentTimeMillis())) {
                throw new NotificationException(409, "nonce already used");
            }
            if (!store.deleteByPubkey(subscriptionId, pubkey)) {
                throw new NotificationException(404, "subscription not found");
            }
        } catch (NotificationException e) {
            throw e;
        } catch (Exception e) {
            log.warn("notify delete failed: {}", e.toString());
            throw new NotificationException(500, "delete failed");
        }
    }

    private void requireFreshNonce(String nonce, long timestamp) {
        if (nonce == null || !NONCE.matcher(nonce).matches()) {
            throw new NotificationException(400, "nonce must be 8-128 characters of [A-Za-z0-9_.:-]");
        }
        long nowSeconds = System.currentTimeMillis() / 1000;
        if (Math.abs(nowSeconds - timestamp) > props.getRegistrationProofMaxSkewSeconds()) {
            throw new NotificationException(400, "timestamp is outside the accepted window");
        }
    }

    private Map<String, Object> view(NotificationSubscription s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("subscriptionId", s.getId());
        m.put("address", s.getAddress());
        m.put("txHash", s.getTxHash());
        m.put("tokenId", s.getTokenId());
        m.put("callbackUrl", s.getCallbackUrl());
        m.put("event", s.getEvent());
        m.put("finality", s.getFinality());
        m.put("active", s.isActive());
        m.put("consecutiveFailures", s.getConsecutiveFailures());
        m.put("createdTime", s.getCreatedTime());
        m.put("lastSuccessTime", s.getLastSuccessTime());
        m.put("cursorChainLength", s.getCursorChainLength());
        return m;
    }

    // ------------------------------------------------------------------
    // validation helpers
    // ------------------------------------------------------------------

    static boolean supportsTxEvent(String event) {
        return TX_EVENTS.contains(event);
    }

    static boolean supportsAddressEvent(String event) {
        return PAYMENT_EVENT.equals(event);
    }

    private String normalizeAddress(String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        try {
            // Parse + re-encode so the stored form exactly matches outputs.toaddress.
            return Address.fromBase58(networkParameters, address.trim()).toBase58();
        } catch (AddressFormatException e) {
            throw new NotificationException(400, "invalid address");
        }
    }

    private String normalizeTxHash(String txHash) {
        if (txHash == null || txHash.isBlank()) {
            return null;
        }
        String trimmed = txHash.trim();
        if (!TX_HASH.matcher(trimmed).matches()) {
            throw new NotificationException(400, "txHash must be 64 hex characters");
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static String string(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static String hex(Map<String, Object> body, String key, int maxLength) {
        String s = string(body, key);
        if (s == null || s.length() > maxLength || (s.length() & 1) != 0 || !HEX.matcher(s).matches()) {
            throw new NotificationException(400, key + " must be a hex string");
        }
        return s.toLowerCase(Locale.ROOT);
    }

    private static long longValue(Map<String, Object> body, String key) {
        Object v = body.get(key);
        try {
            if (v instanceof Number n) {
                return n.longValue();
            }
            return Long.parseLong(String.valueOf(v));
        } catch (Exception e) {
            throw new NotificationException(400, key + " must be a number");
        }
    }

    private static boolean boolValue(Map<String, Object> body, String key, boolean fallback) {
        Object v = body.get(key);
        if (v == null) {
            return fallback;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(v));
    }

    private static String maskAddress(String address) {
        return address.length() <= 10 ? address : address.substring(0, 6) + "..." + address.substring(address.length() - 4);
    }

    /** Fixed-window per-IP limiter; per worker instance, which is enough for abuse control. */
    private static final class RateLimiter {
        private final int limit;
        private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

        RateLimiter(int limit) {
            this.limit = Math.max(1, limit);
        }

        boolean allow(String ip) {
            String key = ip == null ? "unknown" : ip;
            long minute = System.currentTimeMillis() / 60000;
            Window window = windows.compute(key, (k, existing) ->
                    existing == null || existing.minute != minute ? new Window(minute) : existing);
            boolean allowed = window.count.incrementAndGet() <= limit;
            if (windows.size() > 10000) {
                windows.entrySet().removeIf(e -> e.getValue().minute < minute - 1);
            }
            return allowed;
        }

        private static final class Window {
            private final long minute;
            private final AtomicInteger count = new AtomicInteger();

            Window(long minute) {
                this.minute = minute;
            }
        }
    }
}
