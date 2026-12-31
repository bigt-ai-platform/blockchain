package net.bigtai.store;

import java.util.Map;
import java.util.TreeMap;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.state.StateCodec;

/**
 * Canonical node-local encoding for a verified {@link SnapshotImportCoordinator.Completion}
 * persisted alongside the {@code COMMITTED} import journal, so a process restart
 * can roll a committed import forward without the in-memory snapshot artifact.
 *
 * <p>This is Node-local recovery metadata in the {@code snapfloor} pos_state
 * service (never consensus state and never part of a snapshot). It carries the
 * same verified bundle the coordinator accepted: floor, membership header,
 * compact membership images, durable header-chain anchor, floor terminator,
 * lookback finality expectations/evidence and any missed-slot boundary proof.
 * Decoding re-validates every canonical record through its strict codec.</p>
 */
final class SnapshotCompletionRecord {

    private static final int VERSION = 2;
    /** Legacy version without the {@code lookback:hdrchain} evidence field. */
    private static final int VERSION_V1 = 1;

    private SnapshotCompletionRecord() {
    }

    static byte[] encode(SnapshotImportCoordinator.Completion completion)
            throws BlockStoreException {
        if (completion == null || completion.floor() == null
                || completion.membership() == null || completion.membershipImages() == null
                || completion.headerChainAnchor() == null
                || completion.floorTerminator() == null) {
            throw new BlockStoreException("incomplete snapshot completion bundle");
        }
        if (completion.expectedHighestFinalizedEpoch() == null
                || completion.expectedFinalityComplete() == null) {
            throw new BlockStoreException(
                    "completion bundle lacks verified lookback:finality expectations");
        }
        try {
            StateCodec.Writer w = new StateCodec.Writer().u16(VERSION);
            w.i64(completion.expectedHighestFinalizedEpoch());
            w.bool(completion.expectedFinalityComplete());
            encodeBoundaryProof(w, completion.boundaryProof());
            w.bytes(completion.floor().encode());
            w.bytes(completion.membership().encode());
            Map<String, FloorMembershipImage> images = new TreeMap<>(
                    completion.membershipImages());
            w.u32(images.size());
            for (Map.Entry<String, FloorMembershipImage> e : images.entrySet()) {
                if (e.getKey() == null || e.getKey().isEmpty() || e.getValue() == null) {
                    throw new BlockStoreException("invalid completion membership image");
                }
                w.str(e.getKey()).bytes(e.getValue().encode());
            }
            w.bytes(completion.headerChainAnchor().encode());
            w.bytes(completion.floorTerminator().toBytes());
            encodeLookbackEvidence(w, completion.lookbackEvidence());
            return w.toBytes();
        } catch (BlockStoreException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BlockStoreException("snapshot completion bundle is not canonical: "
                    + e.getMessage(), e);
        }
    }

    static SnapshotImportCoordinator.Completion decode(byte[] bytes)
            throws BlockStoreException {
        if (bytes == null) {
            throw new BlockStoreException("missing pending snapshot completion");
        }
        try {
            StateCodec.Reader r = new StateCodec.Reader(bytes);
            int version = r.u16();
            if (version != VERSION && version != VERSION_V1) {
                throw new BlockStoreException("unsupported pending completion version " + version);
            }
            long expectedHighestFinalizedEpoch = r.i64();
            boolean expectedFinalityComplete = r.bool();
            SnapshotFloorVerifier.BoundaryProof boundaryProof = decodeBoundaryProof(r);
            SnapshotFloor floor = SnapshotFloor.decode(r.bytes());
            FloorMembership membership = FloorMembership.decode(r.bytes());
            long imageCount = r.u32();
            if (imageCount > r.remaining() / 3L) {
                throw new BlockStoreException(
                        "pending completion image count " + imageCount + " exceeds payload");
            }
            Map<String, FloorMembershipImage> images = new TreeMap<>();
            for (long i = 0; i < imageCount; i++) {
                String name = r.str();
                FloorMembershipImage image = FloorMembershipImage.decode(r.bytes());
                if (name.isEmpty() || images.put(name, image) != null) {
                    throw new BlockStoreException(
                            "invalid or duplicate pending completion image " + name);
                }
            }
            HeaderChainAnchor anchor = HeaderChainAnchor.decode(r.bytes());
            FloorTerminator terminator = FloorTerminator.fromBytes(r.bytes());
            SnapshotFloorVerifier.LookbackEvidence evidence =
                    decodeLookbackEvidence(r, version >= VERSION);
            r.requireFinished();
            return new SnapshotImportCoordinator.Completion(floor, membership, images, anchor,
                    terminator, expectedHighestFinalizedEpoch, expectedFinalityComplete, null,
                    evidence, boundaryProof);
        } catch (BlockStoreException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BlockStoreException("corrupt pending snapshot completion: "
                    + e.getMessage(), e);
        }
    }

