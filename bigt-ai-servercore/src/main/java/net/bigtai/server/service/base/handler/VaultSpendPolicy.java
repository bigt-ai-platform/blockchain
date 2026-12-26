package net.bigtai.server.service.base.handler;

import net.bigtai.core.Block;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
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
     * True when {@code output} pays a vault script this policy governs. A
     * vault-paying output is a lock: value sent there can only be recovered
     * through the module's release protocol, so a plain transfer to the vault
     * strands the funds permanently.
     */
    default boolean isVaultOutput(TransactionOutput output, NetworkParameters params) {
        return false;
    }

    /**
     * True when this block/transaction/output is an authorized creation of a
     * vault output (for the bridge: a complete, valid peg-in lock). Pure
     * function of the block, transaction, output and genesis parameters; never
     * node-local state. Policies that govern output scripts must reject every
     * form they cannot mint and release later.
     */
    default boolean allowsVaultOutput(Block block, Transaction tx, TransactionOutput output,
            NetworkParameters params) {
        return true;
    }

    /**
     * True when this block/transaction/input is an authorized spend of the
     * vault output. Pure function of the block, transaction, input and spent
     * output: never node-local state.
     */
    boolean allowsVaultSpend(Block block, Transaction tx, TransactionInput input,
            UTXO spentOutput, NetworkParameters params);
}
