package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.ModuleSelectionManifest;
import net.bigtai.state.SnapshotBody;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.ImportJournal;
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
import net.bigtai.store.SnapshotImportCoordinator;
import net.bigtai.store.SnapshotImportCoordinator.CoreJournal;
import net.bigtai.store.SnapshotImportCoordinator.ImportRequest;
import net.bigtai.store.SnapshotImportStore;

/** Phase 3c serving/sync tests using in-memory transports and fakes. */
class SnapshotSyncServiceTest {

    private static final BcPQSignatureProvider PROVIDER = new BcPQSignatureProvider();

    private static final String CHAIN = "bigt-test";
    private static final long ERA = 0L;
    private static final int RULE = 2;
    private static final long SLOTS_PER_EPOCH = 8L;
    private static final long CL = 5000L;
    private static final long SLOT = 40_000L;
    private static final long EPOCH = CL / SLOTS_PER_EPOCH;
    private static final long CURRENT_SLOT = SLOT + 100L;

    private static final byte[] GENESIS = h(2);
    private static final byte[] PARAMS = h(1);
    private static final byte[] CHECKPOINT = h(3);
    private static final byte[] HEADER_DIGEST = h(50);
    private static final byte[] HIGHEST_FINALIZED = h(51);

    private static final PQSignatureProvider.KeyPair AUTHORITY = key(90);
    private static final PQSignatureProvider.KeyPair OTHER_AUTHORITY = key(91);
    private static final List<PQSignatureProvider.KeyPair> SORTED_PAIRS;
    private static final List<ValidatorModule.Entry> VALIDATORS;
    private static final byte[] VALIDATOR_ROOT;
    private static final Map<String, Integer> MODULE_VERSIONS =
            Map.of("core", 1, "lookback", 1, "validator", 1);
    private static final CoverageManifest COVERAGE = CoverageManifest.baseline(MODULE_VERSIONS);
    private static final int SCHEMA = COVERAGE.schemaVersion();
    private static final long HEADER_ANCHOR_CL =
            SnapshotConstants.expectedHeaderAnchorChainlength(CL, SLOTS_PER_EPOCH);

