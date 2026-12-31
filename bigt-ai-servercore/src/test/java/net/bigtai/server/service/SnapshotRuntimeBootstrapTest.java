package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.state.TrustAnchorCodec;
import net.bigtai.state.ValidatorModule;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.KafkaFloorOffsetTracker;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.SnapshotImportCoordinator;
import net.bigtai.store.SnapshotImportCoordinator.CoreJournal;
import net.bigtai.store.VerifiedFloorFixture;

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
        NetworkParameters params;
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
                            case "getParams":
                                return params;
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
        int floorClearedCalls;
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

        @Override
        public void onFloorCleared() {
            floorClearedCalls++;
            indexed = false;
            lastIndexedSource = null;
        }
    }

    @Test
    void chainExpectationParityWithSyncServiceAcrossConfiguredEra()
            throws Exception {
        NetworkParameters params = new TestParams();
        long slots = params.getSlotsPerEpoch();
        byte[] genesis = UtilGeneseBlock.createGenesis(params).getHash().getBytes();
        byte[] parametersDigest = params.consensusDigest();
        int schema = CoverageManifest.SCHEMA_VERSION;
        int defaultRule = params.getSnapshotRuleVersion();

        long[] eras = {0L, 7L};
        int[] configuredRules = {-1, defaultRule};
        int[] configuredSchemas = {-1, schema};
        for (int i = 0; i < eras.length; i++) {
            SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
            settings.setEnabled(true);
            settings.setRecoverOnStartup(false);
            settings.setEraId(eras[i]);
            settings.setRuleVersion(configuredRules[i]);
            settings.setSchemaVersion(configuredSchemas[i]);
            TrustAnchorCodec.TrustAnchor anchor = trustAnchor(params.getChainId(), eras[i],
                    schema, defaultRule, genesis, parametersDigest);
            settings.getServing().setTrustAnchorBase64(
                    Base64.getEncoder().encodeToString(anchor.encode()));

            SnapshotRuntimeBootstrap bootstrap = bootstrapWith(params, settings);
            SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();
            assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status(),
                    result.reason());
            SnapshotImportCoordinator.ChainExpectation bootstrapped =
                    coordinatorExpectation(bootstrap.importCoordinator());
            SnapshotImportCoordinator.ChainExpectation synced = syncExpectation(
                    params, anchor, eras[i], schema, defaultRule, genesis, parametersDigest,
                    slots);

            assertNotNull(bootstrapped, "bootstrap must publish a chain expectation");
            assertSameExpectation(bootstrapped, synced);
            assertEquals(eras[i], bootstrapped.eraId());
            assertEquals(defaultRule, bootstrapped.ruleVersion());
            assertEquals(schema, bootstrapped.schemaVersion());
            bootstrap.shutdown();
        }
    }

    @Test
    void unsupportedNonDefaultSchemaOrRuleVersionFailsFastWithoutWrites()
            throws Exception {
        NetworkParameters params = new TestParams();
        byte[] genesis = UtilGeneseBlock.createGenesis(params).getHash().getBytes();
        byte[] parametersDigest = params.consensusDigest();
        int schema = CoverageManifest.SCHEMA_VERSION;
        int rule = params.getSnapshotRuleVersion();

        for (int variant = 0; variant < 2; variant++) {
            SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
            settings.setEnabled(true);
            settings.setRecoverOnStartup(false);
            if (variant == 0) {
                settings.setSchemaVersion(schema + 1);
            } else {
                settings.setRuleVersion(rule + 1);
            }
            TrustAnchorCodec.TrustAnchor anchor = trustAnchor(params.getChainId(), 0L,
                    variant == 0 ? schema + 1 : schema, variant == 0 ? rule : rule + 1,
                    genesis, parametersDigest);
            settings.getServing().setTrustAnchorBase64(
                    Base64.getEncoder().encodeToString(anchor.encode()));

            FakeStore store = new FakeStore();
            store.params = params;
            store.put(SnapfloorState.SERVICE, SnapfloorState.FLOOR_KEY, floor().encode());
            RecordingRuntimeService runtime = new RecordingRuntimeService();
            SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
            bootstrap.runtimeService = runtime;
            bootstrap.storeService = new FakeStoreService(store.proxy);
            bootstrap.settings = settings;
            bootstrap.storeProviders = List.of(core -> List.of(new FakeImportStore()));

            SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();
            assertEquals(SnapshotRuntimeBootstrap.Status.FAILED, result.status());
            assertFalse(result.attached());
            assertFalse(result.recovered());
            assertTrue(result.reason().contains(variant == 0 ? "schemaVersion" : "ruleVersion"),
                    result.reason());
            assertEquals(0, store.writes.get(),
                    "unsupported protocol version override must not mutate store state");
            assertEquals(0, runtime.recoverCalls);
            assertNull(runtime.attached);
        }
    }

    @Test
    void chainExpectationRefusesAnchorIdentityDisagreementAndMissingAnchor() throws Exception {
        NetworkParameters params = new TestParams();
        byte[] genesis = UtilGeneseBlock.createGenesis(params).getHash().getBytes();
        byte[] parametersDigest = params.consensusDigest();
        int schema = CoverageManifest.SCHEMA_VERSION;
        int rule = params.getSnapshotRuleVersion();
        TrustAnchorCodec.TrustAnchor anchor = trustAnchor(params.getChainId(), 3L, schema, rule,
                genesis, parametersDigest);

        SnapshotRuntimeSettings mismatch = new SnapshotRuntimeSettings();
        mismatch.setEnabled(true);
        mismatch.setRecoverOnStartup(false);
        mismatch.setEraId(4L); // anchor says era 3
        mismatch.setRuleVersion(rule);
        mismatch.setSchemaVersion(schema);
        mismatch.getServing().setTrustAnchorBase64(
                Base64.getEncoder().encodeToString(anchor.encode()));
        SnapshotRuntimeBootstrap mismatched = bootstrapWith(params, mismatch);
        assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED,
                mismatched.wireAndRecover().status());
        assertEquals(null, coordinatorExpectation(mismatched.importCoordinator()),
                "anchor identity disagreement must fail closed with no expectation");
        mismatched.shutdown();

        SnapshotRuntimeSettings missing = new SnapshotRuntimeSettings();
        missing.setEnabled(true);
        missing.setRecoverOnStartup(false);
        SnapshotRuntimeBootstrap absent = bootstrapWith(params, missing);
        assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED,
                absent.wireAndRecover().status());
        assertEquals(null, coordinatorExpectation(absent.importCoordinator()),
                "no configured trust anchor must fail closed with no expectation");
        absent.shutdown();
    }

    private static SnapshotRuntimeBootstrap bootstrapWith(NetworkParameters params,
            SnapshotRuntimeSettings settings) throws Exception {
        FakeStore store = new FakeStore();
        store.params = params;
        store.put(SnapfloorState.SERVICE, SnapfloorState.FLOOR_KEY, floor().encode());
        FakeStoreService storeService = new FakeStoreService(store.proxy);
        RecordingRuntimeService runtime = new RecordingRuntimeService();
        SnapshotRuntimeBootstrap bootstrap = new SnapshotRuntimeBootstrap();
        bootstrap.runtimeService = runtime;
        bootstrap.storeService = storeService;
        bootstrap.settings = settings;
        bootstrap.storeProviders = List.of(core -> List.of(new FakeImportStore()));
        return bootstrap;
    }

    private static SnapshotImportCoordinator.ChainExpectation coordinatorExpectation(
            SnapshotImportCoordinator coordinator) throws Exception {
        Field field = SnapshotImportCoordinator.class.getDeclaredField("expectation");
        field.setAccessible(true);
        return (SnapshotImportCoordinator.ChainExpectation) field.get(coordinator);
    }

    private static SnapshotImportCoordinator.ChainExpectation syncExpectation(
            NetworkParameters params, TrustAnchorCodec.TrustAnchor anchor, long era, int schema,
            int rule, byte[] genesis, byte[] parametersDigest, long slots) {
        SnapshotSyncService.Config config = SnapshotSyncService.Config.builder(
                params.getChainId(), era, genesis, parametersDigest,
                new BcPQSignatureProvider())
                .ruleVersion(rule)
                .schemaVersion(schema)
                .slotsPerEpoch(slots)
                .moduleSetAuthorityPubkey(filled(0x7a))
                .localCoverage(CoverageManifest.baseline(Map.of()))
                .pinnedAnchor(anchor)
                .build();
        SnapshotSyncService service = new SnapshotSyncService((command, frame) -> null, config,
                dummyCoordinator());
        return service.chainExpectation();
    }

    private static SnapshotImportCoordinator dummyCoordinator() {
        CoreJournal journal = new CoreJournal() {
            @Override
            public ImportJournal loadJournal() throws BlockStoreException {
                return null;
            }

            @Override
            public void saveJournal(ImportJournal journal) throws BlockStoreException {
            }

            @Override
            public void clearJournal() throws BlockStoreException {
            }

            @Override
            public SnapshotFloor loadFloor() throws BlockStoreException {
                return null;
            }

            @Override
            public void writeCompletion(SnapshotImportCoordinator.Completion completion)
                    throws BlockStoreException {
            }
        };
        return new SnapshotImportCoordinator(journal, List.of(new FakeImportStore()), false,
                null, 8L, null);
    }

    private static TrustAnchorCodec.TrustAnchor trustAnchor(String chainId, long era, int schema,
            int rule, byte[] genesis, byte[] parametersDigest) {
        byte[] pubkey = new byte[ValidatorModule.PUBKEY_BYTES];
        Arrays.fill(pubkey, (byte) 7);
        List<ValidatorModule.Entry> entries = List.of(
                new ValidatorModule.Entry(pubkey, BigInteger.ONE));
        byte[] root = ValidatorModule.root(entries);
        return new TrustAnchorCodec.TrustAnchor(TrustAnchorCodec.VERSION, schema, rule, chainId,
                era, genesis, parametersDigest, filled(8), 5000L, 40_000L, 625L, root,
                List.of(new TrustAnchorCodec.Validator(pubkey, BigInteger.ONE, 0L)));
    }

    private static void assertSameExpectation(
            SnapshotImportCoordinator.ChainExpectation actual,
            SnapshotImportCoordinator.ChainExpectation expected) {
        assertEquals(expected.schemaVersion(), actual.schemaVersion());
        assertEquals(expected.ruleVersion(), actual.ruleVersion());
        assertEquals(expected.chainId(), actual.chainId());
        assertEquals(expected.eraId(), actual.eraId());
        assertEquals(expected.slotsPerEpoch(), actual.slotsPerEpoch());
        assertEquals(expected.pinnedCheckpointChainlength(),
                actual.pinnedCheckpointChainlength());
        assertEquals(expected.pinnedCheckpointSlot(), actual.pinnedCheckpointSlot());
        assertEquals(expected.pinnedCheckpointEpoch(), actual.pinnedCheckpointEpoch());
        assertTrue(Arrays.equals(expected.parametersDigest(), actual.parametersDigest()));
        assertTrue(Arrays.equals(expected.genesisHash(), actual.genesisHash()));
        assertTrue(Arrays.equals(expected.pinnedCheckpointHash(),
                actual.pinnedCheckpointHash()));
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
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        VerifiedFloorFixture f = VerifiedFloorFixture.local(params,
                net.bigtai.core.Sha256Hash.wrap(filled(4)), 5000L, 625L, 40_000L).seed();
        BlockStoreInterface store = f.store();
        FakeStoreService storeService = new FakeStoreService(store);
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

        assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status(),
                result.reason());
        assertTrue(result.advertised());
        assertTrue(runtime.indexed);
        assertEquals(1, runtime.floorIndexCalls);
        assertSame(expected, runtime.lastIndexedSource);
        assertEquals(1, rebuilds.get());
        assertEquals(0, f.writes, "startup serving rebuild must not write");

        // A repeat rebuild re-registers the rebuilt source from cache without
        // recomputing or writing.
        assertTrue(bootstrap.rebuildServingFromPersistedFloor());
        assertEquals(1, rebuilds.get(), "cached floor/source must not be recomputed");
        assertEquals(2, runtime.floorIndexCalls);
        assertEquals(0, f.writes);
        bootstrap.shutdown();
    }

    @Test
    void startupRebuildFailureKeepsRecoveredStatusButServingCleared() throws Exception {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        VerifiedFloorFixture f = VerifiedFloorFixture.local(params,
                net.bigtai.core.Sha256Hash.wrap(filled(4)), 5000L, 625L, 40_000L).seed();
        BlockStoreInterface store = f.store();
        FakeStoreService storeService = new FakeStoreService(store);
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
            public SnapshotServingSource rebuild(BlockStoreInterface store, SnapshotFloor floor) {
                throw new IllegalStateException("state unavailable");
            }

            @Override
            public SnapshotServingSource rebuild(BlockStoreInterface store, SnapshotFloor floor,
                    long expectedEraId) {
                throw new IllegalStateException("state unavailable");
            }
        });

        SnapshotRuntimeBootstrap.WiringResult result = bootstrap.wireAndRecover();

        assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status());
        assertFalse(result.advertised());
        assertFalse(runtime.indexed);
        assertEquals(0, runtime.floorIndexCalls);
        assertEquals(0, f.writes);
        bootstrap.shutdown();
    }

    @Test
    void startupTamperedFloorIdentityIsRefusedWithoutRebuildOrWrites() throws Exception {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        VerifiedFloorFixture f = VerifiedFloorFixture.local(params,
                net.bigtai.core.Sha256Hash.wrap(filled(4)), 5000L, 625L, 40_000L).seed();
        SnapshotFloor original = f.floor;
        SnapshotFloor wrongChain = new SnapshotFloor(original.schemaVersion,
                original.ruleVersion, original.parametersDigest, original.eraId, "other-chain",
                original.genesisHash, original.checkpointHash, original.checkpointChainlength,
                original.checkpointSlot, original.checkpointEpoch, original.stateRoot,
                original.snapshotId, original.snapshotCommitment,
                original.stateCoverageDigest, original.modules, original.headerAnchorChainlength,
                original.headerChainDigest, original.floorSource, original.flags);
        f.pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY, wrongChain.encode());
        BlockStoreInterface store = f.store();
        FakeStoreService storeService = new FakeStoreService(store);
        RecordingRuntimeService runtime = new RecordingRuntimeService();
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
        assertEquals(0, runtime.floorIndexCalls);
        assertEquals(0, rebuilds.get(), "a tampered persisted floor must not be rebuilt");
        assertEquals(0, f.writes, "refused startup must not write the store");
        bootstrap.shutdown();
    }

    @Test
    void explicitRebuildRefusalClearsPreviouslyInstalledServingWithoutWrites() throws Exception {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        VerifiedFloorFixture f = VerifiedFloorFixture.local(params,
                net.bigtai.core.Sha256Hash.wrap(filled(4)), 5000L, 625L, 40_000L).seed();
        BlockStoreInterface store = f.store();
        FakeStoreService storeService = new FakeStoreService(store);
        RecordingRuntimeService runtime = new RecordingRuntimeService();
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

        assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status(),
                result.reason());
        assertTrue(result.advertised());
        assertTrue(runtime.indexed);
        assertEquals(1, runtime.floorIndexCalls);
        assertEquals(1, rebuilds.get());
        assertEquals(0, f.writes);

        // Tamper the persisted floor identity after serving was installed.
        SnapshotFloor original = f.floor;
        SnapshotFloor wrongChain = new SnapshotFloor(original.schemaVersion,
                original.ruleVersion, original.parametersDigest, original.eraId, "other-chain",
                original.genesisHash, original.checkpointHash, original.checkpointChainlength,
                original.checkpointSlot, original.checkpointEpoch, original.stateRoot,
                original.snapshotId, original.snapshotCommitment,
                original.stateCoverageDigest, original.modules, original.headerAnchorChainlength,
                original.headerChainDigest, original.floorSource, original.flags);
        f.pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY, wrongChain.encode());

        assertFalse(bootstrap.rebuildServingFromPersistedFloor(),
                "tampered floor must refuse the explicit rebuild");
        assertFalse(runtime.indexed, "refusal must clear advertisement");
        assertEquals(1, runtime.floorClearedCalls,
                "refusal must clear the previously installed serving source");
        assertNull(runtime.lastIndexedSource);
        assertEquals(1, rebuilds.get(), "refused rebuild must not recompute");
        assertEquals(0, f.writes, "refused rebuild must not write the store");
        bootstrap.shutdown();
    }

    @Test
    void startupRuntimeRefusalDeclinesAdvertisingWithoutWrites() throws Exception {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        VerifiedFloorFixture f = VerifiedFloorFixture.local(params,
                net.bigtai.core.Sha256Hash.wrap(filled(4)), 5000L, 625L, 40_000L).seed();
        BlockStoreInterface store = f.store();
        FakeStoreService storeService = new FakeStoreService(store);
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

        assertEquals(SnapshotRuntimeBootstrap.Status.RECOVERED, result.status(),
                result.reason());
        assertFalse(result.advertised());
        assertFalse(runtime.indexed);
        assertEquals(1, runtime.floorIndexCalls);
        assertEquals(1, rebuilds.get());
        assertEquals(0, f.writes);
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

            @Override
            public SnapshotServingSource rebuild(BlockStoreInterface store, SnapshotFloor floor,
                    long expectedEraId) {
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
