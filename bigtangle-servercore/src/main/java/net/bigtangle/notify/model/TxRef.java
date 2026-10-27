package net.bigtangle.notify.model;

/** A confirmed transaction candidate: chainlength + containing block + tx hash. */
public record TxRef(long chainLength, String blockHash, String txHash) {
}
