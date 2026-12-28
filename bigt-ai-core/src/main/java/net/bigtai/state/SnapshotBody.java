package net.bigtai.state;

import java.util.ArrayList;
import java.util.List;

/**
 * Canonical FSS body (plan §4 field table) excluding the quorum certificate.
 * The body binds chain identity, checkpoint fields, {@code schemaVersion},
 * {@code ruleVersion}, {@code stateCoverageDigest}, the ordered modules map
 * and {@code stateRoot}. Its hash is the input of {@code snapshotCommitment}
 * and {@code snapshotId} (R13).
 */
public final class SnapshotBody {

    public static final int VERSION = 1;

    public record Module(int version, byte[] root, byte[] chunkManifestRoot, long leafCount,
            long chunkCount) {
        public Module {
            root = root.clone();
            chunkManifestRoot = chunkManifestRoot.clone();
        }
    }

    public record Body(int version, int schemaVersion, int ruleVersion, String chainId, long eraId,
            byte[] parentEraHash, byte[] genesisHash, byte[] checkpointHash,
            long checkpointChainlength, long checkpointSlot, long checkpointEpoch,
            byte[] parametersDigest, byte[] stateRoot, byte[] stateCoverageDigest,
            java.util.Map<String, Module> modules) {
        public Body {
            parentEraHash = parentEraHash.clone();
            genesisHash = genesisHash.clone();
            checkpointHash = checkpointHash.clone();
            parametersDigest = parametersDigest.clone();
            stateRoot = stateRoot.clone();
            stateCoverageDigest = stateCoverageDigest.clone();
            modules = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(modules));
        }

        public byte[] encode() {
            StateCodec.Writer w = new StateCodec.Writer();
            w.u16(version).u32(schemaVersion).u32(ruleVersion).str(chainId).u64(eraId)
                    .raw(parentEraHash).raw(genesisHash).raw(checkpointHash)
                    .i64(checkpointChainlength).i64(checkpointSlot).i64(checkpointEpoch)
                    .raw(parametersDigest).raw(stateRoot).raw(stateCoverageDigest)
                    .u32(modules.size());
            for (java.util.Map.Entry<String, Module> e : modules.entrySet()) {
                Module m = e.getValue();
                w.str(e.getKey()).u32(m.version()).raw(m.root())
                        .raw(m.chunkManifestRoot()).u64(m.leafCount()).u64(m.chunkCount());
            }
            return w.toBytes();
        }

        public static Body decode(byte[] bytes) {
            StateCodec.Reader r = new StateCodec.Reader(bytes);
            int version = r.u16();
            if (version != VERSION) {
                throw new StateCodec.MalformedEncodingException("unsupported snapshot body version "
                        + version);
            }
            int schemaVersion = (int) r.u32();
            int ruleVersion = (int) r.u32();
            String chainId = r.str();
            long eraId = r.u64();
            byte[] parentEraHash = r.raw(32);
            byte[] genesisHash = r.raw(32);
            byte[] checkpointHash = r.raw(32);
            long cl = r.i64();
            long slot = r.i64();
            long epoch = r.i64();
            byte[] parametersDigest = r.raw(32);
            byte[] stateRoot = r.raw(32);
            byte[] coverageDigest = r.raw(32);
            long moduleCount = r.u32();
            if (moduleCount > 1024) {
                throw new StateCodec.MalformedEncodingException("module count out of range "
                        + moduleCount);
            }
            java.util.Map<String, Module> modules = new java.util.TreeMap<>();
            for (long i = 0; i < moduleCount; i++) {
                String name = r.str();
                Module m = new Module((int) r.u32(), r.raw(32), r.raw(32), r.u64(), r.u64());
                if (modules.put(name, m) != null) {
                    throw new StateCodec.MalformedEncodingException("duplicate module " + name);
                }
            }
            r.requireFinished();
            return new Body(version, schemaVersion, ruleVersion, chainId, eraId, parentEraHash,
                    genesisHash, checkpointHash, cl, slot, epoch, parametersDigest, stateRoot,
                    coverageDigest, modules);
        }

        public byte[] snapshotBodyHash() {
            return SnapshotVoteCodec.snapshotBodyHash(encode());
        }

        public byte[] snapshotCommitment() {
            return SnapshotVoteCodec.snapshotCommitment(snapshotBodyHash());
        }

        public byte[] snapshotId() {
            return SnapshotVoteCodec.snapshotId(snapshotBodyHash());
        }

        /** Recomputes the state root over the body's module roots (A.10). */
        public byte[] recomputedStateRoot() {
            java.util.Map<String, byte[]> roots = new java.util.TreeMap<>();
            for (java.util.Map.Entry<String, Module> e : modules.entrySet()) {
                roots.put(e.getKey(), e.getValue().root());
            }
            return StateTree.stateRoot(roots);
        }

        public List<String> moduleNames() {
            return new ArrayList<>(modules.keySet());
        }
    }

    private SnapshotBody() {
    }
}
