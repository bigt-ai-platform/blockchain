package net.bigtai.server.remote;

import java.util.concurrent.Callable;
import java.util.function.LongSupplier;

import net.bigtai.exception.ServerErrorException;

/**
 * Retries an idempotent read-only bridge-proof request when the endpoint
 * answers 429 (rate-limited).
 *
 * <p>L0 and L1 allow one {@code getBridgeProof} call per caller per
 * {@code BRIDGE_PROOF_MIN_INTERVAL_MS} (250 ms). The drill asks for the burn
 * proof and then immediately for the head proof to build the hostile anchor,
 * so the second call lands inside that window and would otherwise abort the
 * drill after funds have already moved. Any other error is not retried.</p>
 */
final class BridgeProofRetry {

    /** Must exceed the server's 250 ms proof-throttle window. */
    static final long RETRY_DELAY_MS = 500L;
    /** Default bound on how long a 429-only retry loop may run. */
    static final long DEFAULT_TIMEOUT_MS = 60_000L;

    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private BridgeProofRetry() {
    }

    static <T> T on429(Callable<T> call, long timeoutMs, long retryDelayMs)
            throws Exception {
        return on429(call, timeoutMs, retryDelayMs, Thread::sleep, System::currentTimeMillis);
    }

    static <T> T on429(Callable<T> call, long timeoutMs, long retryDelayMs, Sleeper sleeper,
            LongSupplier nowMillis) throws Exception {
        if (retryDelayMs <= 250L) {
            throw new IllegalArgumentException(
                    "retry delay must exceed the 250 ms proof throttle: " + retryDelayMs);
        }
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("timeout must be positive: " + timeoutMs);
        }
        long deadline = nowMillis.getAsLong() + timeoutMs;
        while (true) {
            try {
                return call.call();
            } catch (ServerErrorException throttled) {
                if (throttled.getCode() != 429) {
                    throw throttled;
                }
                long remaining = deadline - nowMillis.getAsLong();
                if (remaining <= 0) {
                    throw throttled;
                }
                sleeper.sleep(Math.min(retryDelayMs, remaining));
            }
        }
    }
}
