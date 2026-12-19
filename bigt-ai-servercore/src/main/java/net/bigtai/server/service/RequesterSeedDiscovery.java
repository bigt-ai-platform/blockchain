package net.bigtai.server.service;

import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import net.bigtai.p2p.DnsDiscoveryResolver;
import net.bigtai.p2p.NodeRecord;
import net.bigtai.p2p.PeerManager;
import net.bigtai.p2p.PeerScore;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.ServerInfo;
import net.bigtai.server.config.ServerConfiguration;

/**
 * <p>
 * Live registry of requester (HTTP API) endpoints for block sync and gossip
 * fallback, so a joining node bootstraps from the network seeds instead of
 * hardcoding the full requester mesh in every application.yml:
 * </p>
 * <ul>
 * <li>{@code server.requester} set — operator override, used alone (test and
 * private meshes stay exactly as configured, and a Test-net node never talks
 * to MainNet seeds)</li>
 * <li>{@code server.requester} empty — candidates are built from
 * {@link NetworkParameters#serverSeeds()} (HTTP seed servers), the enrtree DNS
 * seeds ({@link DnsDiscoveryResolver}, API tcpPort) and the peers discovered
 * by the UDP {@link PeerManager}, best score first</li>
 * </ul>
 * Re-resolved periodically like {@link net.bigtai.kafka.KafkaSeedDiscovery}
 * so a node started before any seed answers still finds peers later.
 */
