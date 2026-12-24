package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.GenesisValidators;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;

/**
 * Produces the genesis-fixed bridge bootstrap specification for this chain:
 * epoch 0, the chain's genesis block hash and the weighted genesis validator
 * snapshot. Deployment tooling can collect it from each chain and configure
 * every destination node with the source chain's value via
 * {@code BRIDGE_BOOTSTRAP_STATES}. The value is derived from consensus facts,
 * not local mutable state.
 */
public final class BridgeBootstrapSupport {

    private BridgeBootstrapSupport() {
    }

    public static String currentChainSpec(NetworkParameters params) {
        if (params == null) {
            throw new IllegalArgumentException("network parameters are required");
        }
        List<GenesisValidators.Entry> configured = GenesisValidators.configured();
        if (configured == null || configured.isEmpty()) {
            throw new IllegalStateException(
                    "GENESIS_VALIDATORS is not configured; cannot derive bridge bootstrap");
        }
        List<BridgeValidatorSetCommitment.Entry> entries = new ArrayList<>();
        for (GenesisValidators.Entry entry : configured) {
            BigInteger weight = StakeService.effectiveBalance(entry.amount);
            if (entry.pubkey != null && entry.pubkey.length > 0 && weight.signum() > 0) {
                entries.add(new BridgeValidatorSetCommitment.Entry(entry.pubkey, weight));
            }
        }
        if (entries.isEmpty()) {
            throw new IllegalStateException(
                    "GENESIS_VALIDATORS has no positive-weight validator");
        }
        byte[] setBytes = BridgeValidatorSetCommitment.encode(entries);
        String genesis = UtilGeneseBlock.createGenesis(params).getHash().toString();
        return "0:" + genesis + ":" + Utils.HEX.encode(setBytes);
    }
}
