package net.bigtai.state;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** A.10 floor bundle validation checklist tests. */
public class SnapshotFloorVerifierTest {

    private static final long SLOTS = 8L;
    private static final long CL = 20_000L;
    private static final long EPOCH = CL / SLOTS;
    private static final long SLOT = CL * SLOTS;
    private static final long ANCHOR_CL = CL - SnapshotConstants.wConfirmed(SLOTS) - 1;

    private static byte[] bytes(int fill) {
        byte[] b = new byte[32];
        Arrays.fill(b, (byte) fill);
        return b;
    }

    private static final class Bundle {
        SnapshotRecords.SnapshotFloor floor;
        SnapshotRecords.FloorMembership membership;
        Map<String, SnapshotRecords.FloorMembershipImage> images = new LinkedHashMap<>();
        SnapshotRecords.HeaderChainAnchor anchor;
        SnapshotRecords.FloorTerminator terminator;
        SnapshotFloorVerifier.ChainIdentity identity;
    }

    private static Bundle bundle(boolean snapshotSource) {
        List<StateTree.Leaf> leaves = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            leaves.add(new StateTree.Leaf(
                    StateTree.keyMaterial("outputs", new StateCodec.Writer().u64(i).toBytes()),
                    ("value-" + i).getBytes(StandardCharsets.UTF_8)));
        }
        leaves.sort(Comparator.comparing((StateTree.Leaf l) -> l.keyHash("core"),
                StateCodec::compareUnsigned));
        byte[] moduleRoot = StateTree.root("core", leaves);
        List<SnapshotRecords.FloorMembershipImage.ImageLeaf> imageLeaves = new ArrayList<>();
        List<byte[]> keyHashes = new ArrayList<>();
        for (StateTree.Leaf l : leaves) {
            imageLeaves.add(new SnapshotRecords.FloorMembershipImage.ImageLeaf(l.keyMaterial(),
                    l.valueHash()));
            keyHashes.add(l.keyHash("core"));
        }
        long imageBytes = SnapshotRecords.FloorMembershipImage.encodedSize(imageLeaves);
        byte[] keySetDigest = SnapshotRecords.keySetDigest("core", imageLeaves.size(), keyHashes);
        SnapshotRecords.FloorMembershipImage image =
                new SnapshotRecords.FloorMembershipImage(moduleRoot, imageLeaves.size(), imageLeaves);

        byte[] snapshotId = snapshotSource ? bytes(7) : new byte[32];
        byte[] commitment = snapshotSource ? bytes(8) : new byte[32];
        byte[] manifestRoot = snapshotSource ? bytes(9) : new byte[32];
        long chunkCount = snapshotSource ? 1 : 0;
        List<SnapshotRecords.SnapshotFloor.ModuleEntry> floorModules = List.of(
                new SnapshotRecords.SnapshotFloor.ModuleEntry("core", 1, moduleRoot, manifestRoot,
                        imageLeaves.size(), chunkCount));
        byte[] stateRoot = SnapshotRecords.stateRoot(floorModules);
        byte[] coverageDigest = bytes(11);
        byte[] headerDigest = bytes(12);
        SnapshotRecords.SnapshotFloor floor = new SnapshotRecords.SnapshotFloor(
                CoverageManifest.SCHEMA_VERSION, 2, bytes(1), 0L, "ordermatch", bytes(2), bytes(3),
                CL, SLOT, EPOCH, stateRoot, snapshotId, commitment, coverageDigest, floorModules,
                ANCHOR_CL, headerDigest,
                snapshotSource ? SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT
                        : SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_LOCAL,
                SnapshotRecords.SnapshotFloor.FLAG_VERIFIED);
        SnapshotRecords.FloorMembership membership = new SnapshotRecords.FloorMembership(stateRoot,
                coverageDigest, CL, List.of(new SnapshotRecords.FloorMembership.MembershipModule(
                        "core", moduleRoot, imageLeaves.size(), imageBytes, keySetDigest)));
        SnapshotRecords.HeaderChainAnchor anchor = new SnapshotRecords.HeaderChainAnchor(CL,
                bytes(3), ANCHOR_CL, headerDigest);
        SnapshotRecords.FloorTerminator terminator = new SnapshotRecords.FloorTerminator(
                new SnapshotRecords.FloorTerminator.Header(bytes(3), CL, EPOCH, SLOT, EPOCH - 1,
                        true),
                List.of(), List.of(), List.of(),
                new SnapshotRecords.FloorTerminator.DigestRow(stateRoot, snapshotId, commitment,
                        coverageDigest));

