package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.KafkaFloorOffsetTracker;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.SnapshotImportCoordinator;

/** Startup/lifecycle wiring tests without a Spring context or real database. */
class SnapshotRuntimeBootstrapTest {

    private static byte[] filled(int value) {
        byte[] out = new byte[32];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static SnapshotFloor floor() throws Exception {
        long cl = 5000L;
        SnapshotFloor floor = new SnapshotFloor(
                SnapshotConstants.SCHEMA_VERSION_BASELINE, 2L, filled(1), 0L, "bigt-test",
                filled(2), filled(3), cl, 40_000L, cl / 8L, filled(4),
                SnapshotRecords.ZERO_HASH, SnapshotRecords.ZERO_HASH, filled(7),
                List.of(), SnapshotConstants.expectedHeaderAnchorChainlength(cl, 8L),
                filled(8), SnapshotFloor.FLOOR_SOURCE_LOCAL, SnapshotFloor.FLAG_VERIFIED);
        // round-trip validates the fixture the same way SnapfloorState does
        floor.encode();
        return floor;
    }

    private static ImportJournal journal() {
        return new ImportJournal(ImportJournal.PHASE_ACTIVE,
                SnapshotRecords.ZERO_HASH, SnapshotRecords.ZERO_HASH,
                5000L, 40_000L, 625L, filled(4), filled(7), List.of());
    }

    private static final class FakeStore {
        final Map<String, Map<String, byte[]>> services = new LinkedHashMap<>();
        final AtomicInteger closes = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();
        final BlockStoreInterface proxy;

        FakeStore() {
            proxy = (BlockStoreInterface) Proxy.newProxyInstance(
                    SnapshotRuntimeBootstrapTest.class.getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, (p, method, args) -> {
                        switch (method.getName()) {
                            case "getPosState": {
                                Map<String, byte[]> s = services.get((String) args[0]);
                                byte[] v = s == null ? null : s.get((String) args[1]);
                                return v == null ? null : v.clone();
                            }
                            case "savePosState": {
                                writes.incrementAndGet();
                                services.computeIfAbsent((String) args[0], k -> new LinkedHashMap<>())
                                        .put((String) args[1], ((byte[]) args[2]).clone());
                                return null;
                            }
                            case "deletePosState": {
                                writes.incrementAndGet();
                                Map<String, byte[]> s = services.get((String) args[0]);
                                if (s != null) {
                                    s.remove((String) args[1]);
                                }
                                return null;
                            }
                            case "close":
                                closes.incrementAndGet();
                                return null;
                            case "toString":
                                return "FakeStore";
                            default:
                                break;
                        }
                        if (method.getReturnType() == boolean.class) {
                            return false;
                        }
                        if (method.getReturnType() == int.class) {
                            return 0;
                        }
                        if (method.getReturnType() == long.class) {
                            return 0L;
                        }
                        return null;
                    });
        }

        void put(String service, String key, byte[] value) {
            services.computeIfAbsent(service, k -> new LinkedHashMap<>())
                    .put(key, value.clone());
        }
    }

    private static final class FakeStoreService extends StoreService {
        final BlockStoreInterface store;
        final AtomicInteger opened = new AtomicInteger();

        FakeStoreService(BlockStoreInterface store) {
            this.store = store;
        }

        @Override
        public BlockStoreInterface getStore() {
            opened.incrementAndGet();
            return store;
        }
    }

    private static final class RecordingRuntimeService extends SnapshotRuntimeService {
        SnapshotImportCoordinator attached;
        int recoverCalls;
        int refreshCalls;
        int importStarted;
        int importFailed;
        int floorIndexCalls;
        boolean indexed;
        boolean acceptFloorIndex = true;
        boolean throwOnFloorIndex;
        SnapshotServingSource lastIndexedSource;

        @Override
        public synchronized void attach(SnapshotImportCoordinator importCoordinator,
                SnapshotServingLifecycle.Binding binding, SnapshotPostImportHooks postImportHooks,
                SnapshotVoteCollector voteCollector) {
            this.attached = importCoordinator;
        }

        @Override
        public SnapshotRuntimeCoordinator.RecoveryBinding recoverAndBind() {
            recoverCalls++;
            return new SnapshotRuntimeCoordinator.RecoveryBinding(
                    new SnapshotImportCoordinator.RecoveryResult(
                            SnapshotImportCoordinator.RecoveryAction.NO_JOURNAL_CLEANUP, null),
                    false, false);
        }

        @Override
        public boolean refreshFromPersistedFloor() {
            refreshCalls++;
            return false;
        }

        @Override
        public boolean onFloorIndexed(SnapshotServingSource source,
                SnapshotVoteCollector votes) {
            floorIndexCalls++;
            if (throwOnFloorIndex) {
                throw new IllegalStateException("runtime refused floor index");
            }
            if (!acceptFloorIndex) {
                return false;
            }
            indexed = true;
            lastIndexedSource = source;
            return true;
        }

        @Override
        public void onImportStarted() {
            importStarted++;
        }

        @Override
        public void onImportFailed() {
            importFailed++;
        }
    }

    @Test
    void disabledDefaultDoesNotOpenStoreOrAttach() {
        FakeStore store = new FakeStore();
        FakeStoreService storeService = new FakeStoreService(store.proxy);
        RecordingRuntimeService runtime = new RecordingRuntimeService();
        AtomicInteger rebuilds = new AtomicInteger();
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = runtime;
        bootstrap.storeService = storeService;
        bootstrap.settings = new SnapshotRuntimeSettings();
        bootstrap.setSourceRebuilder(rebulder(rebuilds, null));

        SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();

        assertEquals(SnapshotRuntimeBootstrap.Status.DISABLED, result.status());
        assertEquals(0, storeService.opened.get());
        assertEquals(0, runtime.recoverCalls);
        assertEquals(0, rebuilds.get());
        assertFalse(bootstrap.isWired());
    }

    @Test
    void missingFloorAndJournalStaysNoOpAndClosesStore() {
        FakeStore store = new FakeStore();
        FakeStoreService storeService = new FakeStoreService(store.proxy);
        RecordingRuntimeService runtime = new RecordingRuntimeService();
        AtomicInteger rebuilds = new AtomicInteger();
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEnabled(true);
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = runtime;
        bootstrap.storeService = storeService;
        bootstrap.settings = settings;
        bootstrap.setSourceRebuilder(rebulder(rebuilds, null));

        SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();

        assertEquals(SnapshotRuntimeBootstrap.Status.NO_FLOOR, result.status());
        assertEquals(1, store.closes.get());
        assertEquals(0, runtime.recoverCalls);
        assertEquals(0, rebuilds.get());
        assertFalse(bootstrap.isWired());
    }

    @Test
    void floorPresentAttachesCoordinatorRunsRecoveryAndUsesInjectedTrackerResolver()
            throws Exception {
        FakeStore store = new FakeStore();
        store.put(SnapfloorState.SERVICE, SnapfloorState.FLOOR_KEY, floor().encode());
        FakeStoreService storeService = new FakeStoreService(store.proxy);
        RecordingRuntimeService runtime = new RecordingRuntimeService();
        KafkaFloorOffsetTracker tracker = new KafkaFloorOffsetTracker();
        SnapshotRuntimeStoreProvider provider = core -> List.of(
                new net.bigtai.server.service.SnapshotRuntimeBootstrapTest.FakeImportStore());
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEnabled(true);
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = runtime;
        bootstrap.storeService = storeService;
        bootstrap.settings = settings;
        bootstrap.floorOffsetTracker = tracker;
        bootstrap.storeProviders = List.of(provider);

        SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();

        assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status());
        assertTrue(result.attached());
        assertTrue(bootstrap.isWired());
        assertNotNull(bootstrap.importCoordinator());
        assertSame(bootstrap.importCoordinator(), runtime.attached);
        assertEquals(1, runtime.recoverCalls);
        assertEquals(1, runtime.refreshCalls);
        assertSame(tracker, bootstrap.activeOffsetResolverForTest());
        assertEquals(0, store.closes.get(), "store retained for later imports");
        assertEquals(0, store.writes.get());
        bootstrap.shutdown();
        assertEquals(1, store.closes.get());
    }

