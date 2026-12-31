package net.bigtai.store;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * Assembles the A.10 floor completion bundle (floor, membership, compact
 * leaf-only membership images, durable header-chain anchor and the R17
 * {@code floor_<C>} terminator) from a built {@link StateSnapshotBuilder}
 * result and the module leaf sets, then optionally commits it atomically
 * through {@link SnapfloorCoreJournal}.
 *
 * <p>Local floors ({@code floorSource=0}) carry ZERO snapshot identity and
 * ZERO chunk-manifest fields per the {@code SnapshotFloor} conditional rules;
 * snapshot floors ({@code floorSource=1}) bind the body's non-zero snapshot
 * id/commitment and chunk manifests. Every bundle is checked with
 * {@link SnapshotFloorVerifier} before it can be persisted.</p>
 */
public final class SnapshotFloorAssembler {

    private SnapshotFloorAssembler() {
    }

    /** All deterministic inputs needed to assemble a verified floor bundle. */
    public record Inputs(int coverageSchemaVersion, long ruleVersion, byte[] parametersDigest,
            long eraId, String chainId, byte[] genesisHash,
            byte[] checkpointHash, long checkpointChainlength, long checkpointSlot,
            long checkpointEpoch, long slotsPerEpoch, int floorSource,
            byte[] headerChainDigest,
            Map<String, List<StateTree.Leaf>> moduleLeaves,
            StateSnapshotBuilder.Result built,
            long highestFinalizedEpoch, boolean finalityComplete,
            List<FloorTerminator.BeaconRow> beacons,
            List<FloorTerminator.ConfirmedRow> confirmed,
            List<FloorTerminator.EventRow> events,
            SnapshotFloorVerifier.BoundaryProof boundaryProof,
            SnapshotImportCoordinator.ChainExpectation trustedAnchorExpectation) {
        public Inputs {
            parametersDigest = parametersDigest.clone();
            genesisHash = genesisHash.clone();
            checkpointHash = checkpointHash.clone();
            headerChainDigest = headerChainDigest == null
                    ? new byte[32] : headerChainDigest.clone();
            Map<String, List<StateTree.Leaf>> copy = new TreeMap<>();
            for (Map.Entry<String, List<StateTree.Leaf>> e : moduleLeaves.entrySet()) {
                copy.put(e.getKey(), List.copyOf(e.getValue()));
            }
            moduleLeaves = Map.copyOf(copy);
            beacons = beacons == null ? List.of() : List.copyOf(beacons);
            confirmed = confirmed == null ? List.of() : List.copyOf(confirmed);
            events = events == null ? List.of() : List.copyOf(events);
        }

        /** Inputs without an explicit trusted anchor expectation. */
        public Inputs(int coverageSchemaVersion, long ruleVersion, byte[] parametersDigest,
                long eraId, String chainId, byte[] genesisHash,
                byte[] checkpointHash, long checkpointChainlength, long checkpointSlot,
                long checkpointEpoch, long slotsPerEpoch, int floorSource,
                byte[] headerChainDigest,
                Map<String, List<StateTree.Leaf>> moduleLeaves,
                StateSnapshotBuilder.Result built,
                long highestFinalizedEpoch, boolean finalityComplete,
                List<FloorTerminator.BeaconRow> beacons,
                List<FloorTerminator.ConfirmedRow> confirmed,
                List<FloorTerminator.EventRow> events,
                SnapshotFloorVerifier.BoundaryProof boundaryProof) {
            this(coverageSchemaVersion, ruleVersion, parametersDigest, eraId, chainId,
                    genesisHash, checkpointHash, checkpointChainlength, checkpointSlot,
                    checkpointEpoch, slotsPerEpoch, floorSource, headerChainDigest,
                    moduleLeaves, built, highestFinalizedEpoch, finalityComplete, beacons,
                    confirmed, events, boundaryProof, null);
        }

        /** Inputs without an explicit missed-slot boundary proof. */
        public Inputs(int coverageSchemaVersion, long ruleVersion, byte[] parametersDigest,
                long eraId, String chainId, byte[] genesisHash,
                byte[] checkpointHash, long checkpointChainlength, long checkpointSlot,
                long checkpointEpoch, long slotsPerEpoch, int floorSource,
                byte[] headerChainDigest,
                Map<String, List<StateTree.Leaf>> moduleLeaves,
                StateSnapshotBuilder.Result built,
                long highestFinalizedEpoch, boolean finalityComplete,
                List<FloorTerminator.BeaconRow> beacons,
                List<FloorTerminator.ConfirmedRow> confirmed,
                List<FloorTerminator.EventRow> events) {
            this(coverageSchemaVersion, ruleVersion, parametersDigest, eraId, chainId,
                    genesisHash, checkpointHash, checkpointChainlength, checkpointSlot,
                    checkpointEpoch, slotsPerEpoch, floorSource, headerChainDigest,
                    moduleLeaves, built, highestFinalizedEpoch, finalityComplete, beacons,
                    confirmed, events, null, null);
        }
    }

