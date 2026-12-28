package net.bigtai.state;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A.11/R26 snapshot wire catalogue, common frame header and control-message
 * caps. Every payload is framed by the existing P2P codec; this class owns the
 * snapshot payload bytes and rejects an over-cap, malformed or wrong-frame
 * message with the A.11 reject codes before any write.
 */
public final class SnapshotWireCodec {

    public static final int VERSION = 1;
    public static final int HEADER_BYTES = 39;

    public static final int FRAME_REQUEST = 1;
    public static final int FRAME_RESPONSE = 2;
    public static final int FRAME_REJECT = 3;

    public static final int CODE_VERSION = 1;
    public static final int CODE_SNAPSHOT_ID = 2;
    public static final int CODE_OVER_CAP = 3;
    public static final int CODE_MALFORMED = 4;
    public static final int CODE_UNAVAILABLE = 5;
    public static final int CODE_RATE_LIMITED = 6;
    public static final int CODE_PROOF_MISMATCH = 7;
    public static final int CODE_CONFLICT = 8;
    public static final int CODE_VOTE_CONFLICT = 9;
    public static final int CODE_UNSUPPORTED_FRAME_KIND = 10;

    /** Snapshot P2P command names (lowercase ASCII, <= 12 bytes). */
    public enum Command {
        SNAPREQ("snapreq"), SNAPOFF("snapoff"), SNAPBOD("snapbod"), SNAPMNF("snapmnf"),
        SNAPCHNK("snapchnk"), SNAPPRF("snapprf"), SNAPABS("snapabs"), SNAPQC("snapqc"),
        SNAPVOTE("snapvote"), SNAPREJ("snaprej");

        public final String wireName;

        Command(String wireName) {
            this.wireName = wireName;
        }

        public static Command fromWireName(String name) {
            for (Command c : values()) {
                if (c.wireName.equals(name)) {
                    return c;
                }
            }
            return null;
        }
    }

    private SnapshotWireCodec() {
    }

    /** A frame-level rejection carrying the A.11 code. */
    public static final class SnapshotWireException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int code;

        public SnapshotWireException(int code, String message) {
            super(message);
            this.code = code;
        }

