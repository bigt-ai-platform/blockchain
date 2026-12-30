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
        return bundle(snapshotSource, SLOTS);
    }

    private static Bundle bundle(boolean snapshotSource, long slotsPerEpoch) {
        long epoch = CL / slotsPerEpoch;
        long anchorCl = CL - SnapshotConstants.wConfirmed(slotsPerEpoch) - 1;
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
                CL, SLOT, epoch, stateRoot, snapshotId, commitment, coverageDigest, floorModules,
                anchorCl, headerDigest,
                snapshotSource ? SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT
                        : SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_LOCAL,
                SnapshotRecords.SnapshotFloor.FLAG_VERIFIED);
        SnapshotRecords.FloorMembership membership = new SnapshotRecords.FloorMembership(stateRoot,
                coverageDigest, CL, List.of(new SnapshotRecords.FloorMembership.MembershipModule(
                        "core", moduleRoot, imageLeaves.size(), imageBytes, keySetDigest)));
        SnapshotRecords.HeaderChainAnchor anchor = new SnapshotRecords.HeaderChainAnchor(CL,
                bytes(3), anchorCl, headerDigest);
        SnapshotRecords.FloorTerminator terminator = new SnapshotRecords.FloorTerminator(
                new SnapshotRecords.FloorTerminator.Header(bytes(3), CL, epoch, SLOT, epoch - 1,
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
                bytes(1), "ordermatch", 0L, bytes(2), slotsPerEpoch);
        return b;
    }

    private static Bundle emptyModuleBundle() {
        byte[] moduleRoot = StateTree.EMPTY_ROOT;
        byte[] manifestRoot = StateTree.chunkManifestRoot("core", List.of());
        long leafCount = 0L;
        long chunkCount = 0L;
        SnapshotRecords.FloorMembershipImage image =
                new SnapshotRecords.FloorMembershipImage(moduleRoot, List.of());
        long imageBytes = SnapshotRecords.FloorMembershipImage.encodedSize(List.of());
        byte[] keySetDigest = SnapshotRecords.keySetDigest("core", 0L, List.of());
        List<SnapshotRecords.SnapshotFloor.ModuleEntry> floorModules = List.of(
                new SnapshotRecords.SnapshotFloor.ModuleEntry("core", 1, moduleRoot, manifestRoot,
                        leafCount, chunkCount));
        byte[] stateRoot = SnapshotRecords.stateRoot(floorModules);
        byte[] coverageDigest = bytes(11);
        SnapshotRecords.SnapshotFloor floor = new SnapshotRecords.SnapshotFloor(
                CoverageManifest.SCHEMA_VERSION, 2, bytes(1), 0L, "ordermatch", bytes(2), bytes(3),
                CL, SLOT, EPOCH, stateRoot, bytes(7), bytes(8), coverageDigest, floorModules,
                ANCHOR_CL, bytes(12),
                SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT,
                SnapshotRecords.SnapshotFloor.FLAG_VERIFIED);
        SnapshotRecords.FloorMembership membership = new SnapshotRecords.FloorMembership(stateRoot,
                coverageDigest, CL, List.of(new SnapshotRecords.FloorMembership.MembershipModule(
                        "core", moduleRoot, 0L, imageBytes, keySetDigest)));
        SnapshotRecords.HeaderChainAnchor anchor = new SnapshotRecords.HeaderChainAnchor(CL,
                bytes(3), ANCHOR_CL, bytes(12));
        SnapshotRecords.FloorTerminator terminator = new SnapshotRecords.FloorTerminator(
                new SnapshotRecords.FloorTerminator.Header(bytes(3), CL, EPOCH, SLOT, EPOCH - 1,
                        true),
                List.of(), List.of(), List.of(),
                new SnapshotRecords.FloorTerminator.DigestRow(stateRoot, bytes(7), bytes(8),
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
    void floorVerificationUsesVerifiedSlotsPerEpoch() {
        Bundle b = bundle(true, 32L);
        long epoch = CL / 32L;
        assertDoesNotThrow(() -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images,
                b.anchor, b.terminator, b.identity, epoch - 1, true));
        // The same bundle is rejected under the protocol baseline slots.
        Bundle wrongSlots = new Bundle();
        wrongSlots.floor = b.floor;
        wrongSlots.membership = b.membership;
        wrongSlots.images = b.images;
        wrongSlots.anchor = b.anchor;
        wrongSlots.terminator = b.terminator;
        wrongSlots.identity = bundle(true, SLOTS).identity;
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(wrongSlots.floor, wrongSlots.membership,
                        wrongSlots.images, wrongSlots.anchor, wrongSlots.terminator,
                        wrongSlots.identity, epoch - 1, true));
    }

    @Test
    void canonicalZeroLeafSnapshotModuleVerifies() {
        Bundle b = emptyModuleBundle();
        assertDoesNotThrow(() -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images,
                b.anchor, b.terminator, b.identity, EPOCH - 1, true));
    }

    @Test
    void nonCanonicalOrChunkedZeroLeafSnapshotModuleIsRejected() {
        // Zero leaves with the wrong root.
        Bundle wrongRoot = emptyModuleBundle();
        wrongRoot.floor = new SnapshotRecords.SnapshotFloor(
                wrongRoot.floor.schemaVersion, wrongRoot.floor.ruleVersion,
                wrongRoot.floor.parametersDigest, wrongRoot.floor.eraId, wrongRoot.floor.chainId,
                wrongRoot.floor.genesisHash, wrongRoot.floor.checkpointHash,
                wrongRoot.floor.checkpointChainlength, wrongRoot.floor.checkpointSlot,
                wrongRoot.floor.checkpointEpoch, wrongRoot.floor.stateRoot,
                wrongRoot.floor.snapshotId, wrongRoot.floor.snapshotCommitment,
                wrongRoot.floor.stateCoverageDigest,
                List.of(new SnapshotRecords.SnapshotFloor.ModuleEntry("core", 1L, bytes(20),
                        StateTree.chunkManifestRoot("core", List.of()), 0L, 0L)),
                wrongRoot.floor.headerAnchorChainlength, wrongRoot.floor.headerChainDigest,
                wrongRoot.floor.floorSource, wrongRoot.floor.flags);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(wrongRoot.floor, wrongRoot.membership,
                        wrongRoot.images, wrongRoot.anchor, wrongRoot.terminator,
                        wrongRoot.identity, EPOCH - 1, true));
        // Zero leaves that claim one chunk.
        Bundle chunked = emptyModuleBundle();
        chunked.floor = new SnapshotRecords.SnapshotFloor(
                chunked.floor.schemaVersion, chunked.floor.ruleVersion,
                chunked.floor.parametersDigest, chunked.floor.eraId, chunked.floor.chainId,
                chunked.floor.genesisHash, chunked.floor.checkpointHash,
                chunked.floor.checkpointChainlength, chunked.floor.checkpointSlot,
                chunked.floor.checkpointEpoch, chunked.floor.stateRoot,
                chunked.floor.snapshotId, chunked.floor.snapshotCommitment,
                chunked.floor.stateCoverageDigest,
                List.of(new SnapshotRecords.SnapshotFloor.ModuleEntry("core", 1L,
                        StateTree.EMPTY_ROOT, StateTree.chunkManifestRoot("core", List.of()), 0L,
                        1L)),
                chunked.floor.headerAnchorChainlength, chunked.floor.headerChainDigest,
                chunked.floor.floorSource, chunked.floor.flags);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(chunked.floor, chunked.membership,
                        chunked.images, chunked.anchor, chunked.terminator, chunked.identity,
                        EPOCH - 1, true));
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

    @Test
    void lookbackFinalityExpectationsAreRequiredAndChecked() {
        Bundle b = bundle(true);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, null, true),
                "null expectedHighestFinalizedEpoch must fail closed");
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, null),
                "null expectedFinalityComplete must fail closed");
        // A floorSource=1 bundle behaves identically.
        Bundle snap = bundle(true);
        snap.floor = withCheckpoint(snap.floor, CL, SLOT, EPOCH);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(snap.floor, snap.membership, snap.images,
                        snap.anchor, snap.terminator, snap.identity, null, null));
    }

    @Test
    void structuralCheckpointFieldsAreValidated() {
        Bundle base = bundle(true);
        for (long[] bad : new long[][] {
                {-1L, SLOT, EPOCH},
                {CL, -1L, EPOCH},
                {CL, SLOT, -1L},
                {CL, SLOT, EPOCH - 1L},
                {CL, SLOT, EPOCH + 2L},
                {CL, SLOT, EPOCH + 1L},
        }) {
            Bundle b = bundle(true);
            b.floor = withCheckpoint(base.floor, bad[0], bad[1], bad[2]);
            b.terminator = new SnapshotRecords.FloorTerminator(
                    new SnapshotRecords.FloorTerminator.Header(bytes(3), bad[0], bad[2], bad[1],
                            bad[2] - 1L, true),
                    List.of(), List.of(), List.of(),
                    new SnapshotRecords.FloorTerminator.DigestRow(b.floor.stateRoot,
                            b.floor.snapshotId, b.floor.snapshotCommitment,
                            b.floor.stateCoverageDigest));
            long cl = bad[0];
            long slot = bad[1];
            long epoch = bad[2];
            b.anchor = new SnapshotRecords.HeaderChainAnchor(cl, bytes(3),
                    SnapshotConstants.expectedHeaderAnchorChainlength(cl, SLOTS), bytes(12));
            b.membership = new SnapshotRecords.FloorMembership(b.membership.floorStateRoot,
                    b.membership.floorCoverageDigest, cl, b.membership.modules);
            assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                    () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                            b.terminator, b.identity, epoch - 1L, true),
                    "structural checkpoint mismatch must reject cl=" + cl + " slot=" + slot
                            + " epoch=" + epoch);
        }
    }

    private static SnapshotRecords.SnapshotFloor withCheckpoint(
            SnapshotRecords.SnapshotFloor f, long cl, long slot, long epoch) {
        return new SnapshotRecords.SnapshotFloor(f.schemaVersion, f.ruleVersion,
                f.parametersDigest, f.eraId, f.chainId, f.genesisHash, f.checkpointHash,
                cl, slot, epoch, f.stateRoot, f.snapshotId, f.snapshotCommitment,
                f.stateCoverageDigest, f.modules,
                SnapshotConstants.expectedHeaderAnchorChainlength(Math.max(0L, cl), SLOTS),
                f.headerChainDigest, f.floorSource, f.flags);
    }
}
