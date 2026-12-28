package net.bigtai.state;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/**
 * Complete A.10 validation checklist for a snapshot/local floor bundle: floor
 * identity and conditional fields, {@code stateRoot} reconstruction,
 * {@code FloorMembership} + compact leaf-only {@code FloorMembershipImage}
 * verification ({@code keySetDigest}, sorted unique key hashes, recomputed
 * module SMT root, linear image size), durable {@code HeaderChainAnchor} and
 * the {@code floor_<C>} terminator agreement.
 *
 * <p>Every mismatch throws {@link CorruptFloorException} (defer/purned, never
 * a silent assumption).</p>
 */
public final class SnapshotFloorVerifier {

    private SnapshotFloorVerifier() {
    }

    /** Any missing, corrupt or inconsistent floor record: defer/pruned. */
    public static final class CorruptFloorException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public CorruptFloorException(String message) {
            super(message);
        }
    }

    /** Chain identity expected for the floor. */
    public record ChainIdentity(int schemaVersion, int ruleVersion, byte[] parametersDigest,
            String chainId, long eraId, byte[] genesisHash, long slotsPerEpoch) {
        public ChainIdentity {
            parametersDigest = parametersDigest.clone();
            genesisHash = genesisHash.clone();
        }
    }

    /**
     * Verifies the bundle. {@code expectedHighestFinalizedEpoch} and
     * {@code expectedFinalityComplete} come from the canonical A.9
     * {@code lookback:finality} leaf (or null when the caller validated that
     * leaf separately).
     */
    public static void verify(SnapshotFloor floor, FloorMembership membership,
            Map<String, FloorMembershipImage> images, HeaderChainAnchor anchor,
            SnapshotRecords.FloorTerminator terminator, ChainIdentity identity,
            Long expectedHighestFinalizedEpoch, Boolean expectedFinalityComplete) {
        if (floor == null || membership == null || images == null || anchor == null
                || terminator == null || identity == null) {
            throw new CorruptFloorException("missing floor bundle record");
        }
        // Trigger the floor's structural validation.
        try {
            floor.encode();
        } catch (RuntimeException e) {
            throw new CorruptFloorException("invalid SnapshotFloor: " + e.getMessage());
        }
        if (floor.schemaVersion != identity.schemaVersion()
                || floor.ruleVersion != identity.ruleVersion()
                || !Arrays.equals(floor.parametersDigest, identity.parametersDigest())
                || !floor.chainId.equals(identity.chainId())
                || floor.eraId != identity.eraId()
                || !Arrays.equals(floor.genesisHash, identity.genesisHash())) {
            throw new CorruptFloorException("floor chain identity/schema/rule/parameters mismatch");
        }
        if ((floor.flags & SnapshotFloor.FLAG_VERIFIED) == 0
                || (floor.flags & ~SnapshotFloor.FLAG_VERIFIED) != 0) {
            throw new CorruptFloorException("floor flags must have bit 0 set and no reserved bits");
        }
        verifyFloorSource(floor);
        long expectedAnchor = SnapshotConstants.expectedHeaderAnchorChainlength(
                floor.checkpointChainlength, identity.slotsPerEpoch());
        if (floor.headerAnchorChainlength != expectedAnchor) {
            throw new CorruptFloorException("floor headerAnchorChainlength "
                    + floor.headerAnchorChainlength + " != " + expectedAnchor);
        }
        byte[] recomputedStateRoot = SnapshotRecords.stateRoot(floor.modules);
        if (!Arrays.equals(recomputedStateRoot, floor.stateRoot)) {
            throw new CorruptFloorException("floor stateRoot does not match its module roots");
        }

        // FloorMembership header must equal the floor.
        try {
            membership.encode();
        } catch (RuntimeException e) {
            throw new CorruptFloorException("invalid FloorMembership: " + e.getMessage());
        }
        if (!Arrays.equals(membership.floorStateRoot, floor.stateRoot)
                || !Arrays.equals(membership.floorCoverageDigest, floor.stateCoverageDigest)
                || membership.floorChainlength != floor.checkpointChainlength) {
            throw new CorruptFloorException("membership header disagrees with the floor");
        }
        TreeMap<String, SnapshotFloor.ModuleEntry> floorModules = floorModules(floor);
        TreeMap<String, FloorMembership.MembershipModule> memModules = membershipModules(membership);
        if (!floorModules.keySet().equals(memModules.keySet())) {
            throw new CorruptFloorException("floor/membership module sets differ");
        }
        if (!images.keySet().equals(floorModules.keySet())) {
            throw new CorruptFloorException("floor membership images do not match the module set");
        }
        for (Map.Entry<String, SnapshotFloor.ModuleEntry> e : floorModules.entrySet()) {
            String moduleName = e.getKey();
            SnapshotFloor.ModuleEntry module = e.getValue();
            FloorMembership.MembershipModule mem = memModules.get(moduleName);
            if (!Arrays.equals(mem.moduleRoot, module.root)
                    || mem.leafCount != module.leafCount) {
                throw new CorruptFloorException("membership module " + moduleName
                        + " disagrees with the floor module");
            }
            verifyImage(moduleName, mem, images.get(moduleName));
        }

        // Durable HeaderChainAnchor must match the floor fields.
        if (anchor.checkpointChainlength != floor.checkpointChainlength
                || !Arrays.equals(anchor.checkpointHash, floor.checkpointHash)
                || anchor.anchorChainlength != floor.headerAnchorChainlength
                || !Arrays.equals(anchor.headerChainDigest, floor.headerChainDigest)) {
            throw new CorruptFloorException("durable HeaderChainAnchor disagrees with the floor");
        }

        // floor_<C> terminator agreement (R17/§5.2).
        SnapshotRecords.FloorTerminator.Header h = terminator.header;
        if (!Arrays.equals(h.checkpointHash, floor.checkpointHash)
                || h.chainlength != floor.checkpointChainlength
                || h.slot != floor.checkpointSlot
                || h.epoch != floor.checkpointEpoch) {
            throw new CorruptFloorException("floor terminator H| line disagrees with the floor");
        }
        if (h.finalityComplete != ((floor.flags & SnapshotFloor.FLAG_VERIFIED) != 0)) {
            throw new CorruptFloorException("floor terminator finality flag disagrees with floor flags");
        }
        if (expectedHighestFinalizedEpoch != null
                && h.highestFinalizedEpoch != expectedHighestFinalizedEpoch) {
            throw new CorruptFloorException("floor terminator highestFinalizedEpoch disagrees "
                    + "with lookback:finality");
        }
        if (expectedFinalityComplete != null
                && h.finalityComplete != expectedFinalityComplete) {
            throw new CorruptFloorException("floor terminator finalityComplete disagrees "
                    + "with lookback:finality");
        }
        SnapshotRecords.FloorTerminator.DigestRow d = terminator.digest;
        if (!Arrays.equals(d.stateRoot, floor.stateRoot)
                || !Arrays.equals(d.snapshotId, floor.snapshotId)
                || !Arrays.equals(d.snapshotCommitment, floor.snapshotCommitment)
                || !Arrays.equals(d.coverageDigest, floor.stateCoverageDigest)) {
            throw new CorruptFloorException("floor terminator D| binding disagrees with the floor");
        }
    }

    private static void verifyFloorSource(SnapshotFloor floor) {
        boolean local = floor.floorSource == SnapshotFloor.FLOOR_SOURCE_LOCAL;
        boolean snapshot = floor.floorSource == SnapshotFloor.FLOOR_SOURCE_SNAPSHOT;
        if (!local && !snapshot) {
            throw new CorruptFloorException("unknown floorSource " + floor.floorSource);
        }
        boolean idZero = allZero(floor.snapshotId);
        boolean commitZero = allZero(floor.snapshotCommitment);
        if (local && (!idZero || !commitZero)) {
            throw new CorruptFloorException("local floor must carry ZERO snapshotId/commitment");
        }
        if (snapshot && (idZero || commitZero)) {
            throw new CorruptFloorException("snapshot floor must carry non-zero snapshotId/commitment");
        }
        for (SnapshotFloor.ModuleEntry m : floor.modules) {
            boolean manifestZero = allZero(m.chunkManifestRoot);
            if (local && (!manifestZero || m.chunkCount != 0)) {
                throw new CorruptFloorException("local floor module " + m.name
                        + " must carry ZERO chunkManifestRoot and chunkCount=0");
            }
            if (snapshot && (manifestZero || m.chunkCount < 1)) {
                throw new CorruptFloorException("snapshot floor module " + m.name
                        + " must carry non-zero chunkManifestRoot and chunkCount");
            }
        }
    }

    private static void verifyImage(String moduleName, FloorMembership.MembershipModule mem,
            FloorMembershipImage image) {
        if (image == null) {
            throw new CorruptFloorException("missing floor membership image for " + moduleName);
        }
        try {
            image.encode();
        } catch (RuntimeException e) {
            throw new CorruptFloorException("invalid FloorMembershipImage for " + moduleName
                    + ": " + e.getMessage());
        }
        if (!Arrays.equals(image.moduleRoot, mem.moduleRoot)
                || image.leafCount != mem.leafCount
                || image.leaves.size() != mem.leafCount) {
            throw new CorruptFloorException("floor membership image header/leaf count mismatch for "
                    + moduleName);
        }
        long size = FloorMembershipImage.encodedSize(image.leaves);
        if (size != mem.imageBytes) {
            throw new CorruptFloorException("floor membership image size mismatch for " + moduleName
                    + ": " + size + " != " + mem.imageBytes);
        }
        if (mem.leafCount > SnapshotConstants.MAX_FLOOR_IMAGE_LEAVES
                || mem.imageBytes > SnapshotConstants.MAX_FLOOR_IMAGE_BYTES) {
            throw new CorruptFloorException("floor membership image exceeds resource caps for "
                    + moduleName);
        }
        String namespace = StateSnapshotBuilder.namespaceForModule(moduleName);
        List<byte[]> keyMaterials = new ArrayList<>(image.leaves.size());
        List<byte[]> valueHashes = new ArrayList<>(image.leaves.size());
        List<byte[]> keyHashes = new ArrayList<>(image.leaves.size());
        byte[] previous = null;
        for (FloorMembershipImage.ImageLeaf leaf : image.leaves) {
            if (leaf == null || leaf.keyMaterial == null || leaf.valueHash == null
                    || leaf.valueHash.length != 32) {
                throw new CorruptFloorException("malformed floor membership leaf for " + moduleName);
            }
            if (leaf.keyMaterial.length > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
                throw new CorruptFloorException("floor membership keyMaterial exceeds cap");
            }
            byte[] kh = StateTree.keyHash(namespace, leaf.keyMaterial);
            if (previous != null && StateCodec.compareUnsigned(previous, kh) >= 0) {
                throw new CorruptFloorException("floor membership keyHashes are not strictly ascending "
                        + "for " + moduleName);
            }
            previous = kh;
            keyHashes.add(kh);
            keyMaterials.add(leaf.keyMaterial);
            valueHashes.add(leaf.valueHash);
        }
        byte[] digest = SnapshotRecords.keySetDigest(moduleName, image.leaves.size(), keyHashes);
        if (!Arrays.equals(digest, mem.keySetDigest)) {
            throw new CorruptFloorException("floor membership keySetDigest mismatch for " + moduleName);
        }
        byte[] root;
        try {
            root = StateTree.rootFromKeyMaterialsAndValueHashes(namespace, keyMaterials, valueHashes);
        } catch (RuntimeException e) {
            throw new CorruptFloorException("floor membership SMT rebuild failed for " + moduleName
                    + ": " + e.getMessage());
        }
        if (!Arrays.equals(root, mem.moduleRoot)) {
            throw new CorruptFloorException("floor membership image root mismatch for " + moduleName);
        }
    }

    private static TreeMap<String, SnapshotFloor.ModuleEntry> floorModules(SnapshotFloor floor) {
        TreeMap<String, SnapshotFloor.ModuleEntry> out = new TreeMap<>();
        for (SnapshotFloor.ModuleEntry m : floor.modules) {
            if (out.put(m.name, m) != null) {
                throw new CorruptFloorException("duplicate floor module " + m.name);
            }
        }
        return out;
    }

    private static TreeMap<String, FloorMembership.MembershipModule> membershipModules(
            FloorMembership membership) {
        TreeMap<String, FloorMembership.MembershipModule> out = new TreeMap<>();
        for (FloorMembership.MembershipModule m : membership.modules) {
            if (out.put(m.moduleName, m) != null) {
                throw new CorruptFloorException("duplicate membership module " + m.moduleName);
            }
        }
        return out;
    }

    private static boolean allZero(byte[] b) {
        if (b == null) {
            return true;
        }
        for (byte x : b) {
            if (x != 0) {
                return false;
            }
        }
        return true;
    }
}
