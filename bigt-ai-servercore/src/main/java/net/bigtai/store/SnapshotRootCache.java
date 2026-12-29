package net.bigtai.store;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.SnapshotBody;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * Bounded LRU cache for finalized-checkpoint snapshot computation results and
 * their authenticated roots, with single-flight computation and fail-closed
 * dirty/invalidation handling.
 *
 * <p><b>Reuse granularity (honest):</b> two layers are cached.</p>
 * <ol>
 * <li>The full {@link SnapshotComputation.Result} per immutable finalized
 * checkpoint, keyed by parameter consensus digest, chain id, snapshot rule
 * version, checkpoint hash, era id, genesis hash and floor source (plus the
 * selected checkpoint chainlength/slot/epoch when supplied), bounded by a
 * configurable maximum entry count and a conservative byte estimate with LRU
 * eviction. Single-flight guarantees at most one loader run per key while a
 * computation is in progress.</li>
 * <li>Per-module SMT artifacts (module root, chunks and chunk manifest) keyed
 * by module name, module version and a canonical digest of the sorted encoded
 * leaf set. When a module's leaf set is byte-for-byte unchanged between
 * checkpoints the identical root/chunks/manifest are reused without re-running
 * the SMT/chunk hashing. Leaf collection itself still happens per checkpoint;
 * this is not an incremental authenticated tree over chain mutations.</li>
 * </ol>
 *
 * <p><b>Invalidation / dirty semantics:</b> cached results are only valid for
 * the chain state they were derived from. An unconfirm/state-change boundary
 * must call one of the {@code invalidate*} methods. Affected entries are
 * removed and a dirty mark is recorded; an in-flight computation that started
 * before the mark and whose checkpoint falls inside the boundary fails closed
 * with {@link DirtyStateException} instead of caching or returning a possibly
 * stale root. Future callers can recompute from current state. Callers that
 * never invalidate a changed boundary will observe stale cache hits: wiring
 * the invalidation call into the unconfirm path is required (see the
 * integration notes in the class documentation and report).</p>
 *
 * <p>An entry larger than the configured byte bound is computed but not
 * cached; the byte estimate is approximate (leaves, body, chunks and
 * manifests are counted, transient floor/debug structures are not).</p>
 */
public final class SnapshotRootCache {

    /** Default bounded cache limits. */
    public static final int DEFAULT_MAX_ENTRIES = 16;
    public static final long DEFAULT_MAX_BYTES = 64L * 1024L * 1024L;
    public static final int DEFAULT_MAX_MODULE_ARTIFACTS = 256;
    public static final long DEFAULT_MAX_MODULE_BYTES = 64L * 1024L * 1024L;

    /** Fail-closed marker for a result invalidated while it was being computed. */
    public static final class DirtyStateException extends TransientCheckException {
        private static final long serialVersionUID = 1L;

        public DirtyStateException(String message) {
            super(message);
        }
    }

