package net.bigtai.notify.model;

/**
 * One on-chain output paying the subscribed address.
 *
 * <p>{@code memo} is the sender-supplied note carried by the output — the same
 * value a wallet puts in a payment request's {@code memo} field — so a merchant
 * can correlate a payment with its own order id instead of deriving a fresh
 * address per order. It is part of the signed transaction but is not otherwise
 * validated by the chain: treat it as a matching hint, never as proof that the
 * order's amount or contents were agreed.
 */
public record PaymentOutput(String address, String tokenId, String amount, long outputIndex,
        String memo) {
}
