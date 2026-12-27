package net.bigtai.server.service;

import java.util.concurrent.atomic.AtomicReference;

import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;

/** Process-wide, idempotent registry for the retained-bootstrap provider. */
public final class BridgeRetainedBootstrapProviderRegistry {

    private static final AtomicReference<BridgeRetainedBootstrapProvider> PROVIDER =
            new AtomicReference<>();

    private BridgeRetainedBootstrapProviderRegistry() {
    }

    public static void register(BridgeRetainedBootstrapProvider provider) {
        if (provider != null) {
            PROVIDER.set(provider);
        }
    }

    public static void clear() {
        PROVIDER.set(null);
    }

    public static BridgeRetainedBootstrapProvider get() {
        return PROVIDER.get();
    }

    public static String retainedSpecs(NetworkParameters params, BlockStoreInterface store,
            String sourceChainId) throws Exception {
        BridgeRetainedBootstrapProvider provider = PROVIDER.get();
        if (provider == null) {
            throw new IllegalStateException(
                    "no bridge retained-bootstrap provider is registered on this node");
        }
        return provider.retainedSpecs(params, store, sourceChainId);
    }
}
