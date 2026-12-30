package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.ModuleSelectionManifest;
import net.bigtai.state.SnapshotBody;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.SnapshotVoteCodec;
import net.bigtai.state.SnapshotWireCodec;
import net.bigtai.state.SnapshotWireCodec.Command;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.state.TrustAnchorCodec;
import net.bigtai.state.ValidatorModule;
import net.bigtai.store.SnapshotFloorAssembler;
import net.bigtai.store.SnapshotImportCoordinator;
import net.bigtai.store.SnapshotImportStore;

/**
 * Transport-agnostic Phase 3c snapshot sync client for
 * {@code bigt-ai-servercore}: trust-anchor validation, signed
 * module-selection manifest verification, A.11 framed fetching and
 * verification of the body, QC, manifests, chunks, proofs and absence proofs,
 * SMT root rebuild, A.10 staged import through {@link SnapshotImportCoordinator}
 * and post-import floor verification.
 *
 * <p>Any refusal or deferral leaves the live store untouched and reports
 * {@link Outcome#REFUSED_FULL_SYNC} or {@link Outcome#DEFERRED} so the caller
 * falls back to full sync. The transport owns only framing; it never decides
 * trust. The pinned {@link TrustAnchorCodec.TrustAnchor} is mandatory and is
 * never derived from the snapshot or peers (R2/R3/R13/R14/R24/R26).</p>
 */
public final class SnapshotSyncService {

    /** A.8 Include/Mixed pos_state domains that belong to the lookback module. */
    private static final java.util.Set<String> LOOKBACK_POS_STATE_DOMAINS =
            lookbackPosStateDomains();

    private static java.util.Set<String> lookbackPosStateDomains() {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (CoverageEntry entry : CoverageEntries.allEntries()) {
            if ("lookback".equals(entry.module())
                    && entry.domainTag().startsWith("pos_state:")
                    && (entry.classCode() == CoverageEntry.CLASS_INCLUDE
                            || entry.classCode() == CoverageEntry.CLASS_MIXED)) {
                out.add(entry.domainTag());
            }
        }
        return java.util.Set.copyOf(out);
    }

    /** Sync outcome; only {@link #IMPORTED} may advance live state. */
    public enum Outcome {
        IMPORTED,
        REFUSED_FULL_SYNC,
        DEFERRED
    }

    public record Result(Outcome outcome, String reason, byte[] snapshotId, SnapshotFloor floor) {
        public Result {
            snapshotId = snapshotId == null ? null : snapshotId.clone();
        }

        public boolean imported() {
            return outcome == Outcome.IMPORTED;
        }
    }

    /** One response from the transport: the response command plus raw frame bytes. */
    public record TransportReply(Command command, byte[] frameBytes) {
    }

    /** Simple request/response transport; it carries framed snapshot messages only. */
    public interface Transport {
        TransportReply send(Command requestCommand, byte[] encodedRequestFrame) throws Exception;
    }

    /** Post-import hook for the caller's readiness / floor verification. */
    public interface PostImportCheck {
        void verify(ImportOutcome outcome) throws Exception;
    }

    public record AbsenceCheck(String moduleName, byte[] keyMaterial) {
        public AbsenceCheck {
            keyMaterial = keyMaterial.clone();
        }
    }

    public record ImportOutcome(SnapshotFloor floor, FloorMembership membership,
            Map<String, FloorMembershipImage> membershipImages, HeaderChainAnchor anchor,
            FloorTerminator terminator, SnapshotBody.Body body,
            Map<String, List<StateTree.Leaf>> moduleLeaves) {
        public ImportOutcome {
            membershipImages = membershipImages == null ? Map.of() : Map.copyOf(membershipImages);
            moduleLeaves = moduleLeaves == null ? Map.of() : Map.copyOf(moduleLeaves);
        }
    }

    /** Sync configuration with the pinned operator-trusted anchor and chain expectations. */
    public static final class Config {
        public final String chainId;
        public final long eraId;
        public final byte[] genesisHash;
        public final byte[] parametersDigest;
        public final int ruleVersion;
        public final int schemaVersion;
        public final long slotsPerEpoch;
        public final byte[] moduleSetAuthorityPubkey;
        public final Map<String, Integer> compiledModuleVersions;
        public final CoverageManifest localCoverage;
        public final TrustAnchorCodec.TrustAnchor pinnedAnchor;
        public final byte[] requiredModuleSelectionManifest;
        public final Map<String, String> moduleStoreNames;
        public final boolean verifyProofPages;
        public final boolean verifyAllProofs;
        public final List<AbsenceCheck> absenceChecks;
        public final PQSignatureProvider provider;

        private Config(Builder b) {
            this.chainId = b.chainId;
            this.eraId = b.eraId;
            this.genesisHash = b.genesisHash.clone();
            this.parametersDigest = b.parametersDigest.clone();
            this.ruleVersion = b.ruleVersion;
            this.slotsPerEpoch = b.slotsPerEpoch;
            this.moduleSetAuthorityPubkey = b.moduleSetAuthorityPubkey == null
                    ? null : b.moduleSetAuthorityPubkey.clone();
            this.compiledModuleVersions = Map.copyOf(new TreeMap<>(b.compiledModuleVersions));
            this.localCoverage = b.localCoverage;
            this.schemaVersion = b.schemaVersion < 0
                    ? b.localCoverage.schemaVersion() : b.schemaVersion;
            this.pinnedAnchor = b.pinnedAnchor;
            this.requiredModuleSelectionManifest = b.requiredModuleSelectionManifest == null
                    ? null : b.requiredModuleSelectionManifest.clone();
            this.moduleStoreNames = Map.copyOf(b.moduleStoreNames);
            this.verifyProofPages = b.verifyProofPages;
            this.verifyAllProofs = b.verifyAllProofs;
            this.absenceChecks = List.copyOf(b.absenceChecks);
            this.provider = b.provider;
        }

        public static Builder builder(String chainId, long eraId, byte[] genesisHash,
                byte[] parametersDigest, PQSignatureProvider provider) {
            return new Builder(chainId, eraId, genesisHash, parametersDigest, provider);
        }

        public static final class Builder {
            private final String chainId;
            private final long eraId;
            private final byte[] genesisHash;
            private final byte[] parametersDigest;
            private final PQSignatureProvider provider;
            private int ruleVersion = 2;
            private long slotsPerEpoch;
            private int schemaVersion = -1;
            private byte[] moduleSetAuthorityPubkey;
            private Map<String, Integer> compiledModuleVersions = Map.of();
            private CoverageManifest localCoverage;
            private TrustAnchorCodec.TrustAnchor pinnedAnchor;
            private byte[] requiredModuleSelectionManifest;
            private Map<String, String> moduleStoreNames = Map.of();
            private boolean verifyProofPages = true;
            private boolean verifyAllProofs = false;
            private final List<AbsenceCheck> absenceChecks = new ArrayList<>();

            private Builder(String chainId, long eraId, byte[] genesisHash,
                    byte[] parametersDigest, PQSignatureProvider provider) {
                if (chainId == null) {
                    throw new IllegalArgumentException("chainId is required");
                }
                if (genesisHash == null || genesisHash.length != 32) {
                    throw new IllegalArgumentException("genesisHash must be 32 bytes");
                }
                if (parametersDigest == null || parametersDigest.length != 32) {
                    throw new IllegalArgumentException("parametersDigest must be 32 bytes");
                }
                if (provider == null) {
                    throw new IllegalArgumentException("signature provider is required");
                }
                this.chainId = chainId;
                this.eraId = eraId;
                this.genesisHash = genesisHash.clone();
                this.parametersDigest = parametersDigest.clone();
                this.provider = provider;
            }

            public Builder ruleVersion(int ruleVersion) {
                this.ruleVersion = ruleVersion;
                return this;
            }

            public Builder schemaVersion(int schemaVersion) {
                this.schemaVersion = schemaVersion;
                return this;
            }

