package net.bigtai.server.config;

import net.bigtai.params.NetworkParameters;

/**
 * 2026-12-20 review item 12: the slot interval and the single-proposer election
 * mode are CONSENSUS inputs, but each node's Spring configuration used to copy
 * its own {@code pos.slotIntervalMs} / {@code pos.singleProposer} property into
 * the chain parameters, and {@code SlotService} then compared the property with
 * that same copy — a tautology. Two nodes with different properties could
 * diverge.
 *
 * <p>The production params classes now fix both values. A node-local property
 * may only CONFIRM them: a disagreement fails startup instead of silently
 * changing this node's consensus rules. Test params (SERVER_NET=Test) are a
 * disposable harness chain, so the launch property still defines them.
 */
public final class ChainClockConfiguration {

    private ChainClockConfiguration() {
    }

    public static NetworkParameters apply(NetworkParameters params, boolean testNetwork,
            long configuredSlotIntervalMs, boolean configuredSingleProposer) {
        if (params == null) {
            throw new IllegalStateException("NetworkParameters is required");
        }
        if (testNetwork) {
            params.setSlotIntervalMs(configuredSlotIntervalMs > 0
                    ? configuredSlotIntervalMs : params.getSlotIntervalMs());
            params.setSingleProposer(configuredSingleProposer);
            return params;
        }
        if (configuredSlotIntervalMs > 0
                && configuredSlotIntervalMs != params.getSlotIntervalMs()) {
            throw new IllegalStateException("pos.slotIntervalMs=" + configuredSlotIntervalMs
                    + " disagrees with the chain parameter " + params.getSlotIntervalMs());
        }
        if (configuredSingleProposer != params.isSingleProposer()) {
            throw new IllegalStateException("pos.singleProposer=" + configuredSingleProposer
                    + " disagrees with the chain parameter " + params.isSingleProposer());
        }
        return params;
    }
}
