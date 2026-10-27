package net.bigtangle.notify.model;

import java.util.List;

/**
 * Callback body. Kept small and self-describing so the receiver can verify the
 * payment on-chain instead of trusting the notifier.
 *
 * <p>{@code finalityDepth} is {@code checkpointChainLength - chainlength} (the
 * number of finalized reward chainlengths after the payment block), not a
 * generic confirmation count.
 */
public record NotificationEvent(
        String eventId,
        String event,
        long createdAt,
        String subscriptionId,
        String chain,
        String txHash,
        String blockHash,
        long chainLength,
        String finality,
        long checkpointEpoch,
        String checkpointHash,
        long checkpointChainLength,
        long finalityDepth,
        List<PaymentOutput> payments) {
}
