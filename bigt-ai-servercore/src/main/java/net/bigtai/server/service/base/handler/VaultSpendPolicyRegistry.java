package net.bigtai.server.service.base.handler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide registry for {@link VaultSpendPolicy} implementations. Modules
 * register their vault policy at startup; registration replaces an existing
 * policy of the same class so multiple Spring contexts in one JVM do not
 * accumulate duplicates.
 */
public final class VaultSpendPolicyRegistry {

    private static final List<VaultSpendPolicy> POLICIES = new CopyOnWriteArrayList<>();

    private VaultSpendPolicyRegistry() {
    }

    public static void register(VaultSpendPolicy policy) {
        if (policy != null) {
            POLICIES.removeIf(existing -> existing.getClass().equals(policy.getClass()));
            POLICIES.add(policy);
        }
    }

    public static List<VaultSpendPolicy> policies() {
        return POLICIES;
    }

    public static void clear() {
        POLICIES.clear();
    }
}
