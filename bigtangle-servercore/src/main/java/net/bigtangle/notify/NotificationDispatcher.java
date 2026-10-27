package net.bigtangle.notify;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import jakarta.annotation.PreDestroy;
import net.bigtangle.notify.model.NotificationDelivery;
import net.bigtangle.notify.model.NotificationSubscription;

/**
 * Delivers queued callbacks on a bounded pool, independent of the scanner
 * thread, with per-host concurrency, exponential backoff and a terminal state.
 *
 * <p>At-least-once by design: a crash after the receiver processed a callback
 * but before {@code markDelivered} causes a retry. Receivers dedupe on
 * {@code eventId} / {@code (txHash, event)}.
 */
public class NotificationDispatcher {

    private static final Logger log = LoggerFactory.getLogger(NotificationDispatcher.class);

    private final NotificationStore store;
    private final WebhookSender sender;
    private final WebhookSigner signer;
    private final SsrfGuard ssrf;
    private final NotifyProperties props;
    private final ExecutorService executor;
    private final ConcurrentHashMap<String, Semaphore> hostSemaphores = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();
    /** Bounds queued deliveries so a slow receiver cannot grow the executor queue without limit. */
    private final Semaphore inFlight;
    private final String workerId = NotificationStore.newId("w_");

    public NotificationDispatcher(NotificationStore store, WebhookSender sender, WebhookSigner signer,
            SsrfGuard ssrf, NotifyProperties props) {
        this.store = store;
        this.sender = sender;
        this.signer = signer;
        this.ssrf = ssrf;
        this.props = props;
        this.inFlight = new Semaphore(Math.max(1, props.getDeliveryThreads() * 2));
        this.executor = Executors.newFixedThreadPool(Math.max(1, props.getDeliveryThreads()), runnable -> {
            Thread t = new Thread(runnable, "notify-delivery");
            t.setDaemon(true);
            return t;
        });
    }

    @Scheduled(fixedDelayString = "${notify.poll-interval-ms:2000}")
    public void dispatch() {
        if (!props.isEnabled() || !running.compareAndSet(false, true)) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            int requeued = store.requeueStale(now - props.getStaleDeliveryMs(), now);
            if (requeued > 0) {
                log.warn("notify: requeued {} stale DELIVERING row(s)", requeued);
            }
            int batch = Math.min(props.getDeliveryBatchSize(), inFlight.availablePermits());
            if (batch <= 0) {
                return;
            }
            for (NotificationDelivery delivery : store.claimDue(batch, now, workerId)) {
                if (!inFlight.tryAcquire()) {
                    store.markRetry(delivery.getId(), delivery.getAttempts(), now + 5000,
                            "delivery queue full", false);
                    continue;
                }
                try {
                    executor.submit(() -> {
                        try {
                            deliver(delivery);
                        } finally {
                            inFlight.release();
                        }
                    });
                } catch (RuntimeException e) {
                    inFlight.release();
                    store.markRetry(delivery.getId(), delivery.getAttempts(), now + 5000,
                            "executor rejected", false);
                }
            }
        } catch (Exception e) {
            log.warn("notify dispatch tick failed: {}", e.toString());
        } finally {
            running.set(false);
        }
    }

    private void deliver(NotificationDelivery delivery) {
        long now = System.currentTimeMillis();
        try {
            NotificationSubscription sub = store.getSubscription(delivery.getSubscriptionId());
            if (sub == null || !sub.isActive()) {
                store.markRetry(delivery.getId(), delivery.getAttempts() + 1, 0,
                        "subscription missing or inactive", true);
                return;
            }
            String host = ssrf.host(sub.getCallbackUrl());
            if (hostSemaphores.size() > 10_000) {
                // Bound the map under a hostile many-host registration pattern.
                hostSemaphores.clear();
            }
            Semaphore semaphore = hostSemaphores.computeIfAbsent(host,
                    k -> new Semaphore(Math.max(1, props.getPerHostConcurrency())));
            if (!semaphore.tryAcquire()) {
                // Do not count this as an attempt: put it back with a short delay.
                store.markRetry(delivery.getId(), delivery.getAttempts(), now + 5000,
                        "callback host concurrency limit", false);
                return;
            }
            try {
                String secret = signer.deriveSecret(sub.getId());
                byte[] body = delivery.getPayload().getBytes(StandardCharsets.UTF_8);
                WebhookSender.Result result = sender.send(sub.getCallbackUrl(), secret, delivery.getEventId(),
                        props.getChain(), delivery.getAttempts() + 1, body);
                if (result.delivered()) {
                    store.markDelivered(delivery.getId(), System.currentTimeMillis());
                    store.recordSuccess(sub.getId(), System.currentTimeMillis());
                    return;
                }
                int attempts = delivery.getAttempts() + 1;
                boolean terminal = !result.retryable() || attempts >= props.getMaxAttempts();
                long nextAttempt = terminal ? 0 : System.currentTimeMillis() + backoffMs(attempts);
                store.markRetry(delivery.getId(), attempts, nextAttempt, result.error(), terminal);
                int consecutive = sub.getConsecutiveFailures() + 1;
                store.recordFailure(sub.getId(), consecutive,
                        terminal && consecutive >= props.getDeactivateAfterFailures());
                if (terminal) {
                    log.warn("notify: delivery {} for {} is terminal after {} attempt(s): {}",
                            delivery.getId(), sub.getId(), attempts, result.error());
                }
            } finally {
                semaphore.release();
            }
        } catch (Exception e) {
            log.warn("notify delivery {} failed unexpectedly: {}", delivery.getId(), e.toString());
            try {
                store.markRetry(delivery.getId(), delivery.getAttempts() + 1,
                        System.currentTimeMillis() + backoffMs(delivery.getAttempts() + 1), e.toString(), false);
            } catch (Exception nested) {
                // Row stays DELIVERING and is requeued by the stale reaper.
                log.debug("could not requeue delivery {}: {}", delivery.getId(), nested.toString());
            }
        }
    }

    private long backoffMs(int attempts) {
        int[] schedule = props.getRetryBackoffSeconds();
        if (schedule == null || schedule.length == 0) {
            return TimeUnit.MINUTES.toMillis(1);
        }
        int index = Math.min(Math.max(0, attempts - 1), schedule.length - 1);
        long base = Math.max(1, schedule[index]) * 1000L;
        // ±20% jitter so many subscriptions to the same host do not retry in lockstep.
        double jitter = 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4;
        return (long) (base * jitter);
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
