package net.bigtai.server.service;

import net.bigtai.core.Block;
import net.bigtai.store.BlockStoreInterface;

/**
 * Callback invoked for CROSSTANGLE blocks (cross-chain bridge messages).
 *
 * <p>Implemented by the bridge module so the core server can notify it without
 * depending on it:
 * <ul>
 *   <li>a CROSSTANGLE block is saved locally or received from a peer (batch),
 *       where a layer anchor is validated and recorded;</li>
 * </ul>
 *
 * <p>Confirmation/unconfirmation is handled directly by {@code L0AnchorHandler}
 * (which owns the anchor and vault effects) rather than this callback.
 */
public interface CrosstangleProcessor {

    void onCrosstangleBlockSaved(Block block, BlockStoreInterface store) throws Exception;
}