            public Builder slotsPerEpoch(long slotsPerEpoch) {
                this.slotsPerEpoch = slotsPerEpoch;
                return this;
            }

            public Builder moduleSetAuthorityPubkey(byte[] pubkey) {
                this.moduleSetAuthorityPubkey = pubkey == null ? null : pubkey.clone();
                return this;
            }

            public Builder compiledModuleVersions(Map<String, Integer> versions) {
                this.compiledModuleVersions = versions == null ? Map.of() : Map.copyOf(versions);
                return this;
            }

            public Builder localCoverage(CoverageManifest coverage) {
                this.localCoverage = coverage;
                return this;
            }

            public Builder pinnedAnchor(TrustAnchorCodec.TrustAnchor anchor) {
                this.pinnedAnchor = anchor;
                return this;
            }

            public Builder requiredModuleSelectionManifest(byte[] manifestBytes) {
                this.requiredModuleSelectionManifest = manifestBytes == null
                        ? null : manifestBytes.clone();
                return this;
            }

            public Builder moduleStoreNames(Map<String, String> names) {
                this.moduleStoreNames = names == null ? Map.of() : Map.copyOf(names);
                return this;
            }

            public Builder verifyProofPages(boolean verifyProofPages) {
                this.verifyProofPages = verifyProofPages;
                return this;
            }

            public Builder verifyAllProofs(boolean verifyAllProofs) {
                this.verifyAllProofs = verifyAllProofs;
                return this;
            }

            public Builder absenceCheck(String moduleName, byte[] keyMaterial) {
                this.absenceChecks.add(new AbsenceCheck(moduleName, keyMaterial));
                return this;
            }

            public Config build() {
                if (moduleSetAuthorityPubkey == null) {
                    throw new IllegalArgumentException("moduleSetAuthorityPubkey is required");
                }
                if (localCoverage == null) {
                    if (compiledModuleVersions.isEmpty()) {
                        throw new IllegalArgumentException(
                                "compiledModuleVersions or localCoverage is required");
                    }
                    localCoverage = CoverageManifest.baseline(compiledModuleVersions);
                }
                if (compiledModuleVersions.isEmpty()) {
                    compiledModuleVersions = localCoverage.moduleVersions();
                }
                if (slotsPerEpoch <= 0) {
                    throw new IllegalArgumentException("slotsPerEpoch must be positive");
                }
                return new Config(this);
            }
        }
    }

    private static final class Refusal extends Exception {
        private static final long serialVersionUID = 1L;

        Refusal(String message) {
            super(message);
        }
    }

    private static final class Deferral extends Exception {
        private static final long serialVersionUID = 1L;

        Deferral(String message) {
            super(message);
        }
    }

    private record ModuleArtifact(String name, SnapshotBody.Module module,
            List<StateTree.Chunk> chunks, List<StateTree.ManifestEntry> manifests,
            List<StateTree.Leaf> leaves) {
    }

    private record FetchedBody(SnapshotBody.Body body, byte[] bodyBytes,
            byte[] snapshotBodyHash, byte[] snapshotId, byte[] snapshotCommitment,
            byte[] validatorSetRoot, List<ValidatorModule.Entry> validators) {
    }

    private final Transport transport;
    private final Config config;
    private final SnapshotImportCoordinator coordinator;
    private final PostImportCheck postImportCheck;
    private final AtomicLong requestIds = new AtomicLong(0);
    private final Map<String, Set<String>> allowedDomainNamespaces;
    private final List<ValidatorModule.Entry> anchorValidators;

    public SnapshotSyncService(Transport transport, Config config,
            SnapshotImportCoordinator coordinator) {
        this(transport, config, coordinator, null);
    }

    public SnapshotSyncService(Transport transport, Config config,
            SnapshotImportCoordinator coordinator, PostImportCheck postImportCheck) {
        if (transport == null) {
            throw new IllegalArgumentException("transport is required");
        }
        if (config == null) {
            throw new IllegalArgumentException("config is required");
        }
        if (coordinator == null) {
            throw new IllegalArgumentException("import coordinator is required");
        }
        this.transport = transport;
        this.config = config;
        this.coordinator = coordinator;
        this.postImportCheck = postImportCheck;
        this.allowedDomainNamespaces = buildAllowedDomainNamespaces(config.localCoverage);
        this.anchorValidators = config.pinnedAnchor == null
                ? List.of() : anchorValidators(config.pinnedAnchor);
    }

    /**
     * Runs one snapshot sync attempt at {@code currentSlot}. Never throws for a
     * protocol refusal; returns an outcome and reason so the caller can fall
     * back to full sync.
     */
    public Result sync(long currentSlot) {
        if (config.pinnedAnchor == null) {
            return new Result(Outcome.REFUSED_FULL_SYNC,
                    "missing pinned trust anchor", null, null);
        }
        try {
            validateAnchor(currentSlot);
            boolean journalBusy;
            try {
                journalBusy = coordinator.refusesReadsWhileJournalPreparedOrCommitted();
            } catch (BlockStoreException e) {
                throw new Deferral("snapshot import journal unreadable: " + e.getMessage());
            }
            if (journalBusy) {
                throw new Deferral("snapshot import journal is PREPARED or COMMITTED");
            }
            return doSync();
        } catch (Refusal e) {
            return new Result(Outcome.REFUSED_FULL_SYNC, e.getMessage(), null, null);
        } catch (Deferral e) {
            return new Result(Outcome.DEFERRED, e.getMessage(), null, null);
        } catch (BlockStoreException e) {
            return new Result(Outcome.REFUSED_FULL_SYNC, "snapshot import refused: "
                    + e.getMessage(), null, null);
        } catch (RuntimeException e) {
            return new Result(Outcome.REFUSED_FULL_SYNC, "snapshot sync refused: "
                    + e.getMessage(), null, null);
        }
    }

    // ------------------------------------------------------------------
    // Anchor validation
    // ------------------------------------------------------------------

    private void validateAnchor(long currentSlot) throws Refusal {
        TrustAnchorCodec.TrustAnchor anchor = config.pinnedAnchor;
        try {
            TrustAnchorCodec.validate(anchor, config.ruleVersion, config.chainId, config.eraId,
                    config.genesisHash, config.parametersDigest, currentSlot);
        } catch (TrustAnchorCodec.AnchorValidationException e) {
            throw new Refusal("trust anchor refused: " + e.getMessage());
        } catch (RuntimeException e) {
            throw new Refusal("trust anchor malformed: " + e.getMessage());
        }
        if (anchor.schemaVersion() != config.schemaVersion
                || anchor.schemaVersion() != config.localCoverage.schemaVersion()) {
            throw new Refusal("trust anchor schemaVersion mismatch");
        }
        if (!Arrays.equals(anchor.validatorSetRoot(),
                ValidatorModule.root(anchorValidatorEntries(anchor)))) {
            throw new Refusal("trust anchor validatorSetRoot mismatch");
        }
    }

    private static List<ValidatorModule.Entry> anchorValidatorEntries(
            TrustAnchorCodec.TrustAnchor anchor) {
        List<ValidatorModule.Entry> out = new ArrayList<>(anchor.validatorSet().size());
        for (TrustAnchorCodec.Validator v : anchor.validatorSet()) {
            out.add(new ValidatorModule.Entry(v.pubkey(), v.weight()));
        }
        return out;
    }

    private static List<ValidatorModule.Entry> anchorValidators(
            TrustAnchorCodec.TrustAnchor anchor) {
        return List.copyOf(anchorValidatorEntries(anchor));
    }

