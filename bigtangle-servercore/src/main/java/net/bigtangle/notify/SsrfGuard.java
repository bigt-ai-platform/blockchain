package net.bigtangle.notify;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;

import com.google.common.net.InetAddresses;

import okhttp3.Dns;

/**
 * Outbound callback URL policy.
 *
 * <p>Callback URLs are attacker-controlled. Without this guard a registration
 * would turn the worker into an SSRF proxy into the validator's private
 * network: PostgreSQL, the admin/metrics ports, cloud metadata
 * (169.254.169.254), or the node's own local RPC.
 *
 * <p>Policy:
 * <ul>
 *   <li>HTTPS only (HTTP only with {@code notify.allow-http-callbacks=true}, for
 *       local development).</li>
 *   <li>No credentials in the URL, no fragment.</li>
 *   <li>Reject localhost / mDNS / cloud-metadata hostnames.</li>
 *   <li>Resolve the name and reject every non-public address: loopback,
 *       private, link-local, CGNAT, multicast, ULA, documentation, and
 *       IPv4-mapped IPv6 forms.</li>
 *   <li>Re-check at connect time via {@link SafeDns}, so DNS rebinding between
 *       registration and delivery cannot bypass the check.</li>
 *   <li>Redirects are disabled on the HTTP client, so a 302 cannot hop to an
 *       internal host after validation.</li>
 * </ul>
 */
public class SsrfGuard {

    private final boolean allowHttp;
    private final boolean allowPrivate;

    public SsrfGuard(boolean allowHttp, boolean allowPrivate) {
        this.allowHttp = allowHttp;
        this.allowPrivate = allowPrivate;
    }

    public void validate(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new InvalidCallbackUrlException("callbackUrl is required");
        }
        if (rawUrl.length() > 2048) {
            throw new InvalidCallbackUrlException("callbackUrl is too long");
        }
        URI uri;
        try {
            uri = new URI(rawUrl);
        } catch (URISyntaxException e) {
            throw new InvalidCallbackUrlException("callbackUrl is not a valid URL");
        }
        String scheme = uri.getScheme();
        boolean https = "https".equalsIgnoreCase(scheme);
        boolean http = "http".equalsIgnoreCase(scheme);
        if (!https && !(http && allowHttp)) {
            throw new InvalidCallbackUrlException("callbackUrl must use https");
        }
        if (uri.getUserInfo() != null) {
            throw new InvalidCallbackUrlException("callbackUrl must not contain credentials");
        }
        if (uri.getFragment() != null) {
            throw new InvalidCallbackUrlException("callbackUrl must not contain a fragment");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new InvalidCallbackUrlException("callbackUrl has no host");
        }
        host = stripBrackets(host);
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.equals("localhost") || lower.endsWith(".localhost") || lower.endsWith(".local")
                || lower.endsWith(".internal") || lower.equals("metadata") || lower.equals("instance-data")) {
            throw new InvalidCallbackUrlException("callbackUrl host is not allowed");
        }
        if (allowPrivate) {
            return;
        }
        List<InetAddress> addresses;
        try {
            addresses = InetAddresses.isInetAddress(host)
                    ? List.of(InetAddress.getByName(host))
                    : Dns.SYSTEM.lookup(host);
        } catch (UnknownHostException e) {
            throw new InvalidCallbackUrlException("callbackUrl host does not resolve");
        }
        if (addresses.isEmpty()) {
            throw new InvalidCallbackUrlException("callbackUrl host does not resolve");
        }
        for (InetAddress address : addresses) {
            if (!isPublic(address)) {
                throw new InvalidCallbackUrlException("callbackUrl resolves to a non-public address");
            }
        }
    }

    /** Host used as the per-host concurrency key; never logged with the path. */
    public String host(String rawUrl) {
        try {
            String host = new URI(rawUrl).getHost();
            return host == null ? "invalid" : stripBrackets(host).toLowerCase(Locale.ROOT);
        } catch (URISyntaxException e) {
            return "invalid";
        }
    }

    boolean isAllowed(InetAddress address) {
        return allowPrivate || isPublic(address);
    }

    private static String stripBrackets(String host) {
        return host.startsWith("[") && host.endsWith("]") && host.length() > 2
                ? host.substring(1, host.length() - 1)
                : host;
    }

    /** Package-visible for unit tests. */
    static boolean isPublic(InetAddress address) {
        if (address == null) {
            return false;
        }
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] b = address.getAddress();
        if (b.length == 16) {
            if (isV4Mapped(b)) {
                return isPublicV4(b, 12);
            }
            // fc00::/7 unique-local
            if ((b[0] & 0xfe) == 0xfc) {
                return false;
            }
            // 2001:db8::/32 documentation
            if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x01
                    && (b[2] & 0xff) == 0x0d && (b[3] & 0xff) == 0xb8) {
                return false;
            }
            // 2002::/16 6to4 can encapsulate private v4; block conservatively.
            if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x02) {
                return false;
            }
            return true;
        }
        return isPublicV4(b, 0);
    }

    private static boolean isV4Mapped(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
    }

    private static boolean isPublicV4(byte[] b, int off) {
        int a0 = b[off] & 0xff;
        int a1 = b[off + 1] & 0xff;
        int a2 = b[off + 2] & 0xff;
        if (a0 == 0) {
            return false; // 0.0.0.0/8
        }
        if (a0 == 10) {
            return false; // 10/8
        }
        if (a0 == 127) {
            return false; // loopback
        }
        if (a0 == 169 && a1 == 254) {
            return false; // link-local + cloud metadata
        }
        if (a0 == 172 && a1 >= 16 && a1 <= 31) {
            return false; // 172.16/12
        }
        if (a0 == 192 && a1 == 168) {
            return false; // 192.168/16
        }
        if (a0 == 100 && a1 >= 64 && a1 <= 127) {
            return false; // 100.64/10 CGNAT
        }
        if (a0 == 192 && a1 == 0 && (a2 == 0 || a2 == 2)) {
            return false; // 192.0.0/24, 192.0.2/24
        }
        if (a0 == 198 && (a1 == 18 || a1 == 19)) {
            return false; // 198.18/15 benchmarking
        }
        if (a0 == 198 && a1 == 51 && a2 == 100) {
            return false; // 198.51.100/24 documentation
        }
        if (a0 == 203 && a1 == 0 && a2 == 113) {
            return false; // 203.0.113/24 documentation
        }
        if (a0 >= 224) {
            return false; // multicast + 240/4 reserved
        }
        return true;
    }

    /**
     * Connect-time DNS check. OkHttp connects to the addresses returned here,
     * so a second DNS answer after this lookup (rebinding) cannot redirect the
     * request to a private address.
     */
    static final class SafeDns implements Dns {
        private final SsrfGuard guard;

        SafeDns(SsrfGuard guard) {
            this.guard = guard;
        }

        @Override
        public List<InetAddress> lookup(String hostname) throws UnknownHostException {
            List<InetAddress> addresses = Dns.SYSTEM.lookup(hostname);
            for (InetAddress address : addresses) {
                if (!guard.isAllowed(address)) {
                    throw new UnknownHostException("blocked non-public address for " + hostname);
                }
            }
            return addresses;
        }
    }
}