    private static void encodeBoundaryProof(StateCodec.Writer w,
            SnapshotFloorVerifier.BoundaryProof proof) {
        if (proof == null) {
            w.u8(0);
            return;
        }
        SnapshotSelector.Witness witness = proof.witness();
        int kind = (witness == null ? 0 : 1) | (proof.pinnedToAnchor() ? 2 : 0);
        w.u8(kind);
        if (witness != null) {
            w.raw(witness.hash()).i64(witness.chainlength());
        }
    }

    private static SnapshotFloorVerifier.BoundaryProof decodeBoundaryProof(
            StateCodec.Reader r) throws BlockStoreException {
        int kind = r.u8();
        if (kind == 0) {
            return null;
        }
        if (kind > 3) {
            throw new BlockStoreException("invalid pending completion boundary proof kind "
                    + kind);
        }
        SnapshotSelector.Witness witness = null;
        if ((kind & 1) != 0) {
            byte[] hash = r.raw(32);
            long chainlength = r.i64();
            witness = new SnapshotSelector.Witness(hash, chainlength);
        }
        return new SnapshotFloorVerifier.BoundaryProof(witness, (kind & 2) != 0);
    }

    private static void encodeLookbackEvidence(StateCodec.Writer w,
            SnapshotFloorVerifier.LookbackEvidence evidence) {
        if (evidence == null) {
            w.u8(0);
            return;
        }
        w.u8(1);
        w.bytes(evidence.finality().valueBytes());
        w.bytes(evidence.floorTerm().valueBytes());
        w.bytes(evidence.checkpointEpoch().keyBytes());
        w.bytes(evidence.checkpointEpoch().valueBytes());
        w.bytes(evidence.checkpointJustification().keyBytes());
        w.bytes(evidence.checkpointJustification().valueBytes());
        w.u8(evidence.highestFinalizedCheckpoint() == null ? 0 : 1);
        if (evidence.highestFinalizedCheckpoint() != null) {
            w.bytes(evidence.highestFinalizedCheckpoint().keyBytes());
            w.bytes(evidence.highestFinalizedCheckpoint().valueBytes());
        }
        w.u8(evidence.highestFinalizedJustification() == null ? 0 : 1);
        if (evidence.highestFinalizedJustification() != null) {
            w.bytes(evidence.highestFinalizedJustification().keyBytes());
            w.bytes(evidence.highestFinalizedJustification().valueBytes());
        }
        w.u8(evidence.hdrchain() == null ? 0 : 1);
        if (evidence.hdrchain() != null) {
            w.bytes(evidence.hdrchain().valueBytes());
        }
    }

    private static SnapshotFloorVerifier.LookbackEvidence decodeLookbackEvidence(
            StateCodec.Reader r, boolean withHdrchain) {
        int present = r.u8();
        if (present == 0) {
            return null;
        }
        if (present != 1) {
            throw new StateCodec.MalformedEncodingException(
                    "non-canonical pending completion lookback flag " + present);
        }
        byte[] empty = new byte[0];
        LookbackCodec.FinalityEntry finality = LookbackCodec.FinalityEntry.decode(empty,
                r.bytes());
        LookbackCodec.FloorTermEntry floorTerm = LookbackCodec.FloorTermEntry.decode(empty,
                r.bytes());
        LookbackCodec.CkptEntry ckpt = LookbackCodec.CkptEntry.decode(r.bytes(), r.bytes());
        LookbackCodec.JustEntry just = LookbackCodec.JustEntry.decode(r.bytes(), r.bytes());
        LookbackCodec.CkptEntry finalizedCkpt = null;
        int hasFinalizedCkpt = r.u8();
        if (hasFinalizedCkpt == 1) {
            finalizedCkpt = LookbackCodec.CkptEntry.decode(r.bytes(), r.bytes());
        } else if (hasFinalizedCkpt != 0) {
            throw new StateCodec.MalformedEncodingException(
                    "non-canonical finalized ckpt flag " + hasFinalizedCkpt);
        }
        LookbackCodec.JustEntry finalizedJust = null;
        int hasFinalizedJust = r.u8();
        if (hasFinalizedJust == 1) {
            finalizedJust = LookbackCodec.JustEntry.decode(r.bytes(), r.bytes());
        } else if (hasFinalizedJust != 0) {
            throw new StateCodec.MalformedEncodingException(
                    "non-canonical finalized just flag " + hasFinalizedJust);
        }
        LookbackCodec.HdrchainEntry hdrchain = null;
        if (withHdrchain) {
            int hasHdrchain = r.u8();
            if (hasHdrchain == 1) {
                hdrchain = LookbackCodec.HdrchainEntry.decode(empty, r.bytes());
            } else if (hasHdrchain != 0) {
                throw new StateCodec.MalformedEncodingException(
                        "non-canonical hdrchain flag " + hasHdrchain);
            }
        }
        return new SnapshotFloorVerifier.LookbackEvidence(finality, floorTerm, ckpt, just,
                finalizedCkpt, finalizedJust, hdrchain);
    }
}
