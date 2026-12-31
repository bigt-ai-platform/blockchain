package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.schedule.BlockPruneService;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;
import net.bigtai.store.VerifiedFloorFixture;

/**
 * Finding 2 regression: both production {@code HistoryWindowPruner} callers
 * ({@link BlockPruneService} and {@link BlockStoreService}) thread the
 * configured snapshot era into the cleanup, so an era-N verified floor
 * terminator covers the brfact window; era 0/default settings keep the
 * previous (deferring) behaviour for a non-default-era floor.
 */
class HistoryWindowPrunerProductionEraTest {

    private static final long SLOTS = 8L;
    private static final long WINDOW = SnapshotConstants.wConfirmed(SLOTS);
    private static final long CHECKPOINT_CL = WINDOW + 100L;
    private static final long CUTOFF = CHECKPOINT_CL - WINDOW; // 100
    private static final Sha256Hash CHECKPOINT = hash(1);
    private static final Sha256Hash OLD = hash(55);

    private static NetworkParameters testParams() {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        return params;
    }

    private static Sha256Hash hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed + i * 7);
        }
        return Sha256Hash.wrap(out);
    }

    private static BlockStoreInterface seededStore(long floorEra) throws Exception {
        NetworkParameters params = testParams();
        VerifiedFloorFixture f = new VerifiedFloorFixture(params, CHECKPOINT_CL,
                CHECKPOINT_CL / SLOTS, CHECKPOINT_CL * SLOTS, floorEra, CHECKPOINT,
                SnapshotFloor.FLOOR_SOURCE_LOCAL).seed();
        f.seedRewardChain(CHECKPOINT, CHECKPOINT_CL, null);
        f.pos.put("brfact/b_" + OLD, new byte[] { 1 });
        BlockStoreInterface store = f.store();
        when(store.getBlockEvaluationsByhashs(OLD)).thenReturn(
                BlockEvaluation.build(OLD, 0, CUTOFF - 1L, 0, 0, 2, true));
        return store;
    }

    private static SnapshotRuntimeSettings settings(long eraId) {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEraId(eraId);
        return settings;
    }

    private static BlockPruneService pruneService(ServerConfiguration config,
            BlockStoreInterface store, SnapshotRuntimeSettings runtimeSettings) throws Exception {
        BlockPruneService service = new BlockPruneService();
        StoreService storeService = mock(StoreService.class);
        when(storeService.getStore()).thenReturn(store);
        CasperService casper = mock(CasperService.class);
        when(casper.getLastFinalizedCheckpoint(any())).thenReturn(
                new CasperService.Checkpoint(CHECKPOINT, CHECKPOINT_CL / SLOTS));
        @SuppressWarnings("unchecked")
        ObjectProvider<CasperService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(casper);
        set(service, "serverConfiguration", config);
        set(service, "storeService", storeService);
        set(service, "networkParameters", testParams());
        set(service, "casperServiceProvider", provider);
        set(service, "snapshotRuntimeSettings", runtimeSettings);
        return service;
    }

    private static BlockStoreService blockStoreService(BlockStoreInterface store,
            SnapshotRuntimeSettings runtimeSettings) throws Exception {
        BlockStoreService service = new BlockStoreService();
        CasperService casper = mock(CasperService.class);
        when(casper.getLastFinalizedCheckpoint(any())).thenReturn(
                new CasperService.Checkpoint(CHECKPOINT, CHECKPOINT_CL / SLOTS));
        @SuppressWarnings("unchecked")
        ObjectProvider<CasperService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(casper);
        set(service, "networkParameters", testParams());
        set(service, "casperServiceProvider", provider);
        set(service, "snapshotRuntimeSettings", runtimeSettings);
        return service;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static ServerConfiguration prunedConfig() {
        ServerConfiguration config = new ServerConfiguration();
        config.setServermode("fullpruned");
        config.setPruneKeepChainLength(WINDOW);
        config.setServiceReady(true);
        return config;
    }

    @Test
    void blockPruneServicePassesConfiguredEraIntoWindowCleanup() throws Exception {
        BlockStoreInterface eraNStore = seededStore(7L);
        BlockPruneService eraN = pruneService(prunedConfig(), eraNStore, settings(7L));
        assertDoesNotThrow(eraN::prune);
        verify(eraNStore).deletePosState("brfact", "b_" + OLD);

        BlockStoreInterface eraZeroStore = seededStore(7L);
        BlockPruneService eraZero = pruneService(prunedConfig(), eraZeroStore, settings(0L));
        assertDoesNotThrow(eraZero::prune);
        verify(eraZeroStore, never()).deletePosState(anyString(), anyString());

        // Absent snapshot settings default to era 0 and must not trust an
        // era-N floor either.
        BlockStoreInterface noSettingsStore = seededStore(7L);
        BlockPruneService noSettings = pruneService(prunedConfig(), noSettingsStore, null);
        assertDoesNotThrow(noSettings::prune);
        verify(noSettingsStore, never()).deletePosState(anyString(), anyString());
    }

    @Test
    void blockStoreServiceCleanupPassesConfiguredEraIntoWindowCleanup() throws Exception {
        BlockStoreInterface eraNStore = seededStore(7L);
        BlockStoreService eraN = blockStoreService(eraNStore, settings(7L));
        assertDoesNotThrow(() -> eraN.cleanUpDo(null, eraNStore));
        verify(eraNStore).deletePosState("brfact", "b_" + OLD);

        BlockStoreInterface eraZeroStore = seededStore(7L);
        BlockStoreService eraZero = blockStoreService(eraZeroStore, settings(0L));
        assertDoesNotThrow(() -> eraZero.cleanUpDo(null, eraZeroStore));
        verify(eraZeroStore, never()).deletePosState(anyString(), anyString());
    }
}