    /**
     * Trusted local chain expectation derived from this node's configured
     * chain identity and the operator-pinned anchor. The import coordinator
     * verifies the imported floor against this expectation instead of an
     * identity copied from the floor itself.
     */
    SnapshotImportCoordinator.ChainExpectation chainExpectation() {
        TrustAnchorCodec.TrustAnchor anchor = config.pinnedAnchor;
        if (anchor == null) {
            throw new IllegalStateException("pinned anchor is required for chain expectation");
        }
        return new SnapshotImportCoordinator.ChainExpectation(config.schemaVersion,
                config.ruleVersion, config.parametersDigest, config.chainId, config.eraId,
                config.genesisHash, config.slotsPerEpoch, anchor.checkpointHash(),
                anchor.checkpointChainlength(), anchor.checkpointSlot(),
                anchor.checkpointEpoch());
    }

    // ------------------------------------------------------------------
    // Main sync flow
    // ------------------------------------------------------------------

    private Result doSync() throws Refusal, Deferral, BlockStoreException {
        TrustAnchorCodec.TrustAnchor anchor = config.pinnedAnchor;
        SnapshotWireCodec.SnapReq snapReq = new SnapshotWireCodec.SnapReq(config.chainId,
                config.eraId, config.genesisHash, anchor.checkpointHash(),
                anchor.checkpointChainlength(), anchor.checkpointEpoch(), config.schemaVersion,
                config.ruleVersion, 0);
        long offerRequestId = nextRequestId();
        SnapshotWireCodec.Frame offerRequest = new SnapshotWireCodec.Frame(Command.SNAPREQ,
                SnapshotWireCodec.FRAME_REQUEST, offerRequestId, new byte[32], snapReq.encode());
        TransportReply offerReply = send(Command.SNAPREQ, offerRequest);
        SnapshotWireCodec.Frame offerFrame = parseResponse(offerReply, Command.SNAPOFF,
                offerRequestId, null);
        SnapshotWireCodec.SnapOff offered = decodeOffer(offerFrame.payload());
        byte[] offeredSnapshotId = SnapshotVoteCodec.snapshotId(offered.snapshotBodyHash());
        check(Arrays.equals(offerFrame.snapshotId(), offeredSnapshotId),
                "snapoff frame snapshotId does not match the offered body hash");
        check(Arrays.equals(offered.snapshotCommitment(),
                SnapshotVoteCodec.snapshotCommitment(offered.snapshotBodyHash())),
                "snapoff commitment does not match the offered body hash");
        check(Arrays.equals(offered.checkpointHash(), anchor.checkpointHash())
                && offered.checkpointChainlength() == anchor.checkpointChainlength()
                && offered.checkpointSlot() == anchor.checkpointSlot()
                && offered.checkpointEpoch() == anchor.checkpointEpoch(),
                "offered snapshot checkpoint C is not the pinned anchor A");
        check(offered.schemaVersion() == config.schemaVersion
                && offered.ruleVersion() == config.ruleVersion,
                "offered snapshot schema/rule version mismatch");
        check(offered.bodyLen() >= 0 && offered.bodyLen() <= SnapshotConstants.MAX_BODY_BYTES,
                "offered snapshot bodyLen exceeds cap");
        check(offered.moduleCount() >= 0 && offered.moduleCount() <= 1024,
                "offered snapshot moduleCount out of range");
        check(offered.totalLeaves() >= 0 && offered.chunkCount() >= 0,
                "offered snapshot counts are negative");
        check((offered.flags() & SnapshotWireCodec.SnapOff.FLAG_QC_AVAILABLE) != 0,
                "offered snapshot declares no snapshot QC");

        FetchedBody fetched = fetchAndVerifyBody(offeredSnapshotId, offered);
        SnapshotVoteCodec.Qc qc = fetchAndVerifyQc(offeredSnapshotId, fetched);
        check(SnapshotVoteCodec.verify(config.provider, qc, fetched.snapshotBodyHash(),
                fetched.validators(), fetched.body().checkpointHash(),
                fetched.body().checkpointChainlength(), fetched.body().checkpointEpoch()),
                "snapshot QC failed verification against the pinned anchor validator set");

        Map<String, ModuleArtifact> artifacts = fetchModules(offeredSnapshotId, fetched);
        SnapshotFloorAssembler.Bundle bundle = assembleFloor(fetched, artifacts);
        Map<String, List<StagedRow>> staged = buildStagedRows(artifacts);

        try {
            if (coordinator.refusesReadsWhileJournalPreparedOrCommitted()) {
                throw new Deferral("snapshot import journal became PREPARED/COMMITTED");
            }
        } catch (BlockStoreException e) {
            throw new Deferral("snapshot import journal unreadable: " + e.getMessage());
        }
        SnapshotImportCoordinator.ImportRequest request =
                new SnapshotImportCoordinator.ImportRequest(fetched.snapshotId(),
                        fetched.snapshotCommitment(), fetched.body().checkpointChainlength(),
                        fetched.body().checkpointSlot(), fetched.body().checkpointEpoch(),
                        fetched.body().stateRoot(), fetched.body().stateCoverageDigest(),
                        bundle.floor(), bundle.membership(), bundle.membershipImages(),
                        bundle.anchor(), bundle.terminator(),
                        bundle.expectedHighestFinalizedEpoch(),
                        bundle.expectedFinalityComplete(), staged,
                        bundle.lookbackEvidence(), chainExpectation());
        coordinator.importSnapshot(request, config.slotsPerEpoch);

        // Post-import: no PREPARED/COMMITTED journal may remain and the floor
        // terminator/binding must still verify against the verified bundle.
        check(!coordinator.refusesReadsWhileJournalPreparedOrCommitted(),
                "snapshot import journal remains PREPARED/COMMITTED after import");
        try {
            SnapshotFloorVerifier.verify(bundle.floor(), bundle.membership(),
                    bundle.membershipImages(), bundle.anchor(), bundle.terminator(),
                    chainExpectation().identity(), bundle.expectedHighestFinalizedEpoch(),
                    bundle.expectedFinalityComplete(), bundle.lookbackEvidence(),
                    bundle.boundaryProof() != null
                            ? bundle.boundaryProof()
                            : SnapshotFloorVerifier.BoundaryProof.pinnedAnchor());
        } catch (SnapshotFloorVerifier.CorruptFloorException e) {
            throw new Refusal("post-import floor/terminator verification failed: "
                    + e.getMessage());
        }
        if (postImportCheck != null) {
            Map<String, List<StateTree.Leaf>> leaves = new TreeMap<>();
            for (ModuleArtifact a : artifacts.values()) {
                leaves.put(a.name(), a.leaves());
            }
            try {
                postImportCheck.verify(new ImportOutcome(bundle.floor(), bundle.membership(),
                        bundle.membershipImages(), bundle.anchor(), bundle.terminator(),
                        fetched.body(), leaves));
            } catch (Exception e) {
                throw new Refusal("post-import verification failed: " + e.getMessage());
            }
        }
        return new Result(Outcome.IMPORTED, null, offeredSnapshotId, bundle.floor());
    }

    // ------------------------------------------------------------------
    // Body and manifest verification
    // ------------------------------------------------------------------