    /** Assembled completion bundle; also directly usable by the import coordinator. */
    public record Bundle(SnapshotFloor floor, FloorMembership membership,
            Map<String, FloorMembershipImage> membershipImages, HeaderChainAnchor anchor,
            FloorTerminator terminator, SnapshotImportCoordinator.Completion completion,
            SnapshotFloorVerifier.ChainIdentity identity,
            long expectedHighestFinalizedEpoch, boolean expectedFinalityComplete,
            SnapshotFloorVerifier.LookbackEvidence lookbackEvidence,
            SnapshotFloorVerifier.BoundaryProof boundaryProof) {
        public Bundle {
            membershipImages = java.util.Collections.unmodifiableMap(
                    new LinkedHashMap<>(membershipImages));
        }
    }

    public static Bundle assemble(Inputs in) throws BlockStoreException {
        if (in == null || in.built() == null) {
            throw new BlockStoreException("floor assembly requires a built snapshot");
        }
        if (in.floorSource() != SnapshotFloor.FLOOR_SOURCE_LOCAL
                && in.floorSource() != SnapshotFloor.FLOOR_SOURCE_SNAPSHOT) {
            throw new BlockStoreException("unknown floorSource " + in.floorSource());
        }
        boolean snapshotSource = in.floorSource() == SnapshotFloor.FLOOR_SOURCE_SNAPSHOT;
        long anchorChainlength = expectedAnchor(in.checkpointChainlength(), in.slotsPerEpoch());
        List<FloorTerminator.BeaconRow> beacons = new ArrayList<>(in.beacons());
        beacons.sort(FloorTerminator.BEACON_ORDER);
        List<FloorTerminator.ConfirmedRow> confirmed = new ArrayList<>(in.confirmed());
        confirmed.sort(FloorTerminator.CONFIRMED_ORDER);
        List<FloorTerminator.EventRow> events = new ArrayList<>(in.events());
        events.sort(FloorTerminator.EVENT_ORDER);
        SnapshotFloorVerifier.LookbackEvidence lookbackEvidence =
                requireLookbackEvidence(in.moduleLeaves(), in.checkpointEpoch(), beacons,
                        confirmed, events, anchorChainlength, in.headerChainDigest());
        SnapshotFloorVerifier.BoundaryProof boundaryProof = in.boundaryProof();
        // A local (floorSource=0) missed-slot floor has no operator-pinned
        // trust anchor: a pinned-anchor proof may only be used when an explicit
        // trusted anchor expectation is supplied and the floor matches it.
        if (in.floorSource() == SnapshotFloor.FLOOR_SOURCE_LOCAL
                && boundaryProof != null && boundaryProof.pinnedToAnchor()) {
            if (in.trustedAnchorExpectation() == null) {
                throw new BlockStoreException("local floor assembly refused: pinned-anchor"
                        + " boundary proof requires an explicit trusted anchor expectation");
            }
            requireFloorMatchesExpectation(in, in.trustedAnchorExpectation());
        } else if (in.trustedAnchorExpectation() != null) {
            requireFloorMatchesExpectation(in, in.trustedAnchorExpectation());
        }
        if (lookbackEvidence.finality().highestFinalizedEpoch != in.highestFinalizedEpoch()
                || lookbackEvidence.finality().finalityComplete != in.finalityComplete()) {
            throw new BlockStoreException("floor finality expectations disagree with the "
                    + "authenticated lookback:finality entry");
        }

        net.bigtai.state.SnapshotBody.Body body = in.built().body();
        Map<String, List<StateTree.Leaf>> moduleLeaves = new TreeMap<>(in.moduleLeaves());
        Map<String, byte[]> moduleRoots = new TreeMap<>();
        List<SnapshotFloor.ModuleEntry> floorModules = new ArrayList<>();
        List<FloorMembership.MembershipModule> membershipModules = new ArrayList<>();
        Map<String, FloorMembershipImage> images = new LinkedHashMap<>();

        for (Map.Entry<String, net.bigtai.state.SnapshotBody.Module> e
                : body.modules().entrySet()) {
            String moduleName = e.getKey();
            net.bigtai.state.SnapshotBody.Module module = e.getValue();
            List<StateTree.Leaf> leaves = moduleLeaves.get(moduleName);
            if (leaves == null) {
                throw new BlockStoreException("missing leaf set for module " + moduleName);
            }
            String namespace = StateSnapshotBuilder.namespaceForModule(moduleName);
            byte[] root = StateTree.root(namespace, leaves);
            if (!Arrays.equals(root, module.root())) {
                throw new BlockStoreException("module " + moduleName
                        + " leaves do not reproduce the built module root");
            }
            moduleRoots.put(moduleName, root);
            byte[] manifestRoot = snapshotSource ? module.chunkManifestRoot() : new byte[32];
            long chunkCount = snapshotSource ? module.chunkCount() : 0L;
            floorModules.add(new SnapshotFloor.ModuleEntry(moduleName, module.version(), root,
                    manifestRoot, leaves.size(), chunkCount));

            FloorMembershipImage image = membershipImage(moduleName, namespace, root, leaves);
            images.put(moduleName, image);
            byte[] keySetDigest = keySetDigest(moduleName, namespace, leaves);
            membershipModules.add(new FloorMembership.MembershipModule(moduleName, root,
                    leaves.size(), FloorMembershipImage.encodedSize(image.leaves),
                    keySetDigest));
        }
        if (!moduleRoots.keySet().equals(moduleLeaves.keySet())) {
            throw new BlockStoreException("leaf sets carry modules absent from the snapshot body");
        }
        byte[] stateRoot = net.bigtai.state.StateTree.stateRoot(moduleRoots);
        if (!Arrays.equals(stateRoot, in.built().body().stateRoot())) {
            throw new BlockStoreException("assembled module roots disagree with body stateRoot");
        }
        byte[] snapshotId = snapshotSource ? in.built().body().snapshotId() : new byte[32];
        byte[] snapshotCommitment = snapshotSource
                ? in.built().body().snapshotCommitment() : new byte[32];
        if (snapshotSource && (allZero(snapshotId) || allZero(snapshotCommitment))) {
            throw new BlockStoreException("snapshot floor body produced a zero snapshot identity");
        }
        byte[] coverageDigest = in.built().body().stateCoverageDigest();
        if (in.built().body().schemaVersion() != in.coverageSchemaVersion()) {
            throw new BlockStoreException("body schemaVersion disagrees with the coverage manifest");
        }

        SnapshotFloor floor = new SnapshotFloor(in.coverageSchemaVersion(), in.ruleVersion(),
                in.parametersDigest(), in.eraId(), in.chainId(), in.genesisHash(),
                in.checkpointHash(), in.checkpointChainlength(), in.checkpointSlot(),
                in.checkpointEpoch(), stateRoot, snapshotId, snapshotCommitment, coverageDigest,
                floorModules, anchorChainlength, in.headerChainDigest(), in.floorSource(),
                SnapshotFloor.FLAG_VERIFIED);
        FloorMembership membership = new FloorMembership(stateRoot, coverageDigest,
                in.checkpointChainlength(), membershipModules);
        HeaderChainAnchor anchor = new HeaderChainAnchor(in.checkpointChainlength(),
                in.checkpointHash(), anchorChainlength, floor.headerChainDigest);
        FloorTerminator terminator = new FloorTerminator(
                new FloorTerminator.Header(in.checkpointHash(), in.checkpointChainlength(),
                        in.checkpointEpoch(), in.checkpointSlot(), in.highestFinalizedEpoch(),
                        in.finalityComplete()),
                beacons, confirmed, events,
                new FloorTerminator.DigestRow(stateRoot, snapshotId, snapshotCommitment,
                        coverageDigest));
        SnapshotFloorVerifier.ChainIdentity identity = new SnapshotFloorVerifier.ChainIdentity(
                in.coverageSchemaVersion(), (int) in.ruleVersion(), in.parametersDigest(),
                in.chainId(), in.eraId(), in.genesisHash(), in.slotsPerEpoch());
        try {
            SnapshotFloorVerifier.verify(floor, membership, images, anchor, terminator, identity,
                    in.highestFinalizedEpoch(), in.finalityComplete(), lookbackEvidence,
                    boundaryProof);
        } catch (SnapshotFloorVerifier.CorruptFloorException e) {
            throw new BlockStoreException(
                    "assembled floor bundle failed verification: " + e.getMessage(), e);
        }
        SnapshotImportCoordinator.Completion completion = new SnapshotImportCoordinator.Completion(
                floor, membership, images, anchor, terminator,
                in.highestFinalizedEpoch(), in.finalityComplete(), null, lookbackEvidence,
                boundaryProof);
        return new Bundle(floor, membership, images, anchor, terminator, completion, identity,
                in.highestFinalizedEpoch(), in.finalityComplete(), lookbackEvidence,
                boundaryProof);
    }

