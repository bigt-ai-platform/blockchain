package net.bigtai.server.service.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.base.L0ConsensusFixGate;
import net.bigtai.store.BlockStoreInterface;

/**
 * F-11 second-review follow-up: the retry must be driven by the real epoch-tick
 * path (not only by calling {@code finalizeCheckpoint} twice in a test), and it
 * must cover the whole attestation lookback. This records the calls the tick
 * makes on {@link SlotService}.
 */
class SlotTickRetryTest {

    @AfterEach
    void clearGate() {
        System.clearProperty(L0ConsensusFixGate.STRICT_FINALITY_EPOCH_PROPERTY);
    }

    @Test
    void theTickRetriesTheLookbackWindowAndSkipsPruningForRetries() throws Exception {
        System.setProperty(L0ConsensusFixGate.STRICT_FINALITY_EPOCH_PROPERTY, "0");
        RecordingSlotService slot = new RecordingSlotService();
        new SlotTickService().evaluateFinalityForTick(slot, 15, null);

        assertEquals(List.of(14L), slot.processed,
                "the just-completed epoch is evaluated once through processEpoch");
        assertEquals(SlotTickService.finalityRetryEpochs(15), slot.reevaluated,
                "every older epoch in the lookback is re-evaluated");
        assertEquals(net.bigtai.server.service.CasperService.ATTESTATION_LOOKBACK_EPOCHS,
                slot.reevaluated.size());
        assertTrue(slot.reevaluated.contains(4L),
                "an epoch 11 ticks back, inside the 10-epoch vote lookback, is retried");
    }

    @Test
    void withoutTheGateOnlyTheCompletedEpochIsEvaluated() throws Exception {
        RecordingSlotService slot = new RecordingSlotService();
        new SlotTickService().evaluateFinalityForTick(slot, 15, null);
        assertEquals(List.of(14L), slot.processed);
        assertTrue(slot.reevaluated.isEmpty(), "gate-off must reproduce the legacy single evaluation");
    }

    /**
     * Second-review F-11 residual: drive the REAL SlotService processEpoch /
     * reevaluateFinality / prune path (not an override) and assert the retry
     * reaches finalizeCheckpoint for every epoch in the lookback.
     */
    @Test
    void theRealSlotServiceRetriesEveryLookbackEpochThroughFinalizeCheckpoint() throws Exception {
        System.setProperty(L0ConsensusFixGate.STRICT_FINALITY_EPOCH_PROPERTY, "0");
        CasperService casper = mock(CasperService.class);
        when(casper.getLastFinalizedCheckpoint(any())).thenReturn(null);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosStateKeysByServicePrefix(any(), any())).thenReturn(Collections.emptySet());

        SlotService slot = new SlotService();
        set(slot, "casperService", casper);
        set(slot, "networkParameters", TestParams.get());

        new SlotTickService().evaluateFinalityForTick(slot, 15, store);

        verify(casper, times(1)).finalizeCheckpoint(eq(14L), eq(store));
        for (long epoch : SlotTickService.finalityRetryEpochs(15)) {
            verify(casper, times(1)).finalizeCheckpoint(eq(epoch), eq(store));
        }
        // The prune sweep runs once, from the real processEpoch of the
        // just-completed epoch, and never from a retry.
        verify(store, times(1)).deletePosStateByServiceKeyRange(eq("attestation"), any(), any());
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class RecordingSlotService extends SlotService {
        final List<Long> processed = new ArrayList<>();
        final List<Long> reevaluated = new ArrayList<>();

        @Override
        public void processEpoch(long epoch, BlockStoreInterface store) {
            processed.add(epoch);
        }

        @Override
        public void reevaluateFinality(long epoch, BlockStoreInterface store) {
            reevaluated.add(epoch);
        }
    }
}