    private FetchedBody fetchAndVerifyBody(byte[] offeredSnapshotId,
            SnapshotWireCodec.SnapOff offered) throws Refusal, Deferral {
        long requestId = nextRequestId();
        SnapshotWireCodec.Frame req = new SnapshotWireCodec.Frame(Command.SNAPBOD,
                SnapshotWireCodec.FRAME_REQUEST, requestId, offeredSnapshotId, new byte[0]);
        TransportReply reply = send(Command.SNAPBOD, req);
        SnapshotWireCodec.Frame resp = parseResponse(reply, Command.SNAPBOD, requestId,
                offeredSnapshotId);
        SnapshotWireCodec.SnapBod bod = decodeSnapBod(resp.payload());
        check(bod.body().length <= SnapshotConstants.MAX_BODY_BYTES,
                "snapbod body exceeds cap");
        check(bod.moduleSelectionManifest().length
                <= SnapshotConstants.MAX_MODULE_SELECTION_BYTES,
                "snapbod module selection manifest exceeds cap");
        byte[] bodyBytes = bod.body().clone();
        byte[] bodyHash = SnapshotVoteCodec.snapshotBodyHash(bodyBytes);
        check(Arrays.equals(bodyHash, offered.snapshotBodyHash()),
                "snapbod body hash does not match the snapoff offer");
        check(Arrays.equals(SnapshotVoteCodec.snapshotId(bodyHash), offeredSnapshotId),
                "snapbod snapshotId does not match the offer");
        check(Arrays.equals(SnapshotVoteCodec.snapshotCommitment(bodyHash),
                offered.snapshotCommitment()),
                "snapbod commitment does not match the offer");

        SnapshotBody.Body body;
        try {
            body = SnapshotBody.Body.decode(bodyBytes);
        } catch (RuntimeException e) {
            throw new Refusal("malformed snapshot body: " + e.getMessage());
        }
        check(Arrays.equals(body.encode(), bodyBytes),
                "snapshot body bytes are not canonical");
        check(Arrays.equals(body.snapshotBodyHash(), bodyHash)
                && Arrays.equals(body.snapshotId(), offeredSnapshotId)
                && Arrays.equals(body.snapshotCommitment(), offered.snapshotCommitment()),
                "snapshot body identity mismatch");
        check(body.modules().size() == offered.moduleCount(),
                "snapbod module count does not match the offer");
        long totalLeaves = 0;
        long totalChunks = 0;
        for (SnapshotBody.Module m : body.modules().values()) {
            totalLeaves = Math.addExact(totalLeaves, m.leafCount());
            totalChunks = Math.addExact(totalChunks, m.chunkCount());
        }
        check(totalLeaves == offered.totalLeaves() && totalChunks == offered.chunkCount(),
                "snapbod module totals do not match the offer");

        // Verify the signed module-selection manifest carried by snapbod.
        byte[] manifestBytes = bod.moduleSelectionManifest().clone();
        if (config.requiredModuleSelectionManifest != null) {
            check(Arrays.equals(manifestBytes, config.requiredModuleSelectionManifest),
                    "snapbod module selection manifest differs from the mandatory genesis bundle");
        }
        ModuleSelectionManifest.Manifest selection;
        try {
            selection = ModuleSelectionManifest.Manifest.decode(manifestBytes);
        } catch (RuntimeException e) {
            throw new Refusal("malformed module selection manifest: " + e.getMessage());
        }
        try {
            ModuleSelectionManifest.verify(config.provider, selection,
                    config.moduleSetAuthorityPubkey, config.chainId, config.eraId,
                    config.genesisHash, config.parametersDigest);
        } catch (RuntimeException e) {
            throw new Refusal("signed module selection manifest refused: " + e.getMessage());
        }
        int expectedSchemaVersion = ModuleSelectionManifest.schemaVersion(
                selection.moduleSetVersion());
        check(config.schemaVersion == expectedSchemaVersion
                && config.localCoverage.schemaVersion() == expectedSchemaVersion
                && config.localCoverage.moduleSetVersion() == selection.moduleSetVersion(),
                "module selection manifest schemaVersion/moduleSetVersion mismatch");
        check(selection.moduleVersions().equals(config.compiledModuleVersions)
                && selection.moduleVersions().equals(config.localCoverage.moduleVersions()),
                "module selection manifest does not match the compiled module versions");
        check(body.schemaVersion() == expectedSchemaVersion,
                "snapshot body schemaVersion disagrees with the signed manifest");
        check(body.modules().keySet().equals(selection.moduleVersions().keySet()),
                "snapshot body module set disagrees with the signed manifest");
        for (Map.Entry<String, SnapshotBody.Module> e : body.modules().entrySet()) {
            Integer expectedVersion = selection.moduleVersions().get(e.getKey());
            check(expectedVersion != null && expectedVersion.intValue() == e.getValue().version(),
                    "snapshot body module version disagrees with the signed manifest for "
                            + e.getKey());
        }
        check(Arrays.equals(body.stateCoverageDigest(),
                config.localCoverage.stateCoverageDigest()),
                "snapshot coverage digest disagrees with the local A.13 manifest");
        check(Arrays.equals(body.recomputedStateRoot(), body.stateRoot()),
                "snapshot stateRoot does not match its module roots");

        SnapshotBody.Module validatorModule = body.modules().get("validator");
        check(validatorModule != null, "snapshot body has no validator module");
        byte[] validatorRoot = validatorModule.root();
        try {
            TrustAnchorCodec.requireSnapshotAtAnchor(config.pinnedAnchor, body.schemaVersion(),
                    body.ruleVersion(), body.chainId(), body.eraId(), body.genesisHash(),
                    body.parametersDigest(), body.checkpointHash(), body.checkpointChainlength(),
                    body.checkpointSlot(), body.checkpointEpoch(), validatorRoot);
        } catch (TrustAnchorCodec.AnchorValidationException e) {
            throw new Refusal("snapshot checkpoint C is not the pinned anchor A: "
                    + e.getMessage());
        }
        List<ValidatorModule.Entry> validators = anchorValidatorEntries(config.pinnedAnchor);
        check(Arrays.equals(validatorRoot, ValidatorModule.root(validators)),
                "snapshot validator root disagrees with the pinned validator set");
        return new FetchedBody(body, bodyBytes, bodyHash, offeredSnapshotId.clone(),
                offered.snapshotCommitment(), validatorRoot, validators);
    }

    private SnapshotVoteCodec.Qc fetchAndVerifyQc(byte[] offeredSnapshotId, FetchedBody fetched)
            throws Refusal, Deferral {
        long requestId = nextRequestId();
        SnapshotWireCodec.Frame req = new SnapshotWireCodec.Frame(Command.SNAPQC,
                SnapshotWireCodec.FRAME_REQUEST, requestId, offeredSnapshotId, new byte[0]);
        TransportReply reply = send(Command.SNAPQC, req);
        SnapshotWireCodec.Frame resp = parseResponse(reply, Command.SNAPQC, requestId,
                offeredSnapshotId);
        SnapshotWireCodec.SnapQcResponse qcResponse;
        try {
            qcResponse = SnapshotWireCodec.SnapQcResponse.decode(resp.payload());
        } catch (RuntimeException e) {
            throw new Refusal("malformed snapqc response: " + e.getMessage());
        }
        check(qcResponse.qcBytes().length <= SnapshotConstants.MAX_QC_BYTES,
                "snapshot QC exceeds cap");
        SnapshotVoteCodec.Qc qc;
        try {
            qc = SnapshotVoteCodec.Qc.decode(qcResponse.qcBytes());
        } catch (RuntimeException e) {
            throw new Refusal("malformed snapshot QC: " + e.getMessage());
        }
        check(Arrays.equals(qc.encode(), qcResponse.qcBytes()),
                "snapshot QC bytes are not canonical");
        try {
            qc.requireCanonicalEncoding();
        } catch (RuntimeException e) {
            throw new Refusal("non-canonical snapshot QC: " + e.getMessage());
        }
        check(Arrays.equals(qc.snapshotCommitment(), fetched.snapshotCommitment())
                && Arrays.equals(qc.checkpointHash(), fetched.body().checkpointHash())
                && qc.checkpointChainlength() == fetched.body().checkpointChainlength()
                && qc.checkpointEpoch() == fetched.body().checkpointEpoch(),
                "snapshot QC binding disagrees with the verified body");
        check(Arrays.equals(qc.validatorSetRoot(), fetched.validatorSetRoot()),
                "snapshot QC validatorSetRoot disagrees with the pinned anchor");
        check(SnapshotVoteCodec.verify(config.provider, qc, fetched.snapshotBodyHash(),
                fetched.validators(), fetched.body().checkpointHash(),
                fetched.body().checkpointChainlength(), fetched.body().checkpointEpoch()),
                "snapshot QC verification failed");
        return qc;
    }

    // ------------------------------------------------------------------
    // Module manifest/chunk/proof fetching
    // ------------------------------------------------------------------

