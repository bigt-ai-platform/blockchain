package net.bigtangle.notify.model;

/**
 * The persisted Casper finalized checkpoint, read directly from
 * {@code pos_state} (service {@code casper}, key {@code ckpt_<epoch>}) and
 * translated to a reward chainlength through {@code txreward}.
 *
 * <p>This mirrors {@code CasperService.restoreState()} / {@code
 * BridgeService.isAnchorFinalized(...)} without booting the consensus stack.
 */
public record FinalizedCheckpoint(long epoch, String blockHash, long chainLength) {
}
