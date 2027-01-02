package net.bigtai.server.service.schedule;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import net.bigtai.server.service.ValidatorDutyService;

/**
 * X-3: a retryable BUILD gate refusal must be asked again on the next tick in
 * the same slot; only a definite answer (allowed or final refusal) is cached.
 */
class BlockBatchServiceBuilderGateTest {

    @Test
    void retryableBuilderRefusalIsAskedAgainInTheSameSlot() throws Exception {
        BlockBatchService service = new BlockBatchService();
        ValidatorDutyService duty = mock(ValidatorDutyService.class);
        Field field = BlockBatchService.class.getDeclaredField("validatorDutyService");
        field.setAccessible(true);
        field.set(service, duty);
        when(duty.getCurrentSlotPublic()).thenReturn(100L);
        when(duty.currentBlockBuilderGate())
                .thenReturn(new ValidatorDutyService.BuilderGateDecision(false, true))
                .thenReturn(new ValidatorDutyService.BuilderGateDecision(true, false));

        Method gate = BlockBatchService.class.getDeclaredMethod("builderGateWithWarmup");
        gate.setAccessible(true);

        assertFalse((Boolean) gate.invoke(service), "first tick is a retryable refusal");
        assertTrue((Boolean) gate.invoke(service), "X-3: the next tick re-asks the gate");
        assertTrue((Boolean) gate.invoke(service), "a definite answer is cached for the slot");
        verify(duty, times(2)).currentBlockBuilderGate();
    }

    @Test
    void slotChangeDoesNotReturnThePreviousSlotsBuilderAnswer() throws Exception {
        BlockBatchService service = new BlockBatchService();
        ValidatorDutyService duty = mock(ValidatorDutyService.class);
        Field field = BlockBatchService.class.getDeclaredField("validatorDutyService");
        field.setAccessible(true);
        field.set(service, duty);
        when(duty.getCurrentSlotPublic()).thenReturn(100L, 101L, 101L);
        CountDownLatch inGate = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(duty.currentBlockBuilderGate())
                .thenReturn(new ValidatorDutyService.BuilderGateDecision(true, false))
                .thenAnswer(inv -> {
                    inGate.countDown();
                    assertTrue(release.await(20, TimeUnit.SECONDS));
                    return new ValidatorDutyService.BuilderGateDecision(false, false);
                })
                .thenReturn(new ValidatorDutyService.BuilderGateDecision(false, false));

        Method gate = BlockBatchService.class.getDeclaredMethod("builderGateWithWarmup");
        gate.setAccessible(true);

        assertTrue((Boolean) gate.invoke(service), "slot 100 allowed building");
        // The slow tick has already moved to slot 101 but has not published a
        // slot-101 answer yet. A second overlapping tick on the same new slot
        // must not observe slot 100's allow through the half-updated cache.
        AtomicBoolean slowTick = new AtomicBoolean();
        Thread first = new Thread(() -> {
            try {
                slowTick.set((Boolean) gate.invoke(service));
            } catch (Exception ignored) {
                // assertion below reports the failure
            }
        });
        first.start();
        assertTrue(inGate.await(20, TimeUnit.SECONDS));
        AtomicBoolean overlapping = new AtomicBoolean(true);
        Thread second = new Thread(() -> {
            try {
                overlapping.set((Boolean) gate.invoke(service));
            } catch (Exception ignored) {
                // assertion below reports the failure
            }
        });
        second.start();
        second.join(20_000);
        release.countDown();
        first.join(20_000);
        assertFalse(overlapping.get(),
                "Y-3: an overlapping slot-101 tick must not reuse slot 100's allow");
        assertFalse(slowTick.get(), "the slow slot-101 answer is also a refusal");
        verify(duty, times(3)).currentBlockBuilderGate();
    }
}