    private Map<String, ModuleArtifact> fetchModules(byte[] offeredSnapshotId,
            FetchedBody fetched) throws Refusal, Deferral {
        Map<String, ModuleArtifact> artifacts = new LinkedHashMap<>();
        for (Map.Entry<String, SnapshotBody.Module> e : fetched.body().modules().entrySet()) {
            String moduleName = e.getKey();
            SnapshotBody.Module module = e.getValue();
            String namespace = StateSnapshotBuilder.namespaceForModule(moduleName);
            int chunkCount = checkedInt(module.chunkCount(), "chunkCount for " + moduleName);
            int leafCount = checkedInt(module.leafCount(), "leafCount for " + moduleName);
            List<StateTree.ManifestEntry> manifest = new ArrayList<>();
            List<StateTree.Chunk> chunks = new ArrayList<>(chunkCount);
            List<StateTree.Leaf> leaves = new ArrayList<>(Math.min(leafCount, 65_536));

            if (chunkCount == 0) {
                check(leafCount == 0, "module " + moduleName
                        + " has no chunks but a non-zero leaf count");
                check(Arrays.equals(module.root(), StateTree.EMPTY_ROOT),
                        "empty module " + moduleName + " root is not EMPTY_ROOT");
                check(Arrays.equals(module.chunkManifestRoot(),
                        StateTree.chunkManifestRoot(moduleName, List.of())),
                        "empty module " + moduleName + " chunkManifestRoot mismatch");
            } else {
                int nextIndex = 0;
                byte[] previousLastKeyHash = null;
                while (manifest.size() < chunkCount) {
                    int remaining = chunkCount - manifest.size();
                    int maxEntries = Math.min(64, remaining);
                    SnapshotWireCodec.SnapMnfRequest mnfReq =
                            new SnapshotWireCodec.SnapMnfRequest(moduleName, nextIndex, maxEntries);
                    long requestId = nextRequestId();
                    SnapshotWireCodec.Frame req = new SnapshotWireCodec.Frame(Command.SNAPMNF,
                            SnapshotWireCodec.FRAME_REQUEST, requestId, offeredSnapshotId,
                            mnfReq.encode());
                    TransportReply reply = send(Command.SNAPMNF, req);
                    SnapshotWireCodec.Frame resp = parseResponse(reply, Command.SNAPMNF,
                            requestId, offeredSnapshotId);
                    SnapshotWireCodec.SnapMnfResponse page = decodeMnf(resp.payload());
                    check(moduleName.equals(page.moduleName()),
                            "snapmnf module name mismatch");
                    check(page.firstIndex() == nextIndex, "snapmnf firstIndex mismatch");
                    check(!page.entries().isEmpty() && page.entries().size() <= maxEntries,
                            "snapmnf entryCount out of range");
                    check(page.proofs().size() == page.entries().size(),
                            "snapmnf proof count mismatch");
                    for (int i = 0; i < page.entries().size(); i++) {
                        StateTree.ManifestEntry entry = page.entries().get(i);
                        check(entry.index() == nextIndex + i,
                                "snapmnf entries are not contiguous/ascending");
                        check(manifest.size() < chunkCount,
                                "snapmnf returns more entries than chunkCount");
                        validateManifestEntry(moduleName, module, entry, previousLastKeyHash);
                        boolean proofOk;
                        try {
                            proofOk = verifyManifestProof(moduleName, module.chunkManifestRoot(),
                                    entry, page.proofs().get(i));
                        } catch (RuntimeException ex) {
                            proofOk = false;
                        }
                        check(proofOk, "snapmnf inclusion proof mismatch for module " + moduleName
                                + " entry " + entry.index());
                        manifest.add(entry);
                        previousLastKeyHash = entry.lastKeyHash();
                    }
                    nextIndex += page.entries().size();
                }
                long manifestLeafTotal = 0;
                for (StateTree.ManifestEntry entry : manifest) {
                    manifestLeafTotal += entry.leafCount();
                }
                check(manifestLeafTotal == leafCount,
                        "manifest leaf total disagrees with body leafCount for " + moduleName);
                byte[] recomputedManifestRoot = StateTree.chunkManifestRoot(moduleName, manifest);
                check(Arrays.equals(recomputedManifestRoot, module.chunkManifestRoot()),
                        "manifest does not reproduce chunkManifestRoot for " + moduleName);

                byte[] previousChunkLastKeyHash = null;
                for (StateTree.ManifestEntry entry : manifest) {
                    SnapshotWireCodec.SnapChunkRequest chReq =
                            new SnapshotWireCodec.SnapChunkRequest(moduleName, entry.index());
                    long requestId = nextRequestId();
                    SnapshotWireCodec.Frame req = new SnapshotWireCodec.Frame(Command.SNAPCHNK,
                            SnapshotWireCodec.FRAME_REQUEST, requestId, offeredSnapshotId,
                            chReq.encode());
                    TransportReply reply = send(Command.SNAPCHNK, req);
                    SnapshotWireCodec.Frame resp = parseResponse(reply, Command.SNAPCHNK,
                            requestId, offeredSnapshotId);
                    SnapshotWireCodec.SnapChunkResponse chunk = decodeChunk(resp.payload());
                    check(moduleName.equals(chunk.moduleName()),
                            "snapchnk module name mismatch");
                    check(chunk.chunkIndex() == entry.index(),
                            "snapchnk chunkIndex disagrees with the request/manifest");
                    check(chunk.rawBytes() == entry.rawBytes()
                            && chunk.leafCount() == entry.leafCount()
                            && chunk.chunkBytes().length == chunk.rawBytes(),
                            "snapchnk rawBytes/leafCount mismatch for module " + moduleName);
                    check(chunk.rawBytes() <= SnapshotConstants.MAX_CANONICAL_LEAF_BYTES,
                            "snapchnk exceeds MAX_CANONICAL_LEAF_BYTES");
                    check(chunk.rawBytes() <= SnapshotConstants.CHUNK_MAX_BYTES
                            || chunk.leafCount() == 1,
                            "oversize snapchnk chunk must carry exactly one leaf");
                    check(Arrays.equals(chunk.chunkHash(), entry.chunkHash()),
                            "snapchnk chunkHash disagrees with the manifest");
                    check(Arrays.equals(StateCodec.domainHash("BIGT-CHUNK-V1",
                            chunk.chunkBytes()), entry.chunkHash()),
                            "snapchnk chunk bytes do not hash to the manifest chunkHash");
                    List<StateTree.Leaf> parsed;
                    try {
                        parsed = SnapshotServingSource.decodeChunkLeaves(namespace,
                                chunk.chunkBytes(), entry.leafCount());
                    } catch (SnapshotWireCodec.SnapshotWireException ex) {
                        throw new Refusal("malformed snapchnk chunk " + entry.index()
                                + " for module " + moduleName + ": " + ex.getMessage());
                    }
                    check(!parsed.isEmpty(), "snapchnk chunk has no leaves");
                    check(Arrays.equals(parsed.get(0).keyHash(namespace), entry.firstKeyHash())
                            && Arrays.equals(parsed.get(parsed.size() - 1).keyHash(namespace),
                                    entry.lastKeyHash()),
                            "snapchnk chunk leaf range disagrees with the manifest");
                    if (previousChunkLastKeyHash != null) {
                        check(StateCodec.compareUnsigned(previousChunkLastKeyHash,
                                entry.firstKeyHash()) < 0,
                                "chunks are not globally ascending for module " + moduleName);
                    }
                    previousChunkLastKeyHash = entry.lastKeyHash();
                    for (StateTree.Leaf leaf : parsed) {
                        validateLeaf(moduleName, namespace, leaf);
                    }
                    leaves.addAll(parsed);
                    chunks.add(new StateTree.Chunk(chunk.chunkBytes(), chunk.chunkHash(),
                            entry.firstKeyHash(), entry.lastKeyHash(), chunk.leafCount()));
                }
                check(leaves.size() == leafCount,
                        "fetched leaf count disagrees with body leafCount for " + moduleName);
                byte[] rebuiltRoot;
                try {
                    rebuiltRoot = StateTree.root(namespace, leaves);
                } catch (RuntimeException ex) {
                    throw new Refusal("rebuilt module SMT failed for " + moduleName + ": "
                            + ex.getMessage());
                }
                check(Arrays.equals(rebuiltRoot, module.root()),
                        "rebuilt module SMT root disagrees with the body for " + moduleName);
            }

            if (config.verifyProofPages && leafCount > 0) {
                verifyProofPages(moduleName, namespace, module.root(), leaves, offeredSnapshotId);
            }
            verifyAbsenceChecks(moduleName, namespace, module.root(), leaves, offeredSnapshotId);
            artifacts.put(moduleName, new ModuleArtifact(moduleName, module, List.copyOf(chunks),
                    List.copyOf(manifest), List.copyOf(leaves)));
        }
        // Every configured absence check must reference a module in the body.
        for (AbsenceCheck absent : config.absenceChecks) {
            check(fetched.body().modules().containsKey(absent.moduleName()),
                    "absence check references unknown module " + absent.moduleName());
        }
        return artifacts;
    }

