package net.bigtai.state;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Deterministic FSS construction from per-module state leaves: module SMT
 * roots, deterministic chunks, per-module chunk manifests and their roots,
 * {@code stateRoot} and the canonical {@link SnapshotBody} (plan §4.2/R13/
 * A.10/A.11).
 */
public final class StateSnapshotBuilder {

    private static final java.util.Set<String> PLAIN_NAMESPACES = java.util.Set.of(
            "core", "bridge", "token", "stake", "lookback", "validator");

    private final String chainId;
    private final long eraId;
    private final byte[] genesisHash;
    private final byte[] checkpointHash;
    private final long checkpointChainlength;
    private final long checkpointSlot;
    private final long checkpointEpoch;
    private final byte[] parametersDigest;
    private final int ruleVersion;
    private final CoverageManifest coverage;
    private final Map<String, ModuleInput> modules = new TreeMap<>();

    private record ModuleInput(int version, List<StateTree.Leaf> leaves) {
    }

    /** Built artifact: body plus the chunks and manifests needed to serve it. */
    public record Result(SnapshotBody.Body body, Map<String, List<StateTree.Chunk>> chunks,
            Map<String, List<StateTree.ManifestEntry>> manifests) {
        public Result {
            chunks = Collections.unmodifiableMap(chunks);
            manifests = Collections.unmodifiableMap(manifests);
        }
    }

    public StateSnapshotBuilder(String chainId, long eraId, byte[] genesisHash,
            byte[] checkpointHash, long checkpointChainlength, long checkpointSlot,
            long checkpointEpoch, byte[] parametersDigest, int ruleVersion,
            CoverageManifest coverage) {
        this.chainId = chainId;
        this.eraId = eraId;
        this.genesisHash = genesisHash.clone();
        this.checkpointHash = checkpointHash.clone();
        this.checkpointChainlength = checkpointChainlength;
        this.checkpointSlot = checkpointSlot;
        this.checkpointEpoch = checkpointEpoch;
        this.parametersDigest = parametersDigest.clone();
        this.ruleVersion = ruleVersion;
        this.coverage = coverage;
    }

    /** The leaf namespace of a module (A.10): core/bridge/token/stake/lookback/validator or module:name. */
    public static String namespaceForModule(String moduleName) {
        return PLAIN_NAMESPACES.contains(moduleName) ? moduleName : "module:" + moduleName;
    }

    public StateSnapshotBuilder addModule(String moduleName, int version,
            List<StateTree.Leaf> leaves) {
        if (moduleName == null || moduleName.isEmpty() || modules.containsKey(moduleName)) {
            throw new StateCodec.MalformedEncodingException("invalid or duplicate module "
                    + moduleName);
        }
        if (version < 1) {
            throw new StateCodec.MalformedEncodingException("module version must be >= 1");
        }
        Integer expected = coverage.moduleVersions().get(moduleName);
        if (expected != null && expected != version) {
            throw new StateCodec.MalformedEncodingException("module " + moduleName + " version "
                    + version + " != coverage moduleVersion " + expected);
        }
        modules.put(moduleName, new ModuleInput(version,
                leaves == null ? List.of() : List.copyOf(leaves)));
        return this;
    }

    public Result build() {
        Map<String, SnapshotBody.Module> bodyModules = new TreeMap<>();
        Map<String, List<StateTree.Chunk>> allChunks = new LinkedHashMap<>();
        Map<String, List<StateTree.ManifestEntry>> allManifests = new LinkedHashMap<>();
        Map<String, byte[]> moduleRoots = new TreeMap<>();
        for (Map.Entry<String, ModuleInput> e : modules.entrySet()) {
            String name = e.getKey();
            String namespace = namespaceForModule(name);
            List<StateTree.Leaf> leaves = e.getValue().leaves();
            byte[] root = StateTree.root(namespace, leaves);
            List<StateTree.Chunk> chunks = StateTree.chunk(namespace, leaves);
            List<StateTree.ManifestEntry> manifest = new ArrayList<>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                StateTree.Chunk c = chunks.get(i);
                manifest.add(new StateTree.ManifestEntry(i, c.firstKeyHash(), c.lastKeyHash(),
                        c.leafCount(), c.bytes().length, c.chunkHash()));
            }
            byte[] manifestRoot = StateTree.chunkManifestRoot(name, manifest);
            bodyModules.put(name, new SnapshotBody.Module(e.getValue().version(), root,
                    manifestRoot, leaves.size(), chunks.size()));
            moduleRoots.put(name, root);
            allChunks.put(name, chunks);
            allManifests.put(name, manifest);
        }
        byte[] stateRoot = StateTree.stateRoot(moduleRoots);
        SnapshotBody.Body body = new SnapshotBody.Body(SnapshotBody.VERSION,
                coverage.schemaVersion(), ruleVersion, chainId, eraId, new byte[32], genesisHash,
                checkpointHash, checkpointChainlength, checkpointSlot, checkpointEpoch,
                parametersDigest, stateRoot, coverage.stateCoverageDigest(), bodyModules);
        return new Result(body, allChunks, allManifests);
    }
}
