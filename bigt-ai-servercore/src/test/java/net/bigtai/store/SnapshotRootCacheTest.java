package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotBody;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * Unit tests for bounded SnapshotRootCache: LRU bounds, single-flight,
 * deterministic reuse/no pollution, fail-closed invalidation and module-body
 * parity with the independent SnapshotComputation builder.
 */
public class SnapshotRootCacheTest {

    private static final NetworkParameters PARAMS = TestParams.get();

    private static Sha256Hash cp(String label) {
        return Sha256Hash.of(label.getBytes());
    }

    private static byte[] genesis() {
        byte[] g = new byte[32];
        Arrays.fill(g, (byte) 7);
        return g;
    }

    private static SnapshotRootCache.Key key(Sha256Hash checkpoint) {
        return SnapshotRootCache.keyFor(PARAMS, checkpoint, 0L, genesis(), 0);
    }

    private static SnapshotRootCache.Key key(Sha256Hash checkpoint, byte[] genesis) {
        return SnapshotRootCache.keyFor(PARAMS, checkpoint, 0L, genesis, 0);
    }

    private static SnapshotComputation.Result minimalResult(Sha256Hash checkpoint, long chainlength,
            long slot, long epoch, int valueSize) {
        SnapshotStateCollector.CheckpointContext cp = new SnapshotStateCollector.CheckpointContext(
                checkpoint, chainlength, slot, epoch, 4);
        byte[] keyMaterial = StateTree.keyMaterial("test", new byte[] {1, 2, 3});
        byte[] value = new byte[valueSize];
        Arrays.fill(value, (byte) 9);
        Map<String, List<StateTree.Leaf>> leaves = Map.of("core",
                List.of(new StateTree.Leaf(keyMaterial, value)));
        SnapshotStateCollector.Result collected = new SnapshotStateCollector.Result(cp, leaves,
                Map.of(), List.of(), List.of());
        return new SnapshotComputation.Result(collected, null, null, leaves, null, null, null,
                new byte[32], 0L, true);
    }

    private static SnapshotRootCache.Loader countingLoader(AtomicInteger count,
            SnapshotComputation.Result result) {
        return () -> {
            count.incrementAndGet();
            return result;
        };
    }

    @Test
    void lruEvictsLeastRecentlyUsedEntryAtEntryBound() throws Exception {
        SnapshotRootCache cache = new SnapshotRootCache(2, 10_000_000L);
        Sha256Hash a = cp("a");
        Sha256Hash b = cp("b");
        Sha256Hash c = cp("c");
        Map<String, AtomicInteger> loads = new ConcurrentHashMap<>();
        SnapshotRootCache.Loader la = () -> {
            loads.computeIfAbsent("a", k -> new AtomicInteger()).incrementAndGet();
            return minimalResult(a, 10, 40, 2, 1);
        };
        SnapshotRootCache.Loader lb = () -> {
            loads.computeIfAbsent("b", k -> new AtomicInteger()).incrementAndGet();
            return minimalResult(b, 11, 44, 2, 1);
        };
        SnapshotRootCache.Loader lc = () -> {
            loads.computeIfAbsent("c", k -> new AtomicInteger()).incrementAndGet();
            return minimalResult(c, 12, 48, 2, 1);
        };

        cache.getOrCompute(key(a), la);
        cache.getOrCompute(key(b), lb);
        cache.getOrCompute(key(a), la); // refresh a, so b is LRU
        assertEquals(1, loads.get("a").get());
        assertEquals(2, cache.size());
        assertEquals(1, cache.hits());

        cache.getOrCompute(key(c), lc);
        assertEquals(2, cache.size());
        cache.getOrCompute(key(b), lb);
        assertEquals(2, loads.get("b").get(), "b was evicted and must be recomputed");
        assertEquals(1, loads.get("c").get());
    }

