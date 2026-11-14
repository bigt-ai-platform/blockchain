package net.bigtangle.l1.order.security;

import net.bigtangle.core.BlockType;
import net.bigtangle.params.NetworkParameters;

/**
 * Activation gate for the typed security blocks. The chain must allow the
 * block type and the node must be past the configured activation chainlength.
 * Production deployments should set {@code bigtangle.securities.active=false}
 * until the coordinated validator upgrade is complete.
 */
public final class SecurityActivation {

    public static final String ACTIVE_PROPERTY = "bigtangle.securities.active";
    public static final String ACTIVATION_CHAINLENGTH_PROPERTY = "bigtangle.securities.activationChainlength";

    private SecurityActivation() {
    }

    public static boolean isActive(NetworkParameters params, long chainlength) {
        if (params == null || !params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_SECURITY_ACTION)) {
            return false;
        }
        boolean enabled = Boolean.parseBoolean(System.getProperty(ACTIVE_PROPERTY, "true"));
        long activation = Long.getLong(ACTIVATION_CHAINLENGTH_PROPERTY, 0L);
        return enabled && chainlength >= activation;
    }
}
