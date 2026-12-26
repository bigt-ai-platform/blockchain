package net.bigtai.bridge;

import java.util.Locale;
import java.util.Map;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.base.handler.VaultSpendPolicy;

/**
 * C2 (2026-12-25 review): a genesis-fixed vault output may only be spent by a
 * CROSSTANGLE transaction carrying a structurally valid {@link VaultReleaseInfo}
 * that matches the spent outpoint and the chain owning the vault script.
 *
 * <p>F4 (2026-12-26 review): the full burn/anchor binding exists only on the
 * layer-0 release chain ({@code NetworkParameters.isBridgeVaultReleaseChain}),
 * where {@code L0AnchorHandler} then validates the confirmed matching burn.
 * On any other chain there is no burn-anchor state to bind a release to, so a
 * vault-script spend is deterministically rejected here instead of accepted on
 * a fabricated {@code VaultReleaseInfo}. This keeps the chain-agnostic
 * servercore hook pattern: the policy decides by genesis-fixed parameters,
 * never by local state.</p>
 */
public final class BridgeVaultSpendPolicy implements VaultSpendPolicy {

    @Override
    public boolean isVaultOutput(UTXO spentOutput, NetworkParameters params) {
        if (spentOutput == null || params == null || params.getBridgeVaultScripts() == null) {
            return false;
        }
        String scriptHex;
        if (spentOutput.getScriptHex() != null) {
            scriptHex = spentOutput.getScriptHex();
        } else if (spentOutput.getScript() != null) {
            scriptHex = Utils.HEX.encode(spentOutput.getScript().getProgram());
        } else {
            return false;
        }
        String normalized = scriptHex.trim().toLowerCase(Locale.ROOT);
        for (String vault : params.getBridgeVaultScripts().values()) {
            if (vault != null && normalized.equals(vault.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean allowsVaultSpend(Block block, Transaction tx, TransactionInput input,
            UTXO spentOutput, NetworkParameters params) {
        if (block == null || tx == null || input == null || spentOutput == null || params == null) {
            return false;
        }
        // F4: only the release chain has the confirmed burn-anchor state that
        // makes a burn-bound vault spend valid; every other chain rejects it.
        if (!params.isBridgeVaultReleaseChain()) {
            return false;
        }
        if (block.getBlockType() != BlockType.BLOCKTYPE_CROSSTANGLE) {
            return false;
        }
        if (!VaultReleaseInfo.DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return false;
        }
        VaultReleaseInfo info;
        try {
            info = VaultReleaseInfo.fromBytes(tx.getData());
        } catch (Exception malformed) {
            return false;
        }
        if (info == null || info.getChainId() == null || info.getChainId().isEmpty()
                || info.getAnchorBlockHash() == null || info.getAnchorBlockHash().isEmpty()
                || info.getRecipient() == null || info.getRecipient().isEmpty()
                || info.getTokenIdHex() == null || info.getTokenIdHex().isEmpty()
                || info.getAmount() <= 0 || info.getVaultRef() == null) {
            return false;
        }
        if (input.getOutpoint() == null
                || !info.matches(input.getOutpoint().getBlockHash(), input.getOutpoint().getIndex())) {
            return false;
        }
        // The declared chain must be the chain whose genesis vault script this
        // output actually pays. Otherwise a release could name another chain's
        // vault and pass the structural check while spending the wrong chain's
        // collateral.
        Map<String, String> vaults = params.getBridgeVaultScripts();
        String expected = vaults == null ? null : vaults.get(info.getChainId());
        if (expected == null || expected.trim().isEmpty()) {
            return false;
        }
        String actual = spentOutput.getScript() != null
                ? Utils.HEX.encode(spentOutput.getScript().getProgram())
                : spentOutput.getScriptHex();
        return actual != null && actual.trim().equalsIgnoreCase(expected.trim());
    }
}
