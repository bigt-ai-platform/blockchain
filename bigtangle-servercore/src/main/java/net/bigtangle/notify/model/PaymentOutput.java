package net.bigtangle.notify.model;

/** One on-chain output paying the subscribed address. */
public record PaymentOutput(String address, String tokenId, String amount, long outputIndex) {
}
