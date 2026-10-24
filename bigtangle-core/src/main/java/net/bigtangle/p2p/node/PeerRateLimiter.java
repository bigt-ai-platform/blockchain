package net.bigtangle.p2p.node;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-peer, per-message-type rate limiter. Cheap work (counter + clock) runs
 * before any payload parse or signature verification, so a peer cannot force
 * ML-DSA work by flooding cheap frames.
 */
public final class PeerRateLimiter {

    private static final Map<String, Integer> DEFAULT_LIMITS = Map.ofEntries(
            Map.entry("inv", 500),
            Map.entry("getdata", 200),
            Map.entry("block", 20),
            Map.entry("tx", 200),
            Map.entry("attestation", 100),
            Map.entry("addr", 10),
            Map.entry("getaddr", 10),
            Map.entry("getheaders", 20),
            Map.entry("headers", 20),
            Map.entry("ping", 10),
            Map.entry("pong", 50));

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final Map<String, Integer> limits;

    public PeerRateLimiter() {
        this(DEFAULT_LIMITS);
    }

    public PeerRateLimiter(Map<String, Integer> limits) {
        this.limits = Map.copyOf(limits);
    }

    public boolean allow(String command) {
        Integer limit = limits.get(command);
        if (limit == null) {
            limit = 100;
        }
        long second = System.currentTimeMillis() / 1000;
        Window window = windows.compute(command, (key, current) ->
                (current == null || current.second != second) ? new Window(second, 0) : current);
        synchronized (window) {
            if (window.second != second) {
                window.second = second;
                window.count = 0;
            }
            window.count++;
            return window.count <= limit;
        }
    }

    private static final class Window {
        private long second;
        private int count;

        private Window(long second, int count) {
            this.second = second;
            this.count = count;
        }
    }
}
