package net.bigtai.state;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
     * {@code lookback:finality} leaf and are required: a caller that has not
     * verified that leaf must fail closed instead of delegating the check.
     */
    public static void verify(SnapshotFloor floor, FloorMembership membership,
            Map<String, FloorMembershipImage> images, HeaderChainAnchor anchor,
            SnapshotRecords.FloorTerminator terminator, ChainIdentity identity,
            Long expectedHighestFinalizedEpoch, Boolean expectedFinalityComplete) {
        if (floor == null || membership == null || images == null || anchor == null
                || terminator == null || identity == null) {
            throw new CorruptFloorException("missing floor bundle record");
        }
        if (expectedHighestFinalizedEpoch == null || expectedFinalityComplete == null) {
            throw new CorruptFloorException(
                    "lookback:finality expectations are required for floor verification");
        }
        // Trigger the floor's structural validation.
        try {
            floor.encode();
        } catch (RuntimeException e) {
            throw new CorruptFloorException("invalid SnapshotFloor: " + e.getMessage());
        }
        if (identity.slotsPerEpoch() <= 0) {
            throw new CorruptFloorException("floor verification requires positive slotsPerEpoch");
        }
        if (floor.checkpointChainlength < 0) {
            throw new CorruptFloorException("floor checkpointChainlength must be >= 0");
        }
        if (floor.checkpointSlot < 0) {
            throw new CorruptFloorException("floor checkpointSlot must be >= 0");
        }
        if (floor.checkpointEpoch < 0) {
            throw new CorruptFloorException("floor checkpointEpoch must be >= 0");
        }
        // The checkpoint epoch is normally chainlength / slotsPerEpoch. At a
        // missed-slot epoch boundary the selected boundary beacon can sit
        // below the epoch's chainlength boundary, so the canonical logical
        // epoch can be one above the derived chainlength epoch. Never accept
        // an epoch below the derived epoch or an unbounded forward lie.
        long derivedEpoch = floor.checkpointChainlength / identity.slotsPerEpoch();
        if (floor.checkpointEpoch < derivedEpoch
                || floor.checkpointEpoch > derivedEpoch + 1L) {
            throw new CorruptFloorException("floor checkpointEpoch "
                    + floor.checkpointEpoch + " disagrees with chainlength epoch "
                    + derivedEpoch);
        }
        if (floor.checkpointEpoch == derivedEpoch + 1L) {
            long derivedBoundary = derivedEpoch * identity.slotsPerEpoch();
            boolean missedBoundary = floor.checkpointChainlength > derivedBoundary
                    && (floor.checkpointEpoch > Long.MAX_VALUE / identity.slotsPerEpoch()
                            || floor.checkpointChainlength <= floor.checkpointEpoch
                                    * identity.slotsPerEpoch());
            if (!missedBoundary) {
                throw new CorruptFloorException("floor checkpointEpoch "
                        + floor.checkpointEpoch + " is not a missed-slot boundary epoch for "
                        + "chainlength " + floor.checkpointChainlength);
            }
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
        if (h.highestFinalizedEpoch != expectedHighestFinalizedEpoch) {
            throw new CorruptFloorException("floor terminator highestFinalizedEpoch disagrees "
                    + "with lookback:finality");
        }
        if (h.finalityComplete != expectedFinalityComplete) {
            throw new CorruptFloorException("floor terminator finalityComplete disagrees "
                    + "with lookback:finality");
        }
        if (h.highestFinalizedEpoch < -1L || h.highestFinalizedEpoch > floor.checkpointEpoch - 1L) {
            throw new CorruptFloorException("floor terminator highestFinalizedEpoch out of range");
        }
        SnapshotRecords.FloorTerminator.DigestRow d = terminator.digest;
        if (!Arrays.equals(d.stateRoot, floor.stateRoot)
                || !Arrays.equals(d.snapshotId, floor.snapshotId)
                || !Arrays.equals(d.snapshotCommitment, floor.snapshotCommitment)
                || !Arrays.equals(d.coverageDigest, floor.stateCoverageDigest)) {
            throw new CorruptFloorException("floor terminator D| binding disagrees with the floor");
        }
        verifyTerminatorRows(terminator, floor, identity.slotsPerEpoch());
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
            if (snapshot) {
                if (manifestZero) {
                    throw new CorruptFloorException("snapshot floor module " + m.name
                            + " must carry a non-zero chunkManifestRoot");
                }
                if (m.chunkCount < 0) {
                    throw new CorruptFloorException("snapshot floor module " + m.name
                            + " has a negative chunkCount");
                }
                if (m.chunkCount == 0) {
                    // Canonical zero-leaf module: no chunks, EMPTY_ROOT and the
                    // canonical empty chunk-manifest root.
                    if (m.leafCount != 0
                            || !Arrays.equals(m.root, StateTree.EMPTY_ROOT)
                            || !Arrays.equals(m.chunkManifestRoot,
                                    StateTree.chunkManifestRoot(m.name, List.of()))) {
                        throw new CorruptFloorException("snapshot floor empty module " + m.name
                                + " is not canonical");
                    }
                } else if (m.leafCount == 0) {
                    throw new CorruptFloorException("snapshot floor module " + m.name
                            + " has chunks but zero leaves");
                }
            }
        }
    }

    /**
     * Validates the R17 windowed B|/C|/E| rows: exact R15 window bounds
     * relative to the floor checkpoint and verified slotsPerEpoch, canonical
     * strict ordering, and no duplicate beacon/confirmed identities.
     */
    private static void verifyTerminatorRows(SnapshotRecords.FloorTerminator terminator,
            SnapshotFloor floor, long slotsPerEpoch) {
        byte[] encoded;
        try {
            encoded = terminator.toBytes();
        } catch (RuntimeException e) {
            throw new CorruptFloorException("invalid floor terminator encoding: "
                    + e.getMessage());
        }
        SnapshotRecords.FloorTerminator reparsed;
        try {
            reparsed = SnapshotRecords.FloorTerminator.fromBytes(encoded);
        } catch (RuntimeException e) {
            throw new CorruptFloorException("floor terminator does not parse back: "
                    + e.getMessage());
        }
        if (!Arrays.equals(encoded, reparsed.toBytes())
                || !sameTerminator(terminator, reparsed)) {
            throw new CorruptFloorException("floor terminator does not round-trip canonically");
        }
        if (slotsPerEpoch <= 0) {
            throw new CorruptFloorException("floor verification requires positive slotsPerEpoch");
        }
        long checkpointCl = floor.checkpointChainlength;
        long windowStart = Math.max(0L,
                checkpointCl - SnapshotConstants.wConfirmed(slotsPerEpoch));
        Set<String> beaconHashes = new HashSet<>();
        Map<String, Long> beaconPositions = new TreeMap<>();
        SnapshotRecords.FloorTerminator.BeaconRow previousBeacon = null;
        for (SnapshotRecords.FloorTerminator.BeaconRow row : terminator.beacons) {
            if (row == null) {
                throw new CorruptFloorException("null floor terminator B| row");
            }
            if (row.chainlength < windowStart || row.chainlength > checkpointCl) {
                throw new CorruptFloorException("floor terminator B| row chainlength "
                        + row.chainlength + " outside window [" + windowStart + ", "
                        + checkpointCl + "]");
            }
            if (row.epoch != row.chainlength / slotsPerEpoch) {
                throw new CorruptFloorException("floor terminator B| row epoch " + row.epoch
                        + " != chainlength/slotsPerEpoch at " + row.chainlength);
            }
            if (previousBeacon != null
                    && SnapshotRecords.FloorTerminator.BEACON_ORDER.compare(previousBeacon, row)
                            >= 0) {
                throw new CorruptFloorException("floor terminator B| rows are not strictly "
                        + "canonically ordered");
            }
            String beaconHex = java.util.HexFormat.of().formatHex(row.beaconHash);
            if (!beaconHashes.add(beaconHex)) {
                throw new CorruptFloorException("duplicate floor terminator B| beacon "
                        + beaconHex);
            }
            beaconPositions.put(beaconHex, row.chainlength);
            previousBeacon = row;
        }
        Set<String> confirmedBlocks = new HashSet<>();
        SnapshotRecords.FloorTerminator.ConfirmedRow previousConfirmed = null;
        for (SnapshotRecords.FloorTerminator.ConfirmedRow row : terminator.confirmed) {
            if (row == null) {
                throw new CorruptFloorException("null floor terminator C| row");
            }
            if (row.confirmingChainlength < windowStart || row.confirmingChainlength > checkpointCl) {
                throw new CorruptFloorException("floor terminator C| row confirmingChainlength "
                        + row.confirmingChainlength + " outside window [" + windowStart + ", "
                        + checkpointCl + "]");
            }
            if (previousConfirmed != null
                    && SnapshotRecords.FloorTerminator.CONFIRMED_ORDER.compare(previousConfirmed,
                            row) >= 0) {
                throw new CorruptFloorException("floor terminator C| rows are not strictly "
                        + "canonically ordered");
            }
            String blockHex = java.util.HexFormat.of().formatHex(row.blockHash);
            if (!confirmedBlocks.add(blockHex)) {
                throw new CorruptFloorException("duplicate floor terminator C| block "
                        + blockHex);
            }
            if (row.confirmingBeacon == null) {
                throw new CorruptFloorException("floor terminator C| row lacks a confirming "
                        + "beacon");
            }
            String beaconHex = java.util.HexFormat.of().formatHex(row.confirmingBeacon);
            Long beaconCl = beaconPositions.get(beaconHex);
            if (beaconCl == null || beaconCl != row.confirmingChainlength) {
                throw new CorruptFloorException("floor terminator C| confirming beacon "
                        + beaconHex + " is not a matching B| row");
            }
            previousConfirmed = row;
        }
        SnapshotRecords.FloorTerminator.EventRow previousEvent = null;
        for (SnapshotRecords.FloorTerminator.EventRow row : terminator.events) {
            if (row == null) {
                throw new CorruptFloorException("null floor terminator E| row");
            }
            if (row.position < windowStart || row.position > checkpointCl) {
                throw new CorruptFloorException("floor terminator E| row position "
                        + row.position + " outside window [" + windowStart + ", "
                        + checkpointCl + "]");
            }
            if (row.kind == '|' || row.kind == '\n' || row.kind == '\r') {
                throw new CorruptFloorException("invalid floor terminator E| kind");
            }
            if (previousEvent != null
                    && SnapshotRecords.FloorTerminator.EVENT_ORDER.compare(previousEvent, row)
                            >= 0) {
                throw new CorruptFloorException("floor terminator E| rows are not strictly "
                        + "canonically ordered or contain a duplicate");
            }
            previousEvent = row;
        }
    }

    private static boolean sameTerminator(SnapshotRecords.FloorTerminator a,
            SnapshotRecords.FloorTerminator b) {
        if (a == null || b == null || a.header == null || b.header == null
                || a.digest == null || b.digest == null) {
            return false;
        }
        if (!Arrays.equals(a.header.checkpointHash, b.header.checkpointHash)
                || a.header.chainlength != b.header.chainlength
                || a.header.epoch != b.header.epoch
                || a.header.slot != b.header.slot
                || a.header.highestFinalizedEpoch != b.header.highestFinalizedEpoch
                || a.header.finalityComplete != b.header.finalityComplete) {
            return false;
        }
        if (!Arrays.equals(a.digest.stateRoot, b.digest.stateRoot)
                || !Arrays.equals(a.digest.snapshotId, b.digest.snapshotId)
                || !Arrays.equals(a.digest.snapshotCommitment, b.digest.snapshotCommitment)
                || !Arrays.equals(a.digest.coverageDigest, b.digest.coverageDigest)) {
            return false;
        }
        if (a.beacons.size() != b.beacons.size()
                || a.confirmed.size() != b.confirmed.size()
                || a.events.size() != b.events.size()) {
            return false;
        }
        for (int i = 0; i < a.beacons.size(); i++) {
            SnapshotRecords.FloorTerminator.BeaconRow x = a.beacons.get(i);
            SnapshotRecords.FloorTerminator.BeaconRow y = b.beacons.get(i);
            if (x == null || y == null
                    || !Arrays.equals(x.beaconHash, y.beaconHash)
                    || x.chainlength != y.chainlength || x.epoch != y.epoch
                    || x.epochStart != y.epochStart) {
                return false;
            }
        }
        for (int i = 0; i < a.confirmed.size(); i++) {
            SnapshotRecords.FloorTerminator.ConfirmedRow x = a.confirmed.get(i);
            SnapshotRecords.FloorTerminator.ConfirmedRow y = b.confirmed.get(i);
            if (x == null || y == null
                    || !Arrays.equals(x.blockHash, y.blockHash)
                    || x.confirmingChainlength != y.confirmingChainlength
                    || !Arrays.equals(x.confirmingBeacon, y.confirmingBeacon)) {
                return false;
            }
        }
        for (int i = 0; i < a.events.size(); i++) {
            SnapshotRecords.FloorTerminator.EventRow x = a.events.get(i);
            SnapshotRecords.FloorTerminator.EventRow y = b.events.get(i);
            if (x == null || y == null
                    || x.position != y.position
                    || !Arrays.equals(x.blockHash, y.blockHash)
                    || x.kind != y.kind
                    || !Arrays.equals(x.pubkey, y.pubkey)
                    || x.amount == null || y.amount == null
                    || !x.amount.equals(y.amount)
                    || !Arrays.equals(x.withdrawalCredentials, y.withdrawalCredentials)
                    || !Arrays.equals(x.txHash, y.txHash)
                    || x.activation != y.activation
                    || x.evaluationEpoch != y.evaluationEpoch
                    || !Arrays.equals(x.confirmingBeacon, y.confirmingBeacon)
                    || x.bondOutputIndex != y.bondOutputIndex
                    || x.applied != y.applied) {
                return false;
            }
        }
        return true;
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
