package net.bigtangle.notify.model;

/** Best-effort {@code transactionstatus} view used as a fallback for txs without outputs. */
public record TxStatus(String blockHash, Long chainLength, String status) {
}
