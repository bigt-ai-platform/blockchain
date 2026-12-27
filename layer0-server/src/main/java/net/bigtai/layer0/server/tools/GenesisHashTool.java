package net.bigtai.layer0.server.tools;

import net.bigtai.core.Block;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.layer0.params.Layer0Params;

/**
 * Offline L0 genesis hash predictor for the reset runbook and preflight.
 *
 * <p>Builds the genesis exactly as a production node does: {@code new
 * Layer0Params()} (anchor signers, vault scripts and bridge rules from
 * genesis), the configured {@code GENESIS_VALIDATORS} digest and, when set,
 * the genesis CSV. Prints {@code EXPECTED_GENESIS=<hex>},
 * {@code GENESIS_OUTPUTS=<n>} and {@code GENESIS_VALUE_SAT=<n>}.
 */
public final class GenesisHashTool {
    private GenesisHashTool() {
    }

    /** The genesis block the current build and configuration would create. */
    public static Block genesis() {
        return UtilGeneseBlock.createGenesis(new Layer0Params());
    }

    public static void main(String[] args) {
        Block genesis = genesis();
        System.out.println("EXPECTED_GENESIS=" + genesis.getHashAsString());
        System.out.println("GENESIS_OUTPUTS=" + genesis.getTransactions().get(0).getOutputs().size());
        System.out.println("GENESIS_VALUE_SAT="
                + genesis.getTransactions().get(0).getOutput(0).getValue().getValue());
    }
}