        public int code() {
            return code;
        }
    }

    /** A parsed or to-be-encoded snapshot message frame. */
    public record Frame(Command command, int frameKind, long requestId, byte[] snapshotId,
            byte[] payload) {
        public Frame {
            snapshotId = snapshotId == null ? new byte[32] : snapshotId.clone();
            payload = payload == null ? new byte[0] : payload.clone();
        }

        public byte[] encode() {
            requireLegalFrame(command, frameKind);
            if (requestId == 0 || requestId > 0xFFFFFFFFL) {
                throw new SnapshotWireException(CODE_MALFORMED, "requestId must be nonzero");
            }
            if (snapshotId.length != 32) {
                throw new SnapshotWireException(CODE_MALFORMED, "snapshotId must be 32 bytes");
            }
            int cap = maxPayloadBytes(command, frameKind);
            if (payload.length > cap) {
                throw new SnapshotWireException(CODE_OVER_CAP, command.wireName + " payload "
                        + payload.length + " exceeds cap " + cap);
            }
            StateCodec.Writer w = new StateCodec.Writer();
            w.u16(VERSION).u8(frameKind).u32(requestId).raw(snapshotId).raw(payload);
            return w.toBytes();
        }

        public static Frame decode(byte[] bytes) {
            StateCodec.Reader r = new StateCodec.Reader(bytes);
            int version = r.u16();
            if (version != VERSION) {
                throw new SnapshotWireException(CODE_VERSION, "unsupported snapshot frame version "
                        + version);
            }
            int kind = r.u8();
            if (kind != FRAME_REQUEST && kind != FRAME_RESPONSE && kind != FRAME_REJECT) {
                throw new SnapshotWireException(CODE_UNSUPPORTED_FRAME_KIND,
                        "unsupported frameKind " + kind);
            }
            long requestId = r.u32();
            if (requestId == 0) {
                throw new SnapshotWireException(CODE_MALFORMED, "requestId must be nonzero");
            }
            byte[] snapshotId = r.raw(32);
            byte[] payload = r.raw(r.remaining());
            return new Frame(null, kind, requestId, snapshotId, payload);
        }
    }

    private static void requireLegalFrame(Command command, int frameKind) {
        if (command == null) {
            throw new SnapshotWireException(CODE_MALFORMED, "missing command");
        }
        if (command == Command.SNAPREJ) {
            if (frameKind != FRAME_REJECT) {
                throw new SnapshotWireException(CODE_UNSUPPORTED_FRAME_KIND,
                        "snaprej must be frameKind 3");
            }
            return;
        }
        if (frameKind == FRAME_REJECT) {
            throw new SnapshotWireException(CODE_UNSUPPORTED_FRAME_KIND,
                    "only snaprej may use frameKind 3");
        }
        boolean request = switch (command) {
            case SNAPREQ, SNAPBOD, SNAPMNF, SNAPCHNK, SNAPPRF, SNAPABS, SNAPQC, SNAPVOTE -> true;
            case SNAPOFF -> false;
            default -> false;
        };
        boolean response = switch (command) {
            case SNAPOFF, SNAPBOD, SNAPMNF, SNAPCHNK, SNAPPRF, SNAPABS, SNAPQC, SNAPREQ,
                    SNAPVOTE -> true;
            default -> false;
        };
        // Snapreq has no RESPONSE form; snapoff has no REQUEST form.
        if (command == Command.SNAPREQ && frameKind != FRAME_REQUEST) {
            throw new SnapshotWireException(CODE_UNSUPPORTED_FRAME_KIND,
                    "snapreq has no RESPONSE form");
        }
        if (command == Command.SNAPOFF && frameKind != FRAME_RESPONSE) {
            throw new SnapshotWireException(CODE_UNSUPPORTED_FRAME_KIND,
                    "snapoff has no REQUEST form");
        }
        if (command != Command.SNAPREQ && command != Command.SNAPOFF) {
            if (frameKind == FRAME_REQUEST && !request) {
                throw new SnapshotWireException(CODE_UNSUPPORTED_FRAME_KIND, "no request form");
            }
            if (frameKind == FRAME_RESPONSE && !response) {
                throw new SnapshotWireException(CODE_UNSUPPORTED_FRAME_KIND, "no response form");
            }
        }
    }

    /** Maximum payload bytes for a command/frame form (A.11/R26 caps). */
    public static int maxPayloadBytes(Command command, int frameKind) {
        if (command == Command.SNAPREJ) {
            return SnapshotConstants.MAX_REJECT_BYTES - HEADER_BYTES;
        }
        return switch (command) {
            case SNAPREQ -> SnapshotConstants.MAX_REQUEST_BYTES - HEADER_BYTES;
            case SNAPOFF -> SnapshotConstants.MAX_OFF_BYTES - HEADER_BYTES;
            case SNAPBOD -> frameKind == FRAME_REQUEST
                    ? SnapshotConstants.MAX_REQUEST_BYTES - HEADER_BYTES
                    : SnapshotConstants.MAX_BODY_MESSAGE_BYTES - HEADER_BYTES;
            case SNAPMNF -> frameKind == FRAME_REQUEST
                    ? SnapshotConstants.MAX_REQUEST_BYTES - HEADER_BYTES
                    : (int) SnapshotConstants.MAX_MANIFEST_BYTES - HEADER_BYTES;
            case SNAPCHNK -> frameKind == FRAME_REQUEST
                    ? SnapshotConstants.MAX_REQUEST_BYTES - HEADER_BYTES
                    : SnapshotConstants.MAX_CHUNK_MESSAGE_BYTES - HEADER_BYTES;
            case SNAPPRF -> frameKind == FRAME_REQUEST
                    ? SnapshotConstants.MAX_REQUEST_BYTES - HEADER_BYTES
                    : SnapshotConstants.MAX_SINGLE_LEAF_PROOF_BYTES - HEADER_BYTES;
            case SNAPABS -> frameKind == FRAME_REQUEST
                    ? SnapshotConstants.MAX_ABS_REQUEST_BYTES - HEADER_BYTES
                    : (int) SnapshotConstants.MAX_PROOF_BYTES - HEADER_BYTES;
            case SNAPQC -> frameKind == FRAME_REQUEST
                    ? SnapshotConstants.MAX_REQUEST_BYTES - HEADER_BYTES
                    : (int) SnapshotConstants.MAX_QC_BYTES - HEADER_BYTES;
            case SNAPVOTE -> frameKind == FRAME_REQUEST
                    ? SnapshotConstants.MAX_VOTE_BYTES - HEADER_BYTES
                    : 64;
            default -> SnapshotConstants.MAX_REQUEST_BYTES;
        };
    }

    /** {@code snapreq} request payload. */
    public record SnapReq(String chainId, long eraId, byte[] genesisHash,
            byte[] anchorCheckpointHash, long anchorChainlength, long anchorEpoch,
            int schemaVersion, int ruleVersion, int flags) {
        public byte[] encode() {
            return new StateCodec.Writer().str(chainId).u64(eraId).raw(genesisHash)
                    .raw(anchorCheckpointHash).i64(anchorChainlength).i64(anchorEpoch)
                    .u32(schemaVersion).u32(ruleVersion).u16(flags).toBytes();
        }

        public static SnapReq decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            SnapReq req = new SnapReq(r.str(), r.u64(), r.raw(32), r.raw(32), r.i64(), r.i64(),
                    (int) r.u32(), (int) r.u32(), r.u16());
            r.requireFinished();
            return req;
        }
    }

    /** {@code snapoff} response payload. */
    public record SnapOff(byte[] snapshotBodyHash, byte[] snapshotCommitment,
            byte[] checkpointHash, long checkpointChainlength, long checkpointSlot,
            long checkpointEpoch, int schemaVersion, int ruleVersion, int bodyLen,
            int moduleCount, long totalLeaves, long chunkCount, int flags) {
        public static final int FLAG_QC_AVAILABLE = 1;
        public static final int FLAG_MANIFEST_INDEXED = 2;

        public byte[] encode() {
            return new StateCodec.Writer().raw(snapshotBodyHash).raw(snapshotCommitment)
                    .raw(checkpointHash).i64(checkpointChainlength).i64(checkpointSlot)
                    .i64(checkpointEpoch).u32(schemaVersion).u32(ruleVersion).u32(bodyLen)
                    .u32(moduleCount).u64(totalLeaves).u64(chunkCount).u32(flags).toBytes();
        }

        public static SnapOff decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            SnapOff off = new SnapOff(r.raw(32), r.raw(32), r.raw(32), r.i64(), r.i64(), r.i64(),
                    (int) r.u32(), (int) r.u32(), (int) r.u32(), (int) r.u32(), r.u64(), r.u64(),
                    (int) r.u32());
            r.requireFinished();
            return off;
        }
    }

    /** {@code snapbod} request (empty) and response payload. */
    public record SnapBod(byte[] body, byte[] moduleSelectionManifest) {
        public byte[] encode() {
            if (body.length > SnapshotConstants.MAX_BODY_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "bodyLen exceeds cap");
            }
            if (moduleSelectionManifest.length > SnapshotConstants.MAX_MODULE_SELECTION_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "manifestLen exceeds cap");
            }
            return new StateCodec.Writer().u32(body.length).raw(body)
                    .u32(moduleSelectionManifest.length).raw(moduleSelectionManifest).toBytes();
        }

        public static SnapBod decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            long bodyLen = r.u32();
            if (bodyLen > SnapshotConstants.MAX_BODY_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "bodyLen exceeds cap");
            }
            byte[] body = r.raw((int) bodyLen);
            long manifestLen = r.u32();
            if (manifestLen > SnapshotConstants.MAX_MODULE_SELECTION_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "manifestLen exceeds cap");
            }
            byte[] manifest = r.raw((int) manifestLen);
            r.requireFinished();
            return new SnapBod(body, manifest);
        }
    }

    /** {@code snapmnf} request payload. */
    public record SnapMnfRequest(String moduleName, int firstIndex, int maxEntries) {
        public byte[] encode() {
            if (maxEntries < 1 || maxEntries > 64) {
                throw new SnapshotWireException(CODE_MALFORMED, "maxEntries must be 1..64");
            }
            return new StateCodec.Writer().str(moduleName).u32(firstIndex).u16(maxEntries).toBytes();
        }

        public static SnapMnfRequest decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            SnapMnfRequest req = new SnapMnfRequest(r.str(), (int) r.u32(), r.u16());
            r.requireFinished();
            if (req.maxEntries < 1 || req.maxEntries > 64) {
                throw new SnapshotWireException(CODE_MALFORMED, "maxEntries must be 1..64");
            }
            return req;
        }
    }

    /** {@code snapmnf} response payload with per-entry inclusion proofs. */
    public record SnapMnfResponse(String moduleName, int firstIndex,
            List<StateTree.ManifestEntry> entries, List<byte[]> proofs) {
        public byte[] encode() {
            StateCodec.Writer w = new StateCodec.Writer();
            w.str(moduleName).u32(firstIndex).u16(entries.size());
            for (StateTree.ManifestEntry e : entries) {
                w.raw(e.encode());
            }
            for (byte[] proof : proofs) {
                if (proof.length != StateTree.DEPTH * StateTree.HASH_BYTES) {
                    throw new SnapshotWireException(CODE_MALFORMED, "bad manifest proof length");
                }
                w.raw(proof);
            }
            return w.toBytes();
        }

        public static SnapMnfResponse decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            String moduleName = r.str();
            int firstIndex = (int) r.u32();
            int count = r.u16();
            if (count < 1 || count > 64) {
                throw new SnapshotWireException(CODE_MALFORMED, "entryCount out of range " + count);
            }
            List<StateTree.ManifestEntry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                entries.add(StateTree.ManifestEntry.decode(r));
            }
            List<byte[]> proofs = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                proofs.add(r.raw(StateTree.DEPTH * StateTree.HASH_BYTES));
            }
            r.requireFinished();
            return new SnapMnfResponse(moduleName, firstIndex, entries, proofs);
        }
    }

    /** {@code snapchnk} request and response payloads. */
    public record SnapChunkRequest(String moduleName, int chunkIndex) {
        public byte[] encode() {
            return new StateCodec.Writer().str(moduleName).u32(chunkIndex).toBytes();
        }

        public static SnapChunkRequest decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            SnapChunkRequest req = new SnapChunkRequest(r.str(), (int) r.u32());
            r.requireFinished();
            return req;
        }
    }

    public record SnapChunkResponse(String moduleName, int chunkIndex, int rawBytes, int leafCount,
            byte[] chunkHash, byte[] chunkBytes) {
        public byte[] encode() {
            if (chunkBytes.length != rawBytes) {
                throw new SnapshotWireException(CODE_MALFORMED, "rawBytes mismatch");
            }
            if (rawBytes > StateTree.CHUNK_MAX_BYTES && leafCount != 1) {
                throw new SnapshotWireException(CODE_MALFORMED, "oversize chunk must be single-leaf");
            }
            if (rawBytes > StateTree.MAX_CANONICAL_LEAF_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "chunk exceeds 24 MiB leaf cap");
            }
            return new StateCodec.Writer().str(moduleName).u32(chunkIndex).u32(rawBytes)
                    .u32(leafCount).raw(chunkHash).raw(chunkBytes).toBytes();
        }

        public static SnapChunkResponse decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            String moduleName = r.str();
            int chunkIndex = (int) r.u32();
            long rawBytes = r.u32();
            long leafCount = r.u32();
            byte[] chunkHash = r.raw(32);
            if (rawBytes > StateTree.MAX_CANONICAL_LEAF_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "chunk exceeds 24 MiB leaf cap");
            }
            if (rawBytes > r.remaining()) {
                throw new SnapshotWireException(CODE_MALFORMED, "chunk rawBytes exceeds payload");
            }
            byte[] chunkBytes = r.raw((int) rawBytes);
            r.requireFinished();
            if (rawBytes > StateTree.CHUNK_MAX_BYTES && leafCount != 1) {
                throw new SnapshotWireException(CODE_MALFORMED, "oversize chunk must be single-leaf");
            }
            return new SnapChunkResponse(moduleName, chunkIndex, (int) rawBytes, (int) leafCount,
                    chunkHash, chunkBytes);
        }
    }

    /** {@code snapprf} request payload. */
    public record SnapProofRequest(String moduleName, int firstLeafIndex, int maxLeaves) {
        public byte[] encode() {
            if (maxLeaves < 1 || maxLeaves > 256) {
                throw new SnapshotWireException(CODE_MALFORMED, "maxLeaves must be 1..256");
            }
            return new StateCodec.Writer().str(moduleName).u32(firstLeafIndex).u16(maxLeaves)
                    .toBytes();
        }

        public static SnapProofRequest decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            SnapProofRequest req = new SnapProofRequest(r.str(), (int) r.u32(), r.u16());
            r.requireFinished();
            if (req.maxLeaves < 1 || req.maxLeaves > 256) {
                throw new SnapshotWireException(CODE_MALFORMED, "maxLeaves must be 1..256");
            }
            return req;
        }
    }

    /** One proof page leaf: R19 keyMaterial, canonical value and 256 siblings. */
    public record ProofLeaf(byte[] keyMaterial, byte[] valueBytes, byte[] siblings) {
        public byte[] encode() {
            if (keyMaterial.length > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "keyMaterialLen exceeds 64 KiB");
            }
            if (siblings.length != StateTree.DEPTH * StateTree.HASH_BYTES) {
                throw new SnapshotWireException(CODE_MALFORMED, "proof must carry 256 siblings");
            }
            return new StateCodec.Writer().u32(keyMaterial.length).raw(keyMaterial)
                    .u32(valueBytes.length).raw(valueBytes).raw(siblings).toBytes();
        }

        public static ProofLeaf decode(StateCodec.Reader r) {
            long kmLen = r.u32();
            if (kmLen > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "keyMaterialLen exceeds 64 KiB");
            }
            byte[] km = r.raw((int) kmLen);
            long vLen = r.u32();
            if (vLen > r.remaining()) {
                throw new SnapshotWireException(CODE_MALFORMED, "valueLen exceeds payload");
            }
            byte[] value = r.raw((int) vLen);
            byte[] siblings = r.raw(StateTree.DEPTH * StateTree.HASH_BYTES);
            return new ProofLeaf(km, value, siblings);
        }
    }

    /** {@code snapprf} response payload. */
    public record SnapProofResponse(String moduleName, int firstLeafIndex, List<ProofLeaf> leaves) {
        public byte[] encode() {
            StateCodec.Writer w = new StateCodec.Writer();
            w.str(moduleName).u32(firstLeafIndex).u16(leaves.size());
            for (ProofLeaf leaf : leaves) {
                w.raw(leaf.encode());
            }
            return w.toBytes();
        }

        public static SnapProofResponse decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            String moduleName = r.str();
            int firstLeafIndex = (int) r.u32();
            int count = r.u16();
            if (count < 1 || count > 256) {
                throw new SnapshotWireException(CODE_MALFORMED, "leafCount out of range " + count);
            }
            List<ProofLeaf> leaves = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                leaves.add(ProofLeaf.decode(r));
            }
            r.requireFinished();
            return new SnapProofResponse(moduleName, firstLeafIndex, leaves);
        }
    }

    /** {@code snapabs} request and response payloads. */
    public record SnapAbsRequest(String moduleName, byte[] keyMaterial) {
        public byte[] encode() {
            if (keyMaterial.length > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "keyMaterialLen exceeds 64 KiB");
            }
            return new StateCodec.Writer().str(moduleName).u32(keyMaterial.length)
                    .raw(keyMaterial).toBytes();
        }

        public static SnapAbsRequest decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            String moduleName = r.str();
            long len = r.u32();
            if (len > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "keyMaterialLen exceeds 64 KiB");
            }
            if (len > r.remaining()) {
                throw new SnapshotWireException(CODE_MALFORMED, "keyMaterialLen exceeds payload");
            }
            byte[] km = r.raw((int) len);
            r.requireFinished();
            return new SnapAbsRequest(moduleName, km);
        }
    }

    public record SnapAbsResponse(String moduleName, byte[] keyMaterial, byte[] siblings,
            int terminal) {
        public static final int TERMINAL_EMPTY = 1;

        public byte[] encode() {
            if (siblings.length != StateTree.DEPTH * StateTree.HASH_BYTES) {
                throw new SnapshotWireException(CODE_MALFORMED, "absence proof must carry 256 siblings");
            }
            if (terminal != TERMINAL_EMPTY) {
                throw new SnapshotWireException(CODE_MALFORMED, "terminal must be EMPTY (1)");
            }
            return new StateCodec.Writer().str(moduleName).u32(keyMaterial.length)
                    .raw(keyMaterial).raw(siblings).u8(terminal).toBytes();
        }

        public static SnapAbsResponse decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            String moduleName = r.str();
            long len = r.u32();
            if (len > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "keyMaterialLen exceeds 64 KiB");
            }
            byte[] km = r.raw((int) len);
            byte[] siblings = r.raw(StateTree.DEPTH * StateTree.HASH_BYTES);
            int terminal = r.u8();
            r.requireFinished();
            if (terminal != TERMINAL_EMPTY) {
                throw new SnapshotWireException(CODE_MALFORMED, "terminal must be EMPTY (1)");
            }
            return new SnapAbsResponse(moduleName, km, siblings, terminal);
        }
    }

    /** {@code snapqc} response payload. */
    public record SnapQcResponse(byte[] qcBytes) {
        public byte[] encode() {
            if (qcBytes.length > SnapshotConstants.MAX_QC_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "qcLen exceeds 8 MiB");
            }
            return new StateCodec.Writer().u32(qcBytes.length).raw(qcBytes).toBytes();
        }

        public static SnapQcResponse decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            long len = r.u32();
            if (len > SnapshotConstants.MAX_QC_BYTES) {
                throw new SnapshotWireException(CODE_OVER_CAP, "qcLen exceeds 8 MiB");
            }
            if (len > r.remaining()) {
                throw new SnapshotWireException(CODE_MALFORMED, "qcLen exceeds payload");
            }
            byte[] qc = r.raw((int) len);
            r.requireFinished();
            return new SnapQcResponse(qc);
        }
    }

    /** {@code snapvote} response status payload. */
    public record SnapVoteStatus(int status) {
        public static final int ACCEPTED_NEW = 1;
        public static final int ACCEPTED_DUPLICATE = 2;

        public byte[] encode() {
            if (status != ACCEPTED_NEW && status != ACCEPTED_DUPLICATE) {
                throw new SnapshotWireException(CODE_MALFORMED, "unknown snapvote status " + status);
            }
            return new byte[] {(byte) status};
        }

        public static SnapVoteStatus decode(byte[] payload) {
            if (payload.length != 1) {
                throw new SnapshotWireException(CODE_MALFORMED, "snapvote status must be 1 byte");
            }
            int status = payload[0] & 0xFF;
            if (status != ACCEPTED_NEW && status != ACCEPTED_DUPLICATE) {
                throw new SnapshotWireException(CODE_MALFORMED, "unknown snapvote status " + status);
            }
            return new SnapVoteStatus(status);
        }
    }

    /** {@code snaprej} payload. */
    public record SnapRej(int code, String detail) {
        public byte[] encode() {
            byte[] d = detail == null ? new byte[0] : detail.getBytes(StandardCharsets.UTF_8);
            if (d.length > 256) {
                throw new SnapshotWireException(CODE_MALFORMED, "reject detail exceeds 256 bytes");
            }
            return new StateCodec.Writer().u16(code).u16(d.length).raw(d).toBytes();
        }

        public static SnapRej decode(byte[] payload) {
            StateCodec.Reader r = new StateCodec.Reader(payload);
            int code = r.u16();
            int len = r.u16();
            if (len > 256) {
                throw new SnapshotWireException(CODE_MALFORMED, "reject detail exceeds 256 bytes");
            }
            if (len > r.remaining()) {
                throw new SnapshotWireException(CODE_MALFORMED, "reject detail truncated");
            }
            String detail = new String(r.raw(len), StandardCharsets.UTF_8);
            r.requireFinished();
            return new SnapRej(code, detail);
        }
    }
}
