package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
 * Latest review regression: both production {@code HistoryWindowPruner}
 * callers resolve the finalized checkpoint through an era-aware
 * {@link CasperService#getLastFinalizedCheckpoint(BlockStoreInterface,
 * NetworkParameters, long, long)} over a real {@link CasperService} (no mock
 * of its verdict). On an era-N snapshot-imported store with no pre-floor
 * bodies, the verified floor terminator covers the brfact window end to end
 * and the pre-window row is deleted; era 0 / absent settings on the same
 * era-N floor keep deferring without touching the row, and an era-0 floor
 * keeps its previous behavior.
 */
class HistoryWindowPrunerProductionEraTest {

    private static final long SLOTS = SnapshotConstants.SLOTS_PER_EPOCH;
    private static final long WINDOW = SnapshotConstants.wConfirmed(SLOTS);
    private static final long CHECKPOINT_CL = WINDOW + 100L;
    private static final Sha256Hash CHECKPOINT = hash(1);
    private static final Sha256Hash OLD = hash(55);

    private record Seeded(VerifiedFloorFixture fixture, BlockStoreInterface store,
            long cutoff) {
    }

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

    private static Seeded seededStore(long floorEra) throws Exception {
        NetworkParameters params = testParams();
        VerifiedFloorFixture f = new VerifiedFloorFixture(params, CHECKPOINT_CL,
                CHECKPOINT_CL / SLOTS, CHECKPOINT_CL * SLOTS, floorEra, CHECKPOINT,
                SnapshotFloor.FLOOR_SOURCE_LOCAL).seed();
        f.seedRewardChain(CHECKPOINT, CHECKPOINT_CL, null);
        // The real era-aware finality read resolves the floor's authenticated
        // lookback finality boundary (strictly below the floor checkpoint).
        Sha256Hash finalizedHash = Sha256Hash.wrap(
                f.evidence.finality().highestFinalizedCheckpointHash);
        long finalizedChainlength = f.evidence.highestFinalizedCheckpoint().boundaryChainlength;
        f.rewardChainlength.put(finalizedHash, finalizedChainlength);
        long cutoff = finalizedChainlength - WINDOW;
        f.pos.put("brfact/b_" + OLD, new byte[] { 1 });
        BlockStoreInterface store = f.store();
        when(store.getBlockEvaluationsByhashs(OLD)).thenReturn(
                BlockEvaluation.build(OLD, 0, cutoff - 1L, 0, 0, 2, true));
        return new Seeded(f, store, cutoff);
    }

    private static SnapshotRuntimeSettings settings(long eraId) {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.setEraId(eraId);
        return settings;
    }

    private static ObjectProvider<CasperService> realCasperProvider() {
        CasperService casper = new CasperService();
        @SuppressWarnings("unchecked")
        ObjectProvider<CasperService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(casper);
        return provider;
    }

    private static BlockPruneService pruneService(ServerConfiguration config,
            BlockStoreInterface store, SnapshotRuntimeSettings runtimeSettings) throws Exception {
        BlockPruneService service = new BlockPruneService();
        StoreService storeService = mock(StoreService.class);
        when(storeService.getStore()).thenReturn(store);
        set(service, "serverConfiguration", config);
        set(service, "storeService", storeService);
        set(service, "networkParameters", testParams());
        set(service, "casperServiceProvider", realCasperProvider());
        set(service, "snapshotRuntimeSettings", runtimeSettings);
        return service;
    }

    private static BlockStoreService blockStoreService(BlockStoreInterface store,
            SnapshotRuntimeSettings runtimeSettings) throws Exception {
        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", testParams());
        set(service, "casperServiceProvider", realCasperProvider());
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
    void blockPruneServiceRealCasperEraNDeletesPreWindowBifact() throws Exception {
        Seeded seeded = seededStore(7L);
        BlockPruneService service = pruneService(prunedConfig(), seeded.store(), settings(7L));
        assertDoesNotThrow(service::prune);
        verify(seeded.store()).deletePosState(eq("brfact"), eq("b_" + OLD));
    }

    @Test
    void blockStoreServiceRealCasperEraNDeletesPreWindowBifact() throws Exception {
        Seeded seeded = seededStore(7L);
        BlockStoreService service = blockStoreService(seeded.store(), settings(7L));
        assertDoesNotThrow(() -> service.cleanUpDo(null, seeded.store()));
        verify(seeded.store()).deletePosState(eq("brfact"), eq("b_" + OLD));
    }

    @Test
    void blockPruneServiceEraZeroAndAbsentSettingsDeferOnEraNFloor() throws Exception {
        Seeded eraZeroSeeded = seededStore(7L);
        BlockPruneService eraZero = pruneService(prunedConfig(), eraZeroSeeded.store(),
                settings(0L));
        assertDoesNotThrow(eraZero::prune);
        verify(eraZeroSeeded.store(), never()).deletePosState(anyString(), anyString());

        Seeded noSettingsSeeded = seededStore(7L);
        BlockPruneService noSettings = pruneService(prunedConfig(), noSettingsSeeded.store(),
                null);
        assertDoesNotThrow(noSettings::prune);
        verify(noSettingsSeeded.store(), never()).deletePosState(anyString(), anyString());
    }

    @Test
    void blockStoreServiceEraZeroAndAbsentSettingsDeferOnEraNFloor() throws Exception {
        Seeded eraZeroSeeded = seededStore(7L);
        BlockStoreService eraZero = blockStoreService(eraZeroSeeded.store(), settings(0L));
        assertDoesNotThrow(() -> eraZero.cleanUpDo(null, eraZeroSeeded.store()));
        verify(eraZeroSeeded.store(), never()).deletePosState(anyString(), anyString());

        Seeded noSettingsSeeded = seededStore(7L);
        BlockStoreService noSettings = blockStoreService(noSettingsSeeded.store(), null);
        assertDoesNotThrow(() -> noSettings.cleanUpDo(null, noSettingsSeeded.store()));
        verify(noSettingsSeeded.store(), never()).deletePosState(anyString(), anyString());
    }

    @Test
    void eraZeroFloorKeepsDefaultBehaviorForBothCallers() throws Exception {
        Seeded seeded = seededStore(0L);
        BlockPruneService prune = pruneService(prunedConfig(), seeded.store(), null);
        assertDoesNotThrow(prune::prune);
        verify(seeded.store()).deletePosState(eq("brfact"), eq("b_" + OLD));

        Seeded second = seededStore(0L);
        BlockStoreService storeService = blockStoreService(second.store(), settings(0L));
        assertDoesNotThrow(() -> storeService.cleanUpDo(null, second.store()));
        verify(second.store()).deletePosState(eq("brfact"), eq("b_" + OLD));
    }
}
