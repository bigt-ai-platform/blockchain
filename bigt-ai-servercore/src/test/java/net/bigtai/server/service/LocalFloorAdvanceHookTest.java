package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.schedule.SlotTickService;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapshotComputation;

/** Opt-in local-floor advancement hook invocation/idempotence tests. */
class LocalFloorAdvanceHookTest {

    @Test
    void configuredEraIdReachesEraAwareAdvancer() {
        for (long era : new long[] {0L, 7L}) {
            SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
            settings.setLocalFloorAdvanceEnabled(true);
            settings.setEraId(era);
            AtomicReference<Long> seenEra = new AtomicReference<>();
            AtomicInteger calls = new AtomicInteger();
            LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
            hook.configure(settings, null, null, (LocalFloorAdvanceHook.Advancer) null);
            hook.configureEraAdvancer((store, epoch, checkpoint, eraId) -> {
                calls.incrementAndGet();
                seenEra.set(eraId);
                return LocalFloorAdvanceHook.AdvanceResult
                        .floorOnly(SnapshotFloorFixture.floor());
            });

            assertEquals(era, hook.configuredEraId());
            LocalFloorAdvanceHook.Result result = hook.onFinalizedCheckpoint(5L + era,
                    Sha256Hash.of(new byte[] {(byte) era}), mockStore());
            assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, result.outcome());
            assertEquals(1, calls.get());
            assertEquals(era, seenEra.get(),
                    "era-aware advancer must receive the configured era id");
        }
    }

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
    void unsupportedProtocolVersionOverrideRefusesBeforeAdvancer() throws Exception {
        TestParams params = new TestParams();
        int schema = CoverageManifest.SCHEMA_VERSION;
        int rule = params.getSnapshotRuleVersion();
        for (int variant = 0; variant < 2; variant++) {
            SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
            settings.setLocalFloorAdvanceEnabled(true);
            if (variant == 0) {
                settings.setSchemaVersion(schema + 1);
            } else {
                settings.setRuleVersion(rule + 1);
            }
            AtomicInteger calls = new AtomicInteger();
            LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
            hook.configure(settings, params, null, (store, epoch, cp) -> {
                calls.incrementAndGet();
                return LocalFloorAdvanceHook.AdvanceResult
                        .floorOnly(SnapshotFloorFixture.floor());
            });

            LocalFloorAdvanceHook.Result result = hook.onFinalizedCheckpoint(5L,
                    Sha256Hash.of(new byte[] { (byte) (variant + 1) }), mockStore());
            assertEquals(LocalFloorAdvanceHook.Outcome.FAILED, result.outcome());
            assertTrue(result.reason().contains(
                    variant == 0 ? "schemaVersion" : "ruleVersion"), result.reason());
            assertEquals(0, calls.get(),
                    "unsupported protocol version must refuse before computing a floor");
        }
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
            return LocalFloorAdvanceHook.AdvanceResult.floorOnly(
                    null == floor ? SnapshotFloorFixture.floor() : floor);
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
            return LocalFloorAdvanceHook.AdvanceResult.floorOnly(SnapshotFloorFixture.floor());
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
            return LocalFloorAdvanceHook.AdvanceResult.floorOnly(SnapshotFloorFixture.floor());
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

    @Test
    void aa3HeldFloorTracksReasonEpochAndWarnsOnceAfterEightEpochs() {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setLocalFloorAdvanceEnabled(true);
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(settings, null, null, (LocalFloorAdvanceHook.Advancer) null);
        hook.configureEraAdvancer((store, epoch, cp, eraId) -> {
            throw new TransientCheckException(
                    "local floor advance deferred: queued PoS transition p_held");
        });
        for (long epoch = 10L; epoch <= 18L; epoch++) {
            LocalFloorAdvanceHook.Result result = hook.onFinalizedCheckpoint(epoch,
                    Sha256Hash.of(new byte[] { (byte) epoch }), mockStore());
            assertEquals(LocalFloorAdvanceHook.Outcome.DEFERRED, result.outcome());
            assertTrue(hook.floorHoldReason().contains("queued PoS transition"),
                    hook.floorHoldReason());
            assertEquals(10L, hook.floorHoldSinceEpoch(),
                    "the hold start epoch must not move");
            assertEquals(epoch >= 18L, hook.floorHoldWarned(),
                    "the WARN threshold is eight finalized epochs");
        }
        hook.configureEraAdvancer((store, epoch, cp, eraId) ->
                LocalFloorAdvanceHook.AdvanceResult.floorOnly(SnapshotFloorFixture.floor()));
        assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, hook.onFinalizedCheckpoint(19L,
                Sha256Hash.of(new byte[] { 19 }), mockStore()).outcome());
        assertNull(hook.floorHoldReason());
        assertTrue(hook.floorHoldSinceEpoch() == Long.MIN_VALUE);
        assertFalse(hook.floorHoldWarned());
    }

    @Test
    void registersServingSourceAfterLocalFloorAdvanceWithoutRecomputing() throws Exception {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setLocalFloorAdvanceEnabled(true);
        settings.setEnabled(true);
        SnapshotComputation.Result computed = computationResult();
        AtomicInteger advanceCalls = new AtomicInteger();
        AtomicInteger registerCalls = new AtomicInteger();
        AtomicReference<SnapshotServingSource> registered = new AtomicReference<>();
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(settings, null, null, (store, epoch, cp) -> {
            advanceCalls.incrementAndGet();
            return new LocalFloorAdvanceHook.AdvanceResult(SnapshotFloorFixture.floor(), computed);
        }, (source, votes) -> {
            registerCalls.incrementAndGet();
            registered.set(source);
            return true;
        });

        Sha256Hash cp = Sha256Hash.of(new byte[] { 1, 2, 3 });
        LocalFloorAdvanceHook.Result result = hook.onFinalizedCheckpoint(5L, cp, mockStore());

        assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, result.outcome());
        assertTrue(result.servingRegistered());
        assertEquals(1, advanceCalls.get(), "snapshot must be computed/advanced once");
        assertEquals(1, registerCalls.get());
        assertNotNull(registered.get());
        assertSame(computed.body().body(), registered.get().body(),
                "serving source must be built from the single computed result");

        LocalFloorAdvanceHook.Result duplicate = hook.onFinalizedCheckpoint(5L, cp, mockStore());
        assertEquals(LocalFloorAdvanceHook.Outcome.ALREADY_ATTEMPTED, duplicate.outcome());
        assertEquals(1, advanceCalls.get());
        assertEquals(1, registerCalls.get(), "duplicate checkpoint must not re-register");
    }

    @Test
    void registrationFailureLeavesCommittedFloorIntactAndNonFatal() throws Exception {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setLocalFloorAdvanceEnabled(true);
        settings.setEnabled(true);
        SnapshotFloor floor = SnapshotFloorFixture.floor();
        AtomicInteger advanceCalls = new AtomicInteger();
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(settings, null, null, (store, epoch, cp) -> {
            advanceCalls.incrementAndGet();
            return new LocalFloorAdvanceHook.AdvanceResult(floor, computationResult());
        }, (source, votes) -> {
            throw new IllegalStateException("runtime refused registration");
        });

        Sha256Hash cp = Sha256Hash.of(new byte[] { 4, 5, 6 });
        LocalFloorAdvanceHook.Result result = hook.onFinalizedCheckpoint(6L, cp, mockStore());

        assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, result.outcome());
        assertSame(floor, result.floor(), "committed floor must survive registration failure");
        assertFalse(result.servingRegistered());
        assertEquals(1, advanceCalls.get());

        // The floor was committed, so the same checkpoint is not recomputed.
        LocalFloorAdvanceHook.Result retry = hook.onFinalizedCheckpoint(6L, cp, mockStore());
        assertEquals(LocalFloorAdvanceHook.Outcome.ALREADY_ATTEMPTED, retry.outcome());
        assertEquals(1, advanceCalls.get());
    }

    @Test
    void runtimeRefusalIsReportedNonFatalAndFloorRemains() throws Exception {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setLocalFloorAdvanceEnabled(true);
        settings.setEnabled(true);
        SnapshotFloor floor = SnapshotFloorFixture.floor();
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(settings, null, null,
                (store, epoch, cp) -> new LocalFloorAdvanceHook.AdvanceResult(floor,
                        computationResult()),
                (source, votes) -> false);

        LocalFloorAdvanceHook.Result result = hook.onFinalizedCheckpoint(7L,
                Sha256Hash.of(new byte[] { 7 }), mockStore());

        assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, result.outcome());
        assertSame(floor, result.floor());
        assertFalse(result.servingRegistered());
    }

    @Test
    void servingRegistrationSkippedWhenServingDisabled() throws Exception {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setLocalFloorAdvanceEnabled(true);
        // snapshot.enabled stays false: floor advance is allowed, serving is not.
        AtomicInteger registerCalls = new AtomicInteger();
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(settings, null, null,
                (store, epoch, cp) -> new LocalFloorAdvanceHook.AdvanceResult(
                        SnapshotFloorFixture.floor(), computationResult()),
                (source, votes) -> {
                    registerCalls.incrementAndGet();
                    return true;
                });

        LocalFloorAdvanceHook.Result result = hook.onFinalizedCheckpoint(8L,
                Sha256Hash.of(new byte[] { 8 }), mockStore());

        assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, result.outcome());
        assertFalse(result.servingRegistered());
        assertEquals(0, registerCalls.get());
        assertTrue(result.reason().contains("snapshot.enabled=false"), result.reason());
    }

    @Test
    void explicitRegistrationHookPublishesWithoutDefaultOptIn() throws Exception {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        AtomicReference<SnapshotServingSource> registered = new AtomicReference<>();
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(settings, null, null, null, (source, votes) -> {
            registered.set(source);
            return true;
        });

        assertTrue(hook.registerServingSource(computationResult(), null));
        assertNotNull(registered.get());
        assertFalse(hook.registerServingSource(null, null));
    }

    @Test
    void sourceBuildFailureIsLoggedNonFatal() throws Exception {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEnabled(true);
        SnapshotComputation.Result malformed = new SnapshotComputation.Result(null, null, null,
                Map.of(), null, CoverageManifest.baseline(Map.of()), null, new byte[32], 0L, true);
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(settings, null, null, null, (source, votes) -> true);

        assertFalse(hook.registerServingSource(malformed, null));
    }

    private static BlockStoreInterface mockStore() {
        return Mockito.mock(BlockStoreInterface.class);
    }

    private static SnapshotComputation.Result computationResult() throws Exception {
        byte[] genesis = filled(3, 32);
        byte[] checkpoint = filled(4, 32);
        CoverageManifest coverage = CoverageManifest.baseline(Map.of("core", 1));
        List<StateTree.Leaf> leaves = List.of(
                new StateTree.Leaf(
                        StateTree.keyMaterial("outputs",
                                new StateCodec.Writer().u64(0).toBytes()),
                        "serving-value".getBytes(StandardCharsets.UTF_8)));
        StateSnapshotBuilder builder = new StateSnapshotBuilder("bigt-test", 0L,
                genesis, checkpoint, 5000L, 40_000L, 625L, filled(9, 32), 2, coverage);
        builder.addModule("core", 1, leaves);
        StateSnapshotBuilder.Result built = builder.build();
        return new SnapshotComputation.Result(null, null, null,
                Map.of("core", leaves), built, coverage, null, new byte[32], 0L, true);
    }

    private static byte[] filled(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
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