    private void validateManifestEntry(String moduleName, SnapshotBody.Module module,
            StateTree.ManifestEntry entry, byte[] previousLastKeyHash) throws Refusal {
        check(entry.index() >= 0 && entry.index() < module.chunkCount(),
                "manifest entry index out of range");
        check(entry.leafCount() > 0, "manifest entry has no leaves");
        check(entry.rawBytes() > 0
                && entry.rawBytes() <= StateTree.MAX_CANONICAL_LEAF_BYTES,
                "manifest entry rawBytes out of cap");
        check(entry.rawBytes() <= StateTree.CHUNK_MAX_BYTES
                || entry.leafCount() == 1,
                "oversize manifest entry must carry exactly one leaf");
        check(entry.rawBytes() > StateTree.CHUNK_MAX_BYTES
                || entry.leafCount() <= StateTree.CHUNK_MAX_LEAVES,
                "manifest entry leafCount exceeds chunk leaf cap");
        check(entry.firstKeyHash().length == 32 && entry.lastKeyHash().length == 32
                && entry.chunkHash().length == 32,
                "manifest entry hash length mismatch");
        int within = StateCodec.compareUnsigned(entry.firstKeyHash(), entry.lastKeyHash());
        check(entry.leafCount() == 1 ? within <= 0 : within < 0,
                "manifest entry first/last key hash order invalid");
        if (previousLastKeyHash != null) {
            check(StateCodec.compareUnsigned(previousLastKeyHash, entry.firstKeyHash()) < 0,
                    "manifest entries are not increasing for module " + moduleName);
        }
    }

    private static boolean verifyManifestProof(String moduleName, byte[] manifestRoot,
            StateTree.ManifestEntry entry, byte[] proofBytes) {
        String tag = "manifest:" + moduleName;
        byte[] keyBytes = new StateCodec.Writer().u32(entry.index()).toBytes();
        StateTree.Leaf leaf = new StateTree.Leaf(StateTree.keyMaterial(tag, keyBytes),
                entry.encode());
        byte[][] siblings = SnapshotServingSource.unflattenSiblings(proofBytes);
        return StateTree.verifyPresence(tag, manifestRoot, leaf, siblings);
    }

    private void verifyProofPages(String moduleName, String namespace, byte[] moduleRoot,
            List<StateTree.Leaf> leaves, byte[] offeredSnapshotId) throws Refusal, Deferral {
        if (config.verifyAllProofs) {
            int offset = 0;
            while (offset < leaves.size()) {
                int maxLeaves = Math.min(64, leaves.size() - offset);
                offset += verifyOneProofPage(moduleName, namespace, moduleRoot, leaves, offset,
                        maxLeaves, offeredSnapshotId);
            }
        } else {
            int maxLeaves = Math.min(4, leaves.size());
            verifyOneProofPage(moduleName, namespace, moduleRoot, leaves, 0, maxLeaves,
                    offeredSnapshotId);
        }
    }

    private int verifyOneProofPage(String moduleName, String namespace, byte[] moduleRoot,
            List<StateTree.Leaf> leaves, int firstLeafIndex, int maxLeaves,
            byte[] offeredSnapshotId) throws Refusal, Deferral {
        SnapshotWireCodec.SnapProofRequest proofReq =
                new SnapshotWireCodec.SnapProofRequest(moduleName, firstLeafIndex, maxLeaves);
        long requestId = nextRequestId();
        SnapshotWireCodec.Frame req = new SnapshotWireCodec.Frame(Command.SNAPPRF,
                SnapshotWireCodec.FRAME_REQUEST, requestId, offeredSnapshotId,
                proofReq.encode());
        TransportReply reply = send(Command.SNAPPRF, req);
        SnapshotWireCodec.Frame resp = parseResponse(reply, Command.SNAPPRF, requestId,
                offeredSnapshotId);
        SnapshotWireCodec.SnapProofResponse page = decodeProof(resp.payload());
        check(moduleName.equals(page.moduleName()), "snapprf module name mismatch");
        check(page.firstLeafIndex() == firstLeafIndex, "snapprf firstLeafIndex mismatch");
        check(!page.leaves().isEmpty() && page.leaves().size() <= maxLeaves,
                "snapprf leafCount out of range");
        // Normal proof pages are capped at MAX_PROOF_BYTES; only a single
        // oversize leaf may use MAX_SINGLE_LEAF_PROOF_BYTES.
        long payloadLen = resp.payload().length;
        if (payloadLen > SnapshotConstants.MAX_PROOF_BYTES - SnapshotWireCodec.HEADER_BYTES) {
            StateTree.Leaf firstReturned = new StateTree.Leaf(
                    page.leaves().get(0).keyMaterial(), page.leaves().get(0).valueBytes());
            boolean singleOversize = page.leaves().size() == 1
                    && leafRecordLength(firstReturned)
                            > SnapshotConstants.MAX_PROOF_BYTES;
            if (!singleOversize) {
                throw new Refusal("snapprf response exceeds the normal MAX_PROOF_BYTES cap");
            }
        }
        for (int i = 0; i < page.leaves().size(); i++) {
            int leafIndex = firstLeafIndex + i;
            check(leafIndex < leaves.size(), "snapprf returns an out-of-range leaf");
            StateTree.Leaf returned = new StateTree.Leaf(page.leaves().get(i).keyMaterial(),
                    page.leaves().get(i).valueBytes());
            StateTree.Leaf downloaded = leaves.get(leafIndex);
            check(Arrays.equals(returned.keyMaterial(), downloaded.keyMaterial())
                    && Arrays.equals(returned.valueBytes(), downloaded.valueBytes()),
                    "snapprf leaf does not match the downloaded chunk leaf");
            byte[][] siblings = SnapshotServingSource.unflattenSiblings(
                    page.leaves().get(i).siblings());
            check(StateTree.verifyPresence(namespace, moduleRoot, downloaded, siblings),
                    "snapprf inclusion proof failed for leaf " + leafIndex + " of module "
                            + moduleName);
        }
        return page.leaves().size();
    }

