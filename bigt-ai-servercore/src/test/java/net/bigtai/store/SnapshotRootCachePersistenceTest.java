package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * Tests for the bounded node-local persistent backing of
 * {@link SnapshotRootCache}: restart reuse, bounds/eviction, corruption and
 * wrong-parameter fail-closed handling, invalidation deletes, parity with the
 * independent computation and concurrent single-flight.
 */
public class SnapshotRootCachePersistenceTest {

    private static final NetworkParameters PARAMS = TestParams.get();
    private static final byte[] GENESIS = filled(7);

    private static byte[] filled(int value) {
        byte[] out = new byte[32];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static Sha256Hash cp(String label) {
        return Sha256Hash.of(label.getBytes());
    }

    /** Settings-backed store proxy (the only store API persistence touches). */
    private static final class FakeSettingsStore {
        final Map<String, byte[]> settings = new LinkedHashMap<>();
        final AtomicInteger settingWrites = new AtomicInteger();
        boolean failWrites;
        NetworkParameters params = PARAMS;
        final BlockStoreInterface proxy;

        FakeSettingsStore() {
            proxy = (BlockStoreInterface) Proxy.newProxyInstance(
                    SnapshotRootCachePersistenceTest.class.getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, (p, method, args) -> {
                        switch (method.getName()) {
                            case "getSettingValue": {
                                byte[] v = settings.get((String) args[0]);
                                return v == null ? null : v.clone();
                            }
                            case "saveSettingValue": {
                                if (failWrites) {
                                    throw new net.bigtai.exception.BlockStoreException(
                                            "simulated settings write failure");
                                }
                                settingWrites.incrementAndGet();
                                byte[] value = (byte[]) args[1];
                                settings.put((String) args[0], value.clone());
                                return null;
                            }
                            case "getParams":
                                return params;
                            case "toString":
                                return "FakeSettingsStore";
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

        byte[] storedBundle() {
            return settings.get(SnapshotRootCachePersistence.SETTING_NAME);
        }

        void putBundle(byte[] raw) {
            settings.put(SnapshotRootCachePersistence.SETTING_NAME, raw.clone());
        }
    }

    /** Real on-disk settings backing (temp dir) used to exercise restart reuse. */
    private static final class FileSettingsStore {
        final Path dir;
        final BlockStoreInterface proxy;

        FileSettingsStore(Path dir) {
            this.dir = dir;
            this.proxy = (BlockStoreInterface) Proxy.newProxyInstance(
                    SnapshotRootCachePersistenceTest.class.getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, (p, method, args) -> {
                        switch (method.getName()) {
                            case "getSettingValue": {
                                Path file = dir.resolve("setting-" + args[0]);
                                return Files.exists(file) ? Files.readAllBytes(file) : null;
                            }
                            case "saveSettingValue": {
                                Files.createDirectories(dir);
                                Path target = dir.resolve("setting-" + args[0]);
                                Path temp = Files.createTempFile(dir, "snaprootcache", ".tmp");
                                Files.write(temp, (byte[]) args[1]);
                                try {
                                    Files.move(temp, target,
                                            StandardCopyOption.REPLACE_EXISTING,
                                            StandardCopyOption.ATOMIC_MOVE);
                                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                                    Files.move(temp, target,
                                            StandardCopyOption.REPLACE_EXISTING);
                                }
                                return null;
                            }
                            case "getParams":
                                return PARAMS;
                            case "toString":
                                return "FileSettingsStore";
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

    @Test
    void tempDirBackedSettingsSurviveRestartAndReuseModules(@TempDir Path dir) throws Exception {
        FileSettingsStore first = new FileSettingsStore(dir);
        SnapshotRootCache cache1 = new SnapshotRootCache();
        cache1.attachPersistence(new SnapshotRootCachePersistence(first.proxy, PARAMS));
        Sha256Hash a = cp("tempdir");
        Verified va = verified(a, 14, 56, 3, twoModules(4));
        cache1.getOrCompute(key(a, 14, 56, 3), () -> va.result());
        Path persisted = dir.resolve("setting-" + SnapshotRootCachePersistence.SETTING_NAME);
        assertTrue(Files.size(persisted) > 0);

        FileSettingsStore second = new FileSettingsStore(dir);
        SnapshotRootCache cache2 = new SnapshotRootCache();
        SnapshotRootCachePersistence.RestoreResult rr = cache2.attachPersistence(
                new SnapshotRootCachePersistence(second.proxy, PARAMS));
        assertEquals(1, rr.bodyCount());
        assertEquals(2, rr.modules().size());
        assertEquals(2, cache2.moduleArtifactCount());
        StateSnapshotBuilder.Result rebuilt = cache2.moduleBodyBuilder().build(collector(),
                va.collected(), SnapshotComputation.defaultCoverage(), PARAMS.getChainId(), 0L,
                GENESIS, PARAMS.consensusDigest(), PARAMS.getSnapshotRuleVersion());
        assertEquals(2, cache2.moduleHits());
        assertEquals(0, cache2.moduleMisses());
        assertArrayEquals(va.result().body().body().encode(), rebuilt.body().encode());
    }

    private static final class AltParams extends TestParams {
        @Override
        public byte[] consensusDigest() {
            byte[] digest = super.consensusDigest();
            digest[0] ^= 0x5A;
            return digest;
        }
    }

    private static SnapshotRootCache.Key key(Sha256Hash checkpoint, long chainlength, long slot,
            long epoch) {
        return SnapshotRootCache.keyFor(PARAMS, checkpoint, 0L, GENESIS,
                SnapshotFloor.FLOOR_SOURCE_LOCAL).withSelection(chainlength, slot, epoch);
    }

    private static SnapshotStateCollector collector() {
        return new SnapshotStateCollector(mock(BlockStoreInterface.class),
                mock(SnapshotStateRowSource.class), PARAMS);
    }

    private static List<StateTree.Leaf> leaves(String domain, int count, int valueBase) {
        List<StateTree.Leaf> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            byte[] key = new byte[] { (byte) i, (byte) (i + 1) };
            byte[] value = new byte[] { (byte) (valueBase + i) };
            out.add(new StateTree.Leaf(StateTree.keyMaterial(domain, key), value));
        }
        return out;
    }

    private record Verified(SnapshotComputation.Result result,
            SnapshotStateCollector.CheckpointContext cp,
            SnapshotStateCollector.Result collected) {
    }

    private static Verified verified(Sha256Hash checkpoint, long chainlength, long slot, long epoch,
            Map<String, List<StateTree.Leaf>> leaves) {
        SnapshotStateCollector.CheckpointContext cp = new SnapshotStateCollector.CheckpointContext(
                checkpoint, chainlength, slot, epoch, 4);
        SnapshotStateCollector.Result collected = new SnapshotStateCollector.Result(cp, leaves,
                Map.of(), List.of(), List.of());
        SnapshotRootCache cache = new SnapshotRootCache();
        StateSnapshotBuilder.Result built = cache.moduleBodyBuilder().build(collector(),
                collected, SnapshotComputation.defaultCoverage(), PARAMS.getChainId(), 0L,
                GENESIS, PARAMS.consensusDigest(), PARAMS.getSnapshotRuleVersion());
        SnapshotComputation.Result result = new SnapshotComputation.Result(collected, null, null,
                leaves, built, SnapshotComputation.defaultCoverage(), null, new byte[32], 0L, true);
        return new Verified(result, cp, collected);
    }

    private static Map<String, List<StateTree.Leaf>> twoModules(int valueBase) {
        Map<String, List<StateTree.Leaf>> leaves = new LinkedHashMap<>();
        leaves.put("core", leaves("core", 3, valueBase));
        leaves.put("orders", leaves("orders", 2, valueBase + 10));
        return leaves;
    }

    // ------------------------------------------------------------------
    // persistence / restart reuse
    // ------------------------------------------------------------------

    @Test
    void persistedModulesAndBodySurviveRestartAndReuseModuleArtifacts() throws Exception {
        FakeSettingsStore store = new FakeSettingsStore();
        SnapshotRootCache cache1 = new SnapshotRootCache();
        SnapshotRootCachePersistence p1 = new SnapshotRootCachePersistence(store.proxy, PARAMS);
        cache1.attachPersistence(p1);

        Sha256Hash a = cp("persist-a");
        Verified va = verified(a, 12, 48, 3, twoModules(1));
        SnapshotRootCache.Key key = key(a, 12, 48, 3);
        cache1.getOrCompute(key, () -> va.result());

        assertEquals(1, p1.bodyCount());
        assertEquals(2, p1.moduleCount());
        assertTrue(p1.storedBytes() > 0);
        assertNotNull(store.storedBundle());
        assertTrue(store.storedBundle().length > 0);

        // Simulate a process restart: brand-new cache + persistence over the same store.
        SnapshotRootCache cache2 = new SnapshotRootCache();
        SnapshotRootCachePersistence p2 = new SnapshotRootCachePersistence(store.proxy, PARAMS);
        SnapshotRootCachePersistence.RestoreResult restored = cache2.attachPersistence(p2);
        assertEquals(1, restored.bodyCount());
        assertEquals(2, restored.modules().size());
        assertFalse(restored.cleared());
        assertEquals(1, p2.bodyCount());
        assertEquals(2, p2.moduleCount());
        assertEquals(2, cache2.moduleArtifactCount());

        // Body round-trips byte-for-byte and commitment matches independent computation.
        SnapshotRootCachePersistence.StoredBody stored = p2.findBody(key);
        assertNotNull(stored);
        assertArrayEquals(va.result().body().body().encode(), stored.body().encode());
        assertArrayEquals(va.result().body().body().snapshotCommitment(),
                stored.body().snapshotCommitment());

        // Persisted module artifacts are reused without re-running SMT/chunk hashing.
        StateSnapshotBuilder.Result rebuilt = cache2.moduleBodyBuilder().build(collector(),
                va.collected(), SnapshotComputation.defaultCoverage(), PARAMS.getChainId(), 0L,
                GENESIS, PARAMS.consensusDigest(), PARAMS.getSnapshotRuleVersion());
        assertEquals(2, cache2.moduleHits(), "restored modules must be reused");
        assertEquals(0, cache2.moduleMisses());
        assertArrayEquals(va.result().body().body().encode(), rebuilt.body().encode());
        for (String module : va.result().body().chunks().keySet()) {
            List<StateTree.Chunk> expected = va.result().body().chunks().get(module);
            List<StateTree.Chunk> actual = rebuilt.chunks().get(module);
            assertEquals(expected.size(), actual.size());
            for (int i = 0; i < expected.size(); i++) {
                assertArrayEquals(expected.get(i).bytes(), actual.get(i).bytes());
                assertArrayEquals(expected.get(i).chunkHash(), actual.get(i).chunkHash());
            }
        }
    }

    @Test
    void persistedBodyFastPathServesSnapshotCommitmentWithoutRecomputation() throws Exception {
        FakeSettingsStore store = new FakeSettingsStore();
        SnapshotRootCache cache = new SnapshotRootCache();
        SnapshotRootCachePersistence p = new SnapshotRootCachePersistence(store.proxy, PARAMS);
        cache.attachPersistence(p);

        Sha256Hash a = cp("fast-path");
        Verified va = verified(a, 30, 120, 7, twoModules(3));
        cache.getOrCompute(key(a, 30, 120, 7), () -> va.result());
        assertNotNull(p.findBody(key(a, 30, 120, 7)));

        // Restart.
        SnapshotRootCache cache2 = new SnapshotRootCache();
        SnapshotRootCachePersistence p2 = new SnapshotRootCachePersistence(store.proxy, PARAMS);
        cache2.attachPersistence(p2);

        PostgreSQLFullBlockStore pg = mock(PostgreSQLFullBlockStore.class);
        TXReward genesis = new TXReward();
        genesis.setBlockHash(Sha256Hash.wrap(GENESIS));
        when(pg.getRewardConfirmedAtHeight(0)).thenReturn(genesis);

        byte[] commitment = cache2.snapshotCommitment(pg, PARAMS, a, 30, 120, 7);
        assertArrayEquals(va.result().body().body().snapshotCommitment(), commitment);
        assertTrue(cache2.hits() >= 1);
    }

    // ------------------------------------------------------------------
    // bounds / eviction
    // ------------------------------------------------------------------

    @Test
    void persistedBoundsEvictOldestBodyAndPruneModules() throws Exception {
        FakeSettingsStore store = new FakeSettingsStore();
        SnapshotRootCache cache = new SnapshotRootCache();
        SnapshotRootCachePersistence p = new SnapshotRootCachePersistence(store.proxy, PARAMS,
                1, 1024L * 1024L, 8, 1024L * 1024L);
        cache.attachPersistence(p);

        Sha256Hash a = cp("bound-a");
        Sha256Hash b = cp("bound-b");
        Verified va = verified(a, 10, 40, 2, twoModules(1));
        Verified vb = verified(b, 20, 80, 5, twoModules(2));
        cache.getOrCompute(key(a, 10, 40, 2), () -> va.result());
        assertNotNull(p.findBody(key(a, 10, 40, 2)));
        cache.getOrCompute(key(b, 20, 80, 5), () -> vb.result());

        assertEquals(1, p.bodyCount(), "entry bound must evict the oldest body");
        assertNull(p.findBody(key(a, 10, 40, 2)));
        assertNotNull(p.findBody(key(b, 20, 80, 5)));
        assertEquals(2, p.moduleCount(), "only modules referenced by the surviving body remain");
        assertTrue(p.storedBytes() <= 1024L * 1024L);

        SnapshotRootCachePersistence.RestoreResult restored =
                new SnapshotRootCachePersistence(store.proxy, PARAMS, 1, 1024L * 1024L, 8,
                        1024L * 1024L).restore();
        assertEquals(1, restored.bodyCount());
        assertEquals(2, restored.modules().size());
    }

    @Test
    void oversizedPersistedArtifactIsNotStoredButInMemoryCacheStillWorks() throws Exception {
        FakeSettingsStore store = new FakeSettingsStore();
        SnapshotRootCache cache = new SnapshotRootCache();
        SnapshotRootCachePersistence p = new SnapshotRootCachePersistence(store.proxy, PARAMS,
                16, 128L, 64, 128L);
        cache.attachPersistence(p);

        Sha256Hash a = cp("oversized");
        Verified va = verified(a, 10, 40, 2, twoModules(1));
        SnapshotComputation.Result result = cache.getOrCompute(key(a, 10, 40, 2),
                () -> va.result());
        assertNotNull(result);
        assertEquals(0, p.bodyCount());
        assertEquals(0, p.moduleCount());
        assertEquals(1, cache.size(), "in-memory cache must be unaffected by persistence bounds");
        assertNull(p.findBody(key(a, 10, 40, 2)));
    }

    @Test
    void writeFailureNeverBreaksInMemoryCache() throws Exception {
        FakeSettingsStore store = new FakeSettingsStore();
        store.failWrites = true;
        SnapshotRootCache cache = new SnapshotRootCache();
        SnapshotRootCachePersistence p = new SnapshotRootCachePersistence(store.proxy, PARAMS);
        cache.attachPersistence(p);

        Sha256Hash a = cp("write-fail");
        Verified va = verified(a, 10, 40, 2, twoModules(1));
        SnapshotComputation.Result result = cache.getOrCompute(key(a, 10, 40, 2),
                () -> va.result());
        assertNotNull(result);
        assertEquals(1, cache.size());
        assertEquals(1, p.writeFailures());
        assertNull(store.storedBundle());
    }

    // ------------------------------------------------------------------
    // corruption / partial / wrong params fail closed
    // ------------------------------------------------------------------

    @Test
    void corruptAndPartialBundlesAreDiscardedNeverServed() throws Exception {
        FakeSettingsStore store = new FakeSettingsStore();
        SnapshotRootCache cache = new SnapshotRootCache();
        SnapshotRootCachePersistence p = new SnapshotRootCachePersistence(store.proxy, PARAMS);
        cache.attachPersistence(p);
        Sha256Hash a = cp("corrupt");
        Verified va = verified(a, 10, 40, 2, twoModules(1));
        cache.getOrCompute(key(a, 10, 40, 2), () -> va.result());
        byte[] valid = store.storedBundle().clone();

        // Flip one payload bit: checksum must reject the whole bundle.
        byte[] corrupt = valid.clone();
        corrupt[corrupt.length / 2] ^= 0x40;
        store.putBundle(corrupt);
        SnapshotRootCachePersistence restarted1 =
                new SnapshotRootCachePersistence(store.proxy, PARAMS);
        SnapshotRootCachePersistence.RestoreResult r1 = restarted1.restore();
        assertTrue(r1.cleared());
        assertFalse(r1.restoredAnything());
        assertEquals(0, r1.bodyCount());
        assertEquals(0, r1.modules().size());
        assertEquals(0, restarted1.bodyCount());
        assertNull(restarted1.findBody(key(a, 10, 40, 2)));
        assertEquals(0, store.storedBundle().length, "corrupt row must be cleared");

        // Truncated/partial write.
        store.putBundle(Arrays.copyOf(valid, valid.length / 2));
        SnapshotRootCachePersistence restarted2 =
                new SnapshotRootCachePersistence(store.proxy, PARAMS);
        SnapshotRootCachePersistence.RestoreResult r2 = restarted2.restore();
        assertTrue(r2.cleared());
        assertEquals(0, r2.bodyCount());
        assertNull(restarted2.findBody(key(a, 10, 40, 2)));

        // Garbage that is not even our magic.
        store.putBundle(filled(1));
        SnapshotRootCachePersistence restarted3 =
                new SnapshotRootCachePersistence(store.proxy, PARAMS);
        SnapshotRootCachePersistence.RestoreResult r3 = restarted3.restore();
        assertTrue(r3.cleared());
        assertFalse(r3.restoredAnything());
    }

    @Test
    void wrongParameterBundleIsIgnoredAndDeleted() throws Exception {
        FakeSettingsStore store = new FakeSettingsStore();
        SnapshotRootCache cache = new SnapshotRootCache();
        SnapshotRootCachePersistence p = new SnapshotRootCachePersistence(store.proxy, PARAMS);
        cache.attachPersistence(p);
        Sha256Hash a = cp("wrong-params");
        Verified va = verified(a, 10, 40, 2, twoModules(1));
        cache.getOrCompute(key(a, 10, 40, 2), () -> va.result());
        assertTrue(store.storedBundle().length > 0);

        NetworkParameters alt = new AltParams();
        SnapshotRootCachePersistence other =
                new SnapshotRootCachePersistence(store.proxy, alt);
        SnapshotRootCachePersistence.RestoreResult rr = other.restore();
        assertTrue(rr.wrongParams());
        assertTrue(rr.cleared());
        assertFalse(rr.restoredAnything());
        assertEquals(0, other.bodyCount());
        assertEquals(0, other.moduleCount());
        assertEquals(0, store.storedBundle().length, "wrong-params row must be deleted");

        // The same row under the matching parameters is gone; nothing was served.
        SnapshotRootCachePersistence.RestoreResult back =
                new SnapshotRootCachePersistence(store.proxy, PARAMS).restore();
        assertFalse(back.restoredAnything());
    }

    @Test
    void tamperedRecordWithRecomputedChecksumStillFailsSemanticValidation() throws Exception {
        // A bit-flipped chunk body under a valid envelope checksum: the per-record
        // semantic validation (chunk hash / leaf-set digest / manifest) must reject it.
        FakeSettingsStore store = new FakeSettingsStore();
        SnapshotRootCache cache = new SnapshotRootCache();
        SnapshotRootCachePersistence p = new SnapshotRootCachePersistence(store.proxy, PARAMS);
        cache.attachPersistence(p);
        Sha256Hash a = cp("semantic");
        Verified va = verified(a, 10, 40, 2, twoModules(1));
        cache.getOrCompute(key(a, 10, 40, 2), () -> va.result());
        byte[] valid = store.storedBundle().clone();

        // Flip a byte in the first stored module root, then fix the trailing
        // envelope digest so only semantic validation can catch the inconsistency.
        int off = "BIGT-SNAPROOT-CACHE".length() + 2;
        off += 4 + java.util.HexFormat.of().formatHex(PARAMS.consensusDigest()).length();
        off += 4 + PARAMS.getChainId().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        off += 4 + 4; // ruleVersion and module count
        off += 4 + "core".length(); // first module name (sorted order)
        off += 4; // module version
        off += 4 + 64; // leaf-set digest string
        valid[off] ^= 0x01;
        byte[] payload = Arrays.copyOf(valid, valid.length - 32);
        byte[] digest = net.bigtai.state.StateCodec.sha256(payload);
        System.arraycopy(digest, 0, valid, valid.length - 32, 32);
        store.putBundle(valid);

        SnapshotRootCachePersistence restarted =
                new SnapshotRootCachePersistence(store.proxy, PARAMS);
        SnapshotRootCachePersistence.RestoreResult rr = restarted.restore();
        assertEquals(0, rr.bodyCount(), "body referencing a tampered module root is dropped");
        assertEquals(0, rr.modules().size(), "unreferenced tampered modules are pruned");
        assertTrue(rr.dropped() > 0);
        assertNull(restarted.findBody(key(a, 10, 40, 2)));
    }

    // ------------------------------------------------------------------
    // invalidation
    // ------------------------------------------------------------------

    @Test
    void invalidationBoundariesDeleteAffectedPersistedEntries() throws Exception {
        FakeSettingsStore store = new FakeSettingsStore();
        SnapshotRootCache cache = new SnapshotRootCache();
        SnapshotRootCachePersistence p = new SnapshotRootCachePersistence(store.proxy, PARAMS);
        cache.attachPersistence(p);

        Sha256Hash low = cp("inv-low");
        Sha256Hash mid = cp("inv-mid");
        Sha256Hash high = cp("inv-high");
        cache.getOrCompute(key(low, 5, 20, 1),
                () -> verified(low, 5, 20, 1, twoModules(1)).result());
        cache.getOrCompute(key(mid, 10, 40, 2),
                () -> verified(mid, 10, 40, 2, twoModules(2)).result());
        cache.getOrCompute(key(high, 20, 80, 5),
                () -> verified(high, 20, 80, 5, twoModules(3)).result());
        assertEquals(3, p.bodyCount());

        // unconfirm boundary >= 15 removes only high
        cache.invalidateOnUnconfirmFrom(15);
        assertNull(p.findBody(key(high, 20, 80, 5)));
        assertNotNull(p.findBody(key(mid, 10, 40, 2)));
        assertNotNull(p.findBody(key(low, 5, 20, 1)));
        assertEquals(2, p.bodyCount());

        // at-or-below 5 removes low
        cache.invalidateAtOrBelowChainlength(5);
        assertNull(p.findBody(key(low, 5, 20, 1)));
        assertNotNull(p.findBody(key(mid, 10, 40, 2)));
        assertEquals(1, p.bodyCount());

        // exact checkpoint invalidates the last remaining body and prunes modules
        cache.invalidateCheckpoint(mid);
        assertEquals(0, p.bodyCount());
        assertEquals(0, p.moduleCount());

        // Surviving store shows no restored entries after restart.
        SnapshotRootCachePersistence.RestoreResult restored =
                new SnapshotRootCachePersistence(store.proxy, PARAMS).restore();
        assertFalse(restored.restoredAnything());

        // invalidateAll removes bodies and modules from a populated persistence.
        SnapshotRootCache cache2 = new SnapshotRootCache();
        SnapshotRootCachePersistence p2 = new SnapshotRootCachePersistence(store.proxy, PARAMS);
        cache2.attachPersistence(p2);
        cache2.getOrCompute(key(low, 5, 20, 1),
                () -> verified(low, 5, 20, 1, twoModules(10)).result());
        assertEquals(1, p2.bodyCount());
        cache2.invalidateAll();
        assertEquals(0, p2.bodyCount());
        assertEquals(0, p2.moduleCount());
    }

    // ------------------------------------------------------------------
    // parity and concurrency
    // ------------------------------------------------------------------

    @Test
    void restoredModuleReuseIsByteParityWithIndependentComputation() throws Exception {
        FakeSettingsStore store = new FakeSettingsStore();
        SnapshotRootCache seed = new SnapshotRootCache();
        seed.attachPersistence(new SnapshotRootCachePersistence(store.proxy, PARAMS));
        Sha256Hash a = cp("parity-a");
        Verified va = verified(a, 12, 48, 3, twoModules(5));
        seed.getOrCompute(key(a, 12, 48, 3), () -> va.result());

        SnapshotRootCache cache = new SnapshotRootCache();
        cache.attachPersistence(new SnapshotRootCachePersistence(store.proxy, PARAMS));

        // A later checkpoint with the same leaf sets plus an extra module.
        Map<String, List<StateTree.Leaf>> later = new LinkedHashMap<>();
        later.put("core", twoModules(5).get("core"));
        later.put("orders", twoModules(5).get("orders"));
        later.put("token", leaves("token", 2, 40));
        Sha256Hash b = cp("parity-b");
        Verified vb = verified(b, 13, 52, 3, later);

        SnapshotStateCollector collector = collector();
        StateSnapshotBuilder.Result independent = collector.buildBody(vb.collected(),
                SnapshotComputation.defaultCoverage(), PARAMS.getChainId(), 0L, GENESIS,
                PARAMS.consensusDigest(), PARAMS.getSnapshotRuleVersion());
        StateSnapshotBuilder.Result restoredReuse = cache.moduleBodyBuilder().build(collector,
                vb.collected(), SnapshotComputation.defaultCoverage(), PARAMS.getChainId(), 0L,
                GENESIS, PARAMS.consensusDigest(), PARAMS.getSnapshotRuleVersion());

        assertArrayEquals(independent.body().encode(), restoredReuse.body().encode());
        assertArrayEquals(independent.body().stateRoot(), restoredReuse.body().stateRoot());
        assertEquals(independent.body().modules().keySet(),
                restoredReuse.body().modules().keySet());
        assertEquals(2, cache.moduleHits(), "unchanged core/orders modules reused after restart");
        assertEquals(1, cache.moduleMisses(), "new token module hashed fresh");
    }

    @Test
    void concurrentSingleFlightWithPersistenceComputesAndPersistsOnce() throws Exception {
        FakeSettingsStore store = new FakeSettingsStore();
        SnapshotRootCache cache = new SnapshotRootCache();
        SnapshotRootCachePersistence p = new SnapshotRootCachePersistence(store.proxy, PARAMS);
        cache.attachPersistence(p);

        Sha256Hash a = cp("concurrent");
        SnapshotRootCache.Key key = key(a, 20, 80, 5);
        Verified va = verified(a, 20, 80, 5, twoModules(1));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();
        AtomicReference<SnapshotComputation.Result> computed = new AtomicReference<>();
        SnapshotRootCache.Loader loader = () -> {
            loads.incrementAndGet();
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test loader timed out");
            }
            computed.set(va.result());
            return va.result();
        };
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<SnapshotComputation.Result>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> cache.getOrCompute(key, loader)));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int i = 1; i < 8; i++) {
                futures.add(pool.submit(() -> cache.getOrCompute(key, loader)));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (cache.singleFlightWaits() < 7 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(7, cache.singleFlightWaits());
            release.countDown();
            for (Future<SnapshotComputation.Result> f : futures) {
                SnapshotComputation.Result got = f.get(5, TimeUnit.SECONDS);
                assertEquals(computed.get(), got);
            }
            assertEquals(1, loads.get());
            assertEquals(1, cache.loads());
            assertEquals(1, p.bodyCount());
            assertEquals(1, store.settingWrites.get(), "one persist write for the single load");

            SnapshotRootCache restarted = new SnapshotRootCache();
            SnapshotRootCachePersistence p2 =
                    new SnapshotRootCachePersistence(store.proxy, PARAMS);
            SnapshotRootCachePersistence.RestoreResult rr = restarted.attachPersistence(p2);
            assertEquals(1, rr.bodyCount());
            assertEquals(2, rr.modules().size());
        } finally {
            pool.shutdownNow();
        }
    }
}