        Bundle b = new Bundle();
        b.floor = floor;
        b.membership = membership;
        b.images.put("core", image);
        b.anchor = anchor;
        b.terminator = terminator;
        b.identity = new SnapshotFloorVerifier.ChainIdentity(CoverageManifest.SCHEMA_VERSION, 2,
                bytes(1), "ordermatch", 0L, bytes(2), SLOTS);
        return b;
    }

    @Test
    void validSnapshotFloorBundleVerifies() {
        Bundle b = bundle(true);
        assertDoesNotThrow(() -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images,
                b.anchor, b.terminator, b.identity, EPOCH - 1, true));
    }

    @Test
    void localFloorMustCarryZeroSnapshotFields() {
        Bundle b = bundle(false);
        assertDoesNotThrow(() -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images,
                b.anchor, b.terminator, b.identity, EPOCH - 1, true));
    }

    @Test
    void membershipImageTamperingIsRejected() {
        Bundle b = bundle(true);
        SnapshotRecords.FloorMembershipImage valid = b.images.get("core");
        List<SnapshotRecords.FloorMembershipImage.ImageLeaf> tampered = new ArrayList<>();
        for (int i = 0; i < valid.leaves.size(); i++) {
            SnapshotRecords.FloorMembershipImage.ImageLeaf leaf = valid.leaves.get(i);
            byte[] valueHash = leaf.valueHash.clone();
            if (i == 0) {
                valueHash[0] ^= 0x01;
            }
            tampered.add(new SnapshotRecords.FloorMembershipImage.ImageLeaf(leaf.keyMaterial,
                    valueHash));
        }
        Map<String, SnapshotRecords.FloorMembershipImage> images = new LinkedHashMap<>();
        images.put("core", new SnapshotRecords.FloorMembershipImage(valid.moduleRoot, 5, tampered));
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true));

        // Missing or extra module image.
        Map<String, SnapshotRecords.FloorMembershipImage> missing = new LinkedHashMap<>();
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, missing, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true));
        Map<String, SnapshotRecords.FloorMembershipImage> extra = new LinkedHashMap<>(b.images);
        extra.put("bridge", valid);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, extra, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true));
    }

    @Test
    void floorAndAnchorTerminatorMismatchesAreRejected() {
        Bundle b = bundle(true);
        // Wrong header anchor record.
        SnapshotRecords.HeaderChainAnchor wrongAnchor =
                new SnapshotRecords.HeaderChainAnchor(CL, bytes(3), ANCHOR_CL + 1, bytes(12));
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, wrongAnchor,
                        b.terminator, b.identity, EPOCH - 1, true));
        // Wrong terminator D| digest.
        SnapshotRecords.FloorTerminator wrongDigest = new SnapshotRecords.FloorTerminator(
                b.terminator.header, List.of(), List.of(), List.of(),
                new SnapshotRecords.FloorTerminator.DigestRow(bytes(99), b.floor.snapshotId,
                        b.floor.snapshotCommitment, b.floor.stateCoverageDigest));
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        wrongDigest, b.identity, EPOCH - 1, true));
        // Wrong lookback finality expectation.
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH, true));
        // Wrong chain identity.
        SnapshotFloorVerifier.ChainIdentity wrongParams = new SnapshotFloorVerifier.ChainIdentity(
                CoverageManifest.SCHEMA_VERSION, 2, bytes(98), "ordermatch", 0L, bytes(2), SLOTS);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, wrongParams, EPOCH - 1, true));
        // Wrong header anchor chainlength formula.
        SnapshotRecords.FloorMembership membership = new SnapshotRecords.FloorMembership(
                b.membership.floorStateRoot, b.membership.floorCoverageDigest,
                b.membership.floorChainlength + 1, b.membership.modules);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true));
    }
}
