package net.bigtai.server.service;

import java.util.HashMap;
import java.util.Map;

/** A small, bounded, temporarily quarantining scoreboard for sync requesters. */
final class SyncPeerFailureTracker {
    private final int failureThreshold;
    private final long quarantineMs;
    private final Map<String, Failure> failures = new HashMap<>();

    SyncPeerFailureTracker(int failureThreshold, long quarantineMs) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.quarantineMs = Math.max(0L, quarantineMs);
    }

    synchronized boolean shouldSkip(String peer, long now) {
        if (peer == null) {
            return false;
        }
        Failure failure = failures.get(normalize(peer));
        if (failure == null) {
            return false;
        }
        if (now - failure.lastFailureMs >= quarantineMs) {
            failures.remove(normalize(peer));
            return false;
        }
        return failure.count >= failureThreshold;
    }

    synchronized void recordSuccess(String peer) {
        if (peer != null) {
            failures.remove(normalize(peer));
        }
    }

    synchronized void recordFailure(String peer, long now) {
        if (peer == null) {
            return;
        }
        String key = normalize(peer);
        Failure failure = failures.get(key);
        if (failure == null || now - failure.lastFailureMs >= quarantineMs) {
            failure = new Failure();
            failures.put(key, failure);
        }
        failure.lastFailureMs = now;
        failure.count = Math.min(failureThreshold, failure.count + 1);
    }

    private static String normalize(String peer) {
        return peer.trim();
    }

    private static final class Failure {
        private int count;
        private long lastFailureMs;
    }
}
