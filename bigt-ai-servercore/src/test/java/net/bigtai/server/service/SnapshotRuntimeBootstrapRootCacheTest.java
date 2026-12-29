package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.SnapshotComputation;
import net.bigtai.store.SnapshotImportCoordinator;
import net.bigtai.store.SnapshotImportStore;
import net.bigtai.store.SnapshotRootCache;
import net.bigtai.store.SnapshotRootCachePersistence;
import net.bigtai.store.SnapshotStateCollector;
import net.bigtai.store.SnapshotStateRowSource;

/**
 * Startup warm/restore wiring tests for the persistent snapshot root cache:
 * enabled startup restores a valid bundle without writing, clears a corrupt
 * bundle, and the default {@code snapshot.enabled=false} path never opens the
 * store or attaches persistence.
 */
class SnapshotRuntimeBootstrapRootCacheTest {

    private static final NetworkParameters PARAMS = TestParams.get();
    private static final byte[] GENESIS = filled(7);

    private static byte[] filled(int value) {
        byte[] out = new byte[32];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static SnapshotFloor floorFixture() {
        long cl = 5000L;
        SnapshotFloor floor = new SnapshotFloor(
                SnapshotConstants.SCHEMA_VERSION_BASELINE, 2L, filled(1), 0L, "bigt-test",
                filled(2), filled(3), cl, 40_000L, cl / 8L, filled(4),
                SnapshotRecords.ZERO_HASH, SnapshotRecords.ZERO_HASH, filled(7),
                List.of(), SnapshotConstants.expectedHeaderAnchorChainlength(cl, 8L),
                filled(8), SnapshotFloor.FLOOR_SOURCE_LOCAL, SnapshotFloor.FLAG_VERIFIED);
        floor.encode();
        return floor;
    }

    private static final class FakeStore {
        final Map<String, Map<String, byte[]>> services = new LinkedHashMap<>();
        final Map<String, byte[]> settings = new LinkedHashMap<>();
        final AtomicInteger closes = new AtomicInteger();
        final AtomicInteger posWrites = new AtomicInteger();
        final AtomicInteger settingWrites = new AtomicInteger();
        final BlockStoreInterface proxy;

        FakeStore() {
            proxy = (BlockStoreInterface) Proxy.newProxyInstance(
                    SnapshotRuntimeBootstrapRootCacheTest.class.getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, (p, method, args) -> {
                        switch (method.getName()) {
                            case "getPosState": {
                                Map<String, byte[]> s = services.get((String) args[0]);
                                byte[] v = s == null ? null : s.get((String) args[1]);
                                return v == null ? null : v.clone();
                            }
                            case "savePosState": {
                                posWrites.incrementAndGet();
                                services.computeIfAbsent((String) args[0],
                                        k -> new LinkedHashMap<>())
                                        .put((String) args[1], ((byte[]) args[2]).clone());
                                return null;
                            }
                            case "deletePosState": {
                                posWrites.incrementAndGet();
                                Map<String, byte[]> s = services.get((String) args[0]);
                                if (s != null) {
                                    s.remove((String) args[1]);
                                }
                                return null;
                            }
                            case "getSettingValue": {
                                byte[] v = settings.get((String) args[0]);
                                return v == null ? null : v.clone();
                            }
                            case "saveSettingValue": {
                                settingWrites.incrementAndGet();
                                settings.put((String) args[0], ((byte[]) args[1]).clone());
                                return null;
                            }
                            case "getParams":
                                return PARAMS;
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

        @Override
        public synchronized void attach(SnapshotImportCoordinator importCoordinator,
                SnapshotServingLifecycle.Binding binding, SnapshotPostImportHooks postImportHooks,
                SnapshotVoteCollector voteCollector) {
            this.attached = importCoordinator;
        }

        @Override
        public SnapshotRuntimeCoordinator.RecoveryBinding recoverAndBind() {
            return new SnapshotRuntimeCoordinator.RecoveryBinding(
                    new SnapshotImportCoordinator.RecoveryResult(
                            SnapshotImportCoordinator.RecoveryAction.NO_JOURNAL_CLEANUP, null),
                    false, false);
        }

        @Override
        public boolean refreshFromPersistedFloor() {
            return false;
        }

        @Override
        public boolean onFloorIndexed(SnapshotServingSource source,
                SnapshotVoteCollector votes) {
            return false;
        }
    }

    private static SnapshotImportStore importStore() {
        SnapshotImportStore store = mock(SnapshotImportStore.class);
        when(store.storeName()).thenReturn(SnapshotImportStore.CORE_STORE_NAME);
        return store;
    }

    private static void seedValidBundle(FakeStore store) {
        SnapshotRootCache cache = new SnapshotRootCache();
        SnapshotRootCachePersistence persistence =
                new SnapshotRootCachePersistence(store.proxy, PARAMS);
        cache.attachPersistence(persistence);

        Sha256Hash checkpoint = Sha256Hash.of("bootstrap-cache".getBytes());
        SnapshotStateCollector.CheckpointContext cp = new SnapshotStateCollector.CheckpointContext(
                checkpoint, 12, 48, 3, 4);
        Map<String, List<StateTree.Leaf>> leaves = new LinkedHashMap<>();
        leaves.put("core", List.of(
                new StateTree.Leaf(StateTree.keyMaterial("core", new byte[] {1}), new byte[] {9})));
        leaves.put("orders", List.of(
                new StateTree.Leaf(StateTree.keyMaterial("orders", new byte[] {2}),
                        new byte[] {8})));
        SnapshotStateCollector.Result collected = new SnapshotStateCollector.Result(cp, leaves,
                Map.of(), List.of(), List.of());
        SnapshotStateCollector collector = new SnapshotStateCollector(
                mock(BlockStoreInterface.class), mock(SnapshotStateRowSource.class), PARAMS);
        StateSnapshotBuilder.Result built = collector.buildBody(collected,
                SnapshotComputation.defaultCoverage(), PARAMS.getChainId(), 0L, GENESIS,
                PARAMS.consensusDigest(), PARAMS.getSnapshotRuleVersion());
        SnapshotComputation.Result result = new SnapshotComputation.Result(collected, null, null,
                leaves, built, SnapshotComputation.defaultCoverage(), null, new byte[32], 0L, true);
        try {
            cache.getOrCompute(SnapshotRootCache.keyFor(PARAMS, checkpoint, 0L, GENESIS,
                    SnapshotFloor.FLOOR_SOURCE_LOCAL).withSelection(12, 48, 3),
                    () -> result);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals(2, persistence.moduleCount());
        assertEquals(1, persistence.bodyCount());
        store.settingWrites.set(0);
    }

    @AfterEach
    void detachSharedPersistence() {
        SnapshotRootCache.shared().detachPersistence(null);
    }

    @Test
    void enabledStartupRestoresPersistedCacheWithoutWriting() throws Exception {
        FakeStore store = new FakeStore();
        new SnapfloorState(store.proxy).saveFloor(floorFixture());
        seedValidBundle(store);
        assertEquals(0, store.settingWrites.get());

        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEnabled(true);
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = new RecordingRuntimeService();
        bootstrap.storeService = new FakeStoreService(store.proxy);
        bootstrap.settings = settings;
        bootstrap.storeProviders = List.of(core -> List.of(importStore()));
        try {
            SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();
            assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status());
            assertNotNull(SnapshotRootCache.shared().persistence());
            assertEquals(1, SnapshotRootCache.shared().persistence().bodyCount());
            assertEquals(2, SnapshotRootCache.shared().persistence().moduleCount());
            assertEquals(0, store.settingWrites.get(), "clean restore must not write");
            // The restored module artifact was loaded into the shared in-memory cache.
            assertTrue(SnapshotRootCache.shared().moduleArtifactCount() >= 2);
        } finally {
            bootstrap.shutdown();
        }
    }

    @Test
    void enabledStartupClearsCorruptPersistedCache() throws Exception {
        FakeStore store = new FakeStore();
        new SnapfloorState(store.proxy).saveFloor(floorFixture());
        store.settings.put(SnapshotRootCachePersistence.SETTING_NAME,
                new byte[] {1, 2, 3, 4, 5});
        store.settingWrites.set(0);

        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEnabled(true);
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = new RecordingRuntimeService();
        bootstrap.storeService = new FakeStoreService(store.proxy);
        bootstrap.settings = settings;
        bootstrap.storeProviders = List.of(core -> List.of(importStore()));
        try {
            SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();
            assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status());
            assertNotNull(SnapshotRootCache.shared().persistence());
            assertEquals(0, SnapshotRootCache.shared().persistence().bodyCount());
            assertEquals(0, SnapshotRootCache.shared().persistence().moduleCount());
            assertEquals(0,
                    store.settings.get(SnapshotRootCachePersistence.SETTING_NAME).length,
                    "corrupt persisted bundle must be cleared");
            assertTrue(store.settingWrites.get() >= 1);
        } finally {
            bootstrap.shutdown();
        }
    }

    @Test
    void disabledDefaultDoesNotAttachPersistenceOrTouchStore() throws Exception {
        FakeStore store = new FakeStore();
        seedValidBundle(store);
        byte[] before = store.settings.get(SnapshotRootCachePersistence.SETTING_NAME).clone();
        FakeStoreService storeService = new FakeStoreService(store.proxy);

        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = new RecordingRuntimeService();
        bootstrap.storeService = storeService;
        bootstrap.settings = new SnapshotRuntimeSettings(); // enabled=false default

        SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();
        assertEquals(SnapshotRuntimeBootstrap.Status.DISABLED, result.status());
        assertEquals(0, storeService.opened.get());
        assertNull(SnapshotRootCache.shared().persistence());
        assertEquals(0, store.settingWrites.get());
        assertTrue(Arrays.equals(before,
                store.settings.get(SnapshotRootCachePersistence.SETTING_NAME)));
    }
}
