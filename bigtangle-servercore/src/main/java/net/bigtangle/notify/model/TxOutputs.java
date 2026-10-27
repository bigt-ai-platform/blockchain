package net.bigtangle.notify.model;

import java.util.List;

/** All confirmed outputs of one transaction, with the block that confirmed it. */
public record TxOutputs(String blockHash, long chainLength, List<PaymentOutput> outputs) {
}
