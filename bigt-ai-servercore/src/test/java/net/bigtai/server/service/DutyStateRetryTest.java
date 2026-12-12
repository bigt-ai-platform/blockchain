package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-20 review item 9: one failed duty-state read used to silence the
 * validator until restart (the restore ran only in {@code init()}), and a
 * failure to persist the proposal still broadcast the signed beacon. The guard
 * must retry the restore on later ticks and abort a proposal it cannot protect.
 */
class DutyStateRetryTest {

    @Test
    void aTransientReadFailureIsRetriedOnALaterTick() throws Exception {
        ValidatorDutyService duty = new ValidatorDutyService();
        StoreService storeService = mock(StoreService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(any(), any())).thenReturn(null);
        // First read fails, later reads succeed.
        when(storeService.getStore())
                .thenThrow(new RuntimeException("store temporarily unavailable"))
                .thenReturn(store);
        set(duty, "storeService", storeService);

        duty.restoreDutyState();
        assertFalse(duty.mayPropose(10L), "an unreadable state fails closed");

        assertTrue(duty.retryDutyStateIfUnreliable(),
                "a later tick restores the state once the store is readable");
        assertTrue(duty.mayPropose(10L), "signing resumes without a restart");
    }

    private static void set(Object target, String field, Object value) throws Exception {
        java.lang.reflect.Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    @Test
    void aProposalWhoseRecordCannotBePersistedIsAborted() throws Exception {
        ValidatorDutyService duty = new ValidatorDutyService();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        org.mockito.Mockito.doThrow(new RuntimeException("write failed"))
                .when(store).savePosState(any(), any(), any());

        assertFalse(duty.recordProposed(7L, store),
                "the caller must abort when the slot cannot be recorded");
        assertFalse(duty.mayPropose(7L), "and the guard stays fail-closed");
    }
}
