package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import net.bigtai.core.Sha256Hash;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.schedule.SlotTickService;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;

/** Opt-in local-floor advancement hook invocation/idempotence tests. */
class LocalFloorAdvanceHookTest {

    @Test
    void disabledByDefaultIsNoOp() {
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(new SnapshotRuntimeSettings(), null, null, (store, epoch, cp) -> {
            throw new AssertionError("advancer must not run when disabled");
        });
        LocalFloorAdvanceHook.Result result =
                hook.onFinalizedCheckpoint(5L, Sha256Hash.of(new byte[] { 1 }), mockStore());
        assertEquals(LocalFloorAdvanceHook.Outcome.DISABLED, result.outcome());
        assertFalse(hook.isEnabled());
    }

    @Test
    void advancesOncePerFinalizedCheckpointAndSkipsDuplicates() {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setLocalFloorAdvanceEnabled(true);
        SnapshotFloor floor = null;
        AtomicInteger calls = new AtomicInteger();
        List<Long> epochs = new ArrayList<>();
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(settings, null, null, (store, epoch, cp) -> {
            calls.incrementAndGet();
            epochs.add(epoch);
            return null == floor ? SnapshotFloorFixture.floor() : floor;
        });

        Sha256Hash cp1 = Sha256Hash.of(new byte[] { 1, 2, 3 });
        LocalFloorAdvanceHook.Result first =
                hook.onFinalizedCheckpoint(5L, cp1, mockStore());
        assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, first.outcome());
        assertTrue(first.advanced());
        assertEquals(1, calls.get());

        LocalFloorAdvanceHook.Result duplicate =
                hook.onFinalizedCheckpoint(5L, cp1, mockStore());
        assertEquals(LocalFloorAdvanceHook.Outcome.ALREADY_ATTEMPTED, duplicate.outcome());
        assertEquals(1, calls.get(), "same checkpoint must not recompute the snapshot");

        Sha256Hash cp2 = Sha256Hash.of(new byte[] { 4, 5, 6 });
        LocalFloorAdvanceHook.Result second =
                hook.onFinalizedCheckpoint(6L, cp2, mockStore());
        assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, second.outcome());
        assertEquals(2, calls.get());
        assertEquals(List.of(5L, 6L), epochs);
    }

    @Test
    void deferralIsReportedAndRetryableLater() {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setLocalFloorAdvanceEnabled(true);
        AtomicInteger calls = new AtomicInteger();
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(settings, null, null, (store, epoch, cp) -> {
            if (calls.incrementAndGet() == 1) {
                throw new TransientCheckException("state not ready");
            }
            return SnapshotFloorFixture.floor();
        });

        Sha256Hash cp = Sha256Hash.of(new byte[] { 7, 8, 9 });
        LocalFloorAdvanceHook.Result deferred =
                hook.onFinalizedCheckpoint(3L, cp, mockStore());
        assertEquals(LocalFloorAdvanceHook.Outcome.DEFERRED, deferred.outcome());
        LocalFloorAdvanceHook.Result retried =
                hook.onFinalizedCheckpoint(3L, cp, mockStore());
        assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, retried.outcome());
        assertEquals(2, calls.get());
    }

    @Test
    void slotTickExplicitCallPointInvokesEnabledHookOnce() throws Exception {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setLocalFloorAdvanceEnabled(true);
        AtomicInteger calls = new AtomicInteger();
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(settings, null, null, (store, epoch, cp) -> {
            calls.incrementAndGet();
            return SnapshotFloorFixture.floor();
        });
        SlotTickService tick = new SlotTickService();
        Field field = SlotTickService.class.getDeclaredField("localFloorAdvanceHook");
        field.setAccessible(true);
        field.set(tick, hook);

        BlockStoreInterface store = mockStore();
        CasperService casper = casperService();
        tick.maybeAdvanceLocalFloor(casper, store);
        tick.maybeAdvanceLocalFloor(casper, store);

        assertEquals(1, calls.get(),
                "epoch-boundary call point delegates and duplicate checkpoint is idempotent");
    }

    @Test
    void slotTickCallPointDoesNothingWithoutHook() throws Exception {
        SlotTickService tick = new SlotTickService();
        assertEquals(null, tick.maybeAdvanceLocalFloor(casperService(), mockStore()));
    }

    private static BlockStoreInterface mockStore() {
        return Mockito.mock(BlockStoreInterface.class);
    }

    private static CasperService casperService() {
        CasperService casper = Mockito.mock(CasperService.class);
        CasperService.Checkpoint cp =
                new CasperService.Checkpoint(Sha256Hash.of(new byte[] { 9 }), 5L);
        Mockito.when(casper.getLastFinalizedCheckpoint(
                org.mockito.ArgumentMatchers.any(BlockStoreInterface.class))).thenReturn(cp);
        return casper;
    }

    private static final class SnapshotFloorFixture {
        static SnapshotFloor floor() {
            byte[] h = new byte[32];
            Arrays.fill(h, (byte) 3);
            long cl = 5000L;
            return new SnapshotFloor(
                    net.bigtai.state.SnapshotConstants.SCHEMA_VERSION_BASELINE, 2L, h, 0L,
                    "bigt-test", h, h, cl, 40_000L, 625L, h,
                    net.bigtai.state.SnapshotRecords.ZERO_HASH,
                    net.bigtai.state.SnapshotRecords.ZERO_HASH, h, List.of(),
                    net.bigtai.state.SnapshotConstants.expectedHeaderAnchorChainlength(cl, 8L),
                    h, SnapshotFloor.FLOOR_SOURCE_LOCAL, SnapshotFloor.FLAG_VERIFIED);
        }
    }
}