    private static void requireFloorMatchesExpectation(Inputs in,
            SnapshotImportCoordinator.ChainExpectation expectation) throws BlockStoreException {
        if (expectation.schemaVersion() != in.coverageSchemaVersion()
                || expectation.ruleVersion() != in.ruleVersion()
                || !Arrays.equals(expectation.parametersDigest(), in.parametersDigest())
                || !expectation.chainId().equals(in.chainId())
                || expectation.eraId() != in.eraId()
                || !Arrays.equals(expectation.genesisHash(), in.genesisHash())) {
            throw new BlockStoreException("floor assembly refused: floor chain identity/schema/"
                    + "rule/parameters disagrees with the trusted anchor expectation");
        }
        if (!Arrays.equals(expectation.pinnedCheckpointHash(), in.checkpointHash())
                || expectation.pinnedCheckpointChainlength() != in.checkpointChainlength()
                || expectation.pinnedCheckpointSlot() != in.checkpointSlot()
                || expectation.pinnedCheckpointEpoch() != in.checkpointEpoch()) {
            throw new BlockStoreException("floor assembly refused: floor checkpoint disagrees"
                    + " with the pinned trusted anchor expectation");
        }
    }

    /** Commits a verified bundle through the core-store completion transaction. */
    public static void persist(SnapfloorCoreJournal journal, Bundle bundle)
            throws BlockStoreException {
        if (journal == null || bundle == null) {
            throw new BlockStoreException("journal and bundle are required");
        }
        journal.writeCompletion(bundle.completion());
    }

