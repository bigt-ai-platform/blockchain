package net.bigtangle.server.service;

import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.config.ServerConfiguration;
import net.bigtangle.utils.Json;
import net.bigtangle.utils.OkHttp3Util;

/**
 * Self-registration heartbeat for the {@code bigtangle-seeds} discovery
 * registry (P2).
 *
 * <p>Periodically POSTs this node's public URL + chain to every configured
 * registry so other nodes and clients can discover it. The registry
 * health-checks the candidate ({@code getChainNumber}) before storing, and
 * re-registering the same URL updates it in place, so this is idempotent.
 * Failures are logged and retried on the next tick; registration must never
 * affect consensus.
 *
 * <p>Requires {@code server.serverurl} to be the node's publicly reachable URL.
 * Disable with {@code server.seeds.register=false}.
 */
@Component
public class SeedRegistryRegistrar implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(SeedRegistryRegistrar.class);

    private static final long MIN_INTERVAL_SEC = 15L;

    @Autowired
    NetworkParameters networkParameters;

    @Autowired
    ServerConfiguration serverConfiguration;

    private Thread thread;
    private volatile boolean running = true;

    @PostConstruct
    public void init() {
        if (!enabled()) {
            log.info("seed registry self-registration disabled");
            return;
        }
        thread = new Thread(this::loop, "seed-registry-register");
        thread.setDaemon(true);
        thread.start();
    }

    boolean enabled() {
        ServerConfiguration.Seeds seeds = serverConfiguration.getSeeds();
        return seeds != null && seeds.isRegister();
    }

    private void loop() {
        while (running) {
            try {
                registerOnce();
            } catch (Exception e) {
                log.debug("seed registry register: {}", e.getMessage());
            }
            long interval = Math.max(MIN_INTERVAL_SEC,
                    serverConfiguration.getSeeds() != null
                            ? serverConfiguration.getSeeds().getInterval()
                            : MIN_INTERVAL_SEC);
            try {
                Thread.sleep(interval * 1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Register this node with every configured registry once.
     *
     * @return the number of registries that accepted the registration
     */
    int registerOnce() {
        ServerConfiguration.Seeds seeds = serverConfiguration.getSeeds();
        if (seeds == null || !seeds.isRegister()) {
            return 0;
        }
        String url = serverConfiguration.getServerurl();
        if (url == null || url.isBlank()) {
            log.debug("no server.serverurl set; skipping registry registration");
            return 0;
        }
        String[] registries = registrySeeds();
        if (registries.length == 0) {
            return 0;
        }
        String body = registrationBody(url, seeds.getServertype(), serverConfiguration.getChain(),
                serverConfiguration.isPrunedServermode() ? "fullpruned" : "fullnode");
        int accepted = 0;
        for (String registry : registries) {
            if (registry == null || registry.isBlank()) {
                continue;
            }
            try {
                OkHttp3Util.postString(registry.trim().replaceAll("/+$", "") + "/register", body);
                accepted++;
            } catch (Exception e) {
                log.debug("register at {} failed: {}", registry, e.getMessage());
            }
        }
        if (accepted > 0) {
            log.debug("registered {} (chain={}) at {}/{} registry(ies)", url,
                    serverConfiguration.getChain(), accepted, registries.length);
        }
        return accepted;
    }

    /** Registry bases: {@code server.seeds.urls} override, else the params. */
    String[] registrySeeds() {
        String cfg = serverConfiguration.getSeeds() != null
                ? serverConfiguration.getSeeds().getUrls()
                : null;
        if (cfg != null && !cfg.isBlank()) {
            return cfg.split(",");
        }
        String[] fromParams = networkParameters != null ? networkParameters.registrySeeds() : null;
        return fromParams != null ? fromParams : new String[0];
    }

    /** JSON body for {@code POST /register} ({url, servertype, chain, servermode}). */
    String registrationBody(String url, String servertype, String chain, String servermode) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("url", url == null ? "" : url);
        body.put("servertype", servertype == null ? "" : servertype);
        body.put("chain", chain == null ? "" : chain);
        body.put("servermode", servermode == null ? "" : servermode);
        try {
            return Json.jsonmapper().writeValueAsString(body);
        } catch (Exception e) {
            return "{\"url\":\"" + (url == null ? "" : url) + "\"}";
        }
    }

    @Override
    public void destroy() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
    }
}
