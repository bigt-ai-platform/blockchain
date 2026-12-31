package net.bigtai.state;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    /** Finalized-anchor hash carried by the {@code lookback:finality} singleton. */
    private static final byte[] FINALITY_HASH = bytes(21);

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
        SnapshotFloorVerifier.LookbackEvidence evidence;
    }

    private static SnapshotFloorVerifier.LookbackEvidence evidence(long epoch, long chainlength,
            byte[] checkpointHash) {
        if (epoch == 0L) {
            return new SnapshotFloorVerifier.LookbackEvidence(
                    new LookbackCodec.FinalityEntry(-1L, new byte[32], true),
                    new LookbackCodec.FloorTermEntry(List.of(), List.of(), List.of()),
                    new LookbackCodec.CkptEntry(0L, checkpointHash, chainlength, true, true),
                    new LookbackCodec.JustEntry(0L, -1L, new byte[32], 0L, checkpointHash, true),
                    null, null,
                    new LookbackCodec.HdrchainEntry(
                            SnapshotConstants.expectedHeaderAnchorChainlength(chainlength, SLOTS),
                            bytes(12)));
        }
        long finalizedEpoch = epoch - 1L;
        long finalizedBoundary = Math.multiplyExact(finalizedEpoch, SLOTS);
        long finalizedSourceEpoch = finalizedEpoch > 0L ? finalizedEpoch - 1L : -1L;
        byte[] finalizedSourceHash = finalizedSourceEpoch >= 0L
                ? bytes(22) : new byte[32];
        LookbackCodec.CkptEntry finalizedCkpt = new LookbackCodec.CkptEntry(finalizedEpoch,
                FINALITY_HASH, finalizedBoundary, true, true);
        LookbackCodec.JustEntry finalizedJust = new LookbackCodec.JustEntry(finalizedEpoch,
                finalizedSourceEpoch, finalizedSourceHash, finalizedEpoch, FINALITY_HASH, true);
        LookbackCodec.JustEntry checkpointJust = new LookbackCodec.JustEntry(epoch,
                finalizedEpoch, FINALITY_HASH, epoch, checkpointHash, true);
        return new SnapshotFloorVerifier.LookbackEvidence(
                new LookbackCodec.FinalityEntry(finalizedEpoch, FINALITY_HASH, true),
                new LookbackCodec.FloorTermEntry(List.of(), List.of(), List.of()),
                new LookbackCodec.CkptEntry(epoch, checkpointHash, chainlength, true, false),
                checkpointJust, finalizedCkpt, finalizedJust,
                new LookbackCodec.HdrchainEntry(
                        SnapshotConstants.expectedHeaderAnchorChainlength(chainlength, SLOTS),
                        bytes(12)));
    }

    private static List<StateTree.Leaf> lookbackLeaves(
            SnapshotFloorVerifier.LookbackEvidence evidence) {
        return lookbackLeaves(evidence, true, true, true);
    }

    private static List<StateTree.Leaf> lookbackLeaves(
            SnapshotFloorVerifier.LookbackEvidence evidence, boolean finality, boolean floorTerm,
            boolean ckpt) {
        List<StateTree.Leaf> leaves = new ArrayList<>();
        if (finality) {
            leaves.add(new StateTree.Leaf(
                    StateTree.keyMaterial(LookbackCodec.DOMAIN_FINALITY, new byte[0]),
                    evidence.finality().valueBytes()));
        }
        if (floorTerm) {
            leaves.add(new StateTree.Leaf(
                    StateTree.keyMaterial(LookbackCodec.DOMAIN_FLOORTERM, new byte[0]),
                    evidence.floorTerm().valueBytes()));
        }
        if (ckpt) {
            leaves.add(new StateTree.Leaf(
                    StateTree.keyMaterial(LookbackCodec.DOMAIN_CKPT,
                            evidence.checkpointEpoch().keyBytes()),
                    evidence.checkpointEpoch().valueBytes()));
            if (evidence.checkpointJustification() != null) {
                leaves.add(new StateTree.Leaf(
                        StateTree.keyMaterial(LookbackCodec.DOMAIN_JUST,
                                evidence.checkpointJustification().keyBytes()),
                        evidence.checkpointJustification().valueBytes()));
            }
            if (evidence.highestFinalizedCheckpoint() != null) {
                leaves.add(new StateTree.Leaf(
                        StateTree.keyMaterial(LookbackCodec.DOMAIN_CKPT,
                                evidence.highestFinalizedCheckpoint().keyBytes()),
                        evidence.highestFinalizedCheckpoint().valueBytes()));
            }
            if (evidence.highestFinalizedJustification() != null) {
                leaves.add(new StateTree.Leaf(
                        StateTree.keyMaterial(LookbackCodec.DOMAIN_JUST,
                                evidence.highestFinalizedJustification().keyBytes()),
                        evidence.highestFinalizedJustification().valueBytes()));
            }
        }
        return leaves;
    }

    private static Map<String, List<StateTree.Leaf>> modules(int coreLeaves,
            List<StateTree.Leaf> lookbackLeaves) {
        Map<String, List<StateTree.Leaf>> modules = new LinkedHashMap<>();
        List<StateTree.Leaf> core = new ArrayList<>();
        for (int i = 0; i < coreLeaves; i++) {
            core.add(new StateTree.Leaf(
                    StateTree.keyMaterial("outputs", new StateCodec.Writer().u64(i).toBytes()),
                    ("value-" + i).getBytes(StandardCharsets.UTF_8)));
        }
        modules.put("core", core);
        modules.put("lookback", lookbackLeaves);
        return modules;
    }

    private static Bundle bundle(boolean snapshotSource) {
        return bundle(snapshotSource, SLOTS);
    }

    private static Bundle bundle(boolean snapshotSource, long slotsPerEpoch) {
        long epoch = CL / slotsPerEpoch;
        SnapshotFloorVerifier.LookbackEvidence evidence = evidence(epoch, CL, bytes(3));
        return build(snapshotSource, slotsPerEpoch, CL, SLOT, epoch,
                modules(5, lookbackLeaves(evidence)), evidence);
    }

    private static Bundle build(boolean snapshotSource, long slotsPerEpoch, long cl, long slot,
            long epoch, Map<String, List<StateTree.Leaf>> modules,
            SnapshotFloorVerifier.LookbackEvidence evidence) {
        long anchorCl = SnapshotConstants.expectedHeaderAnchorChainlength(cl, slotsPerEpoch);
        // U3: the live path binds the anchor's header-chain digest to the
        // authenticated lookback:hdrchain singleton. Build the exact evidence
        // and lookback leaf for the assembled anchor so coherent bundles pass.
        LookbackCodec.HdrchainEntry hdrchain = new LookbackCodec.HdrchainEntry(anchorCl,
                bytes(12));
        LookbackEvidenceWithHdrchain bound = new LookbackEvidenceWithHdrchain()
                .bind(evidence, hdrchain);
        Map<String, List<StateTree.Leaf>> withHdrchain = new LinkedHashMap<>(modules);
        List<StateTree.Leaf> lookbackLeaves = new ArrayList<>(
                withHdrchain.getOrDefault("lookback", List.of()));
        lookbackLeaves.add(hdrchain.toLeaf());
        withHdrchain.put("lookback", lookbackLeaves);
        modules = withHdrchain;
        evidence = bound.evidence;
        List<SnapshotRecords.SnapshotFloor.ModuleEntry> floorModules = new ArrayList<>();
        List<SnapshotRecords.FloorMembership.MembershipModule> memModules = new ArrayList<>();
        Map<String, SnapshotRecords.FloorMembershipImage> images = new LinkedHashMap<>();
        for (Map.Entry<String, List<StateTree.Leaf>> e : modules.entrySet()) {
            String moduleName = e.getKey();
            String namespace = StateSnapshotBuilder.namespaceForModule(moduleName);
            List<StateTree.Leaf> leaves = new ArrayList<>(e.getValue());
            leaves.sort(Comparator.comparing((StateTree.Leaf l) -> l.keyHash(namespace),
                    StateCodec::compareUnsigned));
            byte[] moduleRoot = StateTree.root(namespace, leaves);
            List<SnapshotRecords.FloorMembershipImage.ImageLeaf> imageLeaves = new ArrayList<>();
            List<byte[]> keyHashes = new ArrayList<>();
            List<byte[]> keyMaterials = new ArrayList<>();
            List<byte[]> valueHashes = new ArrayList<>();
            byte[] previous = null;
            for (StateTree.Leaf l : leaves) {
                byte[] keyHash = l.keyHash(namespace);
                if (previous != null && StateCodec.compareUnsigned(previous, keyHash) >= 0) {
                    throw new IllegalStateException("duplicate leaf in test fixture module "
                            + moduleName);
                }
                previous = keyHash;
                imageLeaves.add(new SnapshotRecords.FloorMembershipImage.ImageLeaf(
                        l.keyMaterial(), l.valueHash()));
                keyHashes.add(keyHash);
                keyMaterials.add(l.keyMaterial());
                valueHashes.add(l.valueHash());
            }
            byte[] rebuiltRoot = StateTree.rootFromKeyMaterialsAndValueHashes(namespace,
                    keyMaterials, valueHashes);
            if (!Arrays.equals(rebuiltRoot, moduleRoot)) {
                throw new IllegalStateException("fixture image does not rebuild module root");
            }
            long imageBytes = SnapshotRecords.FloorMembershipImage.encodedSize(imageLeaves);
            byte[] keySetDigest = SnapshotRecords.keySetDigest(moduleName, imageLeaves.size(),
                    keyHashes);
            boolean empty = imageLeaves.isEmpty();
            byte[] manifestRoot = empty
                    ? StateTree.chunkManifestRoot(moduleName, List.of())
                    : (snapshotSource ? bytes(9) : new byte[32]);
            long chunkCount = snapshotSource && !empty ? 1L : 0L;
            floorModules.add(new SnapshotRecords.SnapshotFloor.ModuleEntry(moduleName, 1,
                    moduleRoot, empty ? StateTree.chunkManifestRoot(moduleName, List.of())
                            : manifestRoot,
                    imageLeaves.size(), chunkCount));
            memModules.add(new SnapshotRecords.FloorMembership.MembershipModule(moduleName,
                    moduleRoot, imageLeaves.size(), imageBytes, keySetDigest));
            images.put(moduleName, new SnapshotRecords.FloorMembershipImage(moduleRoot,
                    imageLeaves.size(), imageLeaves));
        }
        byte[] snapshotId = snapshotSource ? bytes(7) : new byte[32];
        byte[] commitment = snapshotSource ? bytes(8) : new byte[32];
        byte[] stateRoot = SnapshotRecords.stateRoot(floorModules);
        byte[] coverageDigest = bytes(11);
        byte[] headerDigest = bytes(12);
        SnapshotRecords.SnapshotFloor floor = new SnapshotRecords.SnapshotFloor(
                CoverageManifest.SCHEMA_VERSION, 2, bytes(1), 0L, "ordermatch", bytes(2), bytes(3),
                cl, slot, epoch, stateRoot, snapshotId, commitment, coverageDigest, floorModules,
                anchorCl, headerDigest,
                snapshotSource ? SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT
                        : SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_LOCAL,
                SnapshotRecords.SnapshotFloor.FLAG_VERIFIED);
        SnapshotRecords.FloorMembership membership = new SnapshotRecords.FloorMembership(stateRoot,
                coverageDigest, cl, memModules);
        SnapshotRecords.HeaderChainAnchor anchor = new SnapshotRecords.HeaderChainAnchor(cl,
                bytes(3), anchorCl, headerDigest);
        SnapshotRecords.FloorTerminator terminator = new SnapshotRecords.FloorTerminator(
                new SnapshotRecords.FloorTerminator.Header(bytes(3), cl, epoch, slot, epoch - 1,
                        true),
                List.of(), List.of(), List.of(),
                new SnapshotRecords.FloorTerminator.DigestRow(stateRoot, snapshotId, commitment,
                        coverageDigest));

        Bundle b = new Bundle();
        b.floor = floor;
        b.membership = membership;
        b.images.putAll(images);
        b.anchor = anchor;
        b.terminator = terminator;
        b.identity = new SnapshotFloorVerifier.ChainIdentity(CoverageManifest.SCHEMA_VERSION, 2,
                bytes(1), "ordermatch", 0L, bytes(2), slotsPerEpoch);
        b.evidence = evidence;
        return b;
    }

    /** Helper binding the hdrchain evidence to the assembled anchor. */
    private static final class LookbackEvidenceWithHdrchain {
        SnapshotFloorVerifier.LookbackEvidence evidence;

        LookbackEvidenceWithHdrchain bind(SnapshotFloorVerifier.LookbackEvidence source,
                LookbackCodec.HdrchainEntry hdrchain) {
            evidence = new SnapshotFloorVerifier.LookbackEvidence(source.finality(),
                    source.floorTerm(), source.checkpointEpoch(),
                    source.checkpointJustification(), source.highestFinalizedCheckpoint(),
                    source.highestFinalizedJustification(), hdrchain);
            return this;
        }
    }

    @Test
    void midEpochCheckpointBindsItsEpochBoundaryAncestor() {
        // An ordinary mid-epoch floor checkpoint asserts no boundary above
        // itself, so the authenticated lookback:ckpt entry binds the epoch's
        // ancestor boundary at epoch * slotsPerEpoch.
        long cl = CL + 3L;
        SnapshotFloorVerifier.LookbackEvidence mid = evidence(EPOCH, CL, bytes(44));
        verifyOk(build(true, SLOTS, cl, SLOT, EPOCH, modules(5, lookbackLeaves(mid)), mid),
                EPOCH - 1, true);

        // R4: the epoch boundary chainlength (CL) was skipped, so the
        // authentic boundary ancestor sits below epoch * slotsPerEpoch. An
        // ancestor at or below the threshold and strictly below the checkpoint
        // still verifies.
        SnapshotFloorVerifier.LookbackEvidence skipped = evidence(EPOCH, CL - 1L, bytes(44));
        verifyOk(build(true, SLOTS, cl, SLOT, EPOCH, modules(5, lookbackLeaves(skipped)), skipped),
                EPOCH - 1, true);
        // An ancestor above the epoch threshold is refused.
        SnapshotFloorVerifier.LookbackEvidence aboveThreshold =
                evidence(EPOCH, CL + 1L, bytes(44));
        verifyFails(build(true, SLOTS, cl, SLOT, EPOCH,
                modules(5, lookbackLeaves(aboveThreshold)), aboveThreshold), EPOCH - 1, true);

        // The checkpoint is not its own epoch boundary above the boundary
        // chainlength.
        SnapshotFloorVerifier.LookbackEvidence self = evidence(EPOCH, CL, bytes(3));
        verifyFails(build(true, SLOTS, cl, SLOT, EPOCH, modules(5, lookbackLeaves(self)), self),
                EPOCH - 1, true);

        // Binding the floor's own chainlength instead of the epoch boundary
        // position is refused, even with the right ancestor hash.
        SnapshotFloorVerifier.LookbackEvidence ownChainlength =
                evidence(EPOCH, cl, bytes(44));
        verifyFails(build(true, SLOTS, cl, SLOT, EPOCH,
                modules(5, lookbackLeaves(ownChainlength)), ownChainlength), EPOCH - 1, true);

        // A negative boundary chainlength is not a canonical chain position
        // and is rejected by the codec at construction/decode time.
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> evidence(EPOCH, -1L, bytes(44)));

        // An all-zero boundary hash is not a canonical block hash.
        SnapshotFloorVerifier.LookbackEvidence zeroBoundaryHash =
                evidence(EPOCH, CL - 1L, new byte[32]);
        verifyFails(build(true, SLOTS, cl, SLOT, EPOCH,
                modules(5, lookbackLeaves(zeroBoundaryHash)), zeroBoundaryHash), EPOCH - 1, true);
    }

    private static Bundle emptyModuleBundle() {
        SnapshotFloorVerifier.LookbackEvidence evidence = evidence(EPOCH, CL, bytes(3));
        return build(true, SLOTS, CL, SLOT, EPOCH, modules(0, lookbackLeaves(evidence)), evidence);
    }

    private static void verifyOk(Bundle b, Long expectedHighestFinalized, Boolean complete) {
        verifyOk(b, expectedHighestFinalized, complete, null);
    }

    private static void verifyOk(Bundle b, Long expectedHighestFinalized, Boolean complete,
            SnapshotFloorVerifier.BoundaryProof proof) {
        assertDoesNotThrow(() -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images,
                b.anchor, b.terminator, b.identity, expectedHighestFinalized, complete,
                b.evidence, proof));
    }

    private static void verifyFails(Bundle b, Long expectedHighestFinalized, Boolean complete)
            throws AssertionError {
        verifyFails(b, expectedHighestFinalized, complete, null);
    }

    private static void verifyFails(Bundle b, Long expectedHighestFinalized, Boolean complete,
            SnapshotFloorVerifier.BoundaryProof proof) throws AssertionError {
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images,
                        b.anchor, b.terminator, b.identity, expectedHighestFinalized, complete,
                        b.evidence, proof));
    }

    @Test
    void validSnapshotFloorBundleVerifies() {
        verifyOk(bundle(true), EPOCH - 1, true);
    }

    @Test
    void localFloorMustCarryZeroSnapshotFields() {
        verifyOk(bundle(false), EPOCH - 1, true);
    }

    @Test
    void floorVerificationUsesVerifiedSlotsPerEpoch() {
        Bundle b = bundle(true, 32L);
        long epoch = CL / 32L;
        verifyOk(b, epoch - 1, true);
        // The same bundle is rejected under the protocol baseline slots.
        Bundle wrongSlots = new Bundle();
        wrongSlots.floor = b.floor;
        wrongSlots.membership = b.membership;
        wrongSlots.images = b.images;
        wrongSlots.anchor = b.anchor;
        wrongSlots.terminator = b.terminator;
        wrongSlots.evidence = b.evidence;
        wrongSlots.identity = bundle(true, SLOTS).identity;
        verifyFails(wrongSlots, epoch - 1, true);
    }

    @Test
    void canonicalZeroLeafSnapshotModuleVerifies() {
        verifyOk(emptyModuleBundle(), EPOCH - 1, true);
    }

    @Test
    void nonCanonicalOrChunkedZeroLeafSnapshotModuleIsRejected() {
        // Zero leaves with the wrong root.
        Bundle wrongRoot = emptyModuleBundle();
        List<SnapshotRecords.SnapshotFloor.ModuleEntry> wrongRootModules = new ArrayList<>();
        for (SnapshotRecords.SnapshotFloor.ModuleEntry m : wrongRoot.floor.modules) {
            wrongRootModules.add(m.name.equals("core")
                    ? new SnapshotRecords.SnapshotFloor.ModuleEntry("core", 1L, bytes(20),
                            StateTree.chunkManifestRoot("core", List.of()), 0L, 0L)
                    : m);
        }
        wrongRoot.floor = new SnapshotRecords.SnapshotFloor(
                wrongRoot.floor.schemaVersion, wrongRoot.floor.ruleVersion,
                wrongRoot.floor.parametersDigest, wrongRoot.floor.eraId, wrongRoot.floor.chainId,
                wrongRoot.floor.genesisHash, wrongRoot.floor.checkpointHash,
                wrongRoot.floor.checkpointChainlength, wrongRoot.floor.checkpointSlot,
                wrongRoot.floor.checkpointEpoch, wrongRoot.floor.stateRoot,
                wrongRoot.floor.snapshotId, wrongRoot.floor.snapshotCommitment,
                wrongRoot.floor.stateCoverageDigest, wrongRootModules,
                wrongRoot.floor.headerAnchorChainlength, wrongRoot.floor.headerChainDigest,
                wrongRoot.floor.floorSource, wrongRoot.floor.flags);
        verifyFails(wrongRoot, EPOCH - 1, true);
        // Zero leaves that claim one chunk.
        Bundle chunked = emptyModuleBundle();
        List<SnapshotRecords.SnapshotFloor.ModuleEntry> chunkedModules = new ArrayList<>();
        for (SnapshotRecords.SnapshotFloor.ModuleEntry m : chunked.floor.modules) {
            chunkedModules.add(m.name.equals("core")
                    ? new SnapshotRecords.SnapshotFloor.ModuleEntry("core", 1L,
                            StateTree.EMPTY_ROOT,
                            StateTree.chunkManifestRoot("core", List.of()), 0L, 1L)
                    : m);
        }
        chunked.floor = new SnapshotRecords.SnapshotFloor(
                chunked.floor.schemaVersion, chunked.floor.ruleVersion,
                chunked.floor.parametersDigest, chunked.floor.eraId, chunked.floor.chainId,
                chunked.floor.genesisHash, chunked.floor.checkpointHash,
                chunked.floor.checkpointChainlength, chunked.floor.checkpointSlot,
                chunked.floor.checkpointEpoch, chunked.floor.stateRoot,
                chunked.floor.snapshotId, chunked.floor.snapshotCommitment,
                chunked.floor.stateCoverageDigest, chunkedModules,
                chunked.floor.headerAnchorChainlength, chunked.floor.headerChainDigest,
                chunked.floor.floorSource, chunked.floor.flags);
        verifyFails(chunked, EPOCH - 1, true);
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
        images.put("lookback", b.images.get("lookback"));
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true, b.evidence));

        // Missing or extra module image.
        Map<String, SnapshotRecords.FloorMembershipImage> missing = new LinkedHashMap<>();
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, missing, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true, b.evidence));
        Map<String, SnapshotRecords.FloorMembershipImage> extra = new LinkedHashMap<>(b.images);
        extra.put("bridge", valid);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, extra, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true, b.evidence));
    }

    @Test
    void floorAndAnchorTerminatorMismatchesAreRejected() {
        Bundle b = bundle(true);
        // Wrong header anchor record.
        SnapshotRecords.HeaderChainAnchor wrongAnchor =
                new SnapshotRecords.HeaderChainAnchor(CL, bytes(3), ANCHOR_CL + 1, bytes(12));
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, wrongAnchor,
                        b.terminator, b.identity, EPOCH - 1, true, b.evidence));
        // Wrong terminator D| digest.
        SnapshotRecords.FloorTerminator wrongDigest = new SnapshotRecords.FloorTerminator(
                b.terminator.header, List.of(), List.of(), List.of(),
                new SnapshotRecords.FloorTerminator.DigestRow(bytes(99), b.floor.snapshotId,
                        b.floor.snapshotCommitment, b.floor.stateCoverageDigest));
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        wrongDigest, b.identity, EPOCH - 1, true, b.evidence));
        // Wrong lookback finality expectation.
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH, true, b.evidence));
        // Wrong chain identity.
        SnapshotFloorVerifier.ChainIdentity wrongParams = new SnapshotFloorVerifier.ChainIdentity(
                CoverageManifest.SCHEMA_VERSION, 2, bytes(98), "ordermatch", 0L, bytes(2), SLOTS);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, wrongParams, EPOCH - 1, true, b.evidence));
        // Wrong header anchor chainlength formula.
        SnapshotRecords.FloorMembership membership = new SnapshotRecords.FloorMembership(
                b.membership.floorStateRoot, b.membership.floorCoverageDigest,
                b.membership.floorChainlength + 1, b.membership.modules);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true, b.evidence));
    }

    @Test
    void lookbackFinalityExpectationsAreRequiredAndChecked() {
        Bundle b = bundle(true);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, null, true, b.evidence),
                "null expectedHighestFinalizedEpoch must fail closed");
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, null, b.evidence),
                "null expectedFinalityComplete must fail closed");
        // A floorSource=1 bundle behaves identically.
        Bundle snap = bundle(true);
        snap.floor = withCheckpoint(snap.floor, CL, SLOT, EPOCH);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(snap.floor, snap.membership, snap.images,
                        snap.anchor, snap.terminator, snap.identity, null, null, snap.evidence));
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
            verifyFails(b, epoch - 1L, true);
        }
    }

    // ------------------------------------------------------------------
    // Finding 3: authenticated lookback evidence binds the floor, the
    // floor_<C> terminator rows, the finality expectations and the logical
    // checkpoint epoch to the state the membership images commit to.
    // ------------------------------------------------------------------

    @Test
    void missingOrNullLookbackEvidenceIsRejected() {
        Bundle b = bundle(true);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true, null),
                "a floor without authenticated lookback evidence must fail closed");
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true,
                        new SnapshotFloorVerifier.LookbackEvidence(null, b.evidence.floorTerm(),
                                b.evidence.checkpointEpoch())));
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true,
                        new SnapshotFloorVerifier.LookbackEvidence(b.evidence.finality(), null,
                                b.evidence.checkpointEpoch())));
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true,
                        new SnapshotFloorVerifier.LookbackEvidence(b.evidence.finality(),
                                b.evidence.floorTerm(), null)));
    }

    @Test
    void tamperedTerminatorRowsAreRejected() {
        // A valid row inside the R15 window that the authenticated
        // lookback:floorterm leaf does not carry.
        Bundle b = bundle(true);
        SnapshotRecords.FloorTerminator.BeaconRow row =
                new SnapshotRecords.FloorTerminator.BeaconRow(bytes(31), CL, EPOCH, true);
        b.terminator = new SnapshotRecords.FloorTerminator(b.terminator.header, List.of(row),
                List.of(), List.of(), b.terminator.digest);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true, b.evidence),
                "terminator rows must equal the authenticated lookback:floorterm leaf");
    }

    @Test
    void tamperedHeaderFinalityIsRejected() {
        Bundle b = bundle(true);
        b.terminator = new SnapshotRecords.FloorTerminator(
                new SnapshotRecords.FloorTerminator.Header(bytes(3), CL, EPOCH, SLOT, EPOCH - 2,
                        true),
                List.of(), List.of(), List.of(), b.terminator.digest);
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true, b.evidence),
                "the H| finality line must agree with the authenticated lookback:finality");
    }

    @Test
    void tamperedLookbackFinalityEvidenceIsRejected() {
        Bundle b = bundle(true);
        LookbackCodec.FinalityEntry original = b.evidence.finality();
        // Same epoch and flag, different finalized-anchor hash.
        byte[] otherHash = bytes(55);
        b.evidence = new SnapshotFloorVerifier.LookbackEvidence(
                new LookbackCodec.FinalityEntry(original.highestFinalizedEpoch, otherHash,
                        original.finalityComplete),
                b.evidence.floorTerm(), b.evidence.checkpointEpoch(),
                b.evidence.checkpointJustification(),
                b.evidence.highestFinalizedCheckpoint(),
                b.evidence.highestFinalizedJustification(), b.evidence.hdrchain());
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true, b.evidence),
                "the lookback:finality leaf value hash must match the supplied entry");
        // A finality entry that disagrees with the verified expectations.
        Bundle c = bundle(true);
        c.evidence = new SnapshotFloorVerifier.LookbackEvidence(
                new LookbackCodec.FinalityEntry(EPOCH - 2, FINALITY_HASH, true),
                c.evidence.floorTerm(), c.evidence.checkpointEpoch(),
                c.evidence.checkpointJustification(),
                c.evidence.highestFinalizedCheckpoint(),
                c.evidence.highestFinalizedJustification(), c.evidence.hdrchain());
        verifyFails(c, EPOCH - 1, true);
    }

    @Test
    void tamperedLookbackFloortermLeafIsRejected() {
        Bundle b = bundle(true);
        LookbackCodec.FloorTermEntry original = b.evidence.floorTerm();
        SnapshotRecords.FloorTerminator.BeaconRow row =
                new SnapshotRecords.FloorTerminator.BeaconRow(bytes(31), CL, EPOCH, true);
        b.evidence = new SnapshotFloorVerifier.LookbackEvidence(b.evidence.finality(),
                new LookbackCodec.FloorTermEntry(List.of(row), original.confirmed,
                        original.events),
                b.evidence.checkpointEpoch(), b.evidence.checkpointJustification(),
                b.evidence.highestFinalizedCheckpoint(),
                b.evidence.highestFinalizedJustification(), b.evidence.hdrchain());
        // The terminator rows still restate the image, so the mismatch is the
        // supplied floorterm entry against the authenticated leaf.
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images, b.anchor,
                        b.terminator, b.identity, EPOCH - 1, true, b.evidence),
                "the lookback:floorterm leaf value hash must match the supplied entry");
    }

    @Test
    void missingOrDuplicateLookbackLeavesAreRejected() {
        // Missing lookback:finality leaf.
        SnapshotFloorVerifier.LookbackEvidence evidence = evidence(EPOCH, CL, bytes(3));
        Bundle missingFinality = build(true, SLOTS, CL, SLOT, EPOCH,
                modules(5, lookbackLeaves(evidence, false, true, true)), evidence);
        SnapshotFloorVerifier.CorruptFloorException missingFinalityError =
                assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                        () -> SnapshotFloorVerifier.verify(missingFinality.floor,
                                missingFinality.membership, missingFinality.images,
                                missingFinality.anchor, missingFinality.terminator,
                                missingFinality.identity, EPOCH - 1, true,
                                missingFinality.evidence));
        assertTrue(missingFinalityError.getMessage().contains("lookback:finality"),
                missingFinalityError.getMessage());
        // Missing lookback:floorterm leaf.
        Bundle missingFloorterm = build(true, SLOTS, CL, SLOT, EPOCH,
                modules(5, lookbackLeaves(evidence, true, false, true)), evidence);
        verifyFails(missingFloorterm, EPOCH - 1, true);
        // Missing checkpoint-epoch lookback:ckpt leaf.
        Bundle missingCkpt = build(true, SLOTS, CL, SLOT, EPOCH,
                modules(5, lookbackLeaves(evidence, true, true, false)), evidence);
        verifyFails(missingCkpt, EPOCH - 1, true);
    }

    @Test
    void oneEpochForwardClaimRequiresAuthenticatedLookbackBinding() {
        // chainlength 20003 sits between epoch 2500's boundary (20000) and epoch
        // 2501's boundary (20008); the one-epoch-forward claim needs the
        // authenticated lookback:ckpt entry to bind the checkpoint to it.
        long cl = EPOCH * SLOTS + 3L;
        long epoch = EPOCH + 1L;
        SnapshotFloorVerifier.LookbackEvidence bound = evidence(epoch, cl, bytes(3));
        Bundle valid = build(true, SLOTS, cl, SLOT, epoch, modules(5, lookbackLeaves(bound)),
                bound);
        long boundary = epoch * SLOTS;
        SnapshotFloorVerifier.BoundaryProof witnessProof =
                SnapshotFloorVerifier.BoundaryProof.witness(
                        new SnapshotSelector.Witness(bytes(77), boundary + 1L));
        // Structural missed-slot claim is accepted only with a canonical
        // boundary proof (witness or pinned anchor).
        verifyFails(valid, epoch - 1, true, null);
        verifyFails(valid, epoch - 1, true, SnapshotFloorVerifier.BoundaryProof.witness(
                new SnapshotSelector.Witness(bytes(77), boundary)));
        verifyFails(valid, epoch - 1, true, SnapshotFloorVerifier.BoundaryProof.witness(
                new SnapshotSelector.Witness(bytes(3), boundary + 1L)));
        verifyOk(valid, epoch - 1, true, witnessProof);
        verifyOk(valid, epoch - 1, true,
                SnapshotFloorVerifier.BoundaryProof.pinnedAnchor());

        // Same claim, but the authenticated ckpt entry binds another block.
        SnapshotFloorVerifier.LookbackEvidence wrongHash = evidence(epoch, cl, bytes(44));
        Bundle wrong = build(true, SLOTS, cl, SLOT, epoch,
                modules(5, lookbackLeaves(wrongHash)), wrongHash);
        verifyFails(wrong, epoch - 1, true);

        // Same claim, but the authenticated ckpt entry carries the derived epoch.
        SnapshotFloorVerifier.LookbackEvidence derived = evidence(EPOCH, cl, bytes(3));
        Bundle wrongEpoch = build(true, SLOTS, cl, SLOT, epoch,
                modules(5, lookbackLeaves(derived)), derived);
        verifyFails(wrongEpoch, epoch - 1, true);
    }

    @Test
    void highestFinalizedBoundaryAndZeroHashesAreValidated() {
        SnapshotFloorVerifier.LookbackEvidence good = evidence(EPOCH, CL, bytes(3));
        // Finalized boundary above the highest finalized epoch threshold.
        SnapshotFloorVerifier.LookbackEvidence aboveThreshold =
                new SnapshotFloorVerifier.LookbackEvidence(good.finality(), good.floorTerm(),
                        good.checkpointEpoch(), good.checkpointJustification(),
                        new LookbackCodec.CkptEntry(EPOCH - 1L, FINALITY_HASH,
                                (EPOCH - 1L) * SLOTS + 1L, true, true),
                        good.highestFinalizedJustification(), good.hdrchain());
        verifyFails(buildWithEvidence(aboveThreshold), EPOCH - 1, true);
        // Finalized boundary at or above the floor checkpoint is refused.
        SnapshotFloorVerifier.LookbackEvidence atFloor =
                new SnapshotFloorVerifier.LookbackEvidence(good.finality(), good.floorTerm(),
                        good.checkpointEpoch(), good.checkpointJustification(),
                        new LookbackCodec.CkptEntry(EPOCH - 1L, FINALITY_HASH, CL, true, true),
                        good.highestFinalizedJustification(), good.hdrchain());
        verifyFails(buildWithEvidence(atFloor), EPOCH - 1, true);

        // An all-zero floor checkpoint hash is refused even at an exact epoch
        // boundary / epoch 0.
        Bundle zeroFloorHash = bundle(true);
        zeroFloorHash.floor = withCheckpointHash(zeroFloorHash.floor, new byte[32]);
        verifyFails(zeroFloorHash, EPOCH - 1, true);
        Bundle zeroAnchorHash = bundle(true);
        zeroAnchorHash.anchor = new SnapshotRecords.HeaderChainAnchor(CL, new byte[32],
                ANCHOR_CL, bytes(12));
        verifyFails(zeroAnchorHash, EPOCH - 1, true);
        Bundle zeroTerminatorHash = bundle(true);
        zeroTerminatorHash.terminator = new SnapshotRecords.FloorTerminator(
                new SnapshotRecords.FloorTerminator.Header(new byte[32], CL, EPOCH, SLOT,
                        EPOCH - 1, true),
                List.of(), List.of(), List.of(), zeroTerminatorHash.terminator.digest);
        verifyFails(zeroTerminatorHash, EPOCH - 1, true);
    }

    @Test
    void duplicateOrNonCanonicalLookbackEpochLeavesAreRejected() {
        SnapshotFloorVerifier.LookbackEvidence evidence = evidence(EPOCH, CL, bytes(3));
        // A coherent lookback image with an extra ckpt leaf carrying a
        // non-canonical (4-byte) epoch key. The complete membership/floor
        // bundle is rebuilt so the specific epoch-key validation is reached.
        List<StateTree.Leaf> malformedLeaves = new ArrayList<>(lookbackLeaves(evidence));
        malformedLeaves.add(new StateTree.Leaf(
                StateTree.keyMaterial(LookbackCodec.DOMAIN_CKPT,
                        new byte[] { 0, 0, 0, 1 }),
                new LookbackCodec.CkptEntry(EPOCH, bytes(44), CL, true, false).valueBytes()));
        Bundle malformed = build(true, SLOTS, CL, SLOT, EPOCH,
                modules(5, malformedLeaves), evidence);
        SnapshotFloorVerifier.CorruptFloorException nonCanonical =
                assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                        () -> SnapshotFloorVerifier.verify(malformed.floor,
                                malformed.membership, malformed.images, malformed.anchor,
                                malformed.terminator, malformed.identity, EPOCH - 1, true,
                                malformed.evidence));
        assertTrue(nonCanonical.getMessage().contains("non-canonical lookback:ckpt epoch key"),
                nonCanonical.getMessage());

        // A coherent lookback image with an extra just leaf carrying a
        // negative (0xFF..FF) epoch key.
        List<StateTree.Leaf> negativeLeaves = new ArrayList<>(lookbackLeaves(evidence));
        negativeLeaves.add(new StateTree.Leaf(
                StateTree.keyMaterial(LookbackCodec.DOMAIN_JUST,
                        new byte[] { -1, -1, -1, -1, -1, -1, -1, -1 }),
                new LookbackCodec.JustEntry(EPOCH, -1L, new byte[32], EPOCH, bytes(3), true)
                        .valueBytes()));
        Bundle negative = build(true, SLOTS, CL, SLOT, EPOCH,
                modules(5, negativeLeaves), evidence);
        SnapshotFloorVerifier.CorruptFloorException negativeEpoch =
                assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                        () -> SnapshotFloorVerifier.verify(negative.floor,
                                negative.membership, negative.images, negative.anchor,
                                negative.terminator, negative.identity, EPOCH - 1, true,
                                negative.evidence));
        assertTrue(negativeEpoch.getMessage().contains("negative lookback:just epoch"),
                negativeEpoch.getMessage());

        // Duplicate same-epoch ckpt/just leaves necessarily share the same
        // keyMaterial (and keyHash), so the membership-image uniqueness check
        // rejects them before the epoch validator. Exercise the epoch
        // validator directly to assert its specific duplicate error.
        LookbackCodec.CkptEntry ckpt = evidence.checkpointEpoch();
        StateTree.Leaf ckptLeaf = ckpt.toLeaf();
        SnapshotRecords.FloorMembershipImage duplicateCkpt =
                new SnapshotRecords.FloorMembershipImage(bytes(77), 2, List.of(
                        new SnapshotRecords.FloorMembershipImage.ImageLeaf(
                                ckptLeaf.keyMaterial(), ckptLeaf.valueHash()),
                        new SnapshotRecords.FloorMembershipImage.ImageLeaf(
                                ckptLeaf.keyMaterial(), ckptLeaf.valueHash())));
        SnapshotFloorVerifier.CorruptFloorException duplicateCkptError =
                assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                        () -> SnapshotFloorVerifier.verifyLookbackEpochLeaves(duplicateCkpt));
        assertTrue(duplicateCkptError.getMessage()
                        .contains("duplicate or conflicting lookback:ckpt leaf for epoch "
                                + EPOCH),
                duplicateCkptError.getMessage());

        LookbackCodec.JustEntry just = evidence.checkpointJustification();
        StateTree.Leaf justLeaf = just.toLeaf();
        SnapshotRecords.FloorMembershipImage duplicateJust =
                new SnapshotRecords.FloorMembershipImage(bytes(78), 2, List.of(
                        new SnapshotRecords.FloorMembershipImage.ImageLeaf(
                                justLeaf.keyMaterial(), justLeaf.valueHash()),
                        new SnapshotRecords.FloorMembershipImage.ImageLeaf(
                                justLeaf.keyMaterial(), justLeaf.valueHash())));
        SnapshotFloorVerifier.CorruptFloorException duplicateJustError =
                assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                        () -> SnapshotFloorVerifier.verifyLookbackEpochLeaves(duplicateJust));
        assertTrue(duplicateJustError.getMessage()
                        .contains("duplicate or conflicting lookback:just leaf for epoch "
                                + EPOCH),
                duplicateJustError.getMessage());
    }

    @Test
    void lookbackHdrchainEvidenceIsRequiredAndBoundToTheAnchor() {
        Bundle missing = bundle(true);
        SnapshotFloorVerifier.LookbackEvidence noHdrchain =
                new SnapshotFloorVerifier.LookbackEvidence(missing.evidence.finality(),
                        missing.evidence.floorTerm(), missing.evidence.checkpointEpoch(),
                        missing.evidence.checkpointJustification(),
                        missing.evidence.highestFinalizedCheckpoint(),
                        missing.evidence.highestFinalizedJustification());
        SnapshotFloorVerifier.CorruptFloorException absent =
                assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                        () -> SnapshotFloorVerifier.verify(missing.floor, missing.membership,
                                missing.images, missing.anchor, missing.terminator,
                                missing.identity, EPOCH - 1, true, noHdrchain));
        assertTrue(absent.getMessage().contains("lookback:hdrchain"), absent.getMessage());

        Bundle digest = bundle(true);
        LookbackCodec.HdrchainEntry original = digest.evidence.hdrchain();
        digest.evidence = new SnapshotFloorVerifier.LookbackEvidence(
                digest.evidence.finality(), digest.evidence.floorTerm(),
                digest.evidence.checkpointEpoch(), digest.evidence.checkpointJustification(),
                digest.evidence.highestFinalizedCheckpoint(),
                digest.evidence.highestFinalizedJustification(),
                new LookbackCodec.HdrchainEntry(original.anchorChainlength, bytes(58)));
        SnapshotFloorVerifier.CorruptFloorException wrongDigest =
                assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                        () -> SnapshotFloorVerifier.verify(digest.floor, digest.membership,
                                digest.images, digest.anchor, digest.terminator,
                                digest.identity, EPOCH - 1, true, digest.evidence));
        assertTrue(wrongDigest.getMessage().contains(
                "lookback:hdrchain disagrees with the durable header-chain anchor"),
                wrongDigest.getMessage());

        Bundle length = bundle(true);
        LookbackCodec.HdrchainEntry anchorEntry = length.evidence.hdrchain();
        length.evidence = new SnapshotFloorVerifier.LookbackEvidence(
                length.evidence.finality(), length.evidence.floorTerm(),
                length.evidence.checkpointEpoch(), length.evidence.checkpointJustification(),
                length.evidence.highestFinalizedCheckpoint(),
                length.evidence.highestFinalizedJustification(),
                new LookbackCodec.HdrchainEntry(anchorEntry.anchorChainlength + 1L,
                        anchorEntry.headerChainDigest));
        assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                () -> SnapshotFloorVerifier.verify(length.floor, length.membership,
                        length.images, length.anchor, length.terminator, length.identity,
                        EPOCH - 1, true, length.evidence));
    }

    @Test
    void nonEmptySingletonLookbackKeysAreRejected() {
        for (String domain : List.of(LookbackCodec.DOMAIN_FINALITY,
                LookbackCodec.DOMAIN_HDRCHAIN, LookbackCodec.DOMAIN_FLOORTERM)) {
            byte[] keyMaterial = StateTree.keyMaterial(domain, new byte[] {1});
            SnapshotRecords.FloorMembershipImage image =
                    new SnapshotRecords.FloorMembershipImage(bytes(78), 1,
                            List.of(new SnapshotRecords.FloorMembershipImage.ImageLeaf(
                                    keyMaterial, bytes(79))));
            SnapshotFloorVerifier.CorruptFloorException error =
                    assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                            () -> SnapshotFloorVerifier.verifyLookbackEpochLeaves(image));
            assertTrue(error.getMessage().contains("non-canonical non-empty key"),
                    error.getMessage());
            assertTrue(error.getMessage().contains(domain), error.getMessage());
        }

        // The same rule is reached through the full live verification path.
        SnapshotFloorVerifier.LookbackEvidence evidence = evidence(EPOCH, CL, bytes(3));
        List<StateTree.Leaf> leaves = new ArrayList<>(lookbackLeaves(evidence));
        leaves.add(new StateTree.Leaf(
                StateTree.keyMaterial(LookbackCodec.DOMAIN_FINALITY, new byte[] {1}),
                evidence.finality().valueBytes()));
        Bundle b = build(true, SLOTS, CL, SLOT, EPOCH, modules(5, leaves), evidence);
        SnapshotFloorVerifier.CorruptFloorException live =
                assertThrows(SnapshotFloorVerifier.CorruptFloorException.class,
                        () -> SnapshotFloorVerifier.verify(b.floor, b.membership, b.images,
                                b.anchor, b.terminator, b.identity, EPOCH - 1, true,
                                b.evidence));
        assertTrue(live.getMessage().contains("non-canonical non-empty key"),
                live.getMessage());
    }

    @Test
    void lookbackEvidenceEnforcesJustificationAndFinalityInvariants() {
        SnapshotFloorVerifier.LookbackEvidence good = evidence(EPOCH, CL, bytes(3));
        LookbackCodec.FinalityEntry fin = good.finality();
        LookbackCodec.FloorTermEntry term = good.floorTerm();
        LookbackCodec.CkptEntry ckpt = good.checkpointEpoch();
        LookbackCodec.JustEntry just = good.checkpointJustification();
        LookbackCodec.CkptEntry finalizedCkpt = good.highestFinalizedCheckpoint();
        LookbackCodec.JustEntry finalizedJust = good.highestFinalizedJustification();

        // Checkpoint ckpt cannot be finalized without justification.
        SnapshotFloorVerifier.LookbackEvidence ckptUnjustified =
                new SnapshotFloorVerifier.LookbackEvidence(fin, term,
                        new LookbackCodec.CkptEntry(ckpt.epoch, ckpt.checkpointHash,
                                ckpt.boundaryChainlength, false, true),
                        new LookbackCodec.JustEntry(just.epoch, just.sourceEpoch,
                                just.sourceCheckpointHash, just.targetEpoch,
                                just.targetCheckpointHash, false),
                        finalizedCkpt, finalizedJust, good.hdrchain());
        verifyFails(buildWithEvidence(ckptUnjustified), EPOCH - 1, true);

        // Highest-finalized epoch ckpt cannot be finalized without justification.
        SnapshotFloorVerifier.LookbackEvidence finalizedUnjustified =
                new SnapshotFloorVerifier.LookbackEvidence(fin, term, ckpt, just,
                        new LookbackCodec.CkptEntry(finalizedCkpt.epoch,
                                finalizedCkpt.checkpointHash,
                                finalizedCkpt.boundaryChainlength, false, true),
                        new LookbackCodec.JustEntry(finalizedJust.epoch,
                                finalizedJust.sourceEpoch,
                                finalizedJust.sourceCheckpointHash,
                                finalizedJust.targetEpoch,
                                finalizedJust.targetCheckpointHash, false), good.hdrchain());
        verifyFails(buildWithEvidence(finalizedUnjustified), EPOCH - 1, true);

        // Epoch 0 must always be justified.
        SnapshotFloorVerifier.LookbackEvidence epochZero = evidence(0L, 0L, bytes(3));
        SnapshotFloorVerifier.LookbackEvidence epochZeroUnjustified =
                new SnapshotFloorVerifier.LookbackEvidence(epochZero.finality(),
                        epochZero.floorTerm(),
                        new LookbackCodec.CkptEntry(0L, epochZero.checkpointEpoch().checkpointHash,
                                epochZero.checkpointEpoch().boundaryChainlength, false, true),
                        new LookbackCodec.JustEntry(0L, -1L, new byte[32], 0L,
                                epochZero.checkpointJustification().targetCheckpointHash, false),
                        null, null, epochZero.hdrchain());
        Bundle zero = build(true, SLOTS, 0L, 0L, 0L,
                modules(5, lookbackLeaves(epochZeroUnjustified)), epochZeroUnjustified);
        verifyFails(zero, -1L, true);

        // A finalized checkpoint hash must be ZERO when no epoch is finalized
        // and non-ZERO when an epoch is finalized.
        SnapshotFloorVerifier.LookbackEvidence nonzeroWithoutEpoch =
                new SnapshotFloorVerifier.LookbackEvidence(
                        new LookbackCodec.FinalityEntry(-1L, FINALITY_HASH, true),
                        term,
                        new LookbackCodec.CkptEntry(ckpt.epoch, ckpt.checkpointHash,
                                ckpt.boundaryChainlength, true, false),
                        new LookbackCodec.JustEntry(just.epoch, -1L, new byte[32],
                                just.targetEpoch, just.targetCheckpointHash, true),
                        null, null, good.hdrchain());
        verifyFails(buildWithEvidence(nonzeroWithoutEpoch), -1L, true);
        SnapshotFloorVerifier.LookbackEvidence zeroWithEpoch =
                new SnapshotFloorVerifier.LookbackEvidence(
                        new LookbackCodec.FinalityEntry(fin.highestFinalizedEpoch, new byte[32],
                                true),
                        term, ckpt, just, finalizedCkpt, finalizedJust, good.hdrchain());
        verifyFails(buildWithEvidence(zeroWithEpoch), EPOCH - 1, true);

        // The finalized checkpoint hash must equal the finalized epoch boundary ckpt hash.
        SnapshotFloorVerifier.LookbackEvidence wrongFinalizedHash =
                new SnapshotFloorVerifier.LookbackEvidence(
                        new LookbackCodec.FinalityEntry(fin.highestFinalizedEpoch, bytes(55),
                                true),
                        term, ckpt, just, finalizedCkpt, finalizedJust, good.hdrchain());
        verifyFails(buildWithEvidence(wrongFinalizedHash), EPOCH - 1, true);

        // The checkpoint justification flag must match the lookback:just record.
        SnapshotFloorVerifier.LookbackEvidence justDisagrees =
                new SnapshotFloorVerifier.LookbackEvidence(fin, term, ckpt,
                        new LookbackCodec.JustEntry(just.epoch, just.sourceEpoch,
                                just.sourceCheckpointHash, just.targetEpoch,
                                just.targetCheckpointHash, false),
                        finalizedCkpt, finalizedJust, good.hdrchain());
        verifyFails(buildWithEvidence(justDisagrees), EPOCH - 1, true);

        // A justification target that disagrees with the ckpt entry is refused.
        SnapshotFloorVerifier.LookbackEvidence justWrongTarget =
                new SnapshotFloorVerifier.LookbackEvidence(fin, term, ckpt,
                        new LookbackCodec.JustEntry(just.epoch, just.sourceEpoch,
                                just.sourceCheckpointHash, just.targetEpoch, bytes(56), true),
                        finalizedCkpt, finalizedJust, good.hdrchain());
        verifyFails(buildWithEvidence(justWrongTarget), EPOCH - 1, true);
    }

    @Test
    void missingDuplicateOrTamperedJustificationAndFinalizedLeavesAreRejected() {
        SnapshotFloorVerifier.LookbackEvidence evidence = evidence(EPOCH, CL, bytes(3));
        List<StateTree.Leaf> leaves = new ArrayList<>(lookbackLeaves(evidence));

        // Missing checkpoint-epoch lookback:just leaf.
        List<StateTree.Leaf> missingJust = new ArrayList<>(leaves);
        missingJust.removeIf(l -> Arrays.equals(l.keyMaterial(),
                StateTree.keyMaterial(LookbackCodec.DOMAIN_JUST,
                        evidence.checkpointJustification().keyBytes())));
        Bundle noJust = build(true, SLOTS, CL, SLOT, EPOCH,
                modules(5, missingJust), evidence);
        verifyFails(noJust, EPOCH - 1, true);

        // Missing highest-finalized epoch ckpt leaf.
        List<StateTree.Leaf> missingFinalized = new ArrayList<>(leaves);
        missingFinalized.removeIf(l -> Arrays.equals(l.keyMaterial(),
                StateTree.keyMaterial(LookbackCodec.DOMAIN_CKPT,
                        evidence.highestFinalizedCheckpoint().keyBytes())));
        Bundle noFinalized = build(true, SLOTS, CL, SLOT, EPOCH,
                modules(5, missingFinalized), evidence);
        verifyFails(noFinalized, EPOCH - 1, true);

        // Missing highest-finalized epoch lookback:just leaf.
        List<StateTree.Leaf> missingFinalizedJust = new ArrayList<>(leaves);
        missingFinalizedJust.removeIf(l -> Arrays.equals(l.keyMaterial(),
                StateTree.keyMaterial(LookbackCodec.DOMAIN_JUST,
                        evidence.highestFinalizedJustification().keyBytes())));
        Bundle noFinalizedJust = build(true, SLOTS, CL, SLOT, EPOCH,
                modules(5, missingFinalizedJust), evidence);
        verifyFails(noFinalizedJust, EPOCH - 1, true);

        // Tampered lookback:just leaf value in the authenticated image.
        List<StateTree.Leaf> tampered = new ArrayList<>(leaves);
        for (int i = 0; i < tampered.size(); i++) {
            StateTree.Leaf leaf = tampered.get(i);
            if (Arrays.equals(leaf.keyMaterial(), StateTree.keyMaterial(LookbackCodec.DOMAIN_JUST,
                    evidence.checkpointJustification().keyBytes()))) {
                tampered.set(i, new StateTree.Leaf(leaf.keyMaterial(), bytes(57)));
            }
        }
        Bundle tamperedJust = build(true, SLOTS, CL, SLOT, EPOCH,
                modules(5, tampered), evidence);
        verifyFails(tamperedJust, EPOCH - 1, true);

    }

    private static Bundle buildWithEvidence(SnapshotFloorVerifier.LookbackEvidence evidence) {
        return build(true, SLOTS, CL, SLOT, EPOCH,
                modules(5, lookbackLeaves(evidence)), evidence);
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

    private static SnapshotRecords.SnapshotFloor withCheckpointHash(
            SnapshotRecords.SnapshotFloor f, byte[] checkpointHash) {
        return new SnapshotRecords.SnapshotFloor(f.schemaVersion, f.ruleVersion,
                f.parametersDigest, f.eraId, f.chainId, f.genesisHash, checkpointHash,
                f.checkpointChainlength, f.checkpointSlot, f.checkpointEpoch, f.stateRoot,
                f.snapshotId, f.snapshotCommitment, f.stateCoverageDigest, f.modules,
                f.headerAnchorChainlength, f.headerChainDigest, f.floorSource, f.flags);
    }
}
