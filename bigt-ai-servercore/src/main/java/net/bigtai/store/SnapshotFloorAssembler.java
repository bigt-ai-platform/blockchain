package net.bigtai.store;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import net.bigtai.exception.BlockStoreException;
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
            List<FloorTerminator.EventRow> events) {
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
    }

    /** Assembled completion bundle; also directly usable by the import coordinator. */
    public record Bundle(SnapshotFloor floor, FloorMembership membership,
            Map<String, FloorMembershipImage> membershipImages, HeaderChainAnchor anchor,
            FloorTerminator terminator, SnapshotImportCoordinator.Completion completion,
            SnapshotFloorVerifier.ChainIdentity identity) {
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
                in.beacons(), in.confirmed(), in.events(),
                new FloorTerminator.DigestRow(stateRoot, snapshotId, snapshotCommitment,
                        coverageDigest));
        SnapshotFloorVerifier.ChainIdentity identity = new SnapshotFloorVerifier.ChainIdentity(
                in.coverageSchemaVersion(), (int) in.ruleVersion(), in.parametersDigest(),
                in.chainId(), in.eraId(), in.genesisHash(), in.slotsPerEpoch());
        SnapshotFloorVerifier.verify(floor, membership, images, anchor, terminator, identity,
                in.highestFinalizedEpoch(), in.finalityComplete());
        SnapshotImportCoordinator.Completion completion = new SnapshotImportCoordinator.Completion(
                floor, membership, images, anchor, terminator, null);
        return new Bundle(floor, membership, images, anchor, terminator, completion, identity);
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