    private void verifyAbsenceChecks(String moduleName, String namespace, byte[] moduleRoot,
            List<StateTree.Leaf> leaves, byte[] offeredSnapshotId) throws Refusal, Deferral {
        for (AbsenceCheck absence : config.absenceChecks) {
            if (!moduleName.equals(absence.moduleName())) {
                continue;
            }
            SnapshotWireCodec.SnapAbsRequest absReq =
                    new SnapshotWireCodec.SnapAbsRequest(moduleName, absence.keyMaterial());
            long requestId = nextRequestId();
            SnapshotWireCodec.Frame req = new SnapshotWireCodec.Frame(Command.SNAPABS,
                    SnapshotWireCodec.FRAME_REQUEST, requestId, offeredSnapshotId,
                    absReq.encode());
            TransportReply reply = send(Command.SNAPABS, req);
            SnapshotWireCodec.Frame resp = parseResponse(reply, Command.SNAPABS, requestId,
                    offeredSnapshotId);
            SnapshotWireCodec.SnapAbsResponse page;
            try {
                page = SnapshotWireCodec.SnapAbsResponse.decode(resp.payload());
            } catch (RuntimeException e) {
                throw new Refusal("malformed snapabs response: " + e.getMessage());
            }
            check(moduleName.equals(page.moduleName())
                    && Arrays.equals(page.keyMaterial(), absence.keyMaterial())
                    && page.terminal() == SnapshotWireCodec.SnapAbsResponse.TERMINAL_EMPTY,
                    "snapabs response does not echo the absent request");
            byte[] keyHash = StateTree.keyHash(namespace, absence.keyMaterial());
            check(!containsKeyHash(namespace, leaves, keyHash),
                    "absence check key is actually present in module " + moduleName);
            check(SnapshotServingSource.verifyAbsenceProof(moduleRoot, keyHash,
                    SnapshotServingSource.unflattenSiblings(page.siblings())),
                    "snapabs absence proof failed for module " + moduleName);
        }
    }

