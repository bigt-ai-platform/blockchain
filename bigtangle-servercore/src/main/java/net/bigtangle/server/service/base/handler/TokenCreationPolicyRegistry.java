package net.bigtangle.server.service.base.handler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide registry for {@link TokenCreationPolicy} implementations. L1
 * modules register their token policies at startup, mirroring the
 * {@link BlockTypeHandler} registry.
 */
public final class TokenCreationPolicyRegistry {

    private static final List<TokenCreationPolicy> POLICIES = new CopyOnWriteArrayList<>();

    private TokenCreationPolicyRegistry() {
    }

    public static void register(TokenCreationPolicy policy) {
        if (policy != null) {
            // Multiple Spring contexts can share one JVM (tests, local shells);
            // replace the previous instance of the same policy class instead of
            // accumulating duplicates.
            POLICIES.removeIf(existing -> existing.getClass().equals(policy.getClass()));
            POLICIES.add(policy);
        }
    }

    public static List<TokenCreationPolicy> policies() {
        return POLICIES;
    }

    public static void clear() {
        POLICIES.clear();
    }
}