    @Test
    void startupRebuildsServingSourceFromVerifiedFloorAndIsIdempotent() throws Exception {
        FakeStore store = new FakeStore();
        store.put(SnapfloorState.SERVICE, SnapfloorState.FLOOR_KEY, floor().encode());
        FakeStoreService storeService = new FakeStoreService(store.proxy);
        RecordingRuntimeService runtime = new RecordingRuntimeService();
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEnabled(true);
        AtomicInteger rebuilds = new AtomicInteger();
        SnapshotServingSource expected = source();
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = runtime;
        bootstrap.storeService = storeService;
        bootstrap.settings = settings;
        bootstrap.storeProviders = List.of(core -> List.of(new FakeImportStore()));
        bootstrap.setSourceRebuilder(rebulder(rebuilds, expected));

        SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();

        assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status());
        assertTrue(result.advertised());
        assertTrue(runtime.indexed);
        assertEquals(1, runtime.floorIndexCalls);
        assertSame(expected, runtime.lastIndexedSource);
        assertEquals(1, rebuilds.get());
        assertEquals(0, store.writes.get(), "startup serving rebuild must not write");

        // A repeat rebuild re-registers the rebuilt source from cache without
        // recomputing or writing.
        assertTrue(bootstrap.rebuildServingFromPersistedFloor());
        assertEquals(1, rebuilds.get(), "cached floor/source must not be recomputed");
        assertEquals(2, runtime.floorIndexCalls);
        assertEquals(0, store.writes.get());
        bootstrap.shutdown();
    }

    @Test
    void startupRebuildFailureKeepsRecoveredStatusButServingCleared() throws Exception {
        FakeStore store = new FakeStore();
        store.put(SnapfloorState.SERVICE, SnapfloorState.FLOOR_KEY, floor().encode());
        FakeStoreService storeService = new FakeStoreService(store.proxy);
        RecordingRuntimeService runtime = new RecordingRuntimeService();
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEnabled(true);
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = runtime;
        bootstrap.storeService = storeService;
        bootstrap.settings = settings;
        bootstrap.storeProviders = List.of(core -> List.of(new FakeImportStore()));
        bootstrap.setSourceRebuilder(new SnapshotServingSourceRebuilder() {
            @Override
            public SnapshotServingSource rebuild(BlockStoreInterface store, SnapshotFloor f) {
                throw new IllegalStateException("state unavailable");
            }
        });

        SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();

        assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status());
        assertFalse(result.advertised());
        assertFalse(runtime.indexed);
        assertEquals(0, runtime.floorIndexCalls);
        assertEquals(0, store.writes.get());
        bootstrap.shutdown();
    }

    @Test
    void startupRuntimeRefusalDeclinesAdvertisingWithoutWrites() throws Exception {
        FakeStore store = new FakeStore();
        store.put(SnapfloorState.SERVICE, SnapfloorState.FLOOR_KEY, floor().encode());
        FakeStoreService storeService = new FakeStoreService(store.proxy);
        RecordingRuntimeService runtime = new RecordingRuntimeService();
        runtime.acceptFloorIndex = false;
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEnabled(true);
        AtomicInteger rebuilds = new AtomicInteger();
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = runtime;
        bootstrap.storeService = storeService;
        bootstrap.settings = settings;
        bootstrap.storeProviders = List.of(core -> List.of(new FakeImportStore()));
        bootstrap.setSourceRebuilder(rebulder(rebuilds, source()));

        SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();

        assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status());
        assertFalse(result.advertised());
        assertFalse(runtime.indexed);
        assertEquals(1, runtime.floorIndexCalls);
        assertEquals(1, rebuilds.get());
        assertEquals(0, store.writes.get());
        bootstrap.shutdown();
    }

    @Test
    void explicitRebuildWithMissingWiringIsNoOpAndDoesNotCrash() {
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        assertFalse(bootstrap.rebuildServingFromPersistedFloor());

        SnapshotRuntimeBootstrap noStore = new SnapshotRuntimeBootstrap();
        noStore.runtimeService = new RecordingRuntimeService();
        assertFalse(noStore.rebuildServingFromPersistedFloor());
    }

    @Test
    void journalOnlyStillRunsRecovery() {
        FakeStore store = new FakeStore();
        store.put(SnapfloorState.SERVICE, SnapfloorState.JOURNAL_KEY, journal().encode());
        FakeStoreService storeService = new FakeStoreService(store.proxy);
        RecordingRuntimeService runtime = new RecordingRuntimeService();
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEnabled(true);
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = runtime;
        bootstrap.storeService = storeService;
        bootstrap.settings = settings;
        bootstrap.storeProviders = List.of(
                core -> List.of(new FakeImportStore()));

        SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();

        assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status());
        assertEquals(1, runtime.recoverCalls);
    }

    @Test
    void sharedResolverFallbackUsedWhenNoTrackerBeanInjected() {
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        KafkaFloorOffsetTracker tracker = new KafkaFloorOffsetTracker();
        try {
            KafkaFloorOffsetTracker.installShared(tracker);
            assertSame(tracker, bootstrap.activeOffsetResolverForTest());
        } finally {
            KafkaFloorOffsetTracker.clearShared();
        }
        assertNotNull(bootstrap.activeOffsetResolverForTest(),
                "fallback unbound resolver must never be null");
    }

    @Test
    void explicitHooksDelegateToRuntimeService() {
        RecordingRuntimeService runtime = new RecordingRuntimeService();
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = runtime;

        assertTrue(bootstrap.onVerifiedFloorCommitted(null, null));
        bootstrap.onImportStarted();
        bootstrap.onImportFailed();
        assertTrue(runtime.indexed);
        assertEquals(1, runtime.importStarted);
        assertEquals(1, runtime.importFailed);
        assertFalse(new SnapshotRuntimeBootstrap().onVerifiedFloorCommitted(null, null));
    }

    private static final class FakeImportStore
            implements net.bigtai.store.SnapshotImportStore {
        @Override
        public String storeName() {
            return CORE_STORE_NAME;
        }

        @Override
        public void stage(byte[] snapshotId,
                List<SnapshotRecords.StagedRow> rows) {
        }

        @Override
        public void swapStaged(byte[] snapshotId, byte[] checkpointHash,
                long checkpointChainlength) {
        }

        @Override
        public void discardStaging(byte[] snapshotId) {
        }

        @Override
        public void discardOrphanStaging(byte[] snapshotIdOrNull) {
        }

        @Override
        public List<byte[]> listStagedSnapshotIds() {
            return List.of();
        }

        @Override
        public List<SnapshotRecords.StagedRow> readStaged(byte[] snapshotId) {
            return List.of();
        }

        @Override
        public AppliedMarker readAppliedMarker() {
            return null;
        }

        @Override
        public void writeAppliedMarker(byte[] snapshotId, byte[] checkpointHash,
                long checkpointChainlength) {
        }

        @Override
        public void clearAppliedMarker() {
        }
    }

    private static SnapshotServingSourceRebuilder rebulder(AtomicInteger calls,
            SnapshotServingSource result) {
        return new SnapshotServingSourceRebuilder() {
            @Override
            public SnapshotServingSource rebuild(BlockStoreInterface store, SnapshotFloor floor) {
                calls.incrementAndGet();
                return result;
            }
        };
    }

    private static SnapshotServingSource source() throws Exception {
        byte[] genesis = filled(3);
        byte[] checkpoint = filled(4);
        CoverageManifest coverage = CoverageManifest.baseline(Map.of("core", 1));
        List<StateTree.Leaf> leaves = List.of(
                new StateTree.Leaf(
                        StateTree.keyMaterial("outputs",
                                new StateCodec.Writer().u64(0).toBytes()),
                        "bootstrap-value".getBytes(StandardCharsets.UTF_8)));
        StateSnapshotBuilder builder = new StateSnapshotBuilder("bootstrap-test", 0L,
                genesis, checkpoint, 5000L, 40_000L, 625L, filled(9), 2, coverage);
        builder.addModule("core", 1, leaves);
        StateSnapshotBuilder.Result built = builder.build();
        Map<String, List<StateTree.Leaf>> byModule = new LinkedHashMap<>();
        byModule.put("core", new ArrayList<>(leaves));
        return SnapshotServingSource.fromBuilt(built, byModule, filled(0x7a), filled(0x7b));
    }
}
