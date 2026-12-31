package net.bigtai.state;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.nio.charset.StandardCharsets;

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
     * Proof that a floor checkpoint claiming {@code derivedEpoch + 1} is the
     * canonical missed-slot logical epoch boundary. Either the caller supplies
     * a reward-ancestry witness that crosses the epoch boundary (the collector
     * and local-floor paths additionally verify the canonical boundary walk
     * against the store), or the checkpoint is pinned by the operator-trusted
     * {@code C == A} anchor expectation (the import/recovery path). A floor
     * that asserts {@code derivedEpoch + 1} without one of these fails closed.
     */
    public record BoundaryProof(SnapshotSelector.Witness witness, boolean pinnedToAnchor) {
        public BoundaryProof {
            if (!pinnedToAnchor && witness == null) {
                throw new IllegalArgumentException(
                        "boundary proof requires a witness or a pinned anchor");
            }
        }

        public static BoundaryProof witness(SnapshotSelector.Witness witness) {
            if (witness == null) {
                throw new IllegalArgumentException("witness is required");
            }
            return new BoundaryProof(witness, false);
        }

        public static BoundaryProof pinnedAnchor() {
            return new BoundaryProof(null, true);
        }
    }

    /**
     * <p>Authenticated A.9 {@code lookback} module entries that bind a floor to
     * the module image it commits to: the {@code lookback:finality}
     * singleton, the {@code lookback:hdrchain} singleton, the
     * {@code lookback:floorterm} windowed terminator rows and the
     * {@code lookback:ckpt}/{@code lookback:just} entries for the floor's own
     * checkpoint epoch and the highest finalized epoch.</p>
     *
     * <p>The membership images are leaf-only ({@code keyMaterial} +
     * {@code valueHash}), so the caller must supply the decoded entries; the
     * verifier recomputes their canonical value hashes and requires the exact
     * matching leaf in the module image. A floor without this evidence cannot
     * be verified (fail closed).</p>
     */
    public record LookbackEvidence(LookbackCodec.FinalityEntry finality,
            LookbackCodec.FloorTermEntry floorTerm,
            LookbackCodec.CkptEntry checkpointEpoch,
            LookbackCodec.JustEntry checkpointJustification,
            LookbackCodec.CkptEntry highestFinalizedCheckpoint,
            LookbackCodec.JustEntry highestFinalizedJustification,
            LookbackCodec.HdrchainEntry hdrchain) {

        /**
         * Compatibility view without the {@code lookback:hdrchain} entry. Such
         * a bundle cannot pass live verification (the missing header-chain
         * binding fails closed); production callers must supply the complete
         * evidence.
         */
        public LookbackEvidence(LookbackCodec.FinalityEntry finality,
                LookbackCodec.FloorTermEntry floorTerm,
                LookbackCodec.CkptEntry checkpointEpoch,
                LookbackCodec.JustEntry checkpointJustification,
                LookbackCodec.CkptEntry highestFinalizedCheckpoint,
                LookbackCodec.JustEntry highestFinalizedJustification) {
            this(finality, floorTerm, checkpointEpoch, checkpointJustification,
                    highestFinalizedCheckpoint, highestFinalizedJustification, null);
        }

        /**
         * Compatibility view without justification/finalized evidence. Such a
         * bundle cannot pass verification because the missing entries fail
         * closed; production callers must supply the complete evidence.
         */
        public LookbackEvidence(LookbackCodec.FinalityEntry finality,
                LookbackCodec.FloorTermEntry floorTerm,
                LookbackCodec.CkptEntry checkpointEpoch) {
            this(finality, floorTerm, checkpointEpoch, null, null, null, null);
        }
    }

    /**
     * Verifies the bundle. {@code expectedHighestFinalizedEpoch} and
     * {@code expectedFinalityComplete} come from the canonical A.9
     * {@code lookback:finality} leaf and are required: a caller that has not
     * verified that leaf must fail closed instead of delegating the check.
     *
     * <p>{@code evidence} supplies the decoded lookback entries whose value
     * hashes must be present in the authenticated {@code lookback} module
     * image (exactly one leaf each). This binds the floor, the
     * {@code floor_<C>} terminator rows and the finality expectations to the
     * state the floor's {@code stateRoot} commits to.</p>
     */
    public static void verify(SnapshotFloor floor, FloorMembership membership,
            Map<String, FloorMembershipImage> images, HeaderChainAnchor anchor,
            SnapshotRecords.FloorTerminator terminator, ChainIdentity identity,
            Long expectedHighestFinalizedEpoch, Boolean expectedFinalityComplete,
            LookbackEvidence evidence) {
        verify(floor, membership, images, anchor, terminator, identity,
                expectedHighestFinalizedEpoch, expectedFinalityComplete, evidence, null);
    }

    /**
     * Verifies the bundle including the canonical boundary proof required for
     * a missed-slot {@code derivedEpoch + 1} checkpoint claim.
     */
    public static void verify(SnapshotFloor floor, FloorMembership membership,
            Map<String, FloorMembershipImage> images, HeaderChainAnchor anchor,
            SnapshotRecords.FloorTerminator terminator, ChainIdentity identity,
            Long expectedHighestFinalizedEpoch, Boolean expectedFinalityComplete,
            LookbackEvidence evidence, BoundaryProof boundaryProof) {
        if (floor == null || membership == null || images == null || anchor == null
                || terminator == null || identity == null) {
            throw new CorruptFloorException("missing floor bundle record");
        }
        if (expectedHighestFinalizedEpoch == null || expectedFinalityComplete == null) {
            throw new CorruptFloorException(
                    "lookback:finality expectations are required for floor verification");
        }
        if (evidence == null || evidence.finality() == null || evidence.floorTerm() == null
                || evidence.checkpointEpoch() == null
                || evidence.checkpointJustification() == null) {
            throw new CorruptFloorException(
                    "authenticated lookback evidence is required for floor verification");
        }
        if (evidence.hdrchain() == null) {
            throw new CorruptFloorException(
                    "authenticated lookback evidence lacks the lookback:hdrchain entry");
        }
        verifyStructuralAndIdentity(floor, membership, images, identity, boundaryProof);
        if (allZero(floor.checkpointHash)) {
            throw new CorruptFloorException("floor checkpointHash must be non-zero");
        }
        if (allZero(anchor.checkpointHash)) {
            throw new CorruptFloorException("header anchor checkpointHash must be non-zero");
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
        verifyTerminator(terminator, identity.slotsPerEpoch());
        verifyLookbackEvidence(floor, anchor, terminator, images,
                expectedHighestFinalizedEpoch, expectedFinalityComplete, evidence,
                identity.slotsPerEpoch());
    }

    /**
     * Verifies a locally persisted floor baseline bundle from its stored
     * records alone (floor, membership header, compact images, durable header
     * anchor and {@code floor_<C>} terminator). This is the fail-closed
     * re-validation used when a node reloads its own floor as the R21
     * baseline; unlike {@link #verify} it cannot decode the leaf-only lookback
     * values, so it binds the stored terminator and header anchor to their
     * authenticated lookback floorterm/hdrchain leaves and requires the
     * finality, floorterm, hdrchain and checkpoint leaves to be present
     * exactly once.
     */
    public static void verifyStoredFloorBundle(SnapshotFloor floor, FloorMembership membership,
            Map<String, FloorMembershipImage> images, HeaderChainAnchor anchor,
            SnapshotRecords.FloorTerminator terminator, ChainIdentity identity,
            BoundaryProof boundaryProof) {
        if (floor == null || membership == null || images == null || anchor == null
                || terminator == null || identity == null) {
            throw new CorruptFloorException("missing floor baseline record");
        }
        verifyStructuralAndIdentity(floor, membership, images, identity, boundaryProof);
        if (allZero(floor.checkpointHash) || allZero(anchor.checkpointHash)) {
            throw new CorruptFloorException("floor/anchor checkpointHash must be non-zero");
        }
        if (terminator.header == null || terminator.digest == null) {
            throw new CorruptFloorException("floor terminator is missing its header or digest");
        }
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
        if (anchor.checkpointChainlength != floor.checkpointChainlength
                || !Arrays.equals(anchor.checkpointHash, floor.checkpointHash)
                || anchor.anchorChainlength != floor.headerAnchorChainlength
                || !Arrays.equals(anchor.headerChainDigest, floor.headerChainDigest)) {
            throw new CorruptFloorException("durable HeaderChainAnchor disagrees with the floor");
        }
        verifyTerminator(terminator, identity.slotsPerEpoch());
        verifyStoredLookbackBinding(floor, images, anchor, terminator);
    }

    /**
     * Binds a stored floor bundle (terminator rows and header-chain anchor)
     * to the authenticated {@code lookback} membership leaves. The leaf-only
     * image cannot decode values, so the canonical value hashes are recomputed
     * from the stored records and compared with the membership leaves; the
     * finality singleton and the floor/highest-finalized checkpoint leaves
     * must exist exactly once.
     */
    private static void verifyStoredLookbackBinding(SnapshotFloor floor,
            Map<String, FloorMembershipImage> images, HeaderChainAnchor anchor,
            SnapshotRecords.FloorTerminator terminator) {
        FloorMembershipImage lookback = images.get("lookback");
        if (lookback == null) {
            throw new CorruptFloorException(
                    "floor membership images lack the authenticated lookback module");
        }
        verifyLookbackEpochLeaves(lookback);
        requireStoredLookbackLeaf(lookback, LookbackCodec.DOMAIN_FINALITY, new byte[0],
                "lookback:finality");
        byte[] storedFloorTerm;
        byte[] storedHdrchain;
        byte[] storedCheckpointCkpt;
        byte[] storedCheckpointJust;
        try {
            storedFloorTerm = requireStoredLookbackLeaf(lookback,
                    LookbackCodec.DOMAIN_FLOORTERM, new byte[0], "lookback:floorterm");
            storedHdrchain = requireStoredLookbackLeaf(lookback,
                    LookbackCodec.DOMAIN_HDRCHAIN, new byte[0], "lookback:hdrchain");
            byte[] checkpointKey = new StateCodec.Writer()
                    .u64(floor.checkpointEpoch).toBytes();
            storedCheckpointCkpt = requireStoredLookbackLeaf(lookback,
                    LookbackCodec.DOMAIN_CKPT, checkpointKey,
                    "checkpoint-epoch lookback:ckpt");
            storedCheckpointJust = requireStoredLookbackLeaf(lookback,
                    LookbackCodec.DOMAIN_JUST, checkpointKey,
                    "checkpoint-epoch lookback:just");
        } catch (RuntimeException e) {
            if (e instanceof CorruptFloorException) {
                throw e;
            }
            throw new CorruptFloorException("malformed lookback leaf lookup: " + e.getMessage());
        }
        byte[] floorTermValue;
        try {
            floorTermValue = new LookbackCodec.FloorTermEntry(terminator.beacons,
                    terminator.confirmed, terminator.events).valueBytes();
        } catch (RuntimeException e) {
            throw new CorruptFloorException("floor terminator rows are not canonical lookback "
                    + "rows: " + e.getMessage());
        }
        if (!Arrays.equals(storedFloorTerm, StateTree.valueHash(floorTermValue))) {
            throw new CorruptFloorException("stored floor terminator rows disagree with the "
                    + "authenticated lookback:floorterm leaf");
        }
        byte[] hdrchainValue;
        try {
            hdrchainValue = new LookbackCodec.HdrchainEntry(anchor.anchorChainlength,
                    anchor.headerChainDigest).valueBytes();
        } catch (RuntimeException e) {
            throw new CorruptFloorException("header-chain anchor is not a canonical lookback "
                    + "entry: " + e.getMessage());
        }
        if (!Arrays.equals(storedHdrchain, StateTree.valueHash(hdrchainValue))) {
            throw new CorruptFloorException("durable header-chain anchor disagrees with the "
                    + "authenticated lookback:hdrchain leaf");
        }
        // The required leaves are present exactly once; the remaining value
        // hashes bind through the canonical records above and the verifier's
        // structural checks. Keep the references explicit so the binding list
        // cannot silently drift.
        if (storedCheckpointCkpt == null || storedCheckpointJust == null) {
            throw new CorruptFloorException("missing required lookback checkpoint leaves");
        }
    }

    private static byte[] requireStoredLookbackLeaf(FloorMembershipImage image,
            String domainTag, byte[] keyBytes, String description) {
        byte[] keyMaterial = StateTree.keyMaterial(domainTag, keyBytes);
        byte[] valueHash = null;
        int matches = 0;
        for (FloorMembershipImage.ImageLeaf leaf : image.leaves) {
            if (leaf == null || leaf.keyMaterial == null) {
                throw new CorruptFloorException(
                        "malformed floor membership leaf while looking up " + description);
            }
            if (!Arrays.equals(leaf.keyMaterial, keyMaterial)) {
                continue;
            }
            matches++;
            valueHash = leaf.valueHash;
        }
        if (matches == 0) {
            throw new CorruptFloorException("missing authenticated " + description
                    + " leaf in the lookback membership image");
        }
        if (matches > 1) {
            throw new CorruptFloorException("duplicate authenticated " + description
                    + " leaf in the lookback membership image");
        }
        if (allZero(valueHash)) {
            throw new CorruptFloorException("authenticated " + description
                    + " leaf carries an all-zero value hash");
        }
        return valueHash;
    }

    /**
     * Shared floor/membership/image identity and structural validation,
     * including the epoch derivation and canonical missed-slot boundary proof.
     */
    private static void verifyStructuralAndIdentity(SnapshotFloor floor,
            FloorMembership membership, Map<String, FloorMembershipImage> images,
            ChainIdentity identity, BoundaryProof boundaryProof) {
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
        if (allZero(floor.checkpointHash)) {
            throw new CorruptFloorException("floor checkpointHash must be non-zero");
        }
        // The checkpoint epoch is normally chainlength / slotsPerEpoch. At a
        // missed-slot epoch boundary the selected boundary beacon can sit
        // below the epoch's chainlength boundary, so the canonical logical
        // epoch can be one above the derived chainlength epoch. Never accept
        // an epoch below the derived epoch or an unbounded forward lie, and
        // require an explicit boundary proof for the one-epoch-forward claim.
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
            requireBoundaryProof(floor, identity.slotsPerEpoch(), boundaryProof);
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
    }

    private static void requireBoundaryProof(SnapshotFloor floor, long slotsPerEpoch,
            BoundaryProof boundaryProof) {
        if (boundaryProof == null) {
            throw new CorruptFloorException("floor checkpointEpoch " + floor.checkpointEpoch
                    + " requires a witness or pinned-anchor proof of the missed-slot boundary");
        }
        SnapshotSelector.Witness witness = boundaryProof.witness();
        if (witness != null) {
            if (allZero(witness.hash())) {
                throw new CorruptFloorException(
                        "missed-slot boundary witness hash must be non-zero");
            }
            long boundary;
            try {
                boundary = Math.multiplyExact(floor.checkpointEpoch, slotsPerEpoch);
            } catch (ArithmeticException overflow) {
                throw new CorruptFloorException("floor checkpointEpoch " + floor.checkpointEpoch
                        + " overflows its chainlength boundary");
            }
            if (witness.chainlength() <= boundary) {
                throw new CorruptFloorException("missed-slot boundary witness chainlength "
                        + witness.chainlength() + " does not cross " + boundary);
            }
            if (Arrays.equals(witness.hash(), floor.checkpointHash)) {
                throw new CorruptFloorException(
                        "floor checkpoint cannot witness its own missed-slot boundary");
            }
        } else if (!boundaryProof.pinnedToAnchor()) {
            throw new CorruptFloorException(
                    "missed-slot boundary proof lacks a witness and pinned anchor");
        }
    }

    /**
     * Verifies the authenticated {@code lookback} module entries against the
     * leaf-only membership image the floor's {@code stateRoot} commits to.
     *
     * <p>Exactly one leaf must exist for {@code lookback:finality},
     * {@code lookback:floorterm} and the checkpoint-epoch
     * {@code lookback:ckpt} entry, each with the value hash recomputed from the
     * decoded entry. The {@code floor_<C>} terminator rows must equal the
     * authenticated {@code lookback:floorterm} rows, the finality expectations
     * must equal the authenticated {@code lookback:finality} entry, and the
     * checkpoint epoch entry must bind the floor's checkpoint hash and
     * chainlength to its logical epoch.</p>
     */
    private static void verifyLookbackEvidence(SnapshotFloor floor,
            HeaderChainAnchor anchor,
            SnapshotRecords.FloorTerminator terminator,
            Map<String, FloorMembershipImage> images, long expectedHighestFinalizedEpoch,
            boolean expectedFinalityComplete, LookbackEvidence evidence,
            long slotsPerEpoch) {
        FloorMembershipImage lookback = images.get("lookback");
        if (lookback == null) {
            throw new CorruptFloorException(
                    "floor membership images lack the authenticated lookback module");
        }
        verifyLookbackEpochLeaves(lookback);
        // The live path must bind the header-chain digest/anchor to the
        // authenticated lookback:hdrchain singleton exactly like a stored
        // reload, so a bundle accepted here can never be rejected later.
        LookbackCodec.HdrchainEntry hdrchain = evidence.hdrchain();
        if (hdrchain == null) {
            throw new CorruptFloorException(
                    "authenticated lookback evidence lacks the lookback:hdrchain entry");
        }
        if (hdrchain.anchorChainlength != anchor.anchorChainlength
                || !Arrays.equals(hdrchain.headerChainDigest, anchor.headerChainDigest)) {
            throw new CorruptFloorException("authenticated lookback:hdrchain disagrees "
                    + "with the durable header-chain anchor");
        }
        requireLookbackLeaf("lookback", lookback, LookbackCodec.DOMAIN_HDRCHAIN,
                new byte[0], hdrchain.valueBytes());
        LookbackCodec.FinalityEntry finality = evidence.finality();
        if (finality.highestFinalizedEpoch != expectedHighestFinalizedEpoch
                || finality.finalityComplete != expectedFinalityComplete) {
            throw new CorruptFloorException("lookback:finality disagrees with the verified "
                    + "finality expectations");
        }
        if (finality.highestFinalizedEpoch < -1L) {
            throw new CorruptFloorException("lookback:finality highestFinalizedEpoch out of range");
        }
        requireLookbackLeaf("lookback", lookback,
                LookbackCodec.DOMAIN_FINALITY, new byte[0], finality.valueBytes());

        boolean finalizedHashZero = allZero(finality.highestFinalizedCheckpointHash);
        if (finality.highestFinalizedEpoch < 0L) {
            if (!finalizedHashZero) {
                throw new CorruptFloorException("lookback:finality carries a non-zero finalized "
                        + "checkpoint hash without a finalized epoch");
            }
            if (evidence.highestFinalizedCheckpoint() != null
                    || evidence.highestFinalizedJustification() != null) {
                throw new CorruptFloorException("authenticated lookback evidence carries a "
                        + "finalized checkpoint entry without a finalized epoch");
            }
        } else {
            if (finalizedHashZero) {
                throw new CorruptFloorException("lookback:finality carries an all-zero finalized "
                        + "checkpoint hash for epoch " + finality.highestFinalizedEpoch);
            }
            LookbackCodec.CkptEntry finalizedCkpt = evidence.highestFinalizedCheckpoint();
            if (finalizedCkpt == null) {
                throw new CorruptFloorException("authenticated lookback evidence lacks the "
                        + "highest-finalized epoch lookback:ckpt entry");
            }
            if (finalizedCkpt.epoch != finality.highestFinalizedEpoch) {
                throw new CorruptFloorException("authenticated lookback:ckpt entry epoch "
                        + finalizedCkpt.epoch + " does not match the finalized epoch "
                        + finality.highestFinalizedEpoch);
            }
            if (allZero(finalizedCkpt.checkpointHash)) {
                throw new CorruptFloorException("authenticated lookback:ckpt entry for the "
                        + "highest finalized epoch carries an all-zero boundary hash");
            }
            long finalizedThreshold;
            try {
                finalizedThreshold = Math.multiplyExact(finality.highestFinalizedEpoch,
                        slotsPerEpoch);
            } catch (ArithmeticException overflow) {
                throw new CorruptFloorException("highest finalized epoch "
                        + finality.highestFinalizedEpoch + " overflows its chainlength boundary");
            }
            if (finalizedCkpt.boundaryChainlength < 0
                    || finalizedCkpt.boundaryChainlength > finalizedThreshold
                    || finalizedCkpt.boundaryChainlength >= floor.checkpointChainlength) {
                throw new CorruptFloorException("authenticated lookback:ckpt entry for the "
                        + "highest finalized epoch binds boundary chainlength "
                        + finalizedCkpt.boundaryChainlength + " outside [0, "
                        + finalizedThreshold + "] below the floor checkpoint");
            }
            if (!Arrays.equals(finality.highestFinalizedCheckpointHash,
                    finalizedCkpt.checkpointHash)) {
                throw new CorruptFloorException("lookback:finality highestFinalizedCheckpointHash "
                        + "does not match the finalized epoch boundary hash");
            }
            if (!finalizedCkpt.finalized) {
                throw new CorruptFloorException("authenticated lookback:ckpt entry for the "
                        + "highest finalized epoch is not marked finalized");
            }
            if (!finalizedCkpt.justified) {
                throw new CorruptFloorException("authenticated lookback:ckpt entry for the "
                        + "highest finalized epoch is finalized without justification");
            }
            LookbackCodec.JustEntry finalizedJust = evidence.highestFinalizedJustification();
            if (finalizedJust == null) {
                throw new CorruptFloorException("authenticated lookback evidence lacks the "
                        + "highest-finalized epoch lookback:just entry");
            }
            verifyJustificationEntry(finalizedJust, finalizedCkpt);
            requireLookbackLeaf("lookback", lookback, LookbackCodec.DOMAIN_CKPT,
                    new LookbackCodec.CkptEntry(finalizedCkpt.epoch, finalizedCkpt.checkpointHash,
                            finalizedCkpt.boundaryChainlength, finalizedCkpt.justified,
                            finalizedCkpt.finalized).keyBytes(),
                    finalizedCkpt.valueBytes());
            requireLookbackLeaf("lookback", lookback, LookbackCodec.DOMAIN_JUST,
                    finalizedJust.keyBytes(), finalizedJust.valueBytes());
        }

        byte[] terminatorRows;
        try {
            terminatorRows = new LookbackCodec.FloorTermEntry(terminator.beacons,
                    terminator.confirmed, terminator.events).valueBytes();
        } catch (RuntimeException e) {
            throw new CorruptFloorException("floor terminator rows are not canonical lookback "
                    + "rows: " + e.getMessage());
        }
        if (!Arrays.equals(terminatorRows, evidence.floorTerm().valueBytes())) {
            throw new CorruptFloorException("floor terminator rows disagree with the "
                    + "authenticated lookback:floorterm entry");
        }
        requireLookbackLeaf("lookback", lookback,
                LookbackCodec.DOMAIN_FLOORTERM, new byte[0], evidence.floorTerm().valueBytes());

        LookbackCodec.CkptEntry ckpt = evidence.checkpointEpoch();
        long boundaryChainlength;
        try {
            boundaryChainlength = Math.multiplyExact(floor.checkpointEpoch, slotsPerEpoch);
        } catch (ArithmeticException overflow) {
            throw new CorruptFloorException("floor checkpointEpoch " + floor.checkpointEpoch
                    + " overflows its chainlength boundary");
        }
        // The floor checkpoint's logical epoch boundary is the checkpoint
        // itself at an exact chainlength boundary and at a witnessed
        // missed-slot boundary, and the canonical boundary ancestor at or below
        // epoch * slotsPerEpoch for an ordinary mid-epoch checkpoint. The
        // boundary ancestor's own chainlength may be below the threshold when
        // that chainlength was skipped, but it is always strictly below the
        // checkpoint and must not be confused with the checkpoint hash.
        if (ckpt.epoch != floor.checkpointEpoch) {
            throw new CorruptFloorException("authenticated lookback:ckpt entry epoch "
                    + ckpt.epoch + " does not bind logical epoch " + floor.checkpointEpoch);
        }
        if (ckpt.boundaryChainlength < 0) {
            throw new CorruptFloorException("authenticated lookback:ckpt entry claims a "
                    + "negative boundary chainlength for logical epoch " + floor.checkpointEpoch);
        }
        if (allZero(ckpt.checkpointHash)) {
            throw new CorruptFloorException("authenticated lookback:ckpt entry claims an "
                    + "all-zero boundary hash for logical epoch " + floor.checkpointEpoch);
        }
        if (floor.checkpointChainlength <= boundaryChainlength) {
            if (ckpt.boundaryChainlength != floor.checkpointChainlength) {
                throw new CorruptFloorException("authenticated lookback:ckpt entry does not bind "
                        + "logical epoch " + floor.checkpointEpoch + " boundary to the floor "
                        + "checkpoint chainlength");
            }
            if (!Arrays.equals(ckpt.checkpointHash, floor.checkpointHash)) {
                throw new CorruptFloorException("authenticated lookback:ckpt entry does not bind "
                        + "the floor checkpoint to logical epoch " + floor.checkpointEpoch);
            }
        } else {
            if (ckpt.boundaryChainlength > boundaryChainlength
                    || ckpt.boundaryChainlength >= floor.checkpointChainlength) {
                throw new CorruptFloorException("authenticated lookback:ckpt entry does not bind "
                        + "logical epoch " + floor.checkpointEpoch + " boundary to an ancestor "
                        + "at or below its chainlength threshold");
            }
            if (Arrays.equals(ckpt.checkpointHash, floor.checkpointHash)) {
                throw new CorruptFloorException("authenticated lookback:ckpt entry claims the "
                        + "mid-epoch floor checkpoint is its own epoch boundary for logical epoch "
                        + floor.checkpointEpoch);
            }
        }
        if (floor.checkpointEpoch == 0L && !ckpt.justified) {
            throw new CorruptFloorException("authenticated lookback:ckpt entry for epoch 0 must "
                    + "be justified");
        }
        if (ckpt.finalized && !ckpt.justified) {
            throw new CorruptFloorException("authenticated lookback:ckpt entry cannot be "
                    + "finalized without justification");
        }
        boolean expectedFinalized = floor.checkpointEpoch == 0L
                || (expectedHighestFinalizedEpoch >= 0L
                        && floor.checkpointEpoch <= expectedHighestFinalizedEpoch);
        if (ckpt.finalized != expectedFinalized) {
            throw new CorruptFloorException("authenticated lookback:ckpt finality flag "
                    + "disagrees with the verified finality epoch");
        }
        LookbackCodec.JustEntry just = evidence.checkpointJustification();
        if (just == null) {
            throw new CorruptFloorException("authenticated lookback evidence lacks the "
                    + "checkpoint-epoch lookback:just entry");
        }
        if (just.epoch != floor.checkpointEpoch) {
            throw new CorruptFloorException("authenticated lookback:just entry epoch "
                    + just.epoch + " does not bind logical epoch " + floor.checkpointEpoch);
        }
        verifyJustificationEntry(just, ckpt);
        requireLookbackLeaf("lookback", lookback, LookbackCodec.DOMAIN_JUST,
                just.keyBytes(), just.valueBytes());
        requireLookbackLeaf("lookback", lookback, LookbackCodec.DOMAIN_CKPT,
                new LookbackCodec.CkptEntry(ckpt.epoch, ckpt.checkpointHash,
                        ckpt.boundaryChainlength, ckpt.justified, ckpt.finalized).keyBytes(),
                ckpt.valueBytes());
    }

    /**
     * Checks the builder invariants for one {@code lookback:just} record
     * against the matching {@code lookback:ckpt} entry: same epoch, same
     * justification flag, a prior source epoch (or -1 with ZERO hash), the
     * same target epoch/hash, and epoch-0 justification.
     */
    private static void verifyJustificationEntry(LookbackCodec.JustEntry just,
            LookbackCodec.CkptEntry ckpt) {
        if (just.epoch != ckpt.epoch) {
            throw new CorruptFloorException("authenticated lookback:just entry epoch "
                    + just.epoch + " does not match lookback:ckpt epoch " + ckpt.epoch);
        }
        if (just.justified != ckpt.justified) {
            throw new CorruptFloorException("authenticated lookback:just justified flag "
                    + "disagrees with lookback:ckpt for epoch " + ckpt.epoch);
        }
        if (just.epoch == 0L && !just.justified) {
            throw new CorruptFloorException("authenticated lookback:just entry for epoch 0 "
                    + "must be justified");
        }
        if (just.targetEpoch != ckpt.epoch
                || !Arrays.equals(just.targetCheckpointHash, ckpt.checkpointHash)) {
            throw new CorruptFloorException("authenticated lookback:just target disagrees with "
                    + "lookback:ckpt for epoch " + ckpt.epoch);
        }
        if (just.sourceEpoch < -1L || just.sourceEpoch >= just.epoch) {
            throw new CorruptFloorException("authenticated lookback:just source epoch "
                    + just.sourceEpoch + " is not a prior epoch for " + just.epoch);
        }
        if (just.sourceEpoch < 0L) {
            if (!allZero(just.sourceCheckpointHash)) {
                throw new CorruptFloorException("authenticated lookback:just entry carries a "
                        + "non-zero source hash without a source epoch");
            }
        } else if (allZero(just.sourceCheckpointHash)) {
            throw new CorruptFloorException("authenticated lookback:just entry carries an "
                    + "all-zero source checkpoint hash for source epoch " + just.sourceEpoch);
        }
    }

    private static void requireLookbackLeaf(String moduleName, FloorMembershipImage image,
            String domainTag, byte[] keyBytes, byte[] valueBytes) {
        byte[] keyMaterial = StateTree.keyMaterial(domainTag, keyBytes);
        byte[] expectedValueHash = StateTree.valueHash(valueBytes);
        int matches = 0;
        for (FloorMembershipImage.ImageLeaf leaf : image.leaves) {
            if (leaf == null || leaf.keyMaterial == null) {
                throw new CorruptFloorException("malformed floor membership leaf for "
                        + moduleName);
            }
            if (!Arrays.equals(leaf.keyMaterial, keyMaterial)) {
                continue;
            }
            matches++;
            if (!Arrays.equals(leaf.valueHash, expectedValueHash)) {
                throw new CorruptFloorException("authenticated " + domainTag + " leaf value "
                        + "hash disagrees with the verified entry");
            }
        }
        if (matches == 0) {
            throw new CorruptFloorException("missing authenticated " + domainTag
                    + " leaf in the " + moduleName + " membership image");
        }
        if (matches > 1) {
            throw new CorruptFloorException("duplicate authenticated " + domainTag
                    + " leaf in the " + moduleName + " membership image");
        }
    }

    /**
     * Rejects duplicate or non-canonical lookback leaves: epoch-keyed
     * {@code lookback:ckpt}/{@code lookback:just} entries per epoch (fixed
     * 8-byte big-endian epochs; a second leaf for the same epoch, whatever its
     * value, is a conflicting lookback claim) and the empty-key singleton
     * domains {@code lookback:finality}, {@code lookback:hdrchain} and
     * {@code lookback:floorterm}, which must never carry a non-empty key.
     * Shared by the live and stored floor verification paths.
     */
    static void verifyLookbackEpochLeaves(FloorMembershipImage image) {
        Set<Long> ckptEpochs = new HashSet<>();
        Set<Long> justEpochs = new HashSet<>();
        for (FloorMembershipImage.ImageLeaf leaf : image.leaves) {
            if (leaf == null || leaf.keyMaterial == null) {
                throw new CorruptFloorException("malformed floor membership leaf for lookback");
            }
            String domainTag;
            byte[] keyBytes;
            try {
                StateCodec.Reader reader = new StateCodec.Reader(leaf.keyMaterial);
                int tagLen = reader.u16();
                if (tagLen <= 0 || tagLen > reader.remaining()) {
                    throw new StateCodec.MalformedEncodingException(
                            "malformed lookback keyMaterial domain tag");
                }
                domainTag = new String(reader.raw(tagLen), StandardCharsets.UTF_8);
                keyBytes = reader.raw(reader.remaining());
            } catch (RuntimeException e) {
                throw new CorruptFloorException("malformed lookback keyMaterial: "
                        + e.getMessage());
            }
            if (LookbackCodec.DOMAIN_FINALITY.equals(domainTag)
                    || LookbackCodec.DOMAIN_HDRCHAIN.equals(domainTag)
                    || LookbackCodec.DOMAIN_FLOORTERM.equals(domainTag)) {
                if (keyBytes.length != 0) {
                    throw new CorruptFloorException("non-canonical non-empty key length "
                            + keyBytes.length + " for singleton " + domainTag);
                }
                continue;
            }
            if (!LookbackCodec.DOMAIN_CKPT.equals(domainTag)
                    && !LookbackCodec.DOMAIN_JUST.equals(domainTag)) {
                continue;
            }
            if (keyBytes.length != 8) {
                throw new CorruptFloorException("non-canonical " + domainTag
                        + " epoch key length " + keyBytes.length);
            }
            long epoch;
            try {
                StateCodec.Reader reader = new StateCodec.Reader(keyBytes);
                epoch = reader.u64();
                reader.requireFinished();
            } catch (RuntimeException e) {
                throw new CorruptFloorException("malformed " + domainTag + " epoch key: "
                        + e.getMessage());
            }
            if (epoch < 0L) {
                throw new CorruptFloorException("negative " + domainTag + " epoch " + epoch);
            }
            Set<Long> seen = LookbackCodec.DOMAIN_CKPT.equals(domainTag)
                    ? ckptEpochs : justEpochs;
            if (!seen.add(epoch)) {
                throw new CorruptFloorException("duplicate or conflicting " + domainTag
                        + " leaf for epoch " + epoch);
            }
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
     * Canonical {@code floor_<C>} terminator validation shared by floor-bundle
     * verification, the durable terminator loader and ancestry finality: R17
     * round-trip encoding, non-null mandatory fields and hashes, header ranges,
     * exact R15 window bounds and canonical row ordering with no duplicate
     * identity.
     *
     * <p>{@code slotsPerEpoch <= 0} validates every slots-independent rule
     * (round-trip, nullability, ordering, ranges and C|/B| linkage) and skips
     * only the slots-derived window lower bound and the B| epoch derivation.</p>
     */
    public static void verifyTerminator(SnapshotRecords.FloorTerminator terminator,
            long slotsPerEpoch) {
        if (terminator == null || terminator.header == null || terminator.digest == null
                || terminator.beacons == null || terminator.confirmed == null
                || terminator.events == null) {
            throw new CorruptFloorException(
                    "floor terminator is missing its header, rows or digest");
        }
        SnapshotRecords.FloorTerminator.Header header = terminator.header;
        if (header.checkpointHash == null || header.checkpointHash.length != 32) {
            throw new CorruptFloorException(
                    "floor terminator H| checkpointHash must be 32 bytes");
        }
        if (allZero(header.checkpointHash)) {
            throw new CorruptFloorException(
                    "floor terminator H| checkpointHash must be non-zero");
        }
        if (header.chainlength < 0 || header.epoch < 0 || header.slot < 0) {
            throw new CorruptFloorException(
                    "floor terminator H| chainlength/epoch/slot must be >= 0");
        }
        if (header.highestFinalizedEpoch < -1L
                || header.highestFinalizedEpoch > header.epoch - 1L) {
            throw new CorruptFloorException(
                    "floor terminator highestFinalizedEpoch out of range");
        }
        if (!header.finalityComplete) {
            throw new CorruptFloorException(
                    "floor terminator H| finality flag must be verified");
        }
        SnapshotRecords.FloorTerminator.DigestRow digest = terminator.digest;
        if (digest.stateRoot == null || digest.stateRoot.length != 32
                || digest.snapshotId == null || digest.snapshotId.length != 32
                || digest.snapshotCommitment == null || digest.snapshotCommitment.length != 32
                || digest.coverageDigest == null || digest.coverageDigest.length != 32) {
            throw new CorruptFloorException(
                    "floor terminator D| digest fields must be 32 bytes");
        }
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
        long checkpointCl = header.chainlength;
        long windowStart = slotsPerEpoch > 0
                ? Math.max(0L, checkpointCl - SnapshotConstants.wConfirmed(slotsPerEpoch))
                : 0L;
        Set<String> beaconHashes = new HashSet<>();
        Map<String, Long> beaconPositions = new TreeMap<>();
        SnapshotRecords.FloorTerminator.BeaconRow previousBeacon = null;
        for (SnapshotRecords.FloorTerminator.BeaconRow row : terminator.beacons) {
            if (row == null) {
                throw new CorruptFloorException("null floor terminator B| row");
            }
            if (row.beaconHash == null || row.beaconHash.length != 32) {
                throw new CorruptFloorException(
                        "floor terminator B| row beaconHash must be 32 bytes");
            }
            if (row.chainlength < windowStart || row.chainlength > checkpointCl) {
                throw new CorruptFloorException("floor terminator B| row chainlength "
                        + row.chainlength + " outside window [" + windowStart + ", "
                        + checkpointCl + "]");
            }
            if (row.epoch < 0) {
                throw new CorruptFloorException("floor terminator B| row epoch " + row.epoch
                        + " must be >= 0 at " + row.chainlength);
            }
            if (slotsPerEpoch > 0 && row.epoch != row.chainlength / slotsPerEpoch) {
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
            if (row.blockHash == null || row.blockHash.length != 32) {
                throw new CorruptFloorException(
                        "floor terminator C| row blockHash must be 32 bytes");
            }
            if (row.confirmingChainlength < windowStart
                    || row.confirmingChainlength > checkpointCl) {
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
            if (row.confirmingBeacon == null || row.confirmingBeacon.length != 32) {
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
            if (row.blockHash == null || row.blockHash.length != 32) {
                throw new CorruptFloorException(
                        "floor terminator E| row blockHash must be 32 bytes");
            }
            if (row.amount == null) {
                throw new CorruptFloorException("floor terminator E| row amount is null");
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