    @Test
    void lruEvictsLeastRecentlyUsedEntryAtByteBound() throws Exception {
        // Each synthetic result is roughly 1 KiB + a 1 KiB leaf, so two cannot fit.
        SnapshotRootCache cache = new SnapshotRootCache(10, 2500L);
        Sha256Hash a = cp("byte-a");
        Sha256Hash b = cp("byte-b");
        AtomicInteger loadsA = new AtomicInteger();
        AtomicInteger loadsB = new AtomicInteger();

        cache.getOrCompute(key(a), countingLoader(loadsA, minimalResult(a, 10, 40, 2, 1000)));
        assertEquals(1, cache.size());
        assertTrue(cache.byteSize() > 0 && cache.byteSize() <= 2500L);

        cache.getOrCompute(key(b), countingLoader(loadsB, minimalResult(b, 11, 44, 2, 1000)));
        assertEquals(1, cache.size(), "the previous entry must be evicted by the byte bound");
        assertTrue(cache.byteSize() <= 2500L);

        cache.getOrCompute(key(a), countingLoader(loadsA, minimalResult(a, 10, 40, 2, 1000)));
        assertEquals(2, loadsA.get());
        assertEquals(1, loadsB.get());
    }

    @Test
    void oversizedEntryIsComputedButNotCached() throws Exception {
        SnapshotRootCache cache = new SnapshotRootCache(4, 100L);
        Sha256Hash a = cp("huge");
        AtomicInteger loads = new AtomicInteger();
        SnapshotComputation.Result r = cache.getOrCompute(key(a),
                countingLoader(loads, minimalResult(a, 10, 40, 2, 10)));
        assertNotNull(r);
        assertEquals(0, cache.size());
        cache.getOrCompute(key(a), countingLoader(loads, minimalResult(a, 10, 40, 2, 10)));
        assertEquals(2, loads.get());
    }

