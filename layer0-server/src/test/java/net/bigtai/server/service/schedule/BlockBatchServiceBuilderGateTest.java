package net.bigtai.server.service.schedule;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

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
        when(duty.getCurrentSlotPublic()).thenReturn(100L, 101L);
        when(duty.currentBlockBuilderGate())
                .thenReturn(new ValidatorDutyService.BuilderGateDecision(true, false))
                .thenReturn(new ValidatorDutyService.BuilderGateDecision(false, false));

        Method gate = BlockBatchService.class.getDeclaredMethod("builderGateWithWarmup");
        gate.setAccessible(true);

        assertTrue((Boolean) gate.invoke(service), "slot 100 allowed building");
        assertFalse((Boolean) gate.invoke(service),
                "Y-3: slot 101 must not reuse slot 100's allow");
        verify(duty, times(2)).currentBlockBuilderGate();
    }
}
