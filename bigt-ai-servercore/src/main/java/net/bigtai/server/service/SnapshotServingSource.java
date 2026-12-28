package net.bigtai.server.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import net.bigtai.state.CoverageManifest;
import net.bigtai.state.SnapshotBody;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotWireCodec;
import net.bigtai.state.SnapshotWireCodec.Command;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.store.SnapshotComputation;

/**
 * Transport-agnostic server source for a locally verified finalized snapshot
 * at checkpoint C (Phase 3c, A.11/R26).
 *
 * <p>The source owns one immutable snapshot artifact (body, canonical chunks,
 * chunk manifests, module leaf sets, the signed module-selection manifest and
 * the snapshot QC) and answers the A.11 snapshot request frames. It enforces
 * the leaf-chunk (1 MiB normal, 24 MiB single oversize leaf), manifest/proof
 * page (8 MiB normal, 24 MiB + 16 KiB single oversize leaf), absence-request
 * and body/QC caps with the matching {@link SnapshotWireCodec} reject code,
 * and rejects malformed, unknown-module or out-of-range requests.</p>
 */
public final class SnapshotServingSource {

    private final SnapshotBody.Body body;
    private final byte[] bodyBytes;
    private final byte[] moduleSelectionManifest;
    private final byte[] qcBytes;
    private final Map<String, List<StateTree.Chunk>> chunks;
    private final Map<String, List<StateTree.ManifestEntry>> manifests;
    private final Map<String, List<StateTree.Leaf>> sortedLeaves;
    private final Map<String, List<StateTree.Leaf>> manifestLeaves;
    private final byte[] snapshotId;
    private final byte[] snapshotBodyHash;
    private final byte[] snapshotCommitment;