    private static FloorMembershipImage membershipImage(String moduleName, String namespace,
            byte[] moduleRoot, List<StateTree.Leaf> leaves) throws BlockStoreException {
        List<StateTree.Leaf> sorted = new ArrayList<>(leaves);
        sorted.sort(Comparator.comparing((StateTree.Leaf leaf) -> leaf.keyHash(namespace),
                StateCodec::compareUnsigned));
        List<FloorMembershipImage.ImageLeaf> imageLeaves = new ArrayList<>(sorted.size());
        for (int i = 0; i < sorted.size(); i++) {
            StateTree.Leaf leaf = sorted.get(i);
            if (i > 0 && StateCodec.compareUnsigned(sorted.get(i - 1).keyHash(namespace),
                    leaf.keyHash(namespace)) == 0) {
                throw new BlockStoreException("duplicate leaf keyHash in module " + moduleName);
            }
            imageLeaves.add(new FloorMembershipImage.ImageLeaf(leaf.keyMaterial(),
                    leaf.valueHash()));
        }
        return new FloorMembershipImage(moduleRoot, imageLeaves);
    }

    private static byte[] keySetDigest(String moduleName, String namespace,
            List<StateTree.Leaf> leaves) {
        List<StateTree.Leaf> sorted = new ArrayList<>(leaves);
        sorted.sort(Comparator.comparing((StateTree.Leaf leaf) -> leaf.keyHash(namespace),
                StateCodec::compareUnsigned));
        List<byte[]> keyHashes = new ArrayList<>(sorted.size());
        for (StateTree.Leaf leaf : sorted) {
            keyHashes.add(leaf.keyHash(namespace));
        }
        return SnapshotRecords.keySetDigest(moduleName, sorted.size(), keyHashes);
    }

