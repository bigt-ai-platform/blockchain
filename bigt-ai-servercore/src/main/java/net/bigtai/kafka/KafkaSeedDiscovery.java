package net.bigtai.kafka;

import java.util.ArrayList;
import java.util.List;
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
import net.bigtai.params.NetworkParameters;

/**
 * Live registry of Kafka bootstrap endpoints, filled from three sources in
 * increasing freshness:
 * <ol>
 * <li>static {@code kafka.bootstrapServers} config</li>
 * <li>DNS seeds (enrtree) — re-resolved periodically so a node started before
 * any broker exists still finds one later (the old code resolved once at init
 * and stayed empty forever)</li>
 * <li>gossip advertisements from peers ({@link #addDiscovered})</li>
 * </ol>
 * Consumers: {@link KafkaMessageProducer}, {@link AbstractStreamHandler},
 * {@code GossipProtocol} (advert ingestion).
 */
@Component
public class KafkaSeedDiscovery implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(KafkaSeedDiscovery.class);

    private static final int DEFAULT_KAFKA_PORT = 9092;
    private static final long REFRESH_INTERVAL_SEC = 60;
    /** 2026-12-22 item 24: cap the live broker set and validate advertised endpoints. */
    private static final int MAX_BROKERS = 64;

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private KafkaConfiguration kafkaConfiguration;

    private final Set<String> brokers = ConcurrentHashMap.newKeySet();
    /** True when operator config or trusted DNS seeds define the broker set. */
    private volatile boolean operatorOrDnsTrusted;
    private Thread refresher;
    private volatile boolean running = true;

    @PostConstruct
    public void init() {
        String staticCfg = kafkaConfiguration.getBootstrapServers();
        if (staticCfg != null && !staticCfg.isBlank()) {
            operatorOrDnsTrusted = true;
            addDiscovered(staticCfg.split(","));
            log.info("Kafka discovery seeded from config: {}", staticCfg);
        } else if (networkParameters != null && networkParameters.getDnsSeeds() != null
                && networkParameters.getDnsSeeds().length > 0) {
            operatorOrDnsTrusted = true;
        }
        refreshFromDns();
        refresher = new Thread(this::refreshLoop, "kafka-seed-discovery");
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
            refreshFromDns();
        }
    }

    /** Resolve DNS seeds and merge candidates into the live set. */
    public void refreshFromDns() {
        String[] seeds = networkParameters.getDnsSeeds();
        if (seeds == null || seeds.length == 0) {
            return;
        }
        List<String> found = new ArrayList<>();
        for (String seed : seeds) {
            try {
                List<NodeRecord> records = DnsDiscoveryResolver.resolve(seed);
                for (NodeRecord r : records) {
                    int port = r.getTcpPort() > 0 ? r.getTcpPort() : DEFAULT_KAFKA_PORT;
                    found.add(r.getHost() + ":" + port);
                }
            } catch (Exception e) {
                log.debug("DNS seed {} resolution failed: {}", seed, e.getMessage());
            }
        }
        if (!found.isEmpty()) {
            addDiscovered(found.toArray(new String[0]));
            log.info("Kafka discovery: {} broker endpoint(s) known", brokers.size());
        }
    }

    /** Merge gossip-advertised (or config) endpoints into the live set. */
    public void addDiscovered(String... endpoints) {
        if (endpoints == null) {
            return;
        }
        for (String s : endpoints) {
            if (brokers.size() >= MAX_BROKERS) {
                return;
            }
            String normalized = validEndpoint(s);
            if (normalized != null) {
                brokers.add(normalized);
            }
        }
    }

    /**
     * 2026-12-22 item 24: an unauthenticated gossip peer may advertise its own
     * Kafka brokers. When the operator configured static bootstrap servers (or
     * the chain has trusted DNS seeds), ignore adverts so a peer cannot eclipse
     * the broker list; always validate and cap the endpoints that are accepted.
     */
    public void addGossipAdvertised(String... endpoints) {
        if (operatorOrDnsTrusted || endpoints == null) {
            return;
        }
        if (endpoints.length > 16) {
            String[] capped = new String[16];
            System.arraycopy(endpoints, 0, capped, 0, capped.length);
            endpoints = capped;
        }
        addDiscovered(endpoints);
    }

    private static String validEndpoint(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 255) {
            return null;
        }
        // host[:port] or [ipv6]:port — no scheme, whitespace, or control bytes.
        if (s.contains("://") || s.chars().anyMatch(c -> c <= 0x20 || c >= 0x7f)) {
            return null;
        }
        int colon = s.lastIndexOf(':');
        if (colon >= 0 && !s.startsWith("[")) {
            if (s.indexOf(':') != colon || colon == 0) {
                return null;
            }
            String port = s.substring(colon + 1);
            if (port.isEmpty() || port.length() > 5
                    || !port.chars().allMatch(Character::isDigit)) {
                return null;
            }
            if (Integer.parseInt(port) > 65535) {
                return null;
            }
        }
        return s;
    }

    /**
     * Current bootstrap list as a comma-joined string, or {@code null} when
     * nothing has been discovered yet.
     */
    public String bootstrapServers() {
        if (brokers.isEmpty()) {
            return null;
        }
        // Sorted for stable ordering across calls/nodes.
        List<String> sorted = new ArrayList<>(brokers);
        sorted.sort(String::compareTo);
        return String.join(",", sorted);
    }

    @Override
    public void destroy() {
        running = false;
        if (refresher != null) {
            refresher.interrupt();
        }
    }
}