    private SnapshotServingSource(SnapshotBody.Body body,
            Map<String, List<StateTree.Chunk>> chunks,
            Map<String, List<StateTree.ManifestEntry>> manifests,
            Map<String, List<StateTree.Leaf>> leavesByModule, byte[] moduleSelectionManifest,
            byte[] qcBytes) {
        if (body == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "snapshot body is required");
        }
        this.body = body;
        this.bodyBytes = body.encode();
        if (bodyBytes.length > SnapshotConstants.MAX_BODY_BYTES) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP, "snapshot body exceeds "
                    + SnapshotConstants.MAX_BODY_BYTES + " bytes");
        }
        this.moduleSelectionManifest = moduleSelectionManifest == null
                ? new byte[0] : moduleSelectionManifest.clone();
        if (this.moduleSelectionManifest.length > SnapshotConstants.MAX_MODULE_SELECTION_BYTES) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP, "module selection manifest exceeds cap");
        }
        this.qcBytes = qcBytes == null ? null : qcBytes.clone();
        if (this.qcBytes != null && this.qcBytes.length > SnapshotConstants.MAX_QC_BYTES) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP, "snapshot QC exceeds cap");
        }
        this.snapshotBodyHash = body.snapshotBodyHash();
        this.snapshotId = body.snapshotId();
        this.snapshotCommitment = body.snapshotCommitment();

        Map<String, List<StateTree.Chunk>> chunkCopy = new LinkedHashMap<>();
        Map<String, List<StateTree.ManifestEntry>> manifestCopy = new LinkedHashMap<>();
        Map<String, List<StateTree.Leaf>> leafCopy = new LinkedHashMap<>();
        Map<String, List<StateTree.Leaf>> manifestLeafCopy = new LinkedHashMap<>();
        if (chunks == null || manifests == null || leavesByModule == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "snapshot artifact maps are required");
        }
        if (!chunks.keySet().equals(body.modules().keySet())
                || !manifests.keySet().equals(body.modules().keySet())
                || !leavesByModule.keySet().equals(body.modules().keySet())) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED,
                    "snapshot artifact module set disagrees with the body");
        }
        for (Map.Entry<String, SnapshotBody.Module> e : body.modules().entrySet()) {
            String moduleName = e.getKey();
            SnapshotBody.Module module = e.getValue();
            String namespace = StateSnapshotBuilder.namespaceForModule(moduleName);
            List<StateTree.Chunk> moduleChunks = new ArrayList<>(chunks.get(moduleName));
            List<StateTree.ManifestEntry> moduleManifest =
                    new ArrayList<>(manifests.get(moduleName));
            List<StateTree.Leaf> moduleLeaves = new ArrayList<>(leavesByModule.get(moduleName));
            if (moduleChunks.size() != module.chunkCount()) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED, "chunk count mismatch for module "
                        + moduleName);
            }
            if (moduleManifest.size() != module.chunkCount()) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED, "manifest count mismatch for module "
                        + moduleName);
            }
            if (moduleLeaves.size() != module.leafCount()) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED, "leaf count mismatch for module "
                        + moduleName);
            }
            if (module.leafCount() > Integer.MAX_VALUE) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED, "module leafCount too large");
            }
            List<StateTree.Leaf> sorted = new ArrayList<>(moduleLeaves);
            sorted.sort(Comparator.comparing((StateTree.Leaf l) -> l.keyHash(namespace),
                    StateCodec::compareUnsigned));
            byte[] recomputedRoot;
            try {
                recomputedRoot = StateTree.root(namespace, sorted);
            } catch (RuntimeException ex) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED, "module " + moduleName
                        + " leaf set invalid: " + ex.getMessage());
            }
            if (!Arrays.equals(recomputedRoot, module.root())) {
                throw wire(SnapshotWireCodec.CODE_PROOF_MISMATCH, "module " + moduleName
                        + " leaf set does not reproduce the body root");
            }

            List<StateTree.Leaf> chunkLeaves = new ArrayList<>();
            byte[] previousKeyHash = null;
            for (int i = 0; i < moduleManifest.size(); i++) {
                StateTree.ManifestEntry entry = moduleManifest.get(i);
                StateTree.Chunk chunk = moduleChunks.get(i);
                if (entry.index() != i) {
                    throw wire(SnapshotWireCodec.CODE_MALFORMED,
                            "manifest entry index is not contiguous for module " + moduleName);
                }
                if (entry.rawBytes() != chunk.bytes().length
                        || entry.leafCount() != chunk.leafCount()
                        || !Arrays.equals(entry.chunkHash(), chunk.chunkHash())
                        || !Arrays.equals(entry.firstKeyHash(), chunk.firstKeyHash())
                        || !Arrays.equals(entry.lastKeyHash(), chunk.lastKeyHash())) {
                    throw wire(SnapshotWireCodec.CODE_MALFORMED,
                            "manifest entry disagrees with chunk " + i + " for module "
                                    + moduleName);
                }
                if (entry.rawBytes() <= 0 || entry.rawBytes() > StateTree.MAX_CANONICAL_LEAF_BYTES) {
                    throw wire(SnapshotWireCodec.CODE_OVER_CAP, "chunk rawBytes out of cap");
                }
                if (entry.leafCount() <= 0
                        || (entry.rawBytes() <= StateTree.CHUNK_MAX_BYTES
                                && entry.leafCount() > StateTree.CHUNK_MAX_LEAVES)) {
                    throw wire(SnapshotWireCodec.CODE_MALFORMED, "chunk leafCount out of range");
                }
                if (entry.rawBytes() > StateTree.CHUNK_MAX_BYTES && entry.leafCount() != 1) {
                    throw wire(SnapshotWireCodec.CODE_MALFORMED,
                            "oversize chunk must carry exactly one leaf");
                }
                byte[] chunkHash = StateCodec.domainHash("BIGT-CHUNK-V1", chunk.bytes());
                if (!Arrays.equals(chunkHash, chunk.chunkHash())) {
                    throw wire(SnapshotWireCodec.CODE_PROOF_MISMATCH,
                            "chunk hash mismatch at " + i + " for module " + moduleName);
                }
                List<StateTree.Leaf> parsed;
                try {
                    parsed = decodeChunkLeaves(namespace, chunk.bytes(), chunk.leafCount());
                } catch (SnapshotWireCodec.SnapshotWireException ex) {
                    throw wire(SnapshotWireCodec.CODE_MALFORMED, "module " + moduleName
                            + " chunk " + i + " malformed: " + ex.getMessage());
                }
                if (!Arrays.equals(parsed.get(0).keyHash(namespace), entry.firstKeyHash())
                        || !Arrays.equals(parsed.get(parsed.size() - 1).keyHash(namespace),
                                entry.lastKeyHash())) {
                    throw wire(SnapshotWireCodec.CODE_PROOF_MISMATCH,
                            "chunk first/last key hash mismatch for module " + moduleName);
                }
                if (previousKeyHash != null && StateCodec.compareUnsigned(previousKeyHash,
                        entry.firstKeyHash()) >= 0) {
                    throw wire(SnapshotWireCodec.CODE_MALFORMED,
                            "manifest entries are not globally increasing for module " + moduleName);
                }
                previousKeyHash = entry.lastKeyHash();
                chunkLeaves.addAll(parsed);
            }
            if (chunkLeaves.size() != sorted.size()) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED,
                        "chunks and leaf set differ in size for module " + moduleName);
            }
            for (int i = 0; i < sorted.size(); i++) {
                StateTree.Leaf a = sorted.get(i);
                StateTree.Leaf b = chunkLeaves.get(i);
                if (!Arrays.equals(a.keyMaterial(), b.keyMaterial())
                        || !Arrays.equals(a.valueBytes(), b.valueBytes())) {
                    throw wire(SnapshotWireCodec.CODE_PROOF_MISMATCH,
                            "chunks and leaf set disagree at leaf " + i + " for module "
                                    + moduleName);
                }
            }
            if (module.chunkCount() == 0 && module.leafCount() != 0) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED,
                        "empty chunk list with non-zero leafCount for module " + moduleName);
            }
            byte[] manifestRoot;
            try {
                manifestRoot = StateTree.chunkManifestRoot(moduleName, moduleManifest);
            } catch (RuntimeException ex) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED, "module " + moduleName
                        + " manifest root invalid: " + ex.getMessage());
            }
            if (!Arrays.equals(manifestRoot, module.chunkManifestRoot())) {
                throw wire(SnapshotWireCodec.CODE_PROOF_MISMATCH, "module " + moduleName
                        + " manifest does not reproduce chunkManifestRoot");
            }
            chunkCopy.put(moduleName, List.copyOf(moduleChunks));
            manifestCopy.put(moduleName, List.copyOf(moduleManifest));
            leafCopy.put(moduleName, List.copyOf(sorted));
            List<StateTree.Leaf> manifestLeafList = new ArrayList<>(moduleManifest.size());
            String manifestNamespace = "manifest:" + moduleName;
            for (StateTree.ManifestEntry entry : moduleManifest) {
                byte[] keyBytes = new StateCodec.Writer().u32(entry.index()).toBytes();
                manifestLeafList.add(new StateTree.Leaf(
                        StateTree.keyMaterial(manifestNamespace, keyBytes), entry.encode()));
            }
            manifestLeafCopy.put(moduleName, List.copyOf(manifestLeafList));
        }
        if (!Arrays.equals(body.recomputedStateRoot(), body.stateRoot())) {
            throw wire(SnapshotWireCodec.CODE_PROOF_MISMATCH,
                    "body stateRoot does not match its module roots");
        }
        this.chunks = Map.copyOf(chunkCopy);
        this.manifests = Map.copyOf(manifestCopy);
        this.sortedLeaves = Map.copyOf(leafCopy);
        this.manifestLeaves = Map.copyOf(manifestLeafCopy);
    }

    /** Builds a source from a full snapshot computation result. */
    public static SnapshotServingSource fromComputation(SnapshotComputation.Result result,
            byte[] moduleSelectionManifest, byte[] qcBytes) {
        if (result == null || result.body() == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "snapshot computation result is required");
        }
        return fromBuilt(result.body(), result.moduleLeaves(), moduleSelectionManifest, qcBytes);
    }

    /** Builds a source from a built body/chunks/manifests plus the leaf sets. */
    public static SnapshotServingSource fromBuilt(StateSnapshotBuilder.Result built,
            Map<String, List<StateTree.Leaf>> leavesByModule, byte[] moduleSelectionManifest,
            byte[] qcBytes) {
        if (built == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "built snapshot is required");
        }
        return new SnapshotServingSource(built.body(), built.chunks(), built.manifests(),
                leavesByModule, moduleSelectionManifest, qcBytes);
    }

    /**
     * Builds a source from an explicit body, per-module chunks and leaf sets;
     * the chunk manifests are derived from the chunks.
     */
    public static SnapshotServingSource fromExplicit(SnapshotBody.Body body,
            Map<String, List<StateTree.Chunk>> chunksByModule,
            Map<String, List<StateTree.Leaf>> leavesByModule, byte[] moduleSelectionManifest,
            byte[] qcBytes) {
        if (body == null || chunksByModule == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "body and chunks are required");
        }
        Map<String, List<StateTree.ManifestEntry>> manifests = new LinkedHashMap<>();
        for (Map.Entry<String, List<StateTree.Chunk>> e : chunksByModule.entrySet()) {
            List<StateTree.ManifestEntry> entries = new ArrayList<>(e.getValue().size());
            for (int i = 0; i < e.getValue().size(); i++) {
                StateTree.Chunk c = e.getValue().get(i);
                entries.add(new StateTree.ManifestEntry(i, c.firstKeyHash(), c.lastKeyHash(),
                        c.leafCount(), c.bytes().length, c.chunkHash()));
            }
            manifests.put(e.getKey(), entries);
        }
        return new SnapshotServingSource(body, chunksByModule, manifests, leavesByModule,
                moduleSelectionManifest, qcBytes);
    }

    public SnapshotBody.Body body() {
        return body;
    }

    public byte[] snapshotId() {
        return snapshotId.clone();
    }

    public byte[] bodyBytes() {
        return bodyBytes.clone();
    }

    public List<StateTree.Chunk> chunks(String moduleName) {
        List<StateTree.Chunk> out = chunks.get(moduleName);
        return out == null ? List.of() : out;
    }

    public List<StateTree.ManifestEntry> manifests(String moduleName) {
        List<StateTree.ManifestEntry> out = manifests.get(moduleName);
        return out == null ? List.of() : out;
    }

    public List<StateTree.Leaf> sortedLeaves(String moduleName) {
        List<StateTree.Leaf> out = sortedLeaves.get(moduleName);
        return out == null ? List.of() : out;
    }

    // ------------------------------------------------------------------
    // Request handling
    // ------------------------------------------------------------------

    /** Handles one request frame, throwing the A.11 reject code on failure. */
    public SnapshotWireCodec.Frame handle(Command command, SnapshotWireCodec.Frame request) {
        if (command == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "missing snapshot command");
        }
        if (request == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "missing snapshot request frame");
        }
        if (request.frameKind() != SnapshotWireCodec.FRAME_REQUEST) {
            throw wire(SnapshotWireCodec.CODE_UNSUPPORTED_FRAME_KIND,
                    "snapshot server only accepts request frames");
        }
        int cap = SnapshotWireCodec.maxPayloadBytes(command, SnapshotWireCodec.FRAME_REQUEST);
        if (request.payload().length > cap) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP, "request payload exceeds cap " + cap);
        }
        if (command == Command.SNAPREQ) {
            if (!allZero(request.snapshotId())) {
                throw wire(SnapshotWireCodec.CODE_SNAPSHOT_ID,
                        "snapreq frame snapshotId must be ZERO");
            }
        } else if (!Arrays.equals(request.snapshotId(), snapshotId)) {
            throw wire(SnapshotWireCodec.CODE_SNAPSHOT_ID,
                    "request snapshotId does not match the advertised snapshot");
        }
        try {
            return switch (command) {
                case SNAPREQ -> {
                    SnapshotWireCodec.SnapReq req =
                            SnapshotWireCodec.SnapReq.decode(request.payload());
                    yield response(Command.SNAPOFF, request.requestId(), snapshotId,
                            offer(req).encode());
                }
                case SNAPBOD -> {
                    requireEmptyPayload(request.payload(), "snapbod request");
                    yield response(Command.SNAPBOD, request.requestId(), snapshotId,
                            new SnapshotWireCodec.SnapBod(bodyBytes,
                                    moduleSelectionManifest).encode());
                }
                case SNAPMNF -> {
                    SnapshotWireCodec.SnapMnfRequest req =
                            SnapshotWireCodec.SnapMnfRequest.decode(request.payload());
                    yield response(Command.SNAPMNF, request.requestId(), snapshotId,
                            manifestPage(req).encode());
                }
                case SNAPCHNK -> {
                    SnapshotWireCodec.SnapChunkRequest req =
                            SnapshotWireCodec.SnapChunkRequest.decode(request.payload());
                    yield response(Command.SNAPCHNK, request.requestId(), snapshotId,
                            chunkResponse(req).encode());
                }
                case SNAPPRF -> {
                    SnapshotWireCodec.SnapProofRequest req =
                            SnapshotWireCodec.SnapProofRequest.decode(request.payload());
                    yield response(Command.SNAPPRF, request.requestId(), snapshotId,
                            proofPage(req).encode());
                }
                case SNAPABS -> {
                    SnapshotWireCodec.SnapAbsRequest req =
                            SnapshotWireCodec.SnapAbsRequest.decode(request.payload());
                    yield response(Command.SNAPABS, request.requestId(), snapshotId,
                            absenceResponse(req).encode());
                }
                case SNAPQC -> {
                    requireEmptyPayload(request.payload(), "snapqc request");
                    yield response(Command.SNAPQC, request.requestId(), snapshotId,
                            qcResponse().encode());
                }
                default -> throw wire(SnapshotWireCodec.CODE_UNSUPPORTED_FRAME_KIND,
                        "command " + command.wireName + " is not served by SnapshotServingSource");
            };
        } catch (SnapshotWireCodec.SnapshotWireException e) {
            throw e;
        } catch (RuntimeException e) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "malformed snapshot request: "
                    + e.getMessage());
        }
    }

    /** Handles a request and converts any wire rejection into a {@code snaprej} frame. */
    public SnapshotWireCodec.Frame handleOrReject(Command command,
            SnapshotWireCodec.Frame request) {
        try {
            return handle(command, request);
        } catch (SnapshotWireCodec.SnapshotWireException e) {
            long requestId = request == null || request.requestId() == 0
                    ? 1L : request.requestId();
            byte[] respondSnapshotId = request == null
                    ? new byte[32] : request.snapshotId().clone();
            return rejectFrame(requestId, respondSnapshotId, e.code(), e.getMessage());
        }
    }

    /** Builds a {@code snaprej} frame with a truncated detail. */
    public static SnapshotWireCodec.Frame rejectFrame(long requestId, byte[] snapshotId,
            int code, String detail) {
        String safe = detail == null ? "" : detail;
        if (safe.getBytes(StandardCharsets.UTF_8).length > 200) {
            byte[] bytes = safe.getBytes(StandardCharsets.UTF_8);
            safe = new String(bytes, 0, 200, StandardCharsets.UTF_8);
        }
        byte[] payload = new SnapshotWireCodec.SnapRej(code, safe).encode();
        return new SnapshotWireCodec.Frame(Command.SNAPREJ, SnapshotWireCodec.FRAME_REJECT,
                requestId, snapshotId == null ? new byte[32] : snapshotId, payload);
    }

    /** Builds the A.11 {@code snapoff} offer for a {@code snapreq}. */
    public SnapshotWireCodec.SnapOff offer(SnapshotWireCodec.SnapReq req) {
        if (req == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "missing snapreq payload");
        }
        if (req.flags() != 0) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "snapreq flags must be zero");
        }
        if (!body.chainId().equals(req.chainId())
                || body.eraId() != req.eraId()
                || !Arrays.equals(body.genesisHash(), req.genesisHash())
                || body.schemaVersion() != req.schemaVersion()
                || body.ruleVersion() != req.ruleVersion()) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED,
                    "snapreq chain/era/genesis/schema/rule does not match this snapshot");
        }
        if (!Arrays.equals(body.checkpointHash(), req.anchorCheckpointHash())
                || body.checkpointChainlength() != req.anchorChainlength()
                || body.checkpointEpoch() != req.anchorEpoch()) {
            throw wire(SnapshotWireCodec.CODE_SNAPSHOT_ID,
                    "snapreq anchor checkpoint does not match this snapshot");
        }
        long totalLeaves = 0;
        long totalChunks = 0;
        for (SnapshotBody.Module m : body.modules().values()) {
            totalLeaves += m.leafCount();
            totalChunks += m.chunkCount();
        }
        int flags = (qcBytes != null ? SnapshotWireCodec.SnapOff.FLAG_QC_AVAILABLE : 0)
                | SnapshotWireCodec.SnapOff.FLAG_MANIFEST_INDEXED;
        return new SnapshotWireCodec.SnapOff(snapshotBodyHash, snapshotCommitment,
                body.checkpointHash(), body.checkpointChainlength(), body.checkpointSlot(),
                body.checkpointEpoch(), body.schemaVersion(), body.ruleVersion(),
                bodyBytes.length, body.modules().size(), totalLeaves, totalChunks, flags);
    }

    /** Builds the {@code snapbod} response payload. */
    public SnapshotWireCodec.SnapBod bodyResponse() {
        return new SnapshotWireCodec.SnapBod(bodyBytes, moduleSelectionManifest);
    }

    /** Builds one {@code snapmnf} page. */
    public SnapshotWireCodec.SnapMnfResponse manifestPage(SnapshotWireCodec.SnapMnfRequest req) {
        if (req == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "missing snapmnf request");
        }
        if (req.maxEntries() < 1 || req.maxEntries() > 64) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "maxEntries must be 1..64");
        }
        List<StateTree.ManifestEntry> manifest = manifests.get(req.moduleName());
        if (manifest == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED,
                    "unknown module " + req.moduleName());
        }
        if (req.firstIndex() < 0 || req.firstIndex() >= manifest.size()) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED,
                    "manifest firstIndex out of range for module " + req.moduleName());
        }
        String manifestNamespace = "manifest:" + req.moduleName();
        List<StateTree.Leaf> manifestLeafList = manifestLeaves.get(req.moduleName());
        int remaining = manifest.size() - req.firstIndex();
        int count = Math.min(req.maxEntries(), remaining);
        long base = 4L + utf8Length(req.moduleName()) + 4L + 2L;
        long maxPayload = SnapshotConstants.MAX_MANIFEST_BYTES
                - SnapshotWireCodec.HEADER_BYTES;
        long perEntry = 108L + StateTree.DEPTH * StateTree.HASH_BYTES;
        if (base + perEntry > maxPayload) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP,
                    "manifest response cannot fit its first entry within cap");
        }
        long maxByCap = (maxPayload - base) / perEntry;
        if (count > maxByCap) {
            count = (int) maxByCap;
        }
        if (count < 1) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP, "manifest page exceeds cap");
        }
        List<StateTree.ManifestEntry> entries =
                new ArrayList<>(manifest.subList(req.firstIndex(), req.firstIndex() + count));
        List<byte[]> proofs = new ArrayList<>(count);
        for (StateTree.ManifestEntry entry : entries) {
            StateTree.Leaf leaf = manifestLeaf(req.moduleName(), entry);
            byte[] keyHash = leaf.keyHash(manifestNamespace);
            byte[][] siblings = StateTree.proof(manifestNamespace, manifestLeafList, keyHash);
            proofs.add(flattenSiblings(siblings));
        }
        SnapshotWireCodec.SnapMnfResponse response = new SnapshotWireCodec.SnapMnfResponse(
                req.moduleName(), req.firstIndex(), entries, proofs);
        enforcePayloadCap(response.encode(), SnapshotConstants.MAX_MANIFEST_BYTES,
                "snapmnf response");
        return response;
    }

    /** Builds one {@code snapchnk} response. */
    public SnapshotWireCodec.SnapChunkResponse chunkResponse(
            SnapshotWireCodec.SnapChunkRequest req) {
        if (req == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "missing snapchnk request");
        }
        List<StateTree.Chunk> list = chunks.get(req.moduleName());
        if (list == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "unknown module " + req.moduleName());
        }
        if (req.chunkIndex() < 0 || req.chunkIndex() >= list.size()) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "chunkIndex out of range for module "
                    + req.moduleName());
        }
        StateTree.Chunk chunk = list.get(req.chunkIndex());
        if (chunk.bytes().length > StateTree.MAX_CANONICAL_LEAF_BYTES) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP, "chunk exceeds canonical leaf cap");
        }
        if (chunk.bytes().length > StateTree.CHUNK_MAX_BYTES && chunk.leafCount() != 1) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED,
                    "oversize chunk must carry exactly one leaf");
        }
        return new SnapshotWireCodec.SnapChunkResponse(req.moduleName(), req.chunkIndex(),
                chunk.bytes().length, chunk.leafCount(), chunk.chunkHash(), chunk.bytes());
    }

    /** Builds one {@code snapprf} proof page, packing whole leaves up to the cap. */
    public SnapshotWireCodec.SnapProofResponse proofPage(SnapshotWireCodec.SnapProofRequest req) {
        if (req == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "missing snapprf request");
        }
        if (req.maxLeaves() < 1 || req.maxLeaves() > 256) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "maxLeaves must be 1..256");
        }
        List<StateTree.Leaf> leaves = sortedLeaves.get(req.moduleName());
        if (leaves == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "unknown module " + req.moduleName());
        }
        if (req.firstLeafIndex() < 0 || req.firstLeafIndex() >= leaves.size()) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "firstLeafIndex out of range for module "
                    + req.moduleName());
        }
        String namespace = StateSnapshotBuilder.namespaceForModule(req.moduleName());
        long base = 4L + utf8Length(req.moduleName()) + 4L + 2L;
        long maxNormalPayload = SnapshotConstants.MAX_PROOF_BYTES
                - SnapshotWireCodec.HEADER_BYTES;
        long maxSinglePayload = SnapshotConstants.MAX_SINGLE_LEAF_PROOF_BYTES
                - SnapshotWireCodec.HEADER_BYTES;
        StateTree.Leaf first = leaves.get(req.firstLeafIndex());
        long firstRecordBytes = leafRecordSize(first);
        long firstProofBytes = firstRecordBytes + StateTree.DEPTH * StateTree.HASH_BYTES;
        if (firstRecordBytes > StateTree.MAX_CANONICAL_LEAF_BYTES) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP,
                    "leaf exceeds MAX_CANONICAL_LEAF_BYTES");
        }
        boolean singleOversize = firstRecordBytes > SnapshotConstants.MAX_PROOF_BYTES;
        if (singleOversize) {
            if (base + firstProofBytes > maxSinglePayload) {
                throw wire(SnapshotWireCodec.CODE_OVER_CAP,
                        "single oversize leaf proof exceeds maxSingleLeafProofBytes");
            }
            SnapshotWireCodec.ProofLeaf proof = proofLeaf(namespace, leaves, first);
            SnapshotWireCodec.SnapProofResponse response =
                    new SnapshotWireCodec.SnapProofResponse(req.moduleName(),
                            req.firstLeafIndex(), List.of(proof));
            enforcePayloadCap(response.encode(), SnapshotConstants.MAX_SINGLE_LEAF_PROOF_BYTES,
                    "snapprf single-leaf response");
            return response;
        }
        int count = 0;
        long payloadBytes = base;
        int limit = Math.min(req.maxLeaves(), leaves.size() - req.firstLeafIndex());
        while (count < limit) {
            StateTree.Leaf leaf = leaves.get(req.firstLeafIndex() + count);
            if (leaf.keyMaterial().length > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
                throw wire(SnapshotWireCodec.CODE_OVER_CAP, "keyMaterial exceeds 64 KiB");
            }
            long leafBytes = leafRecordSize(leaf) + StateTree.DEPTH * StateTree.HASH_BYTES;
            if (payloadBytes + leafBytes > maxNormalPayload) {
                break;
            }
            payloadBytes += leafBytes;
            count++;
        }
        if (count < 1) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP,
                    "proof response cannot fit its first leaf within cap");
        }
        List<SnapshotWireCodec.ProofLeaf> proofs = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            proofs.add(proofLeaf(namespace, leaves, leaves.get(req.firstLeafIndex() + i)));
        }
        SnapshotWireCodec.SnapProofResponse response = new SnapshotWireCodec.SnapProofResponse(
                req.moduleName(), req.firstLeafIndex(), proofs);
        enforcePayloadCap(response.encode(), SnapshotConstants.MAX_PROOF_BYTES,
                "snapprf response");
        return response;
    }

    /** Builds an absence proof response (rejects when the key is present). */
    public SnapshotWireCodec.SnapAbsResponse absenceResponse(
            SnapshotWireCodec.SnapAbsRequest req) {
        if (req == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "missing snapabs request");
        }
        if (req.keyMaterial() == null
                || req.keyMaterial().length > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP, "keyMaterial exceeds 64 KiB");
        }
        List<StateTree.Leaf> leaves = sortedLeaves.get(req.moduleName());
        if (leaves == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "unknown module " + req.moduleName());
        }
        String namespace = StateSnapshotBuilder.namespaceForModule(req.moduleName());
        byte[] keyHash = StateTree.keyHash(namespace, req.keyMaterial());
        int lo = 0;
        int hi = leaves.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int cmp = StateCodec.compareUnsigned(leaves.get(mid).keyHash(namespace), keyHash);
            if (cmp == 0) {
                throw wire(SnapshotWireCodec.CODE_PROOF_MISMATCH,
                        "absent request key is present in module " + req.moduleName());
            }
            if (cmp < 0) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        byte[][] siblings = StateTree.proof(namespace, leaves, keyHash);
        byte[] moduleRoot = body.modules().get(req.moduleName()).root();
        if (!verifyAbsenceProof(moduleRoot, keyHash, siblings)) {
            throw wire(SnapshotWireCodec.CODE_PROOF_MISMATCH,
                    "failed to construct absence proof for module " + req.moduleName());
        }
        SnapshotWireCodec.SnapAbsResponse response = new SnapshotWireCodec.SnapAbsResponse(
                req.moduleName(), req.keyMaterial(), flattenSiblings(siblings),
                SnapshotWireCodec.SnapAbsResponse.TERMINAL_EMPTY);
        enforcePayloadCap(response.encode(), SnapshotConstants.MAX_PROOF_BYTES,
                "snapabs response");
        return response;
    }

    /** Builds the {@code snapqc} response. */
    public SnapshotWireCodec.SnapQcResponse qcResponse() {
        if (qcBytes == null) {
            throw wire(SnapshotWireCodec.CODE_UNAVAILABLE,
                    "snapshot QC is not available from this source");
        }
        SnapshotWireCodec.SnapQcResponse response =
                new SnapshotWireCodec.SnapQcResponse(qcBytes);
        enforcePayloadCap(response.encode(), SnapshotConstants.MAX_QC_BYTES, "snapqc response");
        return response;
    }

    // ------------------------------------------------------------------
    // Shared chunk/key material helpers
    // ------------------------------------------------------------------

    /** Decodes concatenated canonical leaf records in one chunk. */
    public static List<StateTree.Leaf> decodeChunkLeaves(String namespace, byte[] chunkBytes,
            int expectedLeafCount) {
        if (namespace == null || chunkBytes == null || expectedLeafCount < 0) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "invalid chunk decode arguments");
        }
        StateCodec.Reader reader = new StateCodec.Reader(chunkBytes);
        List<StateTree.Leaf> out = new ArrayList<>(Math.min(expectedLeafCount, 4096));
        byte[] previousKeyHash = null;
        for (int i = 0; i < expectedLeafCount; i++) {
            long keyMaterialLen = reader.u32();
            if (keyMaterialLen > SnapshotConstants.MAX_KEY_MATERIAL_BYTES
                    || keyMaterialLen > reader.remaining()) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED,
                        "chunk keyMaterialLen out of range");
            }
            byte[] keyMaterial = reader.raw((int) keyMaterialLen);
            long valueLen = reader.u32();
            if (valueLen > reader.remaining()) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED, "chunk valueLen exceeds payload");
            }
            long recordBytes = 8L + keyMaterialLen + valueLen;
            if (recordBytes > StateTree.MAX_CANONICAL_LEAF_BYTES) {
                throw wire(SnapshotWireCodec.CODE_OVER_CAP,
                        "leaf record exceeds MAX_CANONICAL_LEAF_BYTES");
            }
            byte[] valueBytes = reader.raw((int) valueLen);
            StateTree.Leaf leaf = new StateTree.Leaf(keyMaterial, valueBytes);
            byte[] keyHash = leaf.keyHash(namespace);
            if (previousKeyHash != null
                    && StateCodec.compareUnsigned(previousKeyHash, keyHash) >= 0) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED,
                        "chunk leaves are not strictly ascending by keyHash");
            }
            previousKeyHash = keyHash;
            out.add(leaf);
        }
        reader.requireFinished();
        return out;
    }

    /** Decoded R19 key material: domain tag plus key bytes. */
    public record KeyMaterialParts(String domainTag, byte[] keyBytes) {
        public KeyMaterialParts {
            keyBytes = keyBytes.clone();
        }
    }

    /** Splits a canonical keyMaterial into its domain tag and key bytes. */
    public static KeyMaterialParts splitKeyMaterial(byte[] keyMaterial) {
        if (keyMaterial == null) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "missing keyMaterial");
        }
        if (keyMaterial.length > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP, "keyMaterial exceeds 64 KiB");
        }
        StateCodec.Reader reader = new StateCodec.Reader(keyMaterial);
        int tagLen = reader.u16();
        if (tagLen <= 0 || tagLen > reader.remaining()) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "invalid keyMaterial domain tag length");
        }
        String tag = new String(reader.raw(tagLen), StandardCharsets.UTF_8);
        byte[] keyBytes = reader.raw(reader.remaining());
        return new KeyMaterialParts(tag, keyBytes);
    }

    /** Unflattens 256 * 32 proof sibling bytes into per-bit sibling arrays. */
    public static byte[][] unflattenSiblings(byte[] flattened) {
        if (flattened == null || flattened.length != StateTree.DEPTH * StateTree.HASH_BYTES) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "proof must carry 256 siblings");
        }
        byte[][] out = new byte[StateTree.DEPTH][];
        for (int i = 0; i < StateTree.DEPTH; i++) {
            out[i] = Arrays.copyOfRange(flattened, i * StateTree.HASH_BYTES,
                    (i + 1) * StateTree.HASH_BYTES);
        }
        return out;
    }

    /**
     * Verifies a 256-level SMT absence proof against {@code root}. An absent
     * path starts from the empty subtree ({@code ZERO_32}) and stays empty
     * while both the path node and its sibling are empty; once a non-empty
     * sibling is seen, every level up to the root is hashed exactly like the
     * canonical SMT parent computation.
     */
    public static boolean verifyAbsenceProof(byte[] root, byte[] keyHash,
            byte[][] siblings) {
        return StateTree.verifyAbsence(root, keyHash, siblings);
    }

    /** Flattens per-bit 256-byte-child sibling arrays into 8192 bytes. */
    public static byte[] flattenSiblings(byte[][] siblings) {
        if (siblings == null || siblings.length != StateTree.DEPTH) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, "proof must carry 256 siblings");
        }
        byte[] out = new byte[StateTree.DEPTH * StateTree.HASH_BYTES];
        for (int i = 0; i < StateTree.DEPTH; i++) {
            byte[] s = siblings[i];
            if (s == null || s.length != StateTree.HASH_BYTES) {
                throw wire(SnapshotWireCodec.CODE_MALFORMED, "bad proof sibling at " + i);
            }
            System.arraycopy(s, 0, out, i * StateTree.HASH_BYTES, StateTree.HASH_BYTES);
        }
        return out;
    }

    private static SnapshotWireCodec.ProofLeaf proofLeaf(String namespace,
            List<StateTree.Leaf> leaves, StateTree.Leaf leaf) {
        if (leaf.keyMaterial().length > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP, "keyMaterial exceeds 64 KiB");
        }
        byte[] keyHash = leaf.keyHash(namespace);
        byte[][] siblings = StateTree.proof(namespace, leaves, keyHash);
        return new SnapshotWireCodec.ProofLeaf(leaf.keyMaterial(), leaf.valueBytes(),
                flattenSiblings(siblings));
    }

    private static StateTree.Leaf manifestLeaf(String moduleName, StateTree.ManifestEntry entry) {
        String tag = "manifest:" + moduleName;
        byte[] keyBytes = new StateCodec.Writer().u32(entry.index()).toBytes();
        return new StateTree.Leaf(StateTree.keyMaterial(tag, keyBytes), entry.encode());
    }

    private static long leafRecordSize(StateTree.Leaf leaf) {
        return 8L + leaf.keyMaterial().length + leaf.valueBytes().length;
    }

    private static void enforcePayloadCap(byte[] encodedPayload, long frameCap, String what) {
        if (encodedPayload.length > frameCap - SnapshotWireCodec.HEADER_BYTES) {
            throw wire(SnapshotWireCodec.CODE_OVER_CAP, what + " exceeds cap " + frameCap);
        }
    }

    private static int utf8Length(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static boolean allZero(byte[] bytes) {
        if (bytes == null) {
            return true;
        }
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static void requireEmptyPayload(byte[] payload, String what) {
        if (payload.length != 0) {
            throw wire(SnapshotWireCodec.CODE_MALFORMED, what + " payload must be empty");
        }
    }

    private static SnapshotWireCodec.Frame response(Command command, long requestId,
            byte[] responseSnapshotId, byte[] payload) {
        return new SnapshotWireCodec.Frame(command, SnapshotWireCodec.FRAME_RESPONSE,
                requestId, responseSnapshotId, payload);
    }

    private static SnapshotWireCodec.SnapshotWireException wire(int code, String message) {
        return new SnapshotWireCodec.SnapshotWireException(code, message);
    }
}
