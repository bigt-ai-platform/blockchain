package net.bigtai.l1.order.security;

import net.bigtai.core.BlockType;
import net.bigtai.params.NetworkParameters;

/**
 * Activation gate for the typed security blocks.
 *
 * <p>The gate is a consensus rule, so it is pinned to the chain and a height
 * compiled into the release — never to a JVM system property. Two validators
 * running identical jars with different {@code -D} values used to disagree on
 * whether a security block was valid, which is a fork, not a configuration
 * difference. Enabling the block types on a chain is done by
 * {@link NetworkParameters#getAllowedBlockTypes()}; moving the activation
 * height is a coordinated upgrade that ships a new release.</p>
 */
public final class SecurityActivation {

    /**
     * Chainlength from which typed security blocks are valid on a chain that
     * allows {@link BlockType#BLOCKTYPE_SECURITY_ACTION}. Consensus constant:
     * change only in a coordinated release, and keep every validator's build
     * identical.
     */
    public static final long ACTIVATION_CHAINLENGTH = 0L;

    private SecurityActivation() {
    }

    public static boolean isActive(NetworkParameters params, long chainlength) {
        if (!isAllowed(params)) {
            return false;
        }
        return chainlength >= ACTIVATION_CHAINLENGTH;
    }

    /**
     * Height-independent part of the gate: whether this chain allows typed
     * security blocks at all. {@code checkFull} runs before a block has an
     * authoritative chainlength (-1), so it may only consult this.
     */
    public static boolean isAllowed(NetworkParameters params) {
        return params != null && params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_SECURITY_ACTION);
    }
}