    private static boolean containsKeyHash(String namespace, List<StateTree.Leaf> leaves,
            byte[] keyHash) {
        int lo = 0;
        int hi = leaves.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int cmp = StateCodec.compareUnsigned(leaves.get(mid).keyHash(namespace), keyHash);
            if (cmp == 0) {
                return true;
            }
            if (cmp < 0) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Coverage/domain validation and staged import
    // ------------------------------------------------------------------

    private void validateLeaf(String moduleName, String namespace, StateTree.Leaf leaf)
            throws Refusal {
        SnapshotServingSource.KeyMaterialParts parts;
        try {
            parts = SnapshotServingSource.splitKeyMaterial(leaf.keyMaterial());
        } catch (SnapshotWireCodec.SnapshotWireException e) {
            throw new Refusal("leaf keyMaterial malformed in module " + moduleName + ": "
                    + e.getMessage());
        }
        Set<String> allowed = allowedDomainNamespaces.get(moduleName);
        if (allowed == null || !allowed.contains(parts.domainTag() + "\u0000" + namespace)) {
            throw new Refusal("leaf domain tag " + parts.domainTag()
                    + " is not an Include A.8 entry for module " + moduleName
                    + " namespace " + namespace);
        }
    }

    private static Map<String, Set<String>> buildAllowedDomainNamespaces(CoverageManifest coverage) {
        Map<String, Set<String>> out = new HashMap<>();
        for (CoverageEntry e : coverage.entries()) {
            if (e.classCode() == CoverageEntry.CLASS_INCLUDE
                    || e.classCode() == CoverageEntry.CLASS_MIXED) {
                out.computeIfAbsent(e.module(), k -> new java.util.HashSet<>())
                        .add(e.domainTag() + "\u0000" + e.namespace());
            }
        }
        return out;
    }

    private SnapshotFloorAssembler.Bundle assembleFloor(FetchedBody fetched,
            Map<String, ModuleArtifact> artifacts) throws Refusal {
        SnapshotBody.Body body = fetched.body();
        Map<String, List<StateTree.Leaf>> moduleLeaves = new TreeMap<>();
        Map<String, List<StateTree.Chunk>> chunksByModule = new LinkedHashMap<>();
        Map<String, List<StateTree.ManifestEntry>> manifestsByModule = new LinkedHashMap<>();
        for (ModuleArtifact artifact : artifacts.values()) {
            moduleLeaves.put(artifact.name(), artifact.leaves());
            chunksByModule.put(artifact.name(), artifact.chunks());
            manifestsByModule.put(artifact.name(), artifact.manifests());
        }
        List<StateTree.Leaf> lookbackLeaves = moduleLeaves.get("lookback");
        check(lookbackLeaves != null, "snapshot body has no lookback module");
        byte[] headerChainDigest = null;
        Long highestFinalizedEpoch = null;
        Boolean finalityComplete = null;
        LookbackCodec.FloorTermEntry floorTerm = null;
        try {
            for (StateTree.Leaf leaf : lookbackLeaves) {
                SnapshotServingSource.KeyMaterialParts parts =
                        SnapshotServingSource.splitKeyMaterial(leaf.keyMaterial());
                switch (parts.domainTag()) {
                    case LookbackCodec.DOMAIN_HDRCHAIN -> {
                        LookbackCodec.HdrchainEntry hdr = LookbackCodec.HdrchainEntry.decode(
                                parts.keyBytes(), leaf.valueBytes());
                        long expected = SnapshotConstants.expectedHeaderAnchorChainlength(
                                body.checkpointChainlength(), config.slotsPerEpoch);
                        check(hdr.anchorChainlength == expected,
                                "lookback:hdrchain anchorChainlength mismatch");
                        check(headerChainDigest == null, "duplicate lookback:hdrchain entry");
                        headerChainDigest = hdr.headerChainDigest.clone();
                    }
                    case LookbackCodec.DOMAIN_FINALITY -> {
                        LookbackCodec.FinalityEntry fin = LookbackCodec.FinalityEntry.decode(
                                parts.keyBytes(), leaf.valueBytes());
                        check(highestFinalizedEpoch == null,
                                "duplicate lookback:finality entry");
                        check(fin.highestFinalizedEpoch >= 0
                                && fin.highestFinalizedEpoch <= body.checkpointEpoch() - 1,
                                "lookback:finality highestFinalizedEpoch out of range");
                        check(fin.finalityComplete, "lookback:finality is not complete");
                        highestFinalizedEpoch = fin.highestFinalizedEpoch;
                        finalityComplete = fin.finalityComplete;
                    }
                    case LookbackCodec.DOMAIN_FLOORTERM -> {
                        check(floorTerm == null, "duplicate lookback:floorterm entry");
                        floorTerm = LookbackCodec.FloorTermEntry.decode(parts.keyBytes(),
                                leaf.valueBytes());
                    }
                    case LookbackCodec.DOMAIN_CKPT -> LookbackCodec.CkptEntry.decode(
                            parts.keyBytes(), leaf.valueBytes());
                    case LookbackCodec.DOMAIN_JUST -> LookbackCodec.JustEntry.decode(
                            parts.keyBytes(), leaf.valueBytes());
                    case LookbackCodec.DOMAIN_EQ -> LookbackCodec.EqEntry.decode(
                            parts.keyBytes(), leaf.valueBytes());
                    default -> {
                        if (!LOOKBACK_POS_STATE_DOMAINS.contains(parts.domainTag())) {
                            throw new Refusal("unknown lookback leaf domain "
                                    + parts.domainTag());
                        }
                    }
                }
            }
        } catch (Refusal e) {
            throw e;
        } catch (RuntimeException e) {
            throw new Refusal("malformed lookback leaf: " + e.getMessage());
        }
        check(headerChainDigest != null, "snapshot lookback module has no hdrchain entry");
        check(highestFinalizedEpoch != null && finalityComplete != null
                && finalityComplete, "snapshot lookback module has no complete finality entry");
        check(floorTerm != null,
                "snapshot lookback module has no verified floorterm row entry");
        StateSnapshotBuilder.Result built = new StateSnapshotBuilder.Result(body,
                chunksByModule, manifestsByModule);
        SnapshotFloorAssembler.Inputs inputs = new SnapshotFloorAssembler.Inputs(
                body.schemaVersion(), body.ruleVersion(), body.parametersDigest(), body.eraId(),
                body.chainId(), body.genesisHash(), body.checkpointHash(),
                body.checkpointChainlength(), body.checkpointSlot(), body.checkpointEpoch(),
                config.slotsPerEpoch, SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, headerChainDigest,
                moduleLeaves, built, highestFinalizedEpoch, finalityComplete,
                floorTerm.beacons, floorTerm.confirmed, floorTerm.events,
                SnapshotFloorVerifier.BoundaryProof.pinnedAnchor());
        try {
            return SnapshotFloorAssembler.assemble(inputs);
        } catch (BlockStoreException e) {
            throw new Refusal("floor bundle assembly refused: " + e.getMessage());
        } catch (RuntimeException e) {
            throw new Refusal("floor bundle assembly refused: " + e.getMessage());
        }
    }

    private Map<String, List<StagedRow>> buildStagedRows(Map<String, ModuleArtifact> artifacts)
            throws Refusal {
        Map<String, LinkedHashMap<String, StagedRow>> byStore = new LinkedHashMap<>();
        for (SnapshotImportStore store : coordinator.stores()) {
            byStore.put(store.storeName(), new LinkedHashMap<>());
        }
        for (ModuleArtifact artifact : artifacts.values()) {
            String storeName = resolveStoreName(artifact.name(), byStore.keySet());
            LinkedHashMap<String, StagedRow> storeRows = byStore.computeIfAbsent(storeName,
                    k -> new LinkedHashMap<>());
            for (StateTree.Leaf leaf : artifact.leaves()) {
                SnapshotServingSource.KeyMaterialParts parts =
                        SnapshotServingSource.splitKeyMaterial(leaf.keyMaterial());
                String key = parts.domainTag() + "\u0000"
                        + HexFormat.of().formatHex(parts.keyBytes());
                StagedRow row = new StagedRow(parts.domainTag(), parts.keyBytes(),
                        leaf.valueBytes());
                StagedRow existing = storeRows.putIfAbsent(key, row);
                if (existing != null
                        && !Arrays.equals(existing.leafValue, row.leafValue)) {
                    throw new Refusal("conflicting staged rows for domain " + parts.domainTag()
                            + " in store " + storeName);
                }
            }
        }
        Map<String, List<StagedRow>> out = new LinkedHashMap<>();
        for (Map.Entry<String, LinkedHashMap<String, StagedRow>> e : byStore.entrySet()) {
            out.put(e.getKey(), List.copyOf(e.getValue().values()));
        }
        return out;
    }

    private String resolveStoreName(String moduleName, Set<String> storeNames) throws Refusal {
        String configured = config.moduleStoreNames.get(moduleName);
        if (configured != null) {
            check(storeNames.contains(configured), "configured store " + configured
                    + " for module " + moduleName + " is not in the coordinator");
            return configured;
        }
        if (storeNames.contains(moduleName)) {
            return moduleName;
        }
        if (storeNames.contains(SnapshotImportStore.CORE_STORE_NAME)) {
            return SnapshotImportStore.CORE_STORE_NAME;
        }
        return storeNames.iterator().next();
    }

    // ------------------------------------------------------------------
    // Framing helpers
    // ------------------------------------------------------------------

    private long nextRequestId() {
        return requestIds.updateAndGet(prev -> {
            long next = prev + 1;
            if (next <= 0 || next > 0xFFFFFFFFL) {
                next = 1;
            }
            return next;
        });
    }

    private TransportReply send(Command command, SnapshotWireCodec.Frame frame)
            throws Refusal, Deferral {
        byte[] encoded;
        try {
            encoded = frame.encode();
        } catch (SnapshotWireCodec.SnapshotWireException e) {
            throw new Refusal("request frame rejected: " + e.getMessage());
        }
        try {
            TransportReply reply = transport.send(command, encoded);
            if (reply == null) {
                throw new Refusal("transport returned no snapshot reply");
            }
            return reply;
        } catch (Refusal e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Deferral("snapshot transport interrupted");
        } catch (Exception e) {
            throw new Deferral("snapshot transport failed: " + e.getMessage());
        }
    }

    private SnapshotWireCodec.Frame parseResponse(TransportReply reply,
            Command expectedCommand, long expectedRequestId, byte[] expectedSnapshotId)
            throws Refusal {
        if (reply.frameBytes() == null) {
            throw new Refusal("transport reply has no frame bytes");
        }
        SnapshotWireCodec.Frame frame;
        try {
            frame = SnapshotWireCodec.Frame.decode(reply.frameBytes());
        } catch (SnapshotWireCodec.SnapshotWireException e) {
            throw new Refusal("invalid snapshot response frame: " + e.getMessage());
        }
        Command command = reply.command();
        if (command == null) {
            throw new Refusal("snapshot reply did not identify its command");
        }
        if (command == Command.SNAPREJ || frame.frameKind() == SnapshotWireCodec.FRAME_REJECT) {
            SnapshotWireCodec.SnapRej rej;
            try {
                rej = SnapshotWireCodec.SnapRej.decode(frame.payload());
            } catch (RuntimeException e) {
                throw new Refusal("malformed snaprej frame: " + e.getMessage());
            }
            throw new Refusal("peer rejected snapshot request: code " + rej.code() + " ("
                    + rej.detail() + ")");
        }
        if (!command.equals(expectedCommand)) {
            throw new Refusal("unexpected snapshot response command " + command.wireName
                    + " (expected " + expectedCommand.wireName + ")");
        }
        if (frame.frameKind() != SnapshotWireCodec.FRAME_RESPONSE) {
            throw new Refusal("snapshot response has wrong frameKind " + frame.frameKind());
        }
        if (frame.requestId() != expectedRequestId) {
            throw new Refusal("snapshot response requestId does not echo the request");
        }
        if (expectedSnapshotId != null
                && !Arrays.equals(frame.snapshotId(), expectedSnapshotId)) {
            throw new Refusal("snapshot response snapshotId does not match the request");
        }
        int cap = SnapshotWireCodec.maxPayloadBytes(command, SnapshotWireCodec.FRAME_RESPONSE);
        if (frame.payload().length > cap) {
            throw new Refusal("snapshot response exceeds cap " + cap + " for "
                    + command.wireName);
        }
        return frame;
    }

    private static SnapshotWireCodec.SnapOff decodeOffer(byte[] payload) throws Refusal {
        try {
            return SnapshotWireCodec.SnapOff.decode(payload);
        } catch (RuntimeException e) {
            throw new Refusal("malformed snapoff response: " + e.getMessage());
        }
    }

    private static SnapshotWireCodec.SnapBod decodeSnapBod(byte[] payload) throws Refusal {
        try {
            return SnapshotWireCodec.SnapBod.decode(payload);
        } catch (RuntimeException e) {
            throw new Refusal("malformed snapbod response: " + e.getMessage());
        }
    }

    private static SnapshotWireCodec.SnapMnfResponse decodeMnf(byte[] payload) throws Refusal {
        try {
            return SnapshotWireCodec.SnapMnfResponse.decode(payload);
        } catch (RuntimeException e) {
            throw new Refusal("malformed snapmnf response: " + e.getMessage());
        }
    }

    private static SnapshotWireCodec.SnapChunkResponse decodeChunk(byte[] payload)
            throws Refusal {
        try {
            return SnapshotWireCodec.SnapChunkResponse.decode(payload);
        } catch (RuntimeException e) {
            throw new Refusal("malformed snapchnk response: " + e.getMessage());
        }
    }

    private static SnapshotWireCodec.SnapProofResponse decodeProof(byte[] payload)
            throws Refusal {
        try {
            return SnapshotWireCodec.SnapProofResponse.decode(payload);
        } catch (RuntimeException e) {
            throw new Refusal("malformed snapprf response: " + e.getMessage());
        }
    }

    private static long leafRecordLength(StateTree.Leaf leaf) {
        return 8L + leaf.keyMaterial().length + leaf.valueBytes().length;
    }

    private static int checkedInt(long value, String what) throws Refusal {
        if (value < 0 || value > Integer.MAX_VALUE) {
            throw new Refusal(what + " out of range: " + value);
        }
        return (int) value;
    }

    private static void check(boolean condition, String message) throws Refusal {
        if (!condition) {
            throw new Refusal(message);
        }
    }
}