    private static long expectedAnchor(long checkpointChainlength, long slotsPerEpoch) {
        if (slotsPerEpoch <= 0) {
            throw new SnapshotFloorVerifier.CorruptFloorException("slotsPerEpoch must be > 0");
        }
        return SnapshotConstants.expectedHeaderAnchorChainlength(checkpointChainlength,
                slotsPerEpoch);
    }

    /**
     * The authenticated lookback module must carry exactly one
     * {@code lookback:finality}, {@code lookback:floorterm} and checkpoint-epoch
     * {@code lookback:ckpt} leaf; the supplied floor terminator rows may only
     * restate the authenticated floorterm rows. The decoded entries are returned
     * so the floor verifier can bind the membership images to them.
     */
    private static SnapshotFloorVerifier.LookbackEvidence requireLookbackEvidence(
            Map<String, List<StateTree.Leaf>> moduleLeaves, long checkpointEpoch,
            List<FloorTerminator.BeaconRow> beacons,
            List<FloorTerminator.ConfirmedRow> confirmed,
            List<FloorTerminator.EventRow> events,
            long anchorChainlength, byte[] expectedHeaderChainDigest)
            throws BlockStoreException {
        List<StateTree.Leaf> lookbackLeaves = moduleLeaves.get("lookback");
        if (lookbackLeaves == null) {
            throw new BlockStoreException("floor assembly requires a lookback module leaf set");
        }
        LookbackCodec.FloorTermEntry floorTerm = null;
        LookbackCodec.FinalityEntry finality = null;
        LookbackCodec.HdrchainEntry hdrchain = null;
        Map<Long, LookbackCodec.CkptEntry> ckpts = new TreeMap<>();
        Map<Long, LookbackCodec.JustEntry> justs = new TreeMap<>();
        for (StateTree.Leaf leaf : lookbackLeaves) {
            if (leaf == null) {
                continue;
            }
            StateCodec.Reader reader = new StateCodec.Reader(leaf.keyMaterial());
            int tagLen = reader.u16();
            if (tagLen <= 0 || tagLen > reader.remaining()) {
                throw new BlockStoreException("malformed lookback leaf keyMaterial");
            }
            String domainTag = new String(reader.raw(tagLen),
                    java.nio.charset.StandardCharsets.UTF_8);
            byte[] keyBytes = reader.raw(reader.remaining());
            try {
                switch (domainTag) {
                    case LookbackCodec.DOMAIN_FLOORTERM -> {
                        if (floorTerm != null || keyBytes.length != 0) {
                            throw new BlockStoreException("duplicate or non-canonical"
                                    + " lookback:floorterm leaf");
                        }
                        floorTerm = LookbackCodec.FloorTermEntry.decode(keyBytes,
                                leaf.valueBytes());
                    }
                    case LookbackCodec.DOMAIN_FINALITY -> {
                        if (finality != null || keyBytes.length != 0) {
                            throw new BlockStoreException("duplicate or non-canonical"
                                    + " lookback:finality leaf");
                        }
                        finality = LookbackCodec.FinalityEntry.decode(keyBytes,
                                leaf.valueBytes());
                    }
                    case LookbackCodec.DOMAIN_HDRCHAIN -> {
                        if (hdrchain != null || keyBytes.length != 0) {
                            throw new BlockStoreException("duplicate or non-canonical"
                                    + " lookback:hdrchain leaf");
                        }
                        hdrchain = LookbackCodec.HdrchainEntry.decode(keyBytes,
                                leaf.valueBytes());
                    }
                    case LookbackCodec.DOMAIN_CKPT -> {
                        LookbackCodec.CkptEntry ckpt = LookbackCodec.CkptEntry.decode(keyBytes,
                                leaf.valueBytes());
                        if (ckpts.put(ckpt.epoch, ckpt) != null) {
                            throw new BlockStoreException("duplicate lookback:ckpt leaf for epoch "
                                    + ckpt.epoch);
                        }
                    }
                    case LookbackCodec.DOMAIN_JUST -> {
                        LookbackCodec.JustEntry just = LookbackCodec.JustEntry.decode(keyBytes,
                                leaf.valueBytes());
                        if (justs.put(just.epoch, just) != null) {
                            throw new BlockStoreException("duplicate lookback:just leaf for epoch "
                                    + just.epoch);
                        }
                    }
                    default -> {
                        // other lookback entries are not floor evidence
                    }
                }
            } catch (BlockStoreException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new BlockStoreException("malformed lookback leaf " + domainTag + ": "
                        + e.getMessage(), e);
            }
        }
        if (floorTerm == null) {
            throw new BlockStoreException("floor assembly requires a lookback:floorterm leaf");
        }
        if (finality == null) {
            throw new BlockStoreException("floor assembly requires a lookback:finality leaf");
        }
        if (hdrchain == null) {
            throw new BlockStoreException("floor assembly requires a lookback:hdrchain leaf");
        }
        if (hdrchain.anchorChainlength != anchorChainlength
                || !Arrays.equals(hdrchain.headerChainDigest, expectedHeaderChainDigest)) {
            throw new BlockStoreException("lookback:hdrchain disagrees with the assembled"
                    + " header-chain anchor");
        }
        if (finality.highestFinalizedEpoch < -1L) {
            throw new BlockStoreException("lookback:finality highestFinalizedEpoch out of range");
        }
        LookbackCodec.CkptEntry checkpointCkpt = ckpts.get(checkpointEpoch);
        if (checkpointCkpt == null) {
            throw new BlockStoreException("floor assembly requires a lookback:ckpt leaf for "
                    + "checkpoint epoch " + checkpointEpoch);
        }
        LookbackCodec.JustEntry checkpointJust = justs.get(checkpointEpoch);
        if (checkpointJust == null) {
            throw new BlockStoreException("floor assembly requires a lookback:just leaf for "
                    + "checkpoint epoch " + checkpointEpoch);
        }
        LookbackCodec.CkptEntry finalizedCkpt = null;
        LookbackCodec.JustEntry finalizedJust = null;
        if (finality.highestFinalizedEpoch >= 0L) {
            finalizedCkpt = ckpts.get(finality.highestFinalizedEpoch);
            if (finalizedCkpt == null) {
                throw new BlockStoreException("floor assembly requires a lookback:ckpt leaf for "
                        + "highest finalized epoch " + finality.highestFinalizedEpoch);
            }
            finalizedJust = justs.get(finality.highestFinalizedEpoch);
            if (finalizedJust == null) {
                throw new BlockStoreException("floor assembly requires a lookback:just leaf for "
                        + "highest finalized epoch " + finality.highestFinalizedEpoch);
            }
        }
        byte[] expected = new LookbackCodec.FloorTermEntry(beacons, confirmed, events)
                .valueBytes();
        if (!Arrays.equals(expected, floorTerm.valueBytes())) {
            throw new BlockStoreException("floor terminator rows disagree with the authenticated "
                    + "lookback:floorterm leaf");
        }
        return new SnapshotFloorVerifier.LookbackEvidence(finality, floorTerm, checkpointCkpt,
                checkpointJust, finalizedCkpt, finalizedJust, hdrchain);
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
}
