package net.bigtai.store;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.state.SnapshotBody;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * Bounded persistent backing for {@link SnapshotRootCache}.
 *
 * <p><b>Storage mechanism.</b> One Node-local row of the existing
 * {@code settings} table ({@link BlockStoreInterface#getSettingValue} /
 * {@link BlockStoreInterface#saveSettingValue}), the same mechanism used by
 * {@link KafkaFloorOffsetMarker}. {@code settings} is node-local metadata:
 * it is never part of a state root, snapshot body, floor record or coverage
 * manifest, and adding it cannot change consensus state. A single-row upsert
 * is atomic, so a reader observes either the previous or the next complete
 * bundle, never a partial write. There is no {@code deleteSettingValue}
 * method; invalidation/corruption clears the row by writing an empty value.</p>
 *
 * <p><b>What is persisted.</b> Only immutable artifacts that passed the
 * finalized snapshot computation:</p>
 * <ol>
 *   <li>Content-addressed per-module SMT artifacts
 *       ({@code moduleName, moduleVersion, leafSetDigest -> module root,
 *       chunkManifestRoot, chunks, manifests}). They are a pure function of
 *       the module leaf set and are therefore never invalidated by a reorg;
 *       they are pruned only when no persisted body entry references them.</li>
 *   <li>Finalized snapshot bodies keyed by the full {@link SnapshotRootCache.Key}
 *       (parameters digest, chain id, rule version, checkpoint, era, genesis,
 *       floor source and any selected chainlength/slot/epoch). They are used
 *       by the snapshot commitment fast path and are removed on the same
 *       invalidation boundaries as the in-memory cache.</li>
 * </ol>
 *
 * <p><b>Fail-closed.</b> The bundle is bound to the running parameter set
 * (consensus digest, chain id, snapshot rule version) and carries a SHA-256
 * over the whole payload. On restore, a wrong-parameter bundle, a bad/truncated
 * checksum, a malformed record or a self-inconsistent module/body is never
 * served: the corrupt remainder is ignored and the setting is cleared. Every
 * decoded module re-verifies chunk hashes, canonical chunking, leaf order,
 * manifest consistency, the chunk-manifest root and the leaf-set digest; every
 * decoded body re-verifies its state root and key/context bindings.</p>
 *
 * <p><b>Bounds.</b> Total persisted body entries, total stored bytes, module
 * artifact count and module bytes are bounded (defaults below). The oldest
 * body entries are evicted first and unreferenced modules are pruned. A single
 * artifact that does not fit is simply not persisted; it is still usable in
 * memory.</p>
 *
 * <p>All write failures are logged and never break the in-memory cache; a
 * failed flush leaves the previous complete bundle in place and is retried on
 * the next mutation.</p>
 */
public final class SnapshotRootCachePersistence {

    private static final Logger log = LoggerFactory.getLogger(SnapshotRootCachePersistence.class);

    /** Node-local {@code settings.name} (fits the varchar(32) column). */
    public static final String SETTING_NAME = "snaprootcache";

    private static final byte[] MAGIC = "BIGT-SNAPROOT-CACHE".getBytes(StandardCharsets.UTF_8);
    private static final int FORMAT_VERSION = 1;
    private static final int DIGEST_BYTES = 32;

    /** Hard caps for decoding untrusted/corrupt rows. */
    private static final int MAX_DECODE_MODULES = 1024;
    private static final int MAX_DECODE_BODIES = 1024;
    private static final int MAX_DECODE_CHUNKS = 65_536;
    private static final int MAX_DECODE_MANIFESTS = 65_536;
    private static final long MAX_DECODE_BYTES = 256L * 1024L * 1024L;

    public static final int DEFAULT_MAX_ENTRIES = 16;
    public static final long DEFAULT_MAX_BYTES = 16L * 1024L * 1024L;
    public static final int DEFAULT_MAX_MODULE_ARTIFACTS = 64;
    public static final long DEFAULT_MAX_MODULE_BYTES = 16L * 1024L * 1024L;

    private static final long BODY_OVERHEAD_BYTES = 512L;
    private static final long MODULE_OVERHEAD_BYTES = 512L;
    private static final long MANIFEST_BYTES = 128L;

    /** Content-addressed module artifact key. */
    public record ModuleKey(String moduleName, int version, String leafSetDigest) {
        public ModuleKey {
            if (moduleName == null || moduleName.isEmpty()) {
                throw new IllegalArgumentException("module name is required");
            }
            if (version < 1) {
                throw new IllegalArgumentException("module version must be >= 1");
            }
            if (leafSetDigest == null || leafSetDigest.isEmpty()) {
                throw new IllegalArgumentException("leaf set digest is required");
            }
        }
    }

    /** One persisted per-module SMT artifact (immutable, content-addressed). */
    public record StoredModule(ModuleKey key, SnapshotBody.Module module,
            List<StateTree.Chunk> chunks, List<StateTree.ManifestEntry> manifests, long bytes) {
        public StoredModule {
            chunks = List.copyOf(chunks);
            manifests = List.copyOf(manifests);
        }
    }

    /** One persisted finalized snapshot body plus the modules it references. */
    public record StoredBody(SnapshotRootCache.Key key, SnapshotBody.Body body,
            List<ModuleKey> moduleKeys, long bytes) {
        public StoredBody {
            moduleKeys = List.copyOf(moduleKeys);
        }
    }

    /** Outcome of a restore/attach call. */
    public record RestoreResult(List<StoredModule> modules, int bodyCount, int dropped,
            boolean cleared, boolean wrongParams) {
        public RestoreResult {
            modules = List.copyOf(modules);
        }

        public boolean restoredAnything() {
            return !modules.isEmpty() || bodyCount > 0;
        }
    }

    private final BlockStoreInterface store;
    private final String parametersDigest;
    private final String chainId;
    private final int ruleVersion;
    private final int maxEntries;
    private final long maxBytes;
    private final int maxModuleArtifacts;
    private final long maxModuleBytes;

    private final LinkedHashMap<SnapshotRootCache.Key, StoredBody> bodies =
            new LinkedHashMap<>();
    private final LinkedHashMap<ModuleKey, StoredModule> modules = new LinkedHashMap<>();
    private long bodyBytes;
    private long moduleBytes;
    private boolean pendingFlush;

    private final java.util.concurrent.atomic.AtomicLong writes =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong writeFailures =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong restoredModules =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong droppedRecords =
            new java.util.concurrent.atomic.AtomicLong();

    public SnapshotRootCachePersistence(BlockStoreInterface store, NetworkParameters params) {
        this(store, params, DEFAULT_MAX_ENTRIES, DEFAULT_MAX_BYTES,
                DEFAULT_MAX_MODULE_ARTIFACTS, DEFAULT_MAX_MODULE_BYTES);
    }

    public SnapshotRootCachePersistence(BlockStoreInterface store, NetworkParameters params,
            int maxEntries, long maxBytes, int maxModuleArtifacts, long maxModuleBytes) {
        if (store == null || params == null) {
            throw new IllegalArgumentException("store and params are required");
        }
        if (maxEntries < 1 || maxBytes < 1 || maxModuleArtifacts < 1 || maxModuleBytes < 1) {
            throw new IllegalArgumentException("persistence bounds must be positive");
        }
        this.store = store;
        this.parametersDigest = HexFormat.of().formatHex(params.consensusDigest());
        if (params.getChainId() == null) {
            throw new IllegalArgumentException("chain id is required");
        }
        this.chainId = params.getChainId();
        this.ruleVersion = params.getSnapshotRuleVersion();
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
        this.maxModuleArtifacts = maxModuleArtifacts;
        this.maxModuleBytes = maxModuleBytes;
    }

    public BlockStoreInterface store() {
        return store;
    }

    // ------------------------------------------------------------------
    // Restore / load
    // ------------------------------------------------------------------

    /**
     * Reads and validates the persisted bundle. Any corrupt, partial or
     * wrong-parameter content is never returned and the row is cleared.
     */
    public synchronized RestoreResult restore() {
        byte[] raw;
        try {
            raw = store.getSettingValue(SETTING_NAME);
        } catch (BlockStoreException | RuntimeException e) {
            log.warn("snapshot root cache restore unreadable; ignoring persisted cache: {}",
                    e.toString());
            return new RestoreResult(List.of(), 0, 0, false, false);
        }
        bodies.clear();
        modules.clear();
        bodyBytes = 0;
        moduleBytes = 0;
        pendingFlush = false;
        if (raw == null || raw.length == 0) {
            return new RestoreResult(List.of(), 0, 0, false, false);
        }
        Decoded decoded;
        try {
            decoded = decode(raw);
        } catch (RuntimeException e) {
            log.warn("snapshot root cache persisted bundle is corrupt; clearing it: {}",
                    e.toString());
            clearPersisted();
            return new RestoreResult(List.of(), 0, 1, true, false);
        }
        if (!parametersDigest.equals(decoded.parametersDigest)
                || !chainId.equals(decoded.chainId)
                || ruleVersion != decoded.ruleVersion) {
            log.info("snapshot root cache persisted bundle is for different parameters; clearing it");
            clearPersisted();
            return new RestoreResult(List.of(), 0, 1, true, true);
        }
        int dropped = 0;
        // Install only modules that validate, then bodies that reference them.
        for (StoredModule sm : decoded.modules) {
            if (!validateModule(sm)) {
                dropped++;
                continue;
            }
            StoredModule sanitized = withBytes(sm);
            StoredModule old = modules.put(sanitized.key(), sanitized);
            if (old != null) {
                moduleBytes -= old.bytes();
            }
            moduleBytes += sanitized.bytes();
        }
        for (StoredBody sb : decoded.bodies) {
            if (!validateBody(sb, modules)) {
                dropped++;
                continue;
            }
            bodies.put(sb.key(), sb);
            bodyBytes += sb.bytes();
        }
        pruneModules();
        boolean trimmed = enforceBounds();
        if (dropped > 0 || trimmed) {
            droppedRecords.addAndGet(dropped);
            flush();
        }
        restoredModules.addAndGet(modules.size());
        return new RestoreResult(new ArrayList<>(modules.values()), bodies.size(), dropped, false,
                false);
    }

    private record Decoded(String parametersDigest, String chainId, int ruleVersion,
            List<StoredModule> modules, List<StoredBody> bodies) {
    }

    private static Decoded decode(byte[] raw) {
        if (raw.length > MAX_DECODE_BYTES || raw.length < DIGEST_BYTES) {
            throw new StateCodec.MalformedEncodingException("bundle length out of range");
        }
        byte[] payload = Arrays.copyOf(raw, raw.length - DIGEST_BYTES);
        byte[] digest = Arrays.copyOfRange(raw, raw.length - DIGEST_BYTES, raw.length);
        if (!Arrays.equals(StateCodec.sha256(payload), digest)) {
            throw new StateCodec.MalformedEncodingException("bundle checksum mismatch");
        }
        StateCodec.Reader r = new StateCodec.Reader(payload);
        byte[] magic = r.raw(MAGIC.length);
        if (!Arrays.equals(magic, MAGIC)) {
            throw new StateCodec.MalformedEncodingException("bundle magic mismatch");
        }
        int version = r.u16();
        if (version != FORMAT_VERSION) {
            throw new StateCodec.MalformedEncodingException("unsupported bundle version "
                    + version);
        }
        String parametersDigest = r.str();
        String chainId = r.str();
        long ruleVersionLong = r.u32();
        if (ruleVersionLong > Integer.MAX_VALUE) {
            throw new StateCodec.MalformedEncodingException("rule version out of range");
        }
        int ruleVersion = (int) ruleVersionLong;
        long moduleCount = r.u32();
        if (moduleCount > MAX_DECODE_MODULES) {
            throw new StateCodec.MalformedEncodingException("module count out of range "
                    + moduleCount);
        }
        List<StoredModule> modules = new ArrayList<>((int) moduleCount);
        for (long i = 0; i < moduleCount; i++) {
            modules.add(decodeModule(r));
        }
        long bodyCount = r.u32();
        if (bodyCount > MAX_DECODE_BODIES) {
            throw new StateCodec.MalformedEncodingException("body count out of range "
                    + bodyCount);
        }
        List<StoredBody> bodies = new ArrayList<>((int) bodyCount);
        for (long i = 0; i < bodyCount; i++) {
            bodies.add(decodeBody(r));
        }
        r.requireFinished();
        return new Decoded(parametersDigest, chainId, ruleVersion, modules, bodies);
    }

    private static StoredModule decodeModule(StateCodec.Reader r) {
        String moduleName = r.str();
        long versionLong = r.u32();
        if (versionLong > Integer.MAX_VALUE) {
            throw new StateCodec.MalformedEncodingException("module version out of range");
        }
        int version = (int) versionLong;
        String leafSetDigest = r.str();
        byte[] root = r.raw(StateTree.HASH_BYTES);
        byte[] manifestRoot = r.raw(StateTree.HASH_BYTES);
        long leafCount = r.u64();
        long chunkCount = r.u64();
        long chunkListLength = r.u32();
        if (chunkListLength > MAX_DECODE_CHUNKS || chunkListLength != chunkCount) {
            throw new StateCodec.MalformedEncodingException("chunk count out of range");
        }
        List<StateTree.Chunk> chunks = new ArrayList<>((int) chunkListLength);
        for (long i = 0; i < chunkListLength; i++) {
            byte[] bytes = r.bytes();
            byte[] chunkHash = r.raw(StateTree.HASH_BYTES);
            byte[] firstKeyHash = r.raw(StateTree.HASH_BYTES);
            byte[] lastKeyHash = r.raw(StateTree.HASH_BYTES);
            long leafCountLong = r.u32();
            if (leafCountLong > Integer.MAX_VALUE) {
                throw new StateCodec.MalformedEncodingException("chunk leaf count out of range");
            }
            chunks.add(new StateTree.Chunk(bytes, chunkHash, firstKeyHash, lastKeyHash,
                    (int) leafCountLong));
        }
        long manifestLength = r.u32();
        if (manifestLength > MAX_DECODE_MANIFESTS || manifestLength != chunkListLength) {
            throw new StateCodec.MalformedEncodingException("manifest count out of range");
        }
        List<StateTree.ManifestEntry> manifests = new ArrayList<>((int) manifestLength);
        for (long i = 0; i < manifestLength; i++) {
            long indexLong = r.u32();
            if (indexLong > Integer.MAX_VALUE) {
                throw new StateCodec.MalformedEncodingException("manifest index out of range");
            }
            byte[] first = r.raw(StateTree.HASH_BYTES);
            byte[] last = r.raw(StateTree.HASH_BYTES);
            long leafCountLong = r.u32();
            long rawBytesLong = r.u32();
            if (leafCountLong > Integer.MAX_VALUE || rawBytesLong > Integer.MAX_VALUE) {
                throw new StateCodec.MalformedEncodingException("manifest sizes out of range");
            }
            byte[] chunkHash = r.raw(StateTree.HASH_BYTES);
            manifests.add(new StateTree.ManifestEntry((int) indexLong, first, last,
                    (int) leafCountLong, (int) rawBytesLong, chunkHash));
        }
        SnapshotBody.Module module = new SnapshotBody.Module(version, root, manifestRoot,
                leafCount, chunkCount);
        ModuleKey key = new ModuleKey(moduleName, version, leafSetDigest);
        return new StoredModule(key, module, chunks, manifests, 0L);
    }

    private static StoredBody decodeBody(StateCodec.Reader r) {
        String parametersDigest = r.str();
        String chainId = r.str();
        long ruleVersionLong = r.u32();
        if (ruleVersionLong > Integer.MAX_VALUE) {
            throw new StateCodec.MalformedEncodingException("body rule version out of range");
        }
        int ruleVersion = (int) ruleVersionLong;
        String checkpoint = r.str();
        long eraId = r.i64();
        String genesisHash = r.str();
        long floorSourceLong = r.u32();
        if (floorSourceLong > Integer.MAX_VALUE) {
            throw new StateCodec.MalformedEncodingException("floor source out of range");
        }
        int floorSource = (int) floorSourceLong;
        long chainlength = r.i64();
        long slot = r.i64();
        long epoch = r.i64();
        byte[] bodyBytes = r.bytes();
        SnapshotBody.Body body;
        try {
            body = SnapshotBody.Body.decode(bodyBytes);
        } catch (RuntimeException e) {
            throw new StateCodec.MalformedEncodingException("malformed snapshot body: "
                    + e.getMessage());
        }
        long moduleRefCount = r.u32();
        if (moduleRefCount > MAX_DECODE_MODULES) {
            throw new StateCodec.MalformedEncodingException("body module count out of range");
        }
        List<ModuleKey> moduleKeys = new ArrayList<>((int) moduleRefCount);
        for (long i = 0; i < moduleRefCount; i++) {
            String moduleName = r.str();
            long versionLong = r.u32();
            if (versionLong > Integer.MAX_VALUE) {
                throw new StateCodec.MalformedEncodingException("module version out of range");
            }
            String leafSetDigest = r.str();
            moduleKeys.add(new ModuleKey(moduleName, (int) versionLong, leafSetDigest));
        }
        SnapshotRootCache.Key key = new SnapshotRootCache.Key(parametersDigest, chainId,
                ruleVersion, checkpoint, eraId, genesisHash, floorSource, chainlength, slot, epoch);
        long bytes = bodyBytes.length + BODY_OVERHEAD_BYTES;
        return new StoredBody(key, body, moduleKeys, bytes);
    }

    // ------------------------------------------------------------------
    // Validation (fail closed)
    // ------------------------------------------------------------------

    private static boolean validateBody(StoredBody sb, Map<ModuleKey, StoredModule> available) {
        try {
            SnapshotBody.Body body = sb.body();
            SnapshotRootCache.Key key = sb.key();
            if (body == null || !SnapshotRootCache.bodyMatchesKey(body, key)) {
                return false;
            }
            if (!Arrays.equals(body.recomputedStateRoot(), body.stateRoot())) {
                return false;
            }
            Map<String, SnapshotBody.Module> bodyModules = new TreeMap<>(body.modules());
            if (bodyModules.size() != sb.moduleKeys().size()) {
                return false;
            }
            Set<String> seen = new LinkedHashSet<>();
            for (ModuleKey mk : sb.moduleKeys()) {
                if (!seen.add(mk.moduleName())) {
                    return false;
                }
                StoredModule sm = available.get(mk);
                if (sm == null || !validateModule(sm)) {
                    return false;
                }
                SnapshotBody.Module bm = bodyModules.get(mk.moduleName());
                if (bm == null || bm.version() != sm.module().version()
                        || !Arrays.equals(bm.root(), sm.module().root())
                        || !Arrays.equals(bm.chunkManifestRoot(), sm.module().chunkManifestRoot())
                        || bm.leafCount() != sm.module().leafCount()
                        || bm.chunkCount() != sm.module().chunkCount()) {
                    return false;
                }
            }
            return seen.equals(bodyModules.keySet());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean validateModule(StoredModule sm) {
        try {
            ModuleKey key = sm.key();
            SnapshotBody.Module module = sm.module();
            if (key.version() != module.version()) {
                return false;
            }
            if (module.root().length != StateTree.HASH_BYTES
                    || module.chunkManifestRoot().length != StateTree.HASH_BYTES) {
                return false;
            }
            List<StateTree.Chunk> chunks = sm.chunks();
            List<StateTree.ManifestEntry> manifests = sm.manifests();
            if (chunks.size() != module.chunkCount() || manifests.size() != chunks.size()) {
                return false;
            }
            String namespace = StateSnapshotBuilder.namespaceForModule(key.moduleName());
            List<byte[]> allRecords = new ArrayList<>();
            long totalLeaves = 0;
            byte[] previousKeyHash = null;
            int previousLeafCount = 0;
            int previousChunkBytes = 0;
            for (int i = 0; i < chunks.size(); i++) {
                StateTree.Chunk chunk = chunks.get(i);
                StateTree.ManifestEntry manifest = manifests.get(i);
                if (manifest.index() != i
                        || manifest.leafCount() != chunk.leafCount()
                        || manifest.rawBytes() != chunk.bytes().length
                        || !Arrays.equals(manifest.chunkHash(), chunk.chunkHash())
                        || !Arrays.equals(manifest.firstKeyHash(), chunk.firstKeyHash())
                        || !Arrays.equals(manifest.lastKeyHash(), chunk.lastKeyHash())) {
                    return false;
                }
                byte[] expectedHash = StateCodec.domainHash("BIGT-CHUNK-V1", chunk.bytes());
                if (!Arrays.equals(expectedHash, chunk.chunkHash())) {
                    return false;
                }
                if (chunk.leafCount() <= 0) {
                    return false;
                }
                List<byte[]> chunkRecords = decodeLeafRecords(chunk.bytes());
                if (chunkRecords.size() != chunk.leafCount()) {
                    return false;
                }
                int firstLeafSize = chunkRecords.get(0).length;
                if (chunk.bytes().length > StateTree.CHUNK_MAX_BYTES && chunkRecords.size() != 1) {
                    return false;
                }
                // Canonical boundary: the previous chunk must not have had room
                // to accept this chunk's first leaf.
                if (previousKeyHash != null && firstLeafSize <= StateTree.CHUNK_MAX_BYTES
                        && previousLeafCount < StateTree.CHUNK_MAX_LEAVES
                        && previousChunkBytes + firstLeafSize <= StateTree.CHUNK_MAX_BYTES) {
                    return false;
                }
                byte[] firstKeyHash = null;
                byte[] lastKeyHash = null;
                for (byte[] record : chunkRecords) {
                    StateTree.LeafRecord lr = StateTree.decodeLeafRecord(record);
                    byte[] kh = StateTree.keyHash(namespace, lr.keyMaterial());
                    if (previousKeyHash != null
                            && StateCodec.compareUnsigned(previousKeyHash, kh) >= 0) {
                        return false;
                    }
                    if (firstKeyHash == null) {
                        firstKeyHash = kh;
                    }
                    lastKeyHash = kh;
                    previousKeyHash = kh;
                    allRecords.add(record);
                }
                if (!Arrays.equals(firstKeyHash, chunk.firstKeyHash())
                        || !Arrays.equals(lastKeyHash, chunk.lastKeyHash())) {
                    return false;
                }
                if (chunkRecords.size() > StateTree.CHUNK_MAX_LEAVES) {
                    return false;
                }
                previousLeafCount = chunkRecords.size();
                previousChunkBytes = chunk.bytes().length;
                totalLeaves += chunkRecords.size();
            }
            if (totalLeaves != module.leafCount()) {
                return false;
            }
            if (!Arrays.equals(module.chunkManifestRoot(),
                    StateTree.chunkManifestRoot(key.moduleName(), manifests))) {
                return false;
            }
            String recomputedDigest = SnapshotRootCache.leafSetDigestFromEncodedRecords(
                    key.moduleName(), key.version(), allRecords);
            return recomputedDigest.equals(key.leafSetDigest());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Parses canonical leaf-record bytes from one chunk in order. */
    private static List<byte[]> decodeLeafRecords(byte[] chunkBytes) {
        StateCodec.Reader r = new StateCodec.Reader(chunkBytes);
        List<byte[]> records = new ArrayList<>();
        while (r.remaining() > 0) {
            long kmLen = r.u32();
            if (kmLen > StateTree.MAX_KEY_MATERIAL_BYTES || kmLen > r.remaining()) {
                throw new StateCodec.MalformedEncodingException("leaf key length out of range");
            }
            byte[] km = r.raw((int) kmLen);
            long valueLen = r.u32();
            if (valueLen > r.remaining()) {
                throw new StateCodec.MalformedEncodingException("leaf value length out of range");
            }
            byte[] value = r.raw((int) valueLen);
            records.add(StateTree.encodeLeafRecord(km, value));
        }
        return records;
    }

    private static StoredModule withBytes(StoredModule sm) {
        long bytes = MODULE_OVERHEAD_BYTES + sm.chunks().size() * MANIFEST_BYTES;
        for (StateTree.Chunk chunk : sm.chunks()) {
            bytes += chunk.bytes().length;
        }
        return new StoredModule(sm.key(), sm.module(), sm.chunks(), sm.manifests(), bytes);
    }

    // ------------------------------------------------------------------
    // Save / mutate
    // ------------------------------------------------------------------

    /**
     * Persists one finalized snapshot body and the module artifacts it
     * references. Called by {@link SnapshotRootCache} only for results that
     * passed the verified finalized computation.
     */
    synchronized void saveBody(SnapshotRootCache.Key key, SnapshotBody.Body body,
            List<StoredModule> moduleRecords) {
        if (key == null || body == null || moduleRecords == null) {
            return;
        }
        if (!SnapshotRootCache.bodyMatchesKey(body, key)) {
            return;
        }
        if (!Arrays.equals(body.recomputedStateRoot(), body.stateRoot())) {
            return;
        }
        List<StoredModule> validated = new ArrayList<>(moduleRecords.size());
        for (StoredModule sm : moduleRecords) {
            if (!validateModule(sm)) {
                return; // never persist a partially valid/inconsistent body
            }
            validated.add(withBytes(sm));
        }
        byte[] bodyBytesEncoded;
        try {
            bodyBytesEncoded = body.encode();
        } catch (RuntimeException e) {
            return;
        }
        long bytes = bodyBytesEncoded.length + BODY_OVERHEAD_BYTES;
        if (bytes > maxBytes) {
            return;
        }
        StoredBody old = bodies.remove(key);
        if (old != null) {
            bodyBytes -= old.bytes();
        }
        List<ModuleKey> refs = new ArrayList<>(validated.size());
        for (StoredModule sm : validated) {
            refs.add(sm.key());
            StoredModule prior = modules.put(sm.key(), sm);
            if (prior != null) {
                moduleBytes -= prior.bytes();
            }
            moduleBytes += sm.bytes();
        }
        bodies.put(key, new StoredBody(key, body, refs, bytes));
        bodyBytes += bytes;
        pruneModules();
        enforceBounds();
        flush();
    }

    synchronized void invalidateAll() {
        if (bodies.isEmpty()) {
            return;
        }
        bodies.clear();
        bodyBytes = 0;
        pruneModules();
        flush();
    }

    synchronized void invalidateCheckpoint(Sha256Hash checkpoint) {
        if (checkpoint == null || bodies.isEmpty()) {
            return;
        }
        String hex = HexFormat.of().formatHex(checkpoint.getBytes());
        boolean changed = false;
        Iterator<Map.Entry<SnapshotRootCache.Key, StoredBody>> it = bodies.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<SnapshotRootCache.Key, StoredBody> e = it.next();
            if (e.getKey().checkpoint().equalsIgnoreCase(hex)) {
                bodyBytes -= e.getValue().bytes();
                it.remove();
                changed = true;
            }
        }
        if (changed) {
            pruneModules();
            flush();
        }
    }

    synchronized void invalidateFromChainlength(long boundary) {
        if (bodies.isEmpty()) {
            return;
        }
        boolean changed = false;
        Iterator<Map.Entry<SnapshotRootCache.Key, StoredBody>> it = bodies.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<SnapshotRootCache.Key, StoredBody> e = it.next();
            long cl = contextChainlength(e.getValue());
            if (cl >= 0 && cl >= boundary) {
                bodyBytes -= e.getValue().bytes();
                it.remove();
                changed = true;
            }
        }
        if (changed) {
            pruneModules();
            flush();
        }
    }

    synchronized void invalidateAtOrBelowChainlength(long boundary) {
        if (bodies.isEmpty()) {
            return;
        }
        boolean changed = false;
        Iterator<Map.Entry<SnapshotRootCache.Key, StoredBody>> it = bodies.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<SnapshotRootCache.Key, StoredBody> e = it.next();
            long cl = contextChainlength(e.getValue());
            if (cl >= 0 && cl <= boundary) {
                bodyBytes -= e.getValue().bytes();
                it.remove();
                changed = true;
            }
        }
        if (changed) {
            pruneModules();
            flush();
        }
    }

    private static long contextChainlength(StoredBody body) {
        long cl = body.body().checkpointChainlength();
        if (cl < 0) {
            return body.key().chainlength();
        }
        return cl;
    }

    /** Returns the validated persisted body for an exact cache key, or null. */
    public synchronized StoredBody findBody(SnapshotRootCache.Key key) {
        if (key == null) {
            return null;
        }
        StoredBody body = bodies.get(key);
        if (body == null) {
            return null;
        }
        if (!validateBody(body, modules)) {
            bodies.remove(key);
            bodyBytes -= body.bytes();
            pruneModules();
            flush();
            return null;
        }
        return body;
    }

    public synchronized int bodyCount() {
        return bodies.size();
    }

    public synchronized int moduleCount() {
        return modules.size();
    }

    public synchronized long storedBytes() {
        return bodyBytes + moduleBytes;
    }

    public long writes() {
        return writes.get();
    }

    public long writeFailures() {
        return writeFailures.get();
    }

    public long restoredModules() {
        return restoredModules.get();
    }

    public long droppedRecords() {
        return droppedRecords.get();
    }

    private void pruneModules() {
        Set<ModuleKey> referenced = new LinkedHashSet<>();
        for (StoredBody body : bodies.values()) {
            referenced.addAll(body.moduleKeys());
        }
        Iterator<Map.Entry<ModuleKey, StoredModule>> it = modules.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<ModuleKey, StoredModule> e = it.next();
            if (!referenced.contains(e.getKey())) {
                moduleBytes -= e.getValue().bytes();
                it.remove();
            }
        }
    }

    /** Returns true when bounds forced an eviction. */
    private boolean enforceBounds() {
        boolean changed = false;
        while (true) {
            pruneModules();
            boolean overCount = bodies.size() > maxEntries;
            boolean overBytes = bodyBytes + moduleBytes > maxBytes;
            boolean overModules = modules.size() > maxModuleArtifacts;
            boolean overModuleBytes = moduleBytes > maxModuleBytes;
            if (!overCount && !overBytes && !overModules && !overModuleBytes) {
                break;
            }
            if (bodies.isEmpty()) {
                if (!modules.isEmpty()) {
                    moduleBytes = 0;
                    modules.clear();
                    changed = true;
                    continue;
                }
                break;
            }
            Iterator<Map.Entry<SnapshotRootCache.Key, StoredBody>> it = bodies.entrySet().iterator();
            Map.Entry<SnapshotRootCache.Key, StoredBody> eldest = it.next();
            bodyBytes -= eldest.getValue().bytes();
            it.remove();
            changed = true;
        }
        if (bodyBytes < 0) {
            bodyBytes = 0;
        }
        if (moduleBytes < 0) {
            moduleBytes = 0;
        }
        return changed;
    }

    // ------------------------------------------------------------------
    // Encoding / flush
    // ------------------------------------------------------------------

    private void flush() {
        byte[] encoded;
        while (true) {
            pruneModules();
            try {
                encoded = encode();
            } catch (RuntimeException e) {
                log.warn("snapshot root cache encode failed; keeping previous bundle: {}",
                        e.toString());
                pendingFlush = true;
                return;
            }
            if (encoded.length <= maxBytes) {
                break;
            }
            if (bodies.isEmpty()) {
                encoded = new byte[0];
                break;
            }
            Iterator<Map.Entry<SnapshotRootCache.Key, StoredBody>> it = bodies.entrySet().iterator();
            Map.Entry<SnapshotRootCache.Key, StoredBody> eldest = it.next();
            bodyBytes -= eldest.getValue().bytes();
            it.remove();
        }
        try {
            store.saveSettingValue(SETTING_NAME, encoded);
            pendingFlush = false;
            writes.incrementAndGet();
        } catch (BlockStoreException | RuntimeException e) {
            writeFailures.incrementAndGet();
            pendingFlush = true;
            log.warn("snapshot root cache persist failed; previous bundle remains: {}",
                    e.toString());
        }
    }

    private void clearPersisted() {
        bodies.clear();
        modules.clear();
        bodyBytes = 0;
        moduleBytes = 0;
        try {
            store.saveSettingValue(SETTING_NAME, new byte[0]);
            writes.incrementAndGet();
        } catch (BlockStoreException | RuntimeException e) {
            writeFailures.incrementAndGet();
            log.warn("snapshot root cache could not clear persisted bundle: {}", e.toString());
        }
    }

    private byte[] encode() {
        StateCodec.Writer w = new StateCodec.Writer();
        w.raw(MAGIC);
        w.u16(FORMAT_VERSION);
        w.str(parametersDigest);
        w.str(chainId);
        w.u32(ruleVersion);
        List<StoredModule> sortedModules = new ArrayList<>(modules.values());
        sortedModules.sort(Comparator
                .comparing((StoredModule m) -> m.key().moduleName())
                .thenComparingInt(m -> m.key().version())
                .thenComparing(m -> m.key().leafSetDigest()));
        w.u32(sortedModules.size());
        for (StoredModule sm : sortedModules) {
            SnapshotBody.Module m = sm.module();
            w.str(sm.key().moduleName()).u32(m.version()).str(sm.key().leafSetDigest())
                    .raw(m.root()).raw(m.chunkManifestRoot())
                    .u64(m.leafCount()).u64(m.chunkCount());
            w.u32(sm.chunks().size());
            for (StateTree.Chunk c : sm.chunks()) {
                w.bytes(c.bytes()).raw(c.chunkHash()).raw(c.firstKeyHash())
                        .raw(c.lastKeyHash()).u32(c.leafCount());
            }
            w.u32(sm.manifests().size());
            for (StateTree.ManifestEntry e : sm.manifests()) {
                w.u32(e.index()).raw(e.firstKeyHash()).raw(e.lastKeyHash())
                        .u32(e.leafCount()).u32(e.rawBytes()).raw(e.chunkHash());
            }
        }
        w.u32(bodies.size());
        for (StoredBody sb : bodies.values()) {
            SnapshotRootCache.Key key = sb.key();
            byte[] bodyBytesEncoded = sb.body().encode();
            w.str(key.parametersDigest()).str(key.chainId()).u32(key.snapshotRuleVersion())
                    .str(key.checkpoint()).i64(key.eraId()).str(key.genesisHash())
                    .u32(key.floorSource()).i64(key.chainlength()).i64(key.slot())
                    .i64(key.epoch()).bytes(bodyBytesEncoded);
            w.u32(sb.moduleKeys().size());
            for (ModuleKey mk : sb.moduleKeys()) {
                w.str(mk.moduleName()).u32(mk.version()).str(mk.leafSetDigest());
            }
        }
        byte[] payload = w.toBytes();
        byte[] digest = StateCodec.sha256(payload);
        byte[] out = new byte[payload.length + digest.length];
        System.arraycopy(payload, 0, out, 0, payload.length);
        System.arraycopy(digest, 0, out, payload.length, digest.length);
        return out;
    }
}