    @Test
    void singleFlightComputesOnceUnderConcurrency() throws Exception {
        SnapshotRootCache cache = new SnapshotRootCache();
        Sha256Hash checkpoint = cp("single-flight");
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
            SnapshotComputation.Result r = minimalResult(checkpoint, 20, 80, 5, 16);
            computed.set(r);
            return r;
        };
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<SnapshotComputation.Result>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> cache.getOrCompute(key(checkpoint), loader)));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int i = 1; i < 8; i++) {
                futures.add(pool.submit(() -> cache.getOrCompute(key(checkpoint), loader)));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (cache.singleFlightWaits() < 7 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(7, cache.singleFlightWaits());
            release.countDown();
            for (Future<SnapshotComputation.Result> f : futures) {
                SnapshotComputation.Result result = f.get(5, TimeUnit.SECONDS);
                assertSame(computed.get(), result);
            }
            assertEquals(1, loads.get());
            assertEquals(1, cache.loads());
            assertEquals(1, cache.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void reuseIsDeterministicAndDoesNotCrossCheckpointOrParams() throws Exception {
        SnapshotRootCache cache = new SnapshotRootCache();
        Sha256Hash a = cp("det-a");
        Sha256Hash b = cp("det-b");
        byte[] otherGenesis = new byte[32];
        Arrays.fill(otherGenesis, (byte) 11);
        AtomicInteger loads = new AtomicInteger();
        SnapshotRootCache.Loader loaderA = () -> {
            loads.incrementAndGet();
            return minimalResult(a, 10, 40, 2, 5);
        };

        SnapshotComputation.Result first = cache.getOrCompute(key(a), loaderA);
        SnapshotComputation.Result second = cache.getOrCompute(key(a), loaderA);
        assertSame(first, second);
        assertEquals(1, loads.get());

        SnapshotComputation.Result other = cache.getOrCompute(key(b), () -> {
            loads.incrementAndGet();
            return minimalResult(b, 11, 44, 2, 5);
        });
        assertEquals(b, other.collected().checkpoint().checkpoint());
        assertEquals(2, loads.get());

        SnapshotComputation.Result otherParams = cache.getOrCompute(key(a, otherGenesis), () -> {
            loads.incrementAndGet();
            return minimalResult(a, 10, 40, 2, 5);
        });
        assertEquals(3, loads.get());
        assertTrue(otherParams != first || loads.get() == 3);
        assertEquals(3, cache.size());
    }

    @Test
    void checkpointContextMismatchFailsClosedAndIsNotCached() throws Exception {
        SnapshotRootCache cache = new SnapshotRootCache();
        Sha256Hash wanted = cp("wanted");
        Sha256Hash returned = cp("returned");
        assertThrows(SnapshotRootCache.KeyMismatchException.class,
                () -> cache.getOrCompute(key(wanted),
                        () -> minimalResult(returned, 10, 40, 2, 1)));
        assertEquals(0, cache.size());

        // A selected context that disagrees with the computed context also fails closed.
        SnapshotRootCache.Key selected = key(wanted).withSelection(11, 40, 2);
        assertThrows(SnapshotRootCache.KeyMismatchException.class,
                () -> cache.getOrCompute(selected,
                        () -> minimalResult(wanted, 10, 40, 2, 1)));
        assertEquals(0, cache.size());
    }

    @Test
    void invalidationBoundariesRemoveAffectedEntriesAndRecompute() throws Exception {
        SnapshotRootCache cache = new SnapshotRootCache();
        Sha256Hash low = cp("low");
        Sha256Hash mid = cp("mid");
        Sha256Hash high = cp("high");
        AtomicInteger lowLoads = new AtomicInteger();
        AtomicInteger midLoads = new AtomicInteger();
        AtomicInteger highLoads = new AtomicInteger();
        SnapshotRootCache.Loader lowLoader = countingLoader(lowLoads,
                minimalResult(low, 5, 20, 1, 1));
        SnapshotRootCache.Loader midLoader = countingLoader(midLoads,
                minimalResult(mid, 10, 40, 2, 1));
        SnapshotRootCache.Loader highLoader = countingLoader(highLoads,
                minimalResult(high, 20, 80, 5, 1));

        cache.getOrCompute(key(low), lowLoader);
        cache.getOrCompute(key(mid), midLoader);
        cache.getOrCompute(key(high), highLoader);

        // at-or-below 10 invalidates low and mid, not high
        cache.invalidateAtOrBelowChainlength(10);
        assertEquals(1, cache.size());
        cache.getOrCompute(key(high), highLoader);
        assertEquals(1, highLoads.get());
        cache.getOrCompute(key(mid), midLoader);
        assertEquals(2, midLoads.get());
        cache.getOrCompute(key(low), lowLoader);
        assertEquals(2, lowLoads.get());

        // from 15 invalidates high and mid (cl >= 15 only high)
        cache.invalidateFromChainlength(15);
        assertEquals(2, cache.size(), "only the high checkpoint at/above 15 is evicted");
        cache.getOrCompute(key(mid), midLoader);
        assertEquals(2, midLoads.get());
        cache.getOrCompute(key(high), highLoader);
        assertEquals(2, highLoads.get());

        // checkpoint invalidation only removes that checkpoint
        cache.invalidateCheckpoint(mid);
        cache.getOrCompute(key(low), lowLoader);
        assertEquals(2, lowLoads.get());
        cache.getOrCompute(key(mid), midLoader);
        assertEquals(3, midLoads.get());
    }

    @Test
    void inFlightComputationInvalidatedByBoundaryFailsClosed() throws Exception {
        SnapshotRootCache cache = new SnapshotRootCache();
        Sha256Hash checkpoint = cp("dirty-flight");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();
        SnapshotRootCache.Loader loader = () -> {
            loads.incrementAndGet();
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test loader timed out");
            }
            return minimalResult(checkpoint, 30, 120, 7, 4);
        };
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<SnapshotComputation.Result> f = pool.submit(
                    () -> cache.getOrCompute(key(checkpoint), loader));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            cache.invalidateOnUnconfirmFrom(25);
            release.countDown();
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> f.get(5, TimeUnit.SECONDS));
            assertTrue(ex.getCause() instanceof SnapshotRootCache.DirtyStateException);
            assertEquals(0, cache.size());
            assertTrue(cache.dirtyFailures() >= 1);
        } finally {
            pool.shutdownNow();
        }

        // A fresh computation after invalidation succeeds and is cacheable.
        SnapshotRootCache.Loader fresh = () -> {
            loads.incrementAndGet();
            return minimalResult(checkpoint, 30, 120, 7, 4);
        };
        SnapshotComputation.Result result = cache.getOrCompute(key(checkpoint), fresh);
        assertNotNull(result);
        assertEquals(2, loads.get());
        assertEquals(1, cache.size());
    }

    @Test
    void loaderFailureIsNotCachedAndProductionDeferMatchesDirectComputation() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(any())).thenReturn(-1L);
        SnapshotStateRowSource rows = mock(SnapshotStateRowSource.class);
        Sha256Hash checkpoint = cp("defer");
        SnapshotRootCache cache = new SnapshotRootCache();

        assertThrows(TransientCheckException.class, () -> SnapshotComputation.compute(store, rows,
                PARAMS, checkpoint, 0L, genesis(), SnapshotFloor.FLOOR_SOURCE_SNAPSHOT));
        assertThrows(TransientCheckException.class, () -> cache.compute(store, rows, PARAMS,
                checkpoint, 0L, genesis(), SnapshotFloor.FLOOR_SOURCE_SNAPSHOT));
        assertEquals(0, cache.size());
        assertEquals(1, cache.loads());
        assertThrows(TransientCheckException.class, () -> cache.compute(store, rows, PARAMS,
                checkpoint, 0L, genesis(), SnapshotFloor.FLOOR_SOURCE_SNAPSHOT));
        assertEquals(2, cache.loads(), "deferral must not poison the cache");
    }

    @Test
    void configuredEraIsPartOfTheRootCacheKeyAndIsolation() throws Exception {
        SnapshotRootCache cache = new SnapshotRootCache();
        Sha256Hash checkpoint = cp("era-key");
        SnapshotRootCache.Key era0 = SnapshotRootCache.keyFor(PARAMS, checkpoint, 0L,
                genesis(), SnapshotFloor.FLOOR_SOURCE_LOCAL);
        SnapshotRootCache.Key era1 = SnapshotRootCache.keyFor(PARAMS, checkpoint, 1L,
                genesis(), SnapshotFloor.FLOOR_SOURCE_LOCAL);
        assertTrue(!era0.equals(era1), "the configured era must change the cache key");
        AtomicInteger loads = new AtomicInteger();
        SnapshotComputation.Result a = cache.getOrCompute(era0,
                countingLoader(loads, minimalResult(checkpoint, 10, 40, 2, 1)));
        SnapshotComputation.Result b = cache.getOrCompute(era1,
                countingLoader(loads, minimalResult(checkpoint, 10, 40, 2, 1)));
        assertNotNull(a);
        assertNotNull(b);
        assertEquals(2, loads.get(), "era 1 must not reuse an era-0 cached body");
        assertEquals(2, cache.size());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        assertThrows(IllegalArgumentException.class,
                () -> cache.snapshotCommitment(store, PARAMS, checkpoint, 10, 40, 2, null, -1L));
    }

    @Test
    void snapshotCommitmentRequiresPostgresStoreLikeTheProductionProvider() {
        SnapshotRootCache cache = new SnapshotRootCache();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        assertThrows(TransientCheckException.class, () -> cache.snapshotCommitment(store, PARAMS,
                cp("commit"), 10, 40, 2));
    }

    @Test
    void moduleBodyBuilderMatchesDefaultStateSnapshotBuilderAndReusesByLeafSet() {
        SnapshotRootCache cache = new SnapshotRootCache();
        SnapshotStateCollector collector = new SnapshotStateCollector(
                mock(BlockStoreInterface.class), mock(SnapshotStateRowSource.class), PARAMS);
        SnapshotStateCollector.CheckpointContext cp = new SnapshotStateCollector.CheckpointContext(
                cp("body"), 12, 48, 3, 4);
        List<StateTree.Leaf> coreLeaves = List.of(
                new StateTree.Leaf(StateTree.keyMaterial("core", new byte[] {2}), new byte[] {20}),
                new StateTree.Leaf(StateTree.keyMaterial("core", new byte[] {1}), new byte[] {10}));
        List<StateTree.Leaf> orderLeaves = List.of(
                new StateTree.Leaf(StateTree.keyMaterial("orders", new byte[] {5}), new byte[] {50}));
        Map<String, List<StateTree.Leaf>> leaves = new LinkedHashMap<>();
        leaves.put("core", coreLeaves);
        leaves.put("orders", orderLeaves);
        SnapshotStateCollector.Result collected = new SnapshotStateCollector.Result(cp, leaves,
                Map.of(), List.of(), List.of());
        var coverage = SnapshotComputation.defaultCoverage();
        byte[] genesisHash = genesis();
        byte[] parametersDigest = PARAMS.consensusDigest();

        StateSnapshotBuilder.Result reference = collector.buildBody(collected, coverage,
                PARAMS.getChainId(), 0L, genesisHash, parametersDigest,
                PARAMS.getSnapshotRuleVersion());
        StateSnapshotBuilder.Result cached = cache.moduleBodyBuilder().build(collector, collected,
                coverage, PARAMS.getChainId(), 0L, genesisHash, parametersDigest,
                PARAMS.getSnapshotRuleVersion());

        assertArrayEquals(reference.body().encode(), cached.body().encode());
        assertArrayEquals(reference.body().stateRoot(), cached.body().stateRoot());
        assertEquals(reference.body().modules().keySet(), cached.body().modules().keySet());
        assertEquals(reference.chunks().keySet(), cached.chunks().keySet());
        for (String module : reference.chunks().keySet()) {
            List<StateTree.Chunk> a = reference.chunks().get(module);
            List<StateTree.Chunk> b = cached.chunks().get(module);
            assertEquals(a.size(), b.size());
            for (int i = 0; i < a.size(); i++) {
                assertArrayEquals(a.get(i).bytes(), b.get(i).bytes());
                assertArrayEquals(a.get(i).chunkHash(), b.get(i).chunkHash());
            }
            assertEquals(reference.manifests().get(module).size(),
                    cached.manifests().get(module).size());
        }
        assertEquals(0, cache.moduleHits());
        assertEquals(2, cache.moduleMisses());
        assertEquals(2, cache.moduleArtifactCount());

        // Same leaf sets in a different list order: deterministic digest reuse.
        List<StateTree.Leaf> reordered = new ArrayList<>(coreLeaves);
        java.util.Collections.reverse(reordered);
        Map<String, List<StateTree.Leaf>> leaves2 = new LinkedHashMap<>();
        leaves2.put("core", reordered);
        leaves2.put("orders", orderLeaves);
        SnapshotStateCollector.CheckpointContext cp2 = new SnapshotStateCollector.CheckpointContext(
                cp("body-2"), 13, 52, 3, 4);
        SnapshotStateCollector.Result collected2 = new SnapshotStateCollector.Result(cp2, leaves2,
                Map.of(), List.of(), List.of());
        StateSnapshotBuilder.Result cached2 = cache.moduleBodyBuilder().build(collector, collected2,
                coverage, PARAMS.getChainId(), 0L, genesisHash, parametersDigest,
                PARAMS.getSnapshotRuleVersion());
        assertEquals(2, cache.moduleHits(), "both unchanged modules must reuse artifacts");
        assertEquals(2, cache.moduleMisses());

        // Changed leaf set misses only the changed module.
        List<StateTree.Leaf> changedGlobal = List.of(
                new StateTree.Leaf(StateTree.keyMaterial("core", new byte[] {2}), new byte[] {21}),
                new StateTree.Leaf(StateTree.keyMaterial("core", new byte[] {1}), new byte[] {10}));
        Map<String, List<StateTree.Leaf>> leaves3 = new LinkedHashMap<>();
        leaves3.put("core", changedGlobal);
        leaves3.put("orders", orderLeaves);
        SnapshotStateCollector.Result collected3 = new SnapshotStateCollector.Result(cp2, leaves3,
                Map.of(), List.of(), List.of());
        cache.moduleBodyBuilder().build(collector, collected3, coverage, PARAMS.getChainId(), 0L,
                genesisHash, parametersDigest, PARAMS.getSnapshotRuleVersion());
        assertEquals(3, cache.moduleHits());
        assertEquals(3, cache.moduleMisses());
        assertEquals(3, cache.moduleArtifactCount());
    }
}