@Component
public class RequesterSeedDiscovery implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(RequesterSeedDiscovery.class);

    private static final long REFRESH_INTERVAL_SEC = 60;

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private ServerConfiguration serverConfiguration;

    @Autowired(required = false)
    private PeerManager peerManager;

    private volatile Set<String> requesters = new LinkedHashSet<>();
    // Peer URL -> pruned-below chain length from its getChainNumber probe (0 = full history).
    private final Map<String, Long> prunedChainLength = new ConcurrentHashMap<>();
    // Peer URL -> time of its last successful getChainNumber probe.
    private final Map<String, Long> lastProbeMillis = new ConcurrentHashMap<>();

    /** Only peers probed this recently are shared with other nodes. */
    static final long SHARE_FRESH_MS = TimeUnit.MINUTES.toMillis(10);
    static final int SHARE_MAX = 100;
    /** Peer lists fetched per refresh, and new URLs accepted from them. */
    static final int EXCHANGE_PEERS = 5;
    static final int EXCHANGE_MAX_NEW = 50;
    /** Hard cap on discovered requester endpoints (peer-exchange/DNS/UDP Sybil). */
    static final int MAX_REQUESTERS = 256;
    private Thread refresher;
    private volatile boolean running = true;

    @PostConstruct
    public void init() {
        refresh();
        refresher = new Thread(this::refreshLoop, "requester-seed-discovery");
        refresher.setDaemon(true);
        refresher.start();
    }

    private void refreshLoop() {
        while (running) {
            try {
                Thread.sleep(TimeUnit.SECONDS.toMillis(REFRESH_INTERVAL_SEC));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            refresh();
        }
    }

    /** Rebuild the candidate requester list from config and the seeds. */
    public void refresh() {
        Set<String> found = new LinkedHashSet<>();
        String cfg = serverConfiguration.getRequester();
        if (cfg != null && !cfg.isBlank()) {
            // Operator override: the configured mesh is the whole list, in
            // config order. No dynamic merge — deterministic behaviour for
            // test and private nets, and no cross-net seed traffic.
            for (String s : cfg.split(",")) {
                addConfigured(found, s);
            }
        } else {
            // Discovery registries (bigt-ai-seeds): per-chain live node URLs.
            // Registry entries are hints only — each URL is still health-checked
            // and ranked by the sync path (SyncBlockService.syncChain).
            for (String registry : registrySeeds()) {
                if (registry == null || registry.isBlank()) {
                    continue;
                }
                try {
                    for (String url : ServerInfoClient.activeUrlsForChain(
                            ServerInfoClient.list(registry.trim()), serverConfiguration.getChain())) {
                        addDiscovered(found, url);
                    }
                } catch (Exception e) {
                    log.debug("seed registry {} failed: {}", registry, e.getMessage());
                }
            }
            // Chain API seeds from the network params. Scheme-aware: a full URL
            // is kept as-is, a bare "host:port" gets the legacy http:// prefix.
            String[] seeds = networkParameters.serverSeeds();
            if (seeds != null) {
                for (String seed : seeds) {
                    if (seed != null && !seed.isBlank()) {
                        addConfigured(found, toUrl(seed));
                    }
                }
            }
            // DNS (enrtree) discovery records carry the API tcpPort.
            String[] dnsSeeds = networkParameters.getDnsSeeds();
            if (dnsSeeds != null) {
                for (String seed : dnsSeeds) {
                    try {
                        for (NodeRecord r : DnsDiscoveryResolver.resolve(seed)) {
                            if (r.getTcpPort() > 0) {
                                addDiscovered(found, "http://" + r.getHost() + ":" + r.getTcpPort());
                            }
                        }
                    } catch (Exception e) {
                        log.debug("DNS seed {} resolution failed: {}", seed, e.getMessage());
                    }
                }
            }
            // Peer exchange: verified peers of nodes we already know, so discovery
            // keeps working when every registry is down. Candidates only; sync
            // still checks each one's chain and history.
            int exchanged = 0;
            List<String> known = new ArrayList<>(requesters);
            for (int i = 0; i < Math.min(EXCHANGE_PEERS, known.size()) && exchanged < EXCHANGE_MAX_NEW; i++) {
                try {
                    for (String url : ServerInfoClient.activeUrlsForChain(
                            ServerInfoClient.list(known.get(i)), serverConfiguration.getChain())) {
                        if (exchanged >= EXCHANGE_MAX_NEW) {
                            break;
                        }
                        if (url.matches("(?i)^https?://\\S+$") && addDiscovered(found, url)) {
                            exchanged++;
                        }
                    }
                } catch (Exception e) {
                    log.debug("peer list from {} failed: {}", known.get(i), e.getMessage());
                }
            }
            // Peers from UDP discovery, best score first — they join last so
            // the deterministic seeds keep failover priority.
            if (peerManager != null) {
                try {
                    List<NodeRecord> records = peerManager.getRoutingTable().getAllEntries();
                    long maxChain = records.stream().mapToLong(r -> {
                        PeerScore s = peerManager.getScore(r.getNodeId());
                        return s == null ? 0 : s.getChainLength();
                    }).max().orElse(1);
                    records.sort(Comparator.comparingDouble((NodeRecord r) -> {
                        PeerScore s = peerManager.getScore(r.getNodeId());
                        return s == null ? Double.NEGATIVE_INFINITY : s.compute(maxChain);
                    }).reversed());
                    for (NodeRecord r : records) {
                        if (r.getTcpPort() > 0) {
                            addDiscovered(found, "http://" + r.getHost() + ":" + r.getTcpPort());
                        }
                    }
                } catch (Exception e) {
                    log.debug("peer requester merge failed: {}", e.getMessage());
                }
            }
        }
        if (!found.isEmpty()) {
            requesters = found;
            log.info("Requester discovery: {} endpoint(s) known", found.size());
        }
    }

    private void addConfigured(Set<String> set, String url) {
        String normalized = normalizeRequesterUrl(url);
        if (normalized != null) {
            set.add(normalized);
        }
    }

    /**
     * Add a requester URL learned from an untrusted channel (registry, DNS,
     * peer exchange, UDP). Rejects non-http(s) schemes, credentials, and
     * loopback/link-local literal targets, and caps the total discovered
     * endpoint count so a Sybil flood cannot grow the requester set without
     * bound (2026-12-22 review item 24).
     */
    static boolean addDiscovered(Set<String> set, String url) {
        if (set == null || set.size() >= MAX_REQUESTERS) {
            return false;
        }
        String normalized = normalizeRequesterUrl(url);
        if (normalized == null || !isSafeDiscoveredUrl(normalized)) {
            return false;
        }
        return set.add(normalized);
    }

    static String normalizeRequesterUrl(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String candidate = url.trim();
        if (!candidate.contains("://")) {
            candidate = "http://" + candidate;
        }
        candidate = normalizeBase(candidate);
        try {
            URI uri = new URI(candidate);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
                return null;
            }
            if (uri.getHost() == null || uri.getHost().isBlank() || uri.getUserInfo() != null) {
                return null;
            }
            return candidate;
        } catch (Exception invalid) {
            return null;
        }
    }

    static boolean isSafeDiscoveredUrl(String normalizedUrl) {
        try {
            URI uri = new URI(normalizedUrl);
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return false;
            }
            String literal = host.toLowerCase(Locale.ROOT);
            if (literal.startsWith("[") && literal.endsWith("]")) {
                literal = literal.substring(1, literal.length() - 1);
            }
            // A trailing dot is a fully-qualified name alias: "localhost." and
            // "127.0.0.1." must be checked like their dotless forms.
            while (literal.endsWith(".")) {
                literal = literal.substring(0, literal.length() - 1);
            }
            if (literal.isEmpty()) {
                return false;
            }
            if (literal.equals("localhost") || literal.endsWith(".localhost")) {
                return false;
            }
            if (isAmbiguousNumericHost(literal)) {
                // Numeric/ambiguous host forms (integer, hex, octal, short
                // dotted) are never legitimate requesters and can alias
                // loopback/link-local differently across resolvers.
                return false;
            }
            // Resolve EVERY host (not only obvious literals): an arbitrary
            // hostname can alias loopback/link-local/unspecified/multicast.
            // Fail closed when the name cannot be resolved.
            InetAddress[] addresses = InetAddress.getAllByName(literal);
            if (addresses == null || addresses.length == 0) {
                return false;
            }
            for (InetAddress address : addresses) {
                if (address.isLoopbackAddress()
                        || address.isLinkLocalAddress()
                        || address.isAnyLocalAddress()
                        || address.isMulticastAddress()) {
                    return false;
                }
            }
            return true;
        } catch (Exception invalid) {
            return false;
        }
    }

    /**
     * True for numeric/ambiguous host forms that resolvers interpret
     * inconsistently: bare integers, hex/octal/short dotted forms, and
     * anything that is not a canonical dotted-quad IPv4 literal. A canonical
     * IPv4 literal and an IPv6 literal (colon) are still resolved and
     * address-checked by the caller.
     */
    private static boolean isAmbiguousNumericHost(String literal) {
        if (literal.indexOf(':') >= 0) {
            return false; // IPv6 literal, address-checked after resolution
        }
        String[] labels = literal.split("\\.", -1);
        for (String label : labels) {
            if (label.isEmpty()) {
                return true;
            }
            boolean decimal = label.chars().allMatch(c -> c >= '0' && c <= '9');
            boolean hex = (label.startsWith("0x") || label.startsWith("0X"))
                    && label.length() > 2
                    && label.substring(2).chars().allMatch(c -> Character.digit(c, 16) >= 0);
            if (!decimal && !hex) {
                return false; // ordinary hostname label
            }
        }
        if (labels.length != 4) {
            return true;
        }
        for (String label : labels) {
            if (!label.chars().allMatch(c -> c >= '0' && c <= '9')) {
                return true; // hex label in a dotted form
            }
            if (label.length() > 3 || (label.length() > 1 && label.charAt(0) == '0')) {
                return true; // leading-zero / octal ambiguity
            }
            if (Integer.parseInt(label) > 255) {
                return true;
            }
        }
        return false;
    }

    /**
     * Registry base URLs: the {@code server.seeds} override (comma-separated)
     * when set, otherwise the network parameters' registry seeds.
     */
    String[] registrySeeds() {
        String cfg = serverConfiguration.getSeeds() != null ? serverConfiguration.getSeeds().getUrls() : null;
        if (cfg != null && !cfg.isBlank()) {
            return cfg.split(",");
        }
        String[] fromParams = networkParameters.registrySeeds();
        return fromParams != null ? fromParams : new String[0];
    }

    /**
     * Normalize a base URL: collapse duplicated schemes
     * ({@code http://http://host} — seen when a caller prepends a scheme to an
     * operator value that already has one) and strip a trailing slash. A bare
     * {@code host:port} is returned unchanged; callers add the scheme.
     */
    public static String normalizeBase(String url) {
        String s = url == null ? "" : url.trim();
        while (true) {
            int i = s.indexOf("://");
            if (i < 0) break;
            String rest = s.substring(i + 3);
            if (rest.startsWith("http://") || rest.startsWith("https://")) {
                s = rest;
            } else {
                break;
            }
        }
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /** Keep a full URL as-is; prefix a bare {@code host:port} with {@code http://}. */
    static String toUrl(String seed) {
        String s = normalizeBase(seed);
        return s.contains("://") ? s : "http://" + s;
    }

    /**
     * Current candidate list in failover order (operator config first, then
     * seeds, then scored peers), with peers known to have pruned history moved
     * behind the rest. Never null; empty only when nothing is configured and no
     * seed answered.
     */
    public List<String> getRequesters() {
        List<String> list = new ArrayList<>(requesters);
        list.sort(Comparator.comparing((String s) -> prunedChainLength.getOrDefault(s, 0L) > 0));
        return List.copyOf(list);
    }

    /** Records a peer's advertised pruned-below chain length (0 = full history). */
    public void recordPrunedChainLength(String server, long chainLength) {
        prunedChainLength.put(server.trim(), chainLength);
        lastProbeMillis.put(server.trim(), System.currentTimeMillis());
    }

    /**
     * Peers that answered a getChainNumber probe within {@link #SHARE_FRESH_MS},
     * plus this node's own public URL, in the registry's {@code ServerInfo} form.
     */
    public List<ServerInfo> verifiedPeers() {
        List<ServerInfo> out = new ArrayList<>();
        String chain = serverConfiguration.getChain();
        String self = serverConfiguration.getServerurl();
        if (self != null && !self.isBlank()) {
            out.add(serverInfo(self.trim(), chain, serverConfiguration.isPrunedServermode()));
        }
        long cutoff = System.currentTimeMillis() - SHARE_FRESH_MS;
        for (Map.Entry<String, Long> e : lastProbeMillis.entrySet()) {
            if (out.size() >= SHARE_MAX) {
                break;
            }
            if (e.getValue() >= cutoff && !e.getKey().equals(self == null ? null : self.trim())) {
                out.add(serverInfo(e.getKey(), chain, prunedChainLength.getOrDefault(e.getKey(), 0L) > 0));
            }
        }
        return out;
    }

    private static ServerInfo serverInfo(String url, String chain, boolean pruned) {
        ServerInfo s = new ServerInfo();
        s.setUrl(url);
        s.setServertype("bigtangle");
        s.setChain(chain);
        s.setServermode(pruned ? "fullpruned" : "fullnode");
        s.setStatus("active");
        return s;
    }

    /** The peer's pruned-below chain length, or null if it was never probed. */
    public Long prunedChainLength(String server) {
        return prunedChainLength.get(server.trim());
    }

    @Override
    public void destroy() {
        running = false;
        if (refresher != null) {
            refresher.interrupt();
        }
    }
}