    static {
        List<PQSignatureProvider.KeyPair> pairs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            pairs.add(key(10 + i));
        }
        pairs.sort(Comparator.comparing(PQSignatureProvider.KeyPair::publicKey,
                StateCodec::compareUnsigned));
        SORTED_PAIRS = List.copyOf(pairs);
        List<ValidatorModule.Entry> entries = new ArrayList<>();
        for (PQSignatureProvider.KeyPair pair : SORTED_PAIRS) {
            entries.add(new ValidatorModule.Entry(pair.publicKey(), BigInteger.ONE));
        }
        VALIDATORS = List.copyOf(entries);
        VALIDATOR_ROOT = ValidatorModule.root(VALIDATORS);
    }

    private static byte[] h(int fill) {
        byte[] out = new byte[32];
        Arrays.fill(out, (byte) fill);
        return out;
    }

    private static byte[] h(int fill, int len) {
        byte[] out = new byte[len];
        Arrays.fill(out, (byte) fill);
        return out;
    }

    private static PQSignatureProvider.KeyPair key(int seedByte) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) seedByte);
        return PROVIDER.generateKeyPair(PQConstants.ALG_ML_DSA_87, seed);
    }

    private static byte[] u64(long value) {
        return new StateCodec.Writer().u64(value).toBytes();
    }

    private static StateTree.Leaf outputLeaf(int i) {
        return new StateTree.Leaf(
                StateTree.keyMaterial("outputs", new StateCodec.Writer().u64(i).toBytes()),
                ("value-" + i).getBytes(StandardCharsets.UTF_8));
    }

    private static StateTree.Leaf lookbackLeaf(LookbackCodec.Entry entry) {
        return new StateTree.Leaf(
                StateTree.keyMaterial(entry.domainTag(), entry.keyBytes()), entry.valueBytes());
    }

    // ------------------------------------------------------------------
    // Fixture
    // ------------------------------------------------------------------

    private static final class Fixture {
        final StateSnapshotBuilder.Result built;
        final Map<String, List<StateTree.Leaf>> leaves;
        final byte[] manifestBytes;
        final byte[] qcBytes;
        final SnapshotServingSource source;
        final TrustAnchorCodec.TrustAnchor anchor;
        final long slotsPerEpoch;
        final long epoch;
        final Map<String, Integer> moduleVersions;
        final CoverageManifest coverage;

        Fixture() {
            this(SLOTS_PER_EPOCH, null);
        }

        Fixture(long slotsPerEpoch) {
            this(slotsPerEpoch, null);
        }

        Fixture(long slotsPerEpoch, String extraEmptyModule) {
            this.slotsPerEpoch = slotsPerEpoch;
            this.epoch = CL / slotsPerEpoch;
            long headerAnchorCl = SnapshotConstants.expectedHeaderAnchorChainlength(CL,
                    slotsPerEpoch);
            Map<String, Integer> versions = new TreeMap<>(MODULE_VERSIONS);
            if (extraEmptyModule != null) {
                versions.put(extraEmptyModule, 1);
            }
            this.moduleVersions = Map.copyOf(versions);
            this.coverage = CoverageManifest.baseline(this.moduleVersions);
            Map<String, List<StateTree.Leaf>> moduleLeaves = new LinkedHashMap<>();
            moduleLeaves.put("core", List.of(outputLeaf(0), outputLeaf(1), outputLeaf(2)));
            LookbackCodec.FinalityEntry fin = new LookbackCodec.FinalityEntry(epoch - 1,
                    HIGHEST_FINALIZED, true);
            LookbackCodec.HdrchainEntry hdr = new LookbackCodec.HdrchainEntry(headerAnchorCl,
                    HEADER_DIGEST);
            // The authenticated checkpoint-epoch ckpt entry binds the floor
            // checkpoint's own logical epoch to its epoch boundary position.
            long ckptBoundaryChainlength = Math.min(CL, epoch * slotsPerEpoch);
            byte[] ckptBoundaryHash = ckptBoundaryChainlength == CL
                    ? CHECKPOINT
                    : HIGHEST_FINALIZED;
            // Not finalized: the checkpoint's own epoch boundary is above the
            // finalized epoch (epoch - 1) this fixture reports.
            LookbackCodec.CkptEntry ckpt = new LookbackCodec.CkptEntry(epoch, ckptBoundaryHash,
                    ckptBoundaryChainlength, true, false);
            long finalizedEpoch = epoch - 1L;
            long finalizedBoundaryCl = Math.min(CL, finalizedEpoch * slotsPerEpoch);
            LookbackCodec.CkptEntry finalizedCkpt = new LookbackCodec.CkptEntry(finalizedEpoch,
                    HIGHEST_FINALIZED, finalizedBoundaryCl, true, true);
            LookbackCodec.JustEntry checkpointJust = new LookbackCodec.JustEntry(epoch,
                    finalizedEpoch, HIGHEST_FINALIZED, epoch, ckptBoundaryHash, true);
            LookbackCodec.JustEntry finalizedJust = new LookbackCodec.JustEntry(finalizedEpoch,
                    finalizedEpoch > 0L ? finalizedEpoch - 1L : -1L,
                    finalizedEpoch > 0L ? h(52) : new byte[32], finalizedEpoch,
                    HIGHEST_FINALIZED, true);
            LookbackCodec.FloorTermEntry floorTerm = new LookbackCodec.FloorTermEntry(
                    List.of(new SnapshotRecords.FloorTerminator.BeaconRow(CHECKPOINT, CL, epoch,
                            true)),
                    List.of(), List.of());
            moduleLeaves.put("lookback",
                    List.of(lookbackLeaf(fin), lookbackLeaf(hdr), lookbackLeaf(ckpt),
                            lookbackLeaf(finalizedCkpt), lookbackLeaf(checkpointJust),
                            lookbackLeaf(finalizedJust), floorTerm.toLeaf()));
            List<StateTree.Leaf> validatorLeaves = new ArrayList<>();
            for (int i = 0; i < VALIDATORS.size(); i++) {
                ValidatorModule.Entry e = VALIDATORS.get(i);
                validatorLeaves.add(new StateTree.Leaf(ValidatorModule.keyMaterial(e.pubkey()),
                        ValidatorModule.encodeValue(e.weight(), i)));
            }
            moduleLeaves.put("validator", validatorLeaves);
            if (extraEmptyModule != null) {
                moduleLeaves.put(extraEmptyModule, List.of());
            }

            StateSnapshotBuilder builder = new StateSnapshotBuilder(CHAIN, ERA, GENESIS,
                    CHECKPOINT, CL, SLOT, epoch, PARAMS, RULE, coverage);
            for (Map.Entry<String, List<StateTree.Leaf>> e : moduleLeaves.entrySet()) {
                builder.addModule(e.getKey(), 1, e.getValue());
            }
            this.built = builder.build();
            this.leaves = Map.copyOf(moduleLeaves);
            this.manifestBytes = ModuleSelectionManifest.sign(PROVIDER, AUTHORITY.privateKey(),
                    CHAIN, ERA, GENESIS, 1, moduleVersions, PARAMS).encode();
            byte[] commitment = built.body().snapshotCommitment();
            List<SnapshotVoteCodec.Vote> votes = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                PQSignatureProvider.KeyPair pair = SORTED_PAIRS.get(i);
                votes.add(SnapshotVoteCodec.sign(PROVIDER, pair.privateKey(), commitment,
                        CHECKPOINT, CL, epoch, pair.publicKey()));
            }
            SnapshotVoteCodec.Qc qc = SnapshotVoteCodec.assemble(PROVIDER, VALIDATORS, votes,
                    commitment, CHECKPOINT, CL, epoch);
            this.qcBytes = qc.encode();
            this.anchor = new TrustAnchorCodec.TrustAnchor(1, coverage.schemaVersion(), RULE,
                    CHAIN, ERA, GENESIS, PARAMS, CHECKPOINT, CL, SLOT, epoch, VALIDATOR_ROOT,
                    anchorValidators());
            this.source = SnapshotServingSource.fromBuilt(built, leaves, manifestBytes, qcBytes);
        }

        SnapshotSyncService.Config.Builder configBuilder() {
            return SnapshotSyncService.Config.builder(CHAIN, ERA, GENESIS, PARAMS, PROVIDER)
                    .ruleVersion(RULE)
                    .slotsPerEpoch(slotsPerEpoch)
                    .moduleSetAuthorityPubkey(AUTHORITY.publicKey())
                    .compiledModuleVersions(moduleVersions)
                    .localCoverage(coverage)
                    .pinnedAnchor(anchor);
        }

        SnapshotSyncService.Config defaultConfig() {
            return configBuilder()
                    .absenceCheck("core", StateTree.keyMaterial("outputs", u64(99)))
                    .build();
        }

        List<TrustAnchorCodec.Validator> anchorValidators() {
            List<TrustAnchorCodec.Validator> out = new ArrayList<>();
            for (int i = 0; i < VALIDATORS.size(); i++) {
                ValidatorModule.Entry e = VALIDATORS.get(i);
                out.add(new TrustAnchorCodec.Validator(e.pubkey(), e.weight(), i));
            }
            return out;
        }
    }

    private static Brush newBrush(Fixture fx) {
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore store = new FakeStore("core");
        SnapshotImportCoordinator coordinator =
                new SnapshotImportCoordinator(core, List.of(store));
        Wire wire = new Wire(fx.source);
        return new Brush(fx, core, store, coordinator, wire);
    }

    private static final class Brush {
        final Fixture fx;
        final FakeCoreJournal core;
        final FakeStore store;
        final SnapshotImportCoordinator coordinator;
        final Wire wire;

        Brush(Fixture fx, FakeCoreJournal core, FakeStore store,
                SnapshotImportCoordinator coordinator, Wire wire) {
            this.fx = fx;
            this.core = core;
            this.store = store;
            this.coordinator = coordinator;
            this.wire = wire;
        }

        SnapshotSyncService service(SnapshotSyncService.Config config) {
            return service(config, null);
        }

        SnapshotSyncService service(SnapshotSyncService.Config config,
                SnapshotSyncService.PostImportCheck check) {
            return new SnapshotSyncService(wire, config, coordinator, check);
        }
    }

    // ------------------------------------------------------------------
    // In-memory wire/transport
    // ------------------------------------------------------------------

    private static final class Wire implements SnapshotSyncService.Transport {
        final SnapshotServingSource source;
        Function<SnapshotWireCodec.Frame, SnapshotWireCodec.Frame> responseMutator;
        Function<SnapshotSyncService.TransportReply, SnapshotSyncService.TransportReply>
                replyMutator;
        final Set<Command> failCommands = new HashSet<>();
        int calls;
        final Map<Command, Integer> counts = new HashMap<>();

        Wire(SnapshotServingSource source) {
            this.source = source;
        }

        @Override
        public SnapshotSyncService.TransportReply send(Command requestCommand,
                byte[] requestFrameBytes) throws Exception {
            calls++;
            counts.merge(requestCommand, 1, Integer::sum);
            SnapshotWireCodec.Frame request = SnapshotWireCodec.Frame.decode(requestFrameBytes);
            if (failCommands.contains(requestCommand)) {
                SnapshotWireCodec.Frame rej = SnapshotServingSource.rejectFrame(
                        request.requestId(), request.snapshotId(), 5, "unavailable");
                return new SnapshotSyncService.TransportReply(Command.SNAPREJ, rej.encode());
            }
            SnapshotWireCodec.Frame response = source.handleOrReject(requestCommand, request);
            if (responseMutator != null) {
                response = responseMutator.apply(response);
            }
            SnapshotSyncService.TransportReply reply = new SnapshotSyncService.TransportReply(
                    response.command(), response.encode());
            if (replyMutator != null) {
                reply = replyMutator.apply(reply);
            }
            return reply;
        }
    }

    private static SnapshotWireCodec.Frame mutateFrame(SnapshotWireCodec.Frame frame,
            byte[] newPayload) {
        return new SnapshotWireCodec.Frame(frame.command(), frame.frameKind(),
                frame.requestId(), frame.snapshotId(), newPayload);
    }

    private static SnapshotWireCodec.Frame mutateFrameHeader(SnapshotWireCodec.Frame frame,
            byte[] newSnapshotId) {
        return new SnapshotWireCodec.Frame(frame.command(), frame.frameKind(),
                frame.requestId(), newSnapshotId, frame.payload());
    }

    // ------------------------------------------------------------------
    // Fakes
    // ------------------------------------------------------------------

    private static final class FakeStore implements SnapshotImportStore {
        private final String name;
        private final Map<String, Map<String, StagedRow>> staging = new LinkedHashMap<>();
        private final Map<String, Map<String, byte[]>> live = new LinkedHashMap<>();
        private AppliedMarker marker;
        int stageCalls;
        int swapCalls;
        boolean failStage;

        FakeStore(String name) {
            this.name = name;
        }

        @Override
        public String storeName() {
            return name;
        }

        @Override
        public void stage(byte[] snapshotId, List<StagedRow> rows) throws BlockStoreException {
            stageCalls++;
            if (failStage) {
                failStage = false;
                throw new BlockStoreException("injected stage failure");
            }
            Map<String, StagedRow> map = staging.computeIfAbsent(hex(snapshotId),
                    k -> new LinkedHashMap<>());
            for (StagedRow row : rows) {
                map.put(row.domain + "\0" + hex(row.leafKey), row);
            }
        }

        @Override
        public void swapStaged(byte[] snapshotId, byte[] checkpointHash,
                long checkpointChainlength) throws BlockStoreException {
            swapCalls++;
            List<StagedRow> rows = readStaged(snapshotId);
            Map<String, Map<String, byte[]>> next = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, byte[]>> e : live.entrySet()) {
                next.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
            }
            for (StagedRow row : rows) {
                next.computeIfAbsent(row.domain, k -> new LinkedHashMap<>())
                        .put(hex(row.leafKey), row.leafValue.clone());
            }
            live.clear();
            live.putAll(next);
            marker = new AppliedMarker(snapshotId, checkpointHash, checkpointChainlength);
        }

        @Override
        public void discardStaging(byte[] snapshotId) {
            staging.remove(hex(snapshotId));
        }

        @Override
        public void discardOrphanStaging(byte[] snapshotIdOrNull) {
            if (snapshotIdOrNull == null) {
                staging.clear();
            } else {
                String keep = hex(snapshotIdOrNull);
                staging.keySet().removeIf(k -> !k.equals(keep));
            }
        }

        @Override
        public List<byte[]> listStagedSnapshotIds() {
            List<byte[]> out = new ArrayList<>();
            for (String sid : staging.keySet()) {
                out.add(unhex(sid));
            }
            out.sort(StateCodec::compareUnsigned);
            return out;
        }

        @Override
        public List<StagedRow> readStaged(byte[] snapshotId) {
            List<StagedRow> out = new ArrayList<>(
                    staging.getOrDefault(hex(snapshotId), Map.of()).values());
            out.sort((a, b) -> {
                int d = StateCodec.compareUnsigned(a.domain.getBytes(StandardCharsets.UTF_8),
                        b.domain.getBytes(StandardCharsets.UTF_8));
                return d != 0 ? d : StateCodec.compareUnsigned(a.leafKey, b.leafKey);
            });
            return out;
        }

        @Override
        public AppliedMarker readAppliedMarker() {
            return marker;
        }

        @Override
        public void writeAppliedMarker(byte[] snapshotId, byte[] checkpointHash,
                long checkpointChainlength) {
            marker = new AppliedMarker(snapshotId, checkpointHash, checkpointChainlength);
        }

        @Override
        public void clearAppliedMarker() {
            marker = null;
        }

        boolean hasStaging() {
            return !staging.isEmpty();
        }

        int liveDomains() {
            return live.size();
        }

        int liveRows() {
            int total = 0;
            for (Map<String, byte[]> rows : live.values()) {
                total += rows.size();
            }
            return total;
        }
    }

    private static final class FakeCoreJournal implements CoreJournal {
        ImportJournal journal;
        SnapshotFloor floor;
        SnapshotImportCoordinator.Completion lastCompletion;
        int completionWrites;

        @Override
        public ImportJournal loadJournal() {
            return journal;
        }

        @Override
        public void saveJournal(ImportJournal journal) {
            this.journal = journal;
        }

        @Override
        public void clearJournal() {
            journal = null;
        }

        @Override
        public SnapshotFloor loadFloor() {
            return floor;
        }

        @Override
        public void writeCompletion(SnapshotImportCoordinator.Completion completion) {
            this.lastCompletion = completion;
            this.floor = completion.floor();
            this.journal = completion.activeJournal();
            completionWrites++;
        }
    }

    private static String hex(byte[] bytes) {
        return java.util.HexFormat.of().formatHex(bytes);
    }

    private static byte[] unhex(String s) {
        return java.util.HexFormat.of().parseHex(s);
    }

    // ------------------------------------------------------------------
    // Happy path
    // ------------------------------------------------------------------

    @Test
    void validSyncFetchesVerifiesAndStagesTwoPhaseImport() throws Exception {
        Fixture fx = new Fixture();
        Brush brush = newBrush(fx);
        List<SnapshotSyncService.ImportOutcome> postChecks = new ArrayList<>();
        SnapshotSyncService service = brush.service(fx.defaultConfig(), outcome -> {
            postChecks.add(outcome);
            assertArrayEquals(fx.built.body().snapshotId(), outcome.floor().snapshotId);
            assertArrayEquals(fx.built.body().stateRoot(), outcome.floor().stateRoot);
            assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, outcome.floor().floorSource);
            assertEquals(SnapshotFloor.FLAG_VERIFIED, outcome.floor().flags);
            assertNotNull(outcome.terminator());
            assertTrue(outcome.terminator().toLine().contains("D|"));
        });

        SnapshotSyncService.Result result = service.sync(CURRENT_SLOT);

        assertEquals(SnapshotSyncService.Outcome.IMPORTED, result.outcome(), result.reason());
        assertTrue(result.imported());
        assertNotNull(result.floor());
        assertEquals(1, postChecks.size());
        assertEquals(1, brush.core.completionWrites);
        assertNull(brush.core.journal);
        assertNotNull(brush.core.floor);
        assertArrayEquals(fx.built.body().snapshotId(), brush.core.floor.snapshotId);
        assertArrayEquals(fx.built.body().stateRoot(), brush.core.floor.stateRoot);
        assertEquals(1, brush.store.swapCalls);
        assertFalse(brush.store.hasStaging());
        assertTrue(brush.store.liveDomains() >= 3);
        assertTrue(brush.store.liveRows() >= 8);
        assertNotNull(brush.store.marker);
        assertArrayEquals(fx.built.body().snapshotId(), brush.store.marker.appliedSnapshotId);
        assertFalse(brush.coordinator.refusesReadsWhileJournalPreparedOrCommitted());
        // The wire exercised every A.11 frame including proofs and absence proofs.
        assertTrue(brush.wire.counts.getOrDefault(Command.SNAPREQ, 0) >= 1);
        assertTrue(brush.wire.counts.getOrDefault(Command.SNAPBOD, 0) >= 1);
        assertTrue(brush.wire.counts.getOrDefault(Command.SNAPQC, 0) >= 1);
        assertTrue(brush.wire.counts.getOrDefault(Command.SNAPMNF, 0) >= 1);
        assertTrue(brush.wire.counts.getOrDefault(Command.SNAPCHNK, 0) >= 1);
        assertTrue(brush.wire.counts.getOrDefault(Command.SNAPPRF, 0) >= 1);
        assertTrue(brush.wire.counts.getOrDefault(Command.SNAPABS, 0) >= 1);
    }

    @Test
    void importHonoursConfiguredSlotsPerEpochBeyondTheBaseline() {
        for (long slotsPerEpoch : new long[] {8L, 32L, 6L}) {
            Fixture fx = new Fixture(slotsPerEpoch);
            Brush brush = newBrush(fx);
            SnapshotSyncService.Result result =
                    brush.service(fx.defaultConfig()).sync(CURRENT_SLOT);
            assertEquals(SnapshotSyncService.Outcome.IMPORTED, result.outcome(),
                    "slotsPerEpoch=" + slotsPerEpoch + ": " + result.reason());
            assertNotNull(result.floor());
            assertEquals(fx.epoch, result.floor().checkpointEpoch,
                    "epoch must derive from configured slotsPerEpoch");
        }
    }

    @Test
    void zeroLeafSelectedModuleSyncsAndImportsCanonically() {
        for (long slotsPerEpoch : new long[] {8L, 32L}) {
            Fixture fx = new Fixture(slotsPerEpoch, "bridge");
            Brush brush = newBrush(fx);
            SnapshotSyncService.Result result =
                    brush.service(fx.defaultConfig()).sync(CURRENT_SLOT);
            assertEquals(SnapshotSyncService.Outcome.IMPORTED, result.outcome(),
                    "slotsPerEpoch=" + slotsPerEpoch + ": " + result.reason());
            SnapshotBody.Module empty = fx.built.body().modules().get("bridge");
            assertNotNull(empty, "empty selected module must be in the snapshot body");
            assertEquals(0L, empty.leafCount());
            assertEquals(0L, empty.chunkCount());
            assertArrayEquals(StateTree.EMPTY_ROOT, empty.root());
            assertArrayEquals(StateTree.chunkManifestRoot("bridge", List.of()),
                    empty.chunkManifestRoot());
            SnapshotRecords.SnapshotFloor floor = result.floor();
            assertNotNull(floor);
            SnapshotRecords.SnapshotFloor.ModuleEntry floorBridge = null;
            for (SnapshotRecords.SnapshotFloor.ModuleEntry e : floor.modules) {
                if (e.name.equals("bridge")) {
                    floorBridge = e;
                }
            }
            assertNotNull(floorBridge, "empty selected module must be in the floor");
            assertEquals(0L, floorBridge.leafCount);
            assertEquals(0L, floorBridge.chunkCount);
            assertArrayEquals(StateTree.EMPTY_ROOT, floorBridge.root);
            assertArrayEquals(StateTree.chunkManifestRoot("bridge", List.of()),
                    floorBridge.chunkManifestRoot);
            assertNotNull(brush.core.floor);
            assertFalse(brush.store.hasStaging());
            assertNotNull(brush.store.marker);
        }
    }

    @Test
    void mismatchedSlotsPerEpochIsRefused() {
        Fixture fx = new Fixture(32L);
        Brush brush = newBrush(fx);
        SnapshotSyncService.Config wrongSlots = fx.configBuilder().slotsPerEpoch(8L).build();
        SnapshotSyncService.Result result = brush.service(wrongSlots).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, result.outcome());
        assertNoImport(brush);
    }

    // ------------------------------------------------------------------
    // Tampering / protocol refusal
    // ------------------------------------------------------------------

    @Test
    void tamperedSnapshotBodyIsRefusedWithNoImport() {
        Fixture fx = new Fixture();
        Brush brush = newBrush(fx);
        brush.wire.responseMutator = frame -> {
            if (frame.command() != Command.SNAPBOD) {
                return frame;
            }
            SnapshotWireCodec.SnapBod bod = SnapshotWireCodec.SnapBod.decode(frame.payload());
            byte[] bad = bod.body().clone();
            bad[bad.length - 1] ^= 0x01;
            return mutateFrame(frame,
                    new SnapshotWireCodec.SnapBod(bad, bod.moduleSelectionManifest()).encode());
        };
        SnapshotSyncService.Result result =
                brush.service(fx.defaultConfig()).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, result.outcome());
        assertNoImport(brush);
    }

    @Test
    void tamperedChunkIsRefusedWithNoImport() {
        Fixture fx = new Fixture();
        Brush brush = newBrush(fx);
        brush.wire.responseMutator = frame -> {
            if (frame.command() != Command.SNAPCHNK) {
                return frame;
            }
            SnapshotWireCodec.SnapChunkResponse chunk =
                    SnapshotWireCodec.SnapChunkResponse.decode(frame.payload());
            byte[] bad = chunk.chunkBytes().clone();
            bad[bad.length - 1] ^= 0x01;
            return mutateFrame(frame, new SnapshotWireCodec.SnapChunkResponse(
                    chunk.moduleName(), chunk.chunkIndex(), chunk.rawBytes(), chunk.leafCount(),
                    chunk.chunkHash(), bad).encode());
        };
        SnapshotSyncService.Result result =
                brush.service(fx.defaultConfig()).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, result.outcome());
        assertTrue(result.reason().toLowerCase().contains("hash")
                || result.reason().toLowerCase().contains("chunk"));
        assertNoImport(brush);
    }

    @Test
    void tamperedQcIsRefusedWithNoImport() {
        Fixture fx = new Fixture();
        Brush brush = newBrush(fx);
        brush.wire.responseMutator = frame -> {
            if (frame.command() != Command.SNAPQC) {
                return frame;
            }
            SnapshotWireCodec.SnapQcResponse qc =
                    SnapshotWireCodec.SnapQcResponse.decode(frame.payload());
            byte[] bad = qc.qcBytes().clone();
            bad[bad.length - 1] ^= 0x01;
            return mutateFrame(frame, new SnapshotWireCodec.SnapQcResponse(bad).encode());
        };
        SnapshotSyncService.Result result =
                brush.service(fx.defaultConfig()).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, result.outcome());
        assertNoImport(brush);
    }

    @Test
    void bodyRootNotMatchingChunksIsRefused() {
        Fixture fx = new Fixture();
        byte[] tamperedBody;
        byte[] tamperedQc;
        byte[] tamperedBodyHash;
        byte[] tamperedCommitment;
        byte[] tamperedId;
        {
            SnapshotBody.Body orig = fx.built.body();
            Map<String, SnapshotBody.Module> modules = new TreeMap<>(orig.modules());
            SnapshotBody.Module core = modules.get("core");
            modules.put("core", new SnapshotBody.Module(core.version(), h(77),
                    core.chunkManifestRoot(), core.leafCount(), core.chunkCount()));
            Map<String, byte[]> roots = new TreeMap<>();
            for (Map.Entry<String, SnapshotBody.Module> e : modules.entrySet()) {
                roots.put(e.getKey(), e.getValue().root());
            }
            SnapshotBody.Body bad = new SnapshotBody.Body(orig.version(), orig.schemaVersion(),
                    orig.ruleVersion(), orig.chainId(), orig.eraId(), orig.parentEraHash(),
                    orig.genesisHash(), orig.checkpointHash(), orig.checkpointChainlength(),
                    orig.checkpointSlot(), orig.checkpointEpoch(), orig.parametersDigest(),
                    StateTree.stateRoot(roots), orig.stateCoverageDigest(), modules);
            tamperedBody = bad.encode();
            tamperedBodyHash = SnapshotVoteCodec.snapshotBodyHash(tamperedBody);
            tamperedCommitment = SnapshotVoteCodec.snapshotCommitment(tamperedBodyHash);
            tamperedId = SnapshotVoteCodec.snapshotId(tamperedBodyHash);
            List<SnapshotVoteCodec.Vote> votes = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                PQSignatureProvider.KeyPair pair = SORTED_PAIRS.get(i);
                votes.add(SnapshotVoteCodec.sign(PROVIDER, pair.privateKey(), tamperedCommitment,
                        CHECKPOINT, CL, EPOCH, pair.publicKey()));
            }
            tamperedQc = SnapshotVoteCodec.assemble(PROVIDER, VALIDATORS, votes,
                    tamperedCommitment, CHECKPOINT, CL, EPOCH).encode();
        }
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore store = new FakeStore("core");
        SnapshotImportCoordinator coordinator = new SnapshotImportCoordinator(core, List.of(store));
        SnapshotSyncService.Transport transport = new SnapshotSyncService.Transport() {
            @Override
            public SnapshotSyncService.TransportReply send(Command cmd, byte[] requestBytes)
                    throws Exception {
                SnapshotWireCodec.Frame req = SnapshotWireCodec.Frame.decode(requestBytes);
                SnapshotWireCodec.Frame resp;
                if (cmd == Command.SNAPREQ) {
                    SnapshotWireCodec.SnapReq r =
                            SnapshotWireCodec.SnapReq.decode(req.payload());
                    long totalLeaves = 0;
                    long totalChunks = 0;
                    SnapshotBody.Body bad = SnapshotBody.Body.decode(tamperedBody);
                    for (SnapshotBody.Module m : bad.modules().values()) {
                        totalLeaves += m.leafCount();
                        totalChunks += m.chunkCount();
                    }
                    SnapshotWireCodec.SnapOff off = new SnapshotWireCodec.SnapOff(
                            tamperedBodyHash, tamperedCommitment, CHECKPOINT, CL, SLOT, EPOCH,
                            SCHEMA, RULE, tamperedBody.length, bad.modules().size(), totalLeaves,
                            totalChunks, SnapshotWireCodec.SnapOff.FLAG_QC_AVAILABLE
                                    | SnapshotWireCodec.SnapOff.FLAG_MANIFEST_INDEXED);
                    resp = new SnapshotWireCodec.Frame(Command.SNAPOFF,
                            SnapshotWireCodec.FRAME_RESPONSE, req.requestId(), tamperedId,
                            off.encode());
                } else if (cmd == Command.SNAPBOD) {
                    resp = new SnapshotWireCodec.Frame(Command.SNAPBOD,
                            SnapshotWireCodec.FRAME_RESPONSE, req.requestId(), tamperedId,
                            new SnapshotWireCodec.SnapBod(tamperedBody,
                                    fx.manifestBytes).encode());
                } else if (cmd == Command.SNAPQC) {
                    resp = new SnapshotWireCodec.Frame(Command.SNAPQC,
                            SnapshotWireCodec.FRAME_RESPONSE, req.requestId(), tamperedId,
                            new SnapshotWireCodec.SnapQcResponse(tamperedQc).encode());
                } else {
                    SnapshotWireCodec.Frame sourceReq = new SnapshotWireCodec.Frame(cmd,
                            req.frameKind(), req.requestId(), fx.source.snapshotId(),
                            req.payload());
                    SnapshotWireCodec.Frame sourceResp =
                            fx.source.handleOrReject(cmd, sourceReq);
                    byte[] sid = sourceResp.command() == Command.SNAPREJ
                            ? new byte[32] : tamperedId;
                    resp = new SnapshotWireCodec.Frame(sourceResp.command(),
                            sourceResp.frameKind(), sourceResp.requestId(), sid,
                            sourceResp.payload());
                }
                return new SnapshotSyncService.TransportReply(resp.command(), resp.encode());
            }
        };
        SnapshotSyncService.Result result = new SnapshotSyncService(transport,
                fx.defaultConfig(), coordinator).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, result.outcome());
        assertTrue(result.reason().toLowerCase().contains("root"), result.reason());
        assertEquals(0, core.completionWrites);
        assertEquals(0, store.swapCalls);
        assertEquals(0, store.liveDomains());
    }

    @Test
    void missingChunkAndWrongChunkIndexAreRefusedWithNoImport() {
        Fixture fx = new Fixture();
        Brush missing = newBrush(fx);
        missing.wire.failCommands.add(Command.SNAPCHNK);
        SnapshotSyncService.Result missingResult =
                missing.service(fx.defaultConfig()).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, missingResult.outcome());
        assertNoImport(missing);

        Brush wrongIndex = newBrush(fx);
        wrongIndex.wire.responseMutator = frame -> {
            if (frame.command() != Command.SNAPCHNK) {
                return frame;
            }
            SnapshotWireCodec.SnapChunkResponse chunk =
                    SnapshotWireCodec.SnapChunkResponse.decode(frame.payload());
            return mutateFrame(frame, new SnapshotWireCodec.SnapChunkResponse(
                    chunk.moduleName(), chunk.chunkIndex() + 1, chunk.rawBytes(),
                    chunk.leafCount(), chunk.chunkHash(), chunk.chunkBytes()).encode());
        };
        SnapshotSyncService.Result wrongIndexResult =
                wrongIndex.service(fx.defaultConfig()).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, wrongIndexResult.outcome());
        assertNoImport(wrongIndex);
    }

    @Test
    void extraAndDuplicateManifestEntriesAreRefused() {
        Fixture fx = new Fixture();
        Brush brush = newBrush(fx);
        brush.wire.responseMutator = frame -> {
            if (frame.command() != Command.SNAPMNF) {
                return frame;
            }
            SnapshotWireCodec.SnapMnfResponse page =
                    SnapshotWireCodec.SnapMnfResponse.decode(frame.payload());
            List<StateTree.ManifestEntry> entries = new ArrayList<>(page.entries());
            List<byte[]> proofs = new ArrayList<>(page.proofs());
            StateTree.ManifestEntry first = entries.get(0);
            entries.add(first);
            proofs.add(proofs.get(0));
            return mutateFrame(frame, new SnapshotWireCodec.SnapMnfResponse(
                    page.moduleName(), page.firstIndex(), entries, proofs).encode());
        };
        SnapshotSyncService.Result result =
                brush.service(fx.defaultConfig()).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, result.outcome());
        assertNoImport(brush);
    }

    @Test
    void wrongSnapshotIdAndVersionAreRefused() {
        Fixture fx = new Fixture();
        Brush wrongId = newBrush(fx);
        wrongId.wire.responseMutator = frame -> {
            if (frame.command() != Command.SNAPOFF) {
                return frame;
            }
            byte[] badId = frame.snapshotId().clone();
            badId[0] ^= 0x01;
            return mutateFrameHeader(frame, badId);
        };
        SnapshotSyncService.Result idResult =
                wrongId.service(fx.defaultConfig()).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, idResult.outcome());
        assertNoImport(wrongId);

        Brush wrongVersion = newBrush(fx);
        wrongVersion.wire.replyMutator = reply -> {
            byte[] bytes = reply.frameBytes().clone();
            if (bytes.length >= 2 && reply.command() == Command.SNAPOFF) {
                bytes[0] = 0;
                bytes[1] = 2;
            }
            return new SnapshotSyncService.TransportReply(reply.command(), bytes);
        };
        SnapshotSyncService.Result versionResult =
                wrongVersion.service(fx.defaultConfig()).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, versionResult.outcome());
        assertNoImport(wrongVersion);
    }

    @Test
    void overCapResponseFrameIsRefused() {
        Fixture fx = new Fixture();
        Brush brush = newBrush(fx);
        brush.wire.replyMutator = reply -> {
            if (reply.command() != Command.SNAPOFF) {
                return reply;
            }
            byte[] bytes = Arrays.copyOf(reply.frameBytes(),
                    reply.frameBytes().length + 2048);
            return new SnapshotSyncService.TransportReply(reply.command(), bytes);
        };
        SnapshotSyncService.Result result =
                brush.service(fx.defaultConfig()).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, result.outcome());
        assertTrue(result.reason().toLowerCase().contains("cap"), result.reason());
        assertNoImport(brush);
    }

    // ------------------------------------------------------------------
    // Anchor and manifest refusals
    // ------------------------------------------------------------------

    @Test
    void missingStaleAheadMalformedWrongRootAndCNotAAnchorsRefuse() {
        Fixture fx = new Fixture();

        assertAnchorRefused(fx, fx.configBuilder().pinnedAnchor(null).build(), CURRENT_SLOT);
        assertAnchorRefused(fx, fx.configBuilder().pinnedAnchor(copyAnchor(fx.anchor,
                fx.anchor.schemaVersion(), fx.anchor.checkpointHash(), CL,
                SLOT - SnapshotConstants.WITHDRAWAL_DELAY_SLOTS - 1, EPOCH,
                fx.anchor.validatorSetRoot(), fx.anchor.validatorSet())).build(), CURRENT_SLOT);
        assertAnchorRefused(fx, fx.configBuilder().pinnedAnchor(copyAnchor(fx.anchor,
                fx.anchor.schemaVersion(), fx.anchor.checkpointHash(), CL, SLOT + 200, EPOCH,
                fx.anchor.validatorSetRoot(), fx.anchor.validatorSet())).build(), CURRENT_SLOT);
        assertAnchorRefused(fx, fx.configBuilder().pinnedAnchor(copyAnchor(fx.anchor,
                fx.anchor.schemaVersion(), fx.anchor.checkpointHash(), CL, SLOT, EPOCH,
                h(99), fx.anchor.validatorSet())).build(), CURRENT_SLOT);
        // C > A and C < A are both refused.
        assertAnchorRefused(fx, fx.configBuilder().pinnedAnchor(copyAnchor(fx.anchor,
                fx.anchor.schemaVersion(), fx.anchor.checkpointHash(), CL + 1, SLOT, EPOCH,
                fx.anchor.validatorSetRoot(), fx.anchor.validatorSet())).build(), CURRENT_SLOT);
        assertAnchorRefused(fx, fx.configBuilder().pinnedAnchor(copyAnchor(fx.anchor,
                fx.anchor.schemaVersion(), fx.anchor.checkpointHash(), CL - 1, SLOT, EPOCH,
                fx.anchor.validatorSetRoot(), fx.anchor.validatorSet())).build(), CURRENT_SLOT);
        // Different checkpoint hash at the same chainlength is still C != A.
        assertAnchorRefused(fx, fx.configBuilder().pinnedAnchor(copyAnchor(fx.anchor,
                fx.anchor.schemaVersion(), h(88), CL, SLOT, EPOCH,
                fx.anchor.validatorSetRoot(), fx.anchor.validatorSet())).build(), CURRENT_SLOT);
        // Malformed: unsorted validator entries with broken activation indices.
        List<TrustAnchorCodec.Validator> reversed = new ArrayList<>(fx.anchor.validatorSet());
        java.util.Collections.reverse(reversed);
        assertAnchorRefused(fx, fx.configBuilder().pinnedAnchor(copyAnchor(fx.anchor,
                fx.anchor.schemaVersion(), CHECKPOINT, CL, SLOT, EPOCH,
                fx.anchor.validatorSetRoot(), reversed)).build(), CURRENT_SLOT);
    }

    private static TrustAnchorCodec.TrustAnchor copyAnchor(TrustAnchorCodec.TrustAnchor a,
            int schemaVersion, byte[] checkpointHash, long cl, long slot, long epoch,
            byte[] validatorSetRoot, List<TrustAnchorCodec.Validator> validators) {
        return new TrustAnchorCodec.TrustAnchor(a.version(), schemaVersion, a.ruleVersion(),
                a.chainId(), a.eraId(), a.genesisHash(), a.parametersDigest(), checkpointHash,
                cl, slot, epoch, validatorSetRoot, validators);
    }

    private static void assertAnchorRefused(Fixture fx, SnapshotSyncService.Config config,
            long currentSlot) {
        Brush brush = newBrush(fx);
        SnapshotSyncService.Result result = brush.service(config).sync(currentSlot);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, result.outcome(),
                result.reason());
        assertNoImport(brush);
    }

    @Test
    void wrongManifestSignatureCoverageSchemaAndRequiredManifestRefuse() {
        Fixture fx = new Fixture();

        Brush forged = newBrush(fx);
        SnapshotSyncService.Result forgedResult = forged.service(fx.configBuilder()
                .moduleSetAuthorityPubkey(OTHER_AUTHORITY.publicKey()).build())
                .sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, forgedResult.outcome());
        assertNoImport(forged);

        Brush wrongCoverage = newBrush(fx);
        CoverageManifest otherCoverage = CoverageManifest.baseline(
                Map.of("core", 2, "lookback", 1, "validator", 1));
        SnapshotSyncService.Result coverageResult = wrongCoverage.service(fx.configBuilder()
                .localCoverage(otherCoverage).build()).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, coverageResult.outcome());
        assertNoImport(wrongCoverage);

        Brush wrongSchema = newBrush(fx);
        SnapshotSyncService.Result schemaResult = wrongSchema.service(fx.configBuilder()
                .schemaVersion(SCHEMA + 1).build()).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, schemaResult.outcome());
        assertNoImport(wrongSchema);

        Brush requiredMismatch = newBrush(fx);
        SnapshotSyncService.Result requiredResult = requiredMismatch.service(fx.configBuilder()
                .requiredModuleSelectionManifest(new byte[] {1, 2, 3}).build())
                .sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, requiredResult.outcome());
        assertNoImport(requiredMismatch);
    }

    // ------------------------------------------------------------------
    // Readiness and failure cleanup
    // ------------------------------------------------------------------

    @Test
    void preparedJournalDefersWithoutWritesAndStagingFailureLeavesLiveUntouched() {
        Fixture fx = new Fixture();
        Brush prepared = newBrush(fx);
        prepared.core.journal = new ImportJournal(ImportJournal.PHASE_PREPARED,
                fx.built.body().snapshotId(), fx.built.body().snapshotCommitment(), CL, SLOT,
                EPOCH, fx.built.body().stateRoot(), fx.built.body().stateCoverageDigest(),
                List.of(new ImportJournal.StoreEntry("core", 0L,
                        SnapshotRecords.stagedHash(List.of()))));
        SnapshotSyncService.Result deferred = prepared.service(fx.defaultConfig())
                .sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.DEFERRED, deferred.outcome());
        assertEquals(0, prepared.store.stageCalls);
        assertEquals(0, prepared.store.swapCalls);
        assertEquals(0, prepared.store.liveDomains());
        assertNull(prepared.core.floor);

        Brush failing = newBrush(fx);
        failing.store.failStage = true;
        SnapshotSyncService.Result failed = failing.service(fx.defaultConfig())
                .sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, failed.outcome());
        assertEquals(0, failing.store.swapCalls);
        assertEquals(0, failing.store.liveDomains());
        assertFalse(failing.store.hasStaging());
        assertNull(failing.store.marker);
        assertNull(failing.core.floor);
        assertEquals(0, failing.core.completionWrites);
    }

    @Test
    void absenceCheckForPresentKeyIsRefused() {
        Fixture fx = new Fixture();
        Brush brush = newBrush(fx);
        SnapshotSyncService.Config config = fx.configBuilder()
                .absenceCheck("core", StateTree.keyMaterial("outputs", u64(1)))
                .build();
        SnapshotSyncService.Result result = brush.service(config).sync(CURRENT_SLOT);
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, result.outcome());
        assertNoImport(brush);
    }

    @Test
    void transportTimeoutDefersWithNoWrites() {
        Fixture fx = new Fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore store = new FakeStore("core");
        SnapshotImportCoordinator coordinator =
                new SnapshotImportCoordinator(core, List.of(store));
        SnapshotSyncService.Transport failing = (command, requestBytes) -> {
            throw new SnapshotP2PSyncTransport.SnapshotTimeoutException(
                    "snapshot request " + command.wireName + " timed out");
        };
        SnapshotSyncService service =
                new SnapshotSyncService(failing, fx.defaultConfig(), coordinator);

        SnapshotSyncService.Result result = service.sync(CURRENT_SLOT);

        assertEquals(SnapshotSyncService.Outcome.DEFERRED, result.outcome());
        assertTrue(result.reason().contains("timed out"), result.reason());
        assertEquals(0, core.completionWrites);
        assertEquals(0, store.stageCalls);
        assertEquals(0, store.swapCalls);
        assertEquals(0, store.liveDomains());
        assertNull(core.floor);
        assertNull(store.marker);
        assertFalse(store.hasStaging());
    }

    // ------------------------------------------------------------------
    // SnapshotServingSource caps and rejection codes
    // ------------------------------------------------------------------

    @Test
    void servingSourceRejectsMalformedUnknownAndOverCapRequests() {
        Fixture fx = new Fixture();
        SnapshotServingSource source = fx.source;
        byte[] sid = source.snapshotId();

        SnapshotWireCodec.Frame unknownModule = new SnapshotWireCodec.Frame(Command.SNAPMNF,
                SnapshotWireCodec.FRAME_REQUEST, 1L, sid,
                new SnapshotWireCodec.SnapMnfRequest("missing", 0, 1).encode());
        SnapshotWireCodec.SnapshotWireException e1 = assertThrows(
                SnapshotWireCodec.SnapshotWireException.class,
                () -> source.handle(Command.SNAPMNF, unknownModule));
        assertEquals(SnapshotWireCodec.CODE_MALFORMED, e1.code());

        SnapshotWireCodec.Frame wrongIndex = new SnapshotWireCodec.Frame(Command.SNAPCHNK,
                SnapshotWireCodec.FRAME_REQUEST, 2L, sid,
                new SnapshotWireCodec.SnapChunkRequest("core", 99).encode());
        assertEquals(SnapshotWireCodec.CODE_MALFORMED, assertThrows(
                SnapshotWireCodec.SnapshotWireException.class,
                () -> source.handle(Command.SNAPCHNK, wrongIndex)).code());

        SnapshotWireCodec.Frame overCapRequest = new SnapshotWireCodec.Frame(Command.SNAPMNF,
                SnapshotWireCodec.FRAME_REQUEST, 3L, sid, new byte[5000]);
        assertEquals(SnapshotWireCodec.CODE_OVER_CAP, assertThrows(
                SnapshotWireCodec.SnapshotWireException.class,
                () -> source.handle(Command.SNAPMNF, overCapRequest)).code());

        SnapshotWireCodec.Frame wrongSnapshotId = new SnapshotWireCodec.Frame(Command.SNAPBOD,
                SnapshotWireCodec.FRAME_REQUEST, 4L, h(1), new byte[0]);
        assertEquals(SnapshotWireCodec.CODE_SNAPSHOT_ID, assertThrows(
                SnapshotWireCodec.SnapshotWireException.class,
                () -> source.handle(Command.SNAPBOD, wrongSnapshotId)).code());

        SnapshotWireCodec.Frame malformed = new SnapshotWireCodec.Frame(Command.SNAPMNF,
                SnapshotWireCodec.FRAME_REQUEST, 5L, sid, new byte[] {1, 2, 3});
        assertEquals(SnapshotWireCodec.CODE_MALFORMED, assertThrows(
                SnapshotWireCodec.SnapshotWireException.class,
                () -> source.handle(Command.SNAPMNF, malformed)).code());

        SnapshotWireCodec.Frame reject = source.handleOrReject(Command.SNAPCHNK, wrongIndex);
        assertEquals(Command.SNAPREJ, reject.command());
        assertEquals(SnapshotWireCodec.FRAME_REJECT, reject.frameKind());
        SnapshotWireCodec.SnapRej decoded =
                SnapshotWireCodec.SnapRej.decode(reject.payload());
        assertEquals(SnapshotWireCodec.CODE_MALFORMED, decoded.code());

        // Unknown command form for a source is unsupported.
        SnapshotWireCodec.Frame voteRequest = new SnapshotWireCodec.Frame(Command.SNAPVOTE,
                SnapshotWireCodec.FRAME_REQUEST, 6L, sid, new byte[0]);
        assertEquals(SnapshotWireCodec.CODE_UNSUPPORTED_FRAME_KIND, assertThrows(
                SnapshotWireCodec.SnapshotWireException.class,
                () -> source.handle(Command.SNAPVOTE, voteRequest)).code());
    }

    @Test
    void servingSourceProofPaginationAbsenceAndUnavailableQc() {
        Fixture fx = new Fixture();
        SnapshotServingSource source = fx.source;
        byte[] sid = source.snapshotId();

        SnapshotWireCodec.Frame proofReq = new SnapshotWireCodec.Frame(Command.SNAPPRF,
                SnapshotWireCodec.FRAME_REQUEST, 1L, sid,
                new SnapshotWireCodec.SnapProofRequest("core", 0, 256).encode());
        SnapshotWireCodec.Frame proofResp = source.handle(Command.SNAPPRF, proofReq);
        SnapshotWireCodec.SnapProofResponse page =
                SnapshotWireCodec.SnapProofResponse.decode(proofResp.payload());
        assertEquals(3, page.leaves().size());
        assertEquals("core", page.moduleName());
        assertEquals(0, page.firstLeafIndex());
        for (SnapshotWireCodec.ProofLeaf leaf : page.leaves()) {
            byte[][] siblings = SnapshotServingSource.unflattenSiblings(leaf.siblings());
            StateTree.Leaf stateLeaf = new StateTree.Leaf(leaf.keyMaterial(), leaf.valueBytes());
            assertTrue(StateTree.verifyPresence("core",
                    fx.built.body().modules().get("core").root(), stateLeaf, siblings));
        }

        SnapshotWireCodec.SnapProofResponse second = source.proofPage(
                new SnapshotWireCodec.SnapProofRequest("core", 1, 1));
        assertEquals(1, second.leaves().size());
        assertArrayEquals(source.sortedLeaves("core").get(1).keyMaterial(),
                second.leaves().get(0).keyMaterial());

        byte[] absentMaterial = StateTree.keyMaterial("outputs", u64(99));
        SnapshotWireCodec.Frame absRespFrame = source.handle(Command.SNAPABS,
                new SnapshotWireCodec.Frame(Command.SNAPABS,
                        SnapshotWireCodec.FRAME_REQUEST, 2L, sid,
                        new SnapshotWireCodec.SnapAbsRequest("core", absentMaterial).encode()));
        SnapshotWireCodec.SnapAbsResponse absResp =
                SnapshotWireCodec.SnapAbsResponse.decode(absRespFrame.payload());
        assertArrayEquals(absentMaterial, absResp.keyMaterial());
        assertEquals(SnapshotWireCodec.SnapAbsResponse.TERMINAL_EMPTY, absResp.terminal());
        assertTrue(SnapshotServingSource.verifyAbsenceProof(
                fx.built.body().modules().get("core").root(),
                StateTree.keyHash("core", absentMaterial),
                SnapshotServingSource.unflattenSiblings(absResp.siblings())));

        byte[] presentMaterial = StateTree.keyMaterial("outputs", u64(0));
        SnapshotWireCodec.SnapshotWireException present = assertThrows(
                SnapshotWireCodec.SnapshotWireException.class,
                () -> source.absenceResponse(
                        new SnapshotWireCodec.SnapAbsRequest("core", presentMaterial)));
        assertEquals(SnapshotWireCodec.CODE_PROOF_MISMATCH, present.code());

        byte[] tooBigMaterial = new byte[SnapshotConstants.MAX_KEY_MATERIAL_BYTES + 1];
        SnapshotWireCodec.SnapshotWireException tooBig = assertThrows(
                SnapshotWireCodec.SnapshotWireException.class,
                () -> source.absenceResponse(
                        new SnapshotWireCodec.SnapAbsRequest("core", tooBigMaterial)));
        assertEquals(SnapshotWireCodec.CODE_OVER_CAP, tooBig.code());

        // A source without a QC rejects snapqc as unavailable.
        SnapshotServingSource noQc = SnapshotServingSource.fromBuilt(fx.built, fx.leaves,
                fx.manifestBytes, null);
        SnapshotWireCodec.SnapshotWireException unavailable = assertThrows(
                SnapshotWireCodec.SnapshotWireException.class,
                () -> noQc.handle(Command.SNAPQC, new SnapshotWireCodec.Frame(Command.SNAPQC,
                        SnapshotWireCodec.FRAME_REQUEST, 3L, noQc.snapshotId(), new byte[0])));
        assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE, unavailable.code());
    }

    @Test
    void singleOversizeLeafServedAloneInChunkAndProofPageWithinCaps() {
        long bigValueLen = SnapshotConstants.CHUNK_MAX_BYTES + 1024L;
        byte[] bigValue = new byte[(int) bigValueLen];
        Arrays.fill(bigValue, (byte) 0x5A);
        StateTree.Leaf small = outputLeaf(0);
        StateTree.Leaf big = new StateTree.Leaf(
                StateTree.keyMaterial("outputs", u64(1)), bigValue);
        StateSnapshotBuilder builder = new StateSnapshotBuilder(CHAIN, ERA, GENESIS, CHECKPOINT,
                CL, SLOT, EPOCH, PARAMS, RULE, CoverageManifest.baseline(Map.of("core", 1)));
        builder.addModule("core", 1, List.of(small, big));
        StateSnapshotBuilder.Result built = builder.build();
        SnapshotServingSource source = SnapshotServingSource.fromBuilt(built,
                Map.of("core", List.of(small, big)), fxManifest(), null);

        List<StateTree.Chunk> chunks = source.chunks("core");
        assertEquals(2, chunks.size());
        int oversizeIndex = -1;
        for (int i = 0; i < chunks.size(); i++) {
            StateTree.Chunk c = chunks.get(i);
            if (c.bytes().length > SnapshotConstants.CHUNK_MAX_BYTES) {
                oversizeIndex = i;
                assertEquals(1, c.leafCount());
            } else {
                assertTrue(c.bytes().length <= SnapshotConstants.CHUNK_MAX_BYTES);
            }
        }
        assertTrue(oversizeIndex >= 0);

        SnapshotWireCodec.Frame chunkFrame = source.handle(Command.SNAPCHNK,
                new SnapshotWireCodec.Frame(Command.SNAPCHNK,
                        SnapshotWireCodec.FRAME_REQUEST, 1L, source.snapshotId(),
                        new SnapshotWireCodec.SnapChunkRequest("core", oversizeIndex).encode()));
        SnapshotWireCodec.Frame decodedFrame =
                SnapshotWireCodec.Frame.decode(chunkFrame.encode());
        SnapshotWireCodec.SnapChunkResponse chunkResp =
                SnapshotWireCodec.SnapChunkResponse.decode(decodedFrame.payload());
        assertTrue(chunkResp.rawBytes() > SnapshotConstants.CHUNK_MAX_BYTES);
        assertEquals(1, chunkResp.leafCount());
        assertTrue(chunkResp.rawBytes() <= SnapshotConstants.MAX_CANONICAL_LEAF_BYTES);

        int bigLeafIndex = 0;
        for (int i = 0; i < source.sortedLeaves("core").size(); i++) {
            if (Arrays.equals(source.sortedLeaves("core").get(i).keyMaterial(), big.keyMaterial())) {
                bigLeafIndex = i;
            }
        }
        SnapshotWireCodec.SnapProofResponse proof = source.proofPage(
                new SnapshotWireCodec.SnapProofRequest("core", bigLeafIndex, 4));
        assertTrue(proof.leaves().size() >= 1);
        assertTrue(proof.leaves().size() <= 4);
        assertArrayEquals(big.keyMaterial(), proof.leaves().get(0).keyMaterial());
        assertTrue(proof.encode().length
                <= SnapshotConstants.MAX_PROOF_BYTES - SnapshotWireCodec.HEADER_BYTES);
    }

    @Test
    void singleOversizeProofLeafUsesSingleLeafCap() {
        int valueLen = (int) SnapshotConstants.MAX_PROOF_BYTES + 1024;
        byte[] bigValue = new byte[valueLen];
        byte[] keyBytes = new StateCodec.Writer().u64(7).toBytes();
        StateTree.Leaf big = new StateTree.Leaf(
                StateTree.keyMaterial("outputs", keyBytes), bigValue);
        StateSnapshotBuilder builder = new StateSnapshotBuilder(CHAIN, ERA, GENESIS, CHECKPOINT,
                CL, SLOT, EPOCH, PARAMS, RULE, CoverageManifest.baseline(Map.of("core", 1)));
        builder.addModule("core", 1, List.of(big));
        StateSnapshotBuilder.Result built = builder.build();
        SnapshotServingSource source = SnapshotServingSource.fromBuilt(built,
                Map.of("core", List.of(big)), fxManifest(), null);

        SnapshotWireCodec.SnapProofResponse proof = source.proofPage(
                new SnapshotWireCodec.SnapProofRequest("core", 0, 2));
        assertEquals(1, proof.leaves().size());
        int encodedLen = proof.encode().length;
        assertTrue(encodedLen > SnapshotConstants.MAX_PROOF_BYTES
                - SnapshotWireCodec.HEADER_BYTES);
        assertTrue(encodedLen <= SnapshotConstants.MAX_SINGLE_LEAF_PROOF_BYTES
                - SnapshotWireCodec.HEADER_BYTES);
        SnapshotWireCodec.Frame frame = new SnapshotWireCodec.Frame(Command.SNAPPRF,
                SnapshotWireCodec.FRAME_RESPONSE, 1L, source.snapshotId(), proof.encode());
        byte[] wire = frame.encode();
        SnapshotWireCodec.Frame decoded = SnapshotWireCodec.Frame.decode(wire);
        SnapshotWireCodec.SnapProofResponse decodedProof =
                SnapshotWireCodec.SnapProofResponse.decode(decoded.payload());
        assertEquals(1, decodedProof.leaves().size());
        assertArrayEquals(big.keyMaterial(), decodedProof.leaves().get(0).keyMaterial());
    }

    private static byte[] fxManifest() {
        return ModuleSelectionManifest.sign(PROVIDER, AUTHORITY.privateKey(), CHAIN, ERA, GENESIS,
                1, MODULE_VERSIONS, PARAMS).encode();
    }

    private static void assertNoImport(Brush brush) {
        assertEquals(0, brush.core.completionWrites);
        assertEquals(0, brush.store.swapCalls);
        assertEquals(0, brush.store.liveDomains());
        assertNull(brush.core.floor);
        assertNull(brush.store.marker);
    }
}
