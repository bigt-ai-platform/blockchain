package net.bigtai.server.service.base.handler;

import net.bigtai.core.Block;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.params.NetworkParameters;

/**
 * Chain-agnostic consensus hook for spending a genesis-fixed bridge vault
 * output. The core transaction validator consults every registered policy for
 * every non-coinbase input; a vault output may only be spent by the module's
 * authorized protocol path (for the bridge: a CROSSTANGLE transaction carrying
 * a valid {@code VaultReleaseInfo} that the layer-0 handler then validates
 * against the confirmed burn anchor).
 */
public interface VaultSpendPolicy {

    /** True when {@code spentOutput} pays a vault script this policy governs. */
    boolean isVaultOutput(UTXO spentOutput, NetworkParameters params);

    /**
     * True when this block/transaction/input is an authorized spend of the
     * vault output. Pure function of the block, transaction, input and spent
     * output: never node-local state.
     */
    boolean allowsVaultSpend(Block block, Transaction tx, TransactionInput input,
            UTXO spentOutput, NetworkParameters params);
}