    /** Incompatible cached/caller checkpoint context, never served. */
    public static final class KeyMismatchException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        public KeyMismatchException(String message) {
            super(message);
        }
    }

    /** Loader used for single-flight computation. */
    @FunctionalInterface
    public interface Loader {
        SnapshotComputation.Result load() throws Exception;
    }

    /**
     * Immutable cache identity. Expected checkpoint context fields are
     * {@code -1} when the caller does not know them ahead of the computation.
     */
    public record Key(String parametersDigest, String chainId, int snapshotRuleVersion,
            String checkpoint, long eraId, String genesisHash, int floorSource,
            long chainlength, long slot, long epoch) {
        public Key {
            if (parametersDigest == null || chainId == null || checkpoint == null
                    || genesisHash == null) {
                throw new IllegalArgumentException("parameters, chain id, checkpoint and genesis"
                        + " are required");
            }
        }

        public Key withSelection(long chainlength, long slot, long epoch) {
            return new Key(parametersDigest, chainId, snapshotRuleVersion, checkpoint, eraId,
                    genesisHash, floorSource, chainlength, slot, epoch);
        }
    }

    private enum DirtyKind {
        ALL, CHECKPOINT, AT_OR_BELOW, FROM
    }

    private record DirtyMark(long seq, DirtyKind kind, Sha256Hash checkpoint, long boundary) {
        boolean affects(Sha256Hash cp, long chainlength) {
            return switch (kind) {
                case ALL -> true;
                case CHECKPOINT -> cp != null && cp.equals(checkpoint);
                case AT_OR_BELOW -> chainlength >= 0 && chainlength <= boundary;
                case FROM -> chainlength >= 0 && chainlength >= boundary;
            };
        }
    }

    private record Entry(SnapshotComputation.Result result, Sha256Hash checkpoint,
            long chainlength, long slot, long epoch, long bytes, long createdSeq) {
    }

    private record ModuleKey(String moduleName, int version, String leafSetDigest) {
    }

    private record ModuleArtifact(SnapshotBody.Module module, List<StateTree.Chunk> chunks,
            List<StateTree.ManifestEntry> manifests, long bytes) {
    }

    private final int maxEntries;
    private final long maxBytes;
    private final int maxModuleArtifacts;
    private final long maxModuleBytes;

    private final Object lock = new Object();
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final LinkedHashMap<ModuleKey, ModuleArtifact> modules =
            new LinkedHashMap<>(32, 0.75f, true);
    private final Map<Key, CompletableFuture<Entry>> inFlight = new HashMap<>();
    private final List<DirtyMark> dirtyMarks = new ArrayList<>();
    private final TreeMap<Long, Integer> activeStarts = new TreeMap<>();
    private long totalBytes;
    private long moduleBytes;
    private long generation;

    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong loads = new AtomicLong();
    private final AtomicLong singleFlightWaits = new AtomicLong();
    private final AtomicLong invalidationCount = new AtomicLong();
    private final AtomicLong dirtyFailures = new AtomicLong();
    private final AtomicLong moduleHits = new AtomicLong();
    private final AtomicLong moduleMisses = new AtomicLong();

    public SnapshotRootCache() {
        this(DEFAULT_MAX_ENTRIES, DEFAULT_MAX_BYTES, DEFAULT_MAX_MODULE_ARTIFACTS,
                DEFAULT_MAX_MODULE_BYTES);
    }

    public SnapshotRootCache(int maxEntries, long maxBytes) {
        this(maxEntries, maxBytes, DEFAULT_MAX_MODULE_ARTIFACTS, maxBytes);
    }

    public SnapshotRootCache(int maxEntries, long maxBytes, int maxModuleArtifacts,
            long maxModuleBytes) {
        if (maxEntries < 1 || maxBytes < 1 || maxModuleArtifacts < 1 || maxModuleBytes < 1) {
            throw new IllegalArgumentException("cache bounds must be positive");
        }
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
        this.maxModuleArtifacts = maxModuleArtifacts;
        this.maxModuleBytes = maxModuleBytes;
    }

    /** Process-wide shared cache for callers that explicitly opt in to the wiring. */
    private static final SnapshotRootCache SHARED = new SnapshotRootCache();

    public static SnapshotRootCache shared() {
        return SHARED;
    }

    public int maxEntries() {
        return maxEntries;
    }

    public long maxBytes() {
        return maxBytes;
    }

    public int size() {
        synchronized (lock) {
            return entries.size();
        }
    }

    public long byteSize() {
        synchronized (lock) {
            return totalBytes;
        }
    }

    public int moduleArtifactCount() {
        synchronized (lock) {
            return modules.size();
        }
    }

    public long moduleByteSize() {
        synchronized (lock) {
            return moduleBytes;
        }
    }

    public long hits() {
        return hits.get();
    }

    public long misses() {
        return misses.get();
    }

    public long loads() {
        return loads.get();
    }

    public long singleFlightWaits() {
        return singleFlightWaits.get();
    }

    public long invalidationCount() {
        return invalidationCount.get();
    }

    public long dirtyFailures() {
        return dirtyFailures.get();
    }

    public long moduleHits() {
        return moduleHits.get();
    }

    public long moduleMisses() {
        return moduleMisses.get();
    }

    // ------------------------------------------------------------------
    // Key construction and production entry points
    // ------------------------------------------------------------------

    public static Key keyFor(NetworkParameters params, Sha256Hash checkpoint, long eraId,
            byte[] genesisHash, int floorSource) {
        if (params == null || checkpoint == null || genesisHash == null) {
            throw new IllegalArgumentException("params, checkpoint and genesis are required");
        }
        return new Key(hex(params.consensusDigest()), params.getChainId(),
                params.getSnapshotRuleVersion(), hex(checkpoint.getBytes()), eraId,
                hex(genesisHash), floorSource, -1L, -1L, -1L);
    }

    /**
     * Production computation entry point using this cache and module-artifact
     * reuse. Semantics (including deferral exceptions) are identical to
     * {@link SnapshotComputation#compute}.
     */
    public SnapshotComputation.Result compute(BlockStoreInterface store,
            SnapshotStateRowSource rowSource, NetworkParameters params, Sha256Hash checkpoint,
            long eraId, byte[] genesisHash, int floorSource) throws BlockStoreException {
        Key key = keyFor(params, checkpoint, eraId, genesisHash, floorSource);
        try {
            return getOrCompute(key, () -> SnapshotComputation.compute(store, rowSource, params,
                    checkpoint, eraId, genesisHash, floorSource, moduleBodyBuilder()));
        } catch (BlockStoreException e) {
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new BlockStoreException("snapshot computation failed at " + checkpoint, e);
        }
    }

    /** Convenience production entry point for the PostgreSQL core store. */
    public SnapshotComputation.Result compute(PostgreSQLFullBlockStore store,
            NetworkParameters params, Sha256Hash checkpoint, long eraId, byte[] genesisHash,
            int floorSource) throws BlockStoreException {
        return compute(store, new PostgreSQLSnapshotStateRowSource(store), params, checkpoint,
                eraId, genesisHash, floorSource);
    }

    /**
     * Cache-aware equivalent of
     * {@code SnapshotCommitmentService.CommitmentProvider.snapshotCommitment}.
     * The supplied checkpoint context is validated against the computed
     * checkpoint and included in the key, so a cache hit can never cross
     * checkpoints or parameter sets.
     */
    public byte[] snapshotCommitment(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, long chainlength, long slot, long epoch) throws Exception {
        if (!(store instanceof PostgreSQLFullBlockStore pg)) {
            throw new TransientCheckException(
                    "snapshot commitment requires a PostgreSQLFullBlockStore state source");
        }
        byte[] genesisHash = resolveGenesisHash(pg, params);
        if (genesisHash == null || genesisHash.length != 32) {
            throw new TransientCheckException("genesis hash unavailable for snapshot commitment");
        }
        Key key = keyFor(params, checkpoint, 0L, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL)
                .withSelection(chainlength, slot, epoch);
        try {
            SnapshotComputation.Result result = getOrCompute(key,
                    () -> SnapshotComputation.compute(pg, params, checkpoint, 0L, genesisHash,
                            SnapshotFloor.FLOOR_SOURCE_LOCAL, moduleBodyBuilder()));
            byte[] commitment = result.body().body().snapshotCommitment();
            if (commitment == null || commitment.length != 32 || allZero(commitment)) {
                throw new TransientCheckException(
                        "snapshot body produced a zero commitment at " + checkpoint);
            }
            return commitment;
        } catch (TransientCheckException e) {
            throw e;
        } catch (BlockStoreException e) {
            throw new TransientCheckException("snapshot state is not readable at " + checkpoint, e);
        } catch (SnapshotStateRowSource.RowSourceException e) {
            throw new TransientCheckException(
                    "snapshot state row source failed at " + checkpoint, e);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TransientCheckException("snapshot computation deferred at " + checkpoint, e);
        }
    }

    private static byte[] resolveGenesisHash(BlockStoreInterface store, NetworkParameters params)
            throws BlockStoreException {
        TXReward genesisReward = store.getRewardConfirmedAtHeight(0);
        if (genesisReward != null && genesisReward.getBlockHash() != null) {
            return genesisReward.getBlockHash().getBytes();
        }
        if (params == null) {
            return null;
        }
        return UtilGeneseBlock.createGenesis(params).getHash().getBytes();
    }

    // ------------------------------------------------------------------
    // Single-flight get-or-compute
    // ------------------------------------------------------------------

    public SnapshotComputation.Result getOrCompute(Key key, Loader loader) throws Exception {
        if (key == null || loader == null) {
            throw new IllegalArgumentException("key and loader are required");
        }
        CompletableFuture<Entry> future;
        boolean leader = false;
        long startGen = -1L;
        synchronized (lock) {
            Entry hit = cachedLocked(key);
            if (hit != null) {
                hits.incrementAndGet();
                return hit.result();
            }
            future = inFlight.get(key);
            if (future == null) {
                future = new CompletableFuture<>();
                inFlight.put(key, future);
                startGen = generation;
                activeStarts.merge(startGen, 1, Integer::sum);
                leader = true;
            } else {
                singleFlightWaits.incrementAndGet();
            }
        }
        if (!leader) {
            return await(future);
        }
        misses.incrementAndGet();
        loads.incrementAndGet();
        boolean activeReleased = false;
        try {
            SnapshotComputation.Result result = loader.load();
            Entry entry = buildEntry(key, result, startGen);
            DirtyStateException dirty = null;
            synchronized (lock) {
                if (affectedSinceLocked(startGen, entry.checkpoint(), entry.chainlength())) {
                    dirtyFailures.incrementAndGet();
                    dirty = new DirtyStateException("snapshot root for checkpoint "
                            + entry.checkpoint() + " was invalidated while computing");
                } else {
                    putEntryLocked(key, entry);
                }
                if (inFlight.get(key) == future) {
                    inFlight.remove(key);
                }
                releaseActiveLocked(startGen);
                activeReleased = true;
                if (dirty != null) {
                    future.completeExceptionally(dirty);
                } else {
                    future.complete(entry);
                }
            }
            if (dirty != null) {
                throw dirty;
            }
            return entry.result();
        } catch (Throwable t) {
            synchronized (lock) {
                if (inFlight.get(key) == future) {
                    inFlight.remove(key);
                }
                if (!activeReleased) {
                    releaseActiveLocked(startGen);
                    activeReleased = true;
                }
                if (!future.isDone()) {
                    future.completeExceptionally(t);
                }
            }
            if (t instanceof Exception e) {
                throw e;
            }
            if (t instanceof Error e) {
                throw e;
            }
            throw new IllegalStateException(t);
        }
    }

    private Entry cachedLocked(Key key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        for (DirtyMark mark : dirtyMarks) {
            if (mark.seq() > entry.createdSeq()
                    && mark.affects(entry.checkpoint(), entry.chainlength())) {
                removeEntryLocked(key, entry);
                return null;
            }
        }
        return entry;
    }

    private Entry buildEntry(Key key, SnapshotComputation.Result result, long createdSeq) {
        if (result == null || result.collected() == null
                || result.collected().checkpoint() == null) {
            throw new KeyMismatchException("snapshot result has no checkpoint context");
        }
        SnapshotStateCollector.CheckpointContext cp = result.collected().checkpoint();
        if (!key.checkpoint().equalsIgnoreCase(hex(cp.checkpoint().getBytes()))) {
            throw new KeyMismatchException("snapshot result checkpoint " + cp.checkpoint()
                    + " does not match cache key " + key.checkpoint());
        }
        if (key.chainlength() >= 0 && key.chainlength() != cp.chainlength()) {
            throw new KeyMismatchException("snapshot result chainlength " + cp.chainlength()
                    + " does not match cache key " + key.chainlength());
        }
        if (key.slot() >= 0 && key.slot() != cp.slot()) {
            throw new KeyMismatchException("snapshot result slot " + cp.slot()
                    + " does not match cache key " + key.slot());
        }
        if (key.epoch() >= 0 && key.epoch() != cp.epoch()) {
            throw new KeyMismatchException("snapshot result epoch " + cp.epoch()
                    + " does not match cache key " + key.epoch());
        }
        return new Entry(result, cp.checkpoint(), cp.chainlength(), cp.slot(), cp.epoch(),
                estimateBytes(result), createdSeq);
    }

    private void putEntryLocked(Key key, Entry entry) {
        if (entry.bytes() > maxBytes) {
            return;
        }
        Entry old = entries.put(key, entry);
        if (old != null) {
            totalBytes -= old.bytes();
        }
        totalBytes += entry.bytes();
        Iterator<Map.Entry<Key, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext() && (entries.size() > maxEntries || totalBytes > maxBytes)) {
            Map.Entry<Key, Entry> eldest = it.next();
            if (eldest.getKey().equals(key) && entries.size() == 1 && totalBytes <= maxBytes) {
                break;
            }
            totalBytes -= eldest.getValue().bytes();
            it.remove();
        }
    }

    private void removeEntryLocked(Key key, Entry entry) {
        Entry removed = entries.remove(key);
        if (removed != null) {
            totalBytes -= removed.bytes();
        } else if (entry != null) {
            totalBytes -= entry.bytes();
        }
        if (totalBytes < 0) {
            totalBytes = 0;
        }
    }

    private boolean affectedSinceLocked(long startSeq, Sha256Hash checkpoint, long chainlength) {
        for (DirtyMark mark : dirtyMarks) {
            if (mark.seq() > startSeq && mark.affects(checkpoint, chainlength)) {
                return true;
            }
        }
        return false;
    }

    private void releaseActiveLocked(long startSeq) {
        Integer count = activeStarts.get(startSeq);
        if (count == null) {
            return;
        }
        if (count <= 1) {
            activeStarts.remove(startSeq);
        } else {
            activeStarts.put(startSeq, count - 1);
        }
        long pruneThrough = activeStarts.isEmpty() ? Long.MAX_VALUE : activeStarts.firstKey();
        dirtyMarks.removeIf(mark -> mark.seq() <= pruneThrough);
    }

    private static SnapshotComputation.Result await(CompletableFuture<Entry> future) throws Exception {
        try {
            return future.get().result();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransientCheckException("interrupted waiting for snapshot root", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException(cause);
        }
    }

    // ------------------------------------------------------------------
    // Invalidation and dirty boundaries
    // ------------------------------------------------------------------

    public void invalidateAll() {
        invalidate(DirtyKind.ALL, null, Long.MIN_VALUE);
    }

    public void invalidateCheckpoint(Sha256Hash checkpoint) {
        if (checkpoint == null) {
            throw new IllegalArgumentException("checkpoint is required");
        }
        invalidate(DirtyKind.CHECKPOINT, checkpoint, Long.MIN_VALUE);
    }

    /**
     * Invalidates checkpoints at or below {@code chainlengthBoundary}
     * (inclusive). Apply when a state change affects state-at-C up to that
     * chainlength.
     */
    public void invalidateAtOrBelowChainlength(long chainlengthBoundary) {
        invalidate(DirtyKind.AT_OR_BELOW, null, chainlengthBoundary);
    }

    /**
     * Invalidates checkpoints at or above {@code chainlengthBoundary}
     * (inclusive). This is the correct conservative boundary for an unconfirm
     * or reorg starting at a block chainlength: finalized checkpoints at or
     * above the unconfirmed block can no longer be trusted.
     */
    public void invalidateFromChainlength(long chainlengthBoundary) {
        invalidate(DirtyKind.FROM, null, chainlengthBoundary);
    }

    /** Alias documenting the unconfirm boundary semantics. */
    public void invalidateOnUnconfirmFrom(long unconfirmedChainlength) {
        invalidateFromChainlength(unconfirmedChainlength);
    }

    private void invalidate(DirtyKind kind, Sha256Hash checkpoint, long boundary) {
        synchronized (lock) {
            generation++;
            long seq = generation;
            dirtyMarks.add(new DirtyMark(seq, kind, checkpoint, boundary));
            invalidationCount.incrementAndGet();
            Iterator<Map.Entry<Key, Entry>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Key, Entry> e = it.next();
                if (markAffectsKey(kind, checkpoint, boundary, e.getKey(), e.getValue())) {
                    totalBytes -= e.getValue().bytes();
                    it.remove();
                }
            }
            if (totalBytes < 0) {
                totalBytes = 0;
            }
            Iterator<Map.Entry<Key, CompletableFuture<Entry>>> fit =
                    inFlight.entrySet().iterator();
            while (fit.hasNext()) {
                Map.Entry<Key, CompletableFuture<Entry>> e = fit.next();
                if (markAffectsKey(kind, checkpoint, boundary, e.getKey(), null)) {
                    fit.remove();
                }
            }
        }
    }

    private static boolean markAffectsKey(DirtyKind kind, Sha256Hash checkpoint, long boundary,
            Key key, Entry entry) {
        return switch (kind) {
            case ALL -> true;
            case CHECKPOINT -> key.checkpoint().equalsIgnoreCase(hex(checkpoint.getBytes()));
            case AT_OR_BELOW -> {
                long cl = contextChainlength(key, entry);
                yield cl >= 0 && cl <= boundary;
            }
            case FROM -> {
                long cl = contextChainlength(key, entry);
                yield cl >= 0 && cl >= boundary;
            }
        };
    }

    private static long contextChainlength(Key key, Entry entry) {
        if (entry != null) {
            return entry.chainlength();
        }
        return key.chainlength();
    }

    // ------------------------------------------------------------------
    // Module SMT artifact reuse
    // ------------------------------------------------------------------

    /**
     * Returns the body builder used by the cached production path. Its output
     * is byte-for-byte identical to
     * {@link SnapshotStateCollector#buildBody}; only unchanged per-module SMT
     * roots/chunks/manifests are reused from the bounded content-addressed
     * module cache.
     */
    public SnapshotComputation.BodyBuilder moduleBodyBuilder() {
        return (collector, mergedResult, coverage, chainId, eraId, genesisHash,
                parametersDigest, ruleVersion) -> buildBodyWithModuleCache(mergedResult, coverage,
                        chainId, eraId, genesisHash, parametersDigest, ruleVersion);
    }

    private StateSnapshotBuilder.Result buildBodyWithModuleCache(
            SnapshotStateCollector.Result mergedResult, CoverageManifest coverage, String chainId,
            long eraId, byte[] genesisHash, byte[] parametersDigest, int ruleVersion) {
        if (mergedResult == null || coverage == null) {
            throw new IllegalArgumentException("result and coverage are required");
        }
        SnapshotStateCollector.CheckpointContext cp = mergedResult.checkpoint();
        Map<String, SnapshotBody.Module> bodyModules = new TreeMap<>();
        Map<String, List<StateTree.Chunk>> allChunks = new LinkedHashMap<>();
        Map<String, List<StateTree.ManifestEntry>> allManifests = new LinkedHashMap<>();
        Map<String, byte[]> moduleRoots = new TreeMap<>();
        TreeMap<String, List<StateTree.Leaf>> sorted = new TreeMap<>(mergedResult.moduleLeaves());
        for (Map.Entry<String, List<StateTree.Leaf>> e : sorted.entrySet()) {
            String name = e.getKey();
            if (name == null || name.isEmpty()) {
                throw new StateCodec.MalformedEncodingException("invalid module " + name);
            }
            int version = coverage.moduleVersions().getOrDefault(name, 1);
            if (version < 1) {
                throw new StateCodec.MalformedEncodingException("module version must be >= 1");
            }
            Integer expected = coverage.moduleVersions().get(name);
            if (expected != null && expected != version) {
                throw new StateCodec.MalformedEncodingException("module " + name + " version "
                        + version + " != coverage moduleVersion " + expected);
            }
            List<StateTree.Leaf> leaves = e.getValue() == null ? List.of() : e.getValue();
            ModuleArtifact artifact = moduleArtifact(name, version, leaves);
            bodyModules.put(name, artifact.module());
            moduleRoots.put(name, artifact.module().root());
            allChunks.put(name, artifact.chunks());
            allManifests.put(name, artifact.manifests());
        }
        byte[] stateRoot = StateTree.stateRoot(moduleRoots);
        SnapshotBody.Body body = new SnapshotBody.Body(SnapshotBody.VERSION,
                coverage.schemaVersion(), ruleVersion, chainId, eraId, new byte[32], genesisHash,
                cp.checkpoint().getBytes(), cp.chainlength(), cp.slot(), cp.epoch(),
                parametersDigest, stateRoot, coverage.stateCoverageDigest(), bodyModules);
        return new StateSnapshotBuilder.Result(body, allChunks, allManifests);
    }

    private ModuleArtifact moduleArtifact(String moduleName, int version,
            List<StateTree.Leaf> leaves) {
        String digest = leafSetDigest(moduleName, version, leaves);
        ModuleKey key = new ModuleKey(moduleName, version, digest);
        synchronized (lock) {
            ModuleArtifact hit = modules.get(key);
            if (hit != null) {
                moduleHits.incrementAndGet();
                return hit;
            }
        }
        moduleMisses.incrementAndGet();
        String namespace = StateSnapshotBuilder.namespaceForModule(moduleName);
        byte[] root = StateTree.root(namespace, leaves);
        List<StateTree.Chunk> chunks = List.copyOf(StateTree.chunk(namespace, leaves));
        List<StateTree.ManifestEntry> manifest = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            StateTree.Chunk c = chunks.get(i);
            manifest.add(new StateTree.ManifestEntry(i, c.firstKeyHash(), c.lastKeyHash(),
                    c.leafCount(), c.bytes().length, c.chunkHash()));
        }
        List<StateTree.ManifestEntry> manifests = List.copyOf(manifest);
        byte[] manifestRoot = StateTree.chunkManifestRoot(moduleName, manifests);
        SnapshotBody.Module module = new SnapshotBody.Module(version, root, manifestRoot,
                leaves.size(), chunks.size());
        long bytes = 256L + chunks.size() * 128L + manifests.size() * 128L;
        for (StateTree.Chunk c : chunks) {
            bytes += c.bytes().length;
        }
        ModuleArtifact artifact = new ModuleArtifact(module, chunks, manifests, bytes);
        synchronized (lock) {
            ModuleArtifact existing = modules.get(key);
            if (existing != null) {
                moduleHits.incrementAndGet();
                return existing;
            }
            if (artifact.bytes() <= maxModuleBytes) {
                ModuleArtifact old = modules.put(key, artifact);
                if (old != null) {
                    moduleBytes -= old.bytes();
                }
                moduleBytes += artifact.bytes();
                Iterator<Map.Entry<ModuleKey, ModuleArtifact>> it =
                        modules.entrySet().iterator();
                while (it.hasNext() && (modules.size() > maxModuleArtifacts
                        || moduleBytes > maxModuleBytes)) {
                    Map.Entry<ModuleKey, ModuleArtifact> eldest = it.next();
                    if (eldest.getKey().equals(key) && modules.size() == 1
                            && moduleBytes <= maxModuleBytes) {
                        break;
                    }
                    moduleBytes -= eldest.getValue().bytes();
                    it.remove();
                }
            }
        }
        return artifact;
    }

    private static String leafSetDigest(String moduleName, int version,
            List<StateTree.Leaf> leaves) {
        List<byte[]> records = new ArrayList<>(leaves.size());
        for (StateTree.Leaf leaf : leaves) {
            records.add(leaf.encodeRecord());
        }
        records.sort(StateCodec::compareUnsigned);
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        md.update("BIGT-SNAPSHOT-MODULE-V1".getBytes(StandardCharsets.UTF_8));
        updateInt(md, moduleName.getBytes(StandardCharsets.UTF_8).length);
        md.update(moduleName.getBytes(StandardCharsets.UTF_8));
        updateInt(md, version);
        updateInt(md, records.size());
        for (byte[] record : records) {
            updateInt(md, record.length);
            md.update(record);
        }
        return hex(md.digest());
    }

    private static void updateInt(MessageDigest md, int value) {
        md.update((byte) (value >>> 24));
        md.update((byte) (value >>> 16));
        md.update((byte) (value >>> 8));
        md.update((byte) value);
    }

    private static long estimateBytes(SnapshotComputation.Result result) {
        long bytes = 1024L;
        if (result.moduleLeaves() != null) {
            for (List<StateTree.Leaf> list : result.moduleLeaves().values()) {
                if (list == null) {
                    continue;
                }
                for (StateTree.Leaf leaf : list) {
                    if (leaf != null) {
                        bytes += 64L + leaf.keyMaterial().length + leaf.valueBytes().length;
                    }
                }
            }
        }
        if (result.body() != null) {
            StateSnapshotBuilder.Result body = result.body();
            try {
                if (body.body() != null) {
                    bytes += body.body().encode().length;
                }
            } catch (RuntimeException ignored) {
                bytes += 1024L;
            }
            if (body.chunks() != null) {
                for (List<StateTree.Chunk> list : body.chunks().values()) {
                    if (list == null) {
                        continue;
                    }
                    for (StateTree.Chunk chunk : list) {
                        if (chunk != null) {
                            bytes += 64L + chunk.bytes().length;
                        }
                    }
                }
            }
            if (body.manifests() != null) {
                for (List<StateTree.ManifestEntry> list : body.manifests().values()) {
                    if (list != null) {
                        bytes += 128L * list.size();
                    }
                }
            }
        }
        return bytes;
    }

    private static boolean allZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
