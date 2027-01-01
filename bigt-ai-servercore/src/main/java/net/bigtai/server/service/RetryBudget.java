package net.bigtai.server.service;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.LongSupplier;

import net.bigtai.params.NetworkParameters;

/**
 * Shared per-role per-slot retry budget with quarter-slot spacing (X-3, Y-2).
 *
 * <p>Both the gate's live-read probe and the duty/builder enforced-read
 * deferrals use this helper so the attempt limit, slot reset and retry gap are
 * identical. Failure attempts are spaced from the last failure; a delayed or
 * exhausted check never opens a store. The default clock is monotonic
 * ({@link System#nanoTime()}) so a backwards wall-clock step cannot suppress
 * retries for the slot; tests may install a deterministic clock.</p>
 */
final class RetryBudget {

    enum Admission {
        ATTEMPT,
        DELAYED,
        EXHAUSTED
    }

    private static final class State {
        long slot = Long.MIN_VALUE;
        int attempts;
        long lastFailedAtNanos = Long.MIN_VALUE;
        String lastDeferral;
    }

    private final int maxAttempts;
    private final Map<ImportedFloorValidatorGate.DutyRole, State> states =
            new EnumMap<>(ImportedFloorValidatorGate.DutyRole.class);
    private final LongSupplier monotonicNanos = System::nanoTime;
    private volatile LongSupplier clockNanos = monotonicNanos;

    RetryBudget(int maxAttempts) {
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    /** Test hook; {@code null} restores the monotonic default clock. */
    void setClockMillis(LongSupplier clockMillis) {
        if (clockMillis == null) {
            this.clockNanos = monotonicNanos;
        } else {
            this.clockNanos = () -> clockMillis.getAsLong() * 1_000_000L;
        }
    }

    synchronized Admission admit(ImportedFloorValidatorGate.DutyRole role, long slot,
            long minGapMillis) {
        State state = state(role, slot);
        if (state.attempts >= maxAttempts) {
            return Admission.EXHAUSTED;
        }
        if (state.attempts > 0 && state.lastFailedAtNanos != Long.MIN_VALUE
                && clockNanos.getAsLong() - state.lastFailedAtNanos
                        < Math.max(0L, minGapMillis) * 1_000_000L) {
            return Admission.DELAYED;
        }
        return Admission.ATTEMPT;
    }

    /**
     * Y-2: pre-store admission check. Reads the slot lazily only when this role
     * already has a failed attempt, so a healthy or first-tick caller keeps its
     * existing slot-read laziness (young-floor refusals never read the slot).
     */
    synchronized Admission admit(ImportedFloorValidatorGate.DutyRole role,
            LongSupplier slotSupplier, long minGapMillis) {
        State state = states.get(role);
        if (state == null || state.attempts == 0) {
            return Admission.ATTEMPT;
        }
        long slot;
        try {
            slot = slotSupplier == null ? -1L : slotSupplier.getAsLong();
        } catch (Exception unreadable) {
            return Admission.ATTEMPT;
        }
        if (slot < 0L) {
            return Admission.ATTEMPT;
        }
        return admit(role, slot, minGapMillis);
    }

    synchronized boolean recordFailure(ImportedFloorValidatorGate.DutyRole role, long slot,
            String deferral) {
        State state = state(role, slot);
        state.attempts++;
        state.lastFailedAtNanos = clockNanos.getAsLong();
        state.lastDeferral = deferral;
        return state.attempts < maxAttempts;
    }

    synchronized void recordSuccess(ImportedFloorValidatorGate.DutyRole role, long slot) {
        State state = state(role, slot);
        state.lastFailedAtNanos = Long.MIN_VALUE;
        state.lastDeferral = null;
    }

    synchronized String lastDeferral(ImportedFloorValidatorGate.DutyRole role, long slot) {
        return state(role, slot).lastDeferral;
    }

    private State state(ImportedFloorValidatorGate.DutyRole role, long slot) {
        State state = states.get(role);
        if (state == null) {
            state = new State();
            states.put(role, state);
        }
        if (state.slot != slot) {
            state.slot = slot;
            state.attempts = 0;
            state.lastFailedAtNanos = Long.MIN_VALUE;
            state.lastDeferral = null;
        }
        return state;
    }

    /** At least a quarter of the configured slot interval, never zero. */
    static long retryGapMillis(NetworkParameters params) {
        long interval = 0L;
        try {
            if (params != null) {
                interval = params.getSlotIntervalMs();
            }
        } catch (Exception ignore) {
            // Fall through to the static configured mirror.
        }
        if (interval <= 0L) {
            interval = SlotService.configuredSlotIntervalMs();
        }
        if (interval <= 0L) {
            interval = 12_000L;
        }
        return Math.max(1L, interval / 4L);
    }
}
