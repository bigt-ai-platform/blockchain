package net.bigtangle.notify;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import net.bigtangle.notify.model.FinalizedCheckpoint;
import net.bigtangle.notify.model.NotificationEvent;
import net.bigtangle.notify.model.NotificationSubscription;
import net.bigtangle.notify.model.PaymentOutput;
import net.bigtangle.notify.model.TxOutputs;
import net.bigtangle.notify.model.TxRef;
import net.bigtangle.notify.model.TxStatus;
import net.bigtangle.utils.Json;

/**
 * Scans confirmed outputs for FINALIZED payments and enqueues callbacks.
 *
 * <p>Why outputs and not {@code transactionstatus}: the status row's
 * {@code address} is the first parseable output, which is often the sender's
 * change address for a real payment. {@code outputs} records every output with
 * its {@code toaddress}, a durable history (spent rows are kept), and indexes
 * on both {@code toaddress} and {@code hash}. That makes address matching exact
 * and cheap.
 *
 * <p>The scan is keyed on {@code blocks.chainlength <= finalized checkpoint
 * chainlength}. A confirmed-but-not-final block is simply not scanned yet, so
 * there is no reorg bookkeeping: finality is a prefix and only immutable blocks
 * are ever reported.
 */
public class NotificationScanner {

    private static final Logger log = LoggerFactory.getLogger(NotificationScanner.class);

    private final NotificationStore store;
    private final FinalityOracle finality;
    private final NotifyProperties props;
    private final AtomicBoolean running = new AtomicBoolean();

    public NotificationScanner(NotificationStore store, FinalityOracle finality, NotifyProperties props) {
        this.store = store;
        this.finality = finality;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${notify.poll-interval-ms:2000}")
    public void scan() {
        if (!props.isEnabled() || !running.compareAndSet(false, true)) {
            return;
        }
        try {
            FinalizedCheckpoint checkpoint = finality.current();
            if (checkpoint == null) {
                return;
            }
            long now = System.currentTimeMillis();
            int budget = Math.max(1, props.getScanTxBudget());
            for (NotificationSubscription sub : store.activeSubscriptions(props.getScanBatchSize())) {
                if (budget <= 0) {
                    break;
                }
                try {
                    int used;
                    if (sub.getTxHash() != null) {
                        used = scanTxHash(sub, checkpoint);
                    } else {
                        used = scanAddress(sub, checkpoint, Math.min(props.getScanBatchSize(), budget));
                    }
                    budget -= used;
                    store.touchScanned(sub.getId(), now);
                } catch (Exception e) {
                    // Back off this subscription for 30s without blocking the others.
                    log.warn("notify scan failed for {}: {}", sub.getId(), e.toString());
                    try {
                        store.touchScanned(sub.getId(), now + 30000);
                    } catch (Exception ignored) {
                        // store unavailable; next tick will retry
                    }
                }
            }
        } catch (Exception e) {
            log.warn("notify scan tick failed: {}", e.toString());
        } finally {
            running.set(false);
        }
    }

    private int scanAddress(NotificationSubscription sub, FinalizedCheckpoint checkpoint, int limit)
            throws Exception {
        List<TxRef> refs = store.findConfirmedPaymentTxs(sub.getAddress(), sub.getTokenId(),
                sub.getCursorChainLength(), sub.getCursorHash(), checkpoint.chainLength(), limit);
        for (TxRef ref : refs) {
            List<PaymentOutput> payments = store.findOutputsToAddress(ref.txHash(), ref.blockHash(),
                    sub.getAddress(), sub.getTokenId());
            if (!payments.isEmpty()) {
                enqueue(sub, ref, payments, checkpoint);
            }
            store.advanceCursor(sub.getId(), ref.chainLength(), ref.txHash(), System.currentTimeMillis());
        }
        if (!refs.isEmpty()) {
            log.debug("notify: {} payment(s) matched subscription {}", refs.size(), sub.getId());
        }
        return refs.size();
    }

    /** @return 1 when the subscription was resolved (enqueued or deactivated), else 0 */
    private int scanTxHash(NotificationSubscription sub, FinalizedCheckpoint checkpoint) throws Exception {
        TxOutputs tx = store.findFinalizedOutputs(sub.getTxHash(), checkpoint.chainLength(),
                sub.getTokenId());
        if (tx != null) {
            enqueue(sub, new TxRef(tx.chainLength(), tx.blockHash(), sub.getTxHash()), tx.outputs(), checkpoint);
            store.deactivate(sub.getId());
            return 1;
        }
        TxStatus status = store.findTransactionStatus(sub.getTxHash());
        if (status == null) {
            return 0;
        }
        if ("DROPPED".equals(status.status())) {
            log.info("txHash subscription {} dropped before finality; deactivating", sub.getId());
            store.deactivate(sub.getId());
            return 1;
        }
        // A finalized tx with no parseable outputs (contract call, multisig, ...)
        // still deserves a status callback. A token-filtered subscription is not
        // satisfied by an empty payment list, so it stays pending.
        if (sub.getTokenId() == null && status.blockHash() != null && status.chainLength() != null
                && status.chainLength() > 0 && status.chainLength() <= checkpoint.chainLength()) {
            enqueue(sub, new TxRef(status.chainLength(), status.blockHash(), sub.getTxHash()), List.of(),
                    checkpoint);
            store.deactivate(sub.getId());
            return 1;
        }
        return 0;
    }

    private void enqueue(NotificationSubscription sub, TxRef ref, List<PaymentOutput> payments,
            FinalizedCheckpoint checkpoint) throws Exception {
        String eventId = WebhookSigner.newEventId();
        long nowSeconds = System.currentTimeMillis() / 1000;
        NotificationEvent event = new NotificationEvent(
                eventId,
                sub.getEvent(),
                nowSeconds,
                sub.getId(),
                props.getChain(),
                ref.txHash(),
                ref.blockHash(),
                ref.chainLength(),
                "FINALIZED",
                checkpoint.epoch(),
                checkpoint.blockHash(),
                checkpoint.chainLength(),
                Math.max(0, checkpoint.chainLength() - ref.chainLength()),
                payments);
        byte[] payload = Json.jsonmapper().writeValueAsBytes(event);
        if (payload.length > props.getMaxEventBytes()) {
            log.warn("notify payload for {} exceeds {} bytes; skipping", ref.txHash(), props.getMaxEventBytes());
            return;
        }
        boolean inserted = store.enqueue(sub.getId(), ref.txHash(), eventId, event.event(),
                new String(payload, StandardCharsets.UTF_8), System.currentTimeMillis());
        if (!inserted) {
            log.debug("notify delivery already queued for {} {}", sub.getId(), ref.txHash());
        }
    }
}
