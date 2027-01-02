package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.ModuleSelectionManifest;
import net.bigtai.state.SnapshotBody;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.state.SnapshotVoteCodec;
import net.bigtai.state.SnapshotWireCodec;
import net.bigtai.state.SnapshotWireCodec.Command;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateRows;
import net.bigtai.state.StateTree;
import net.bigtai.state.TrustAnchorCodec;
import net.bigtai.state.ValidatorModule;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.store.PostgreSQLSnapshotImportStore;
import net.bigtai.store.PostgreSQLSnapshotStateRowSource;
import net.bigtai.store.SnapfloorCoreJournal;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.SnapshotComputation;
import net.bigtai.store.SnapshotImportCoordinator;
import net.bigtai.store.SnapshotImportStore;
import net.bigtai.store.SnapshotStateRowSource;

/**
 * DB-optional real-PostgreSQL end-to-end coverage of snapshot serving, sync,
 * verification and two-phase import (R24/A.10, R26/A.11).
 *
 * <p>Builds a real source store with a deterministic finalized chain and
 * populated Include tables, computes a real {@link SnapshotComputation} result
 * at checkpoint C, signs the module-selection manifest and snapshot QC with
 * ML-DSA test keys, and serves the artifact through a real
 * {@link SnapshotServingSource} over an in-process transport. A fresh target
 * PostgreSQL store is driven through {@link SnapshotSyncService} and
 * {@link SnapshotImportCoordinator}, exercising the generic A.8 table-domain
 * writers, native {@code pos_state} swap, completion floor/membership/anchor,
 * marker, readiness/serving and idempotent rerun/recovery.</p>
 *
 * <p>Windowed {@code brfact} rows remain in the lookback module (the sync
 * verifier accepts their A.8 lookback pos_state domains), and the native
 * {@code PostgreSQLSnapshotImportStore} pos_state writer decodes the canonical
 * nullable BYTEA framing into the live raw value column.</p>
 *
 * <p>Skipped cleanly when no local PostgreSQL is reachable.</p>
 */
class SnapshotSyncDbTest {

    private static final String DB_SRC = "bigtangle_snapshot_sync_it_src";
    private static final String DB_TGT = "bigtangle_snapshot_sync_it_tgt";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final BcPQSignatureProvider PROVIDER = new BcPQSignatureProvider();
    private static final long DEFAULT_SLOTS = 8L;
    private long SLOTS = DEFAULT_SLOTS;
    private static final long DEFAULT_CHAIN_BEACONS = 80L;
    private long chainBeacons = DEFAULT_CHAIN_BEACONS;
    private long configuredCheckpointCl;
    private boolean includeBelowWindowStakeFixture;
    private Block belowWindowStakeBlock;
    private int snapshotFloorSource = SnapshotFloor.FLOOR_SOURCE_SNAPSHOT;
    private static final long ERA = 0L;

    private static final PQSignatureProvider.KeyPair AUTHORITY = key(90);
    private static final PQSignatureProvider.KeyPair OTHER_AUTHORITY = key(91);
    private static final PQSignatureProvider.KeyPair VALIDATOR_KEY = key(7);
    private static final PQKey VALIDATOR_PQKEY = PQKey.fromMLDSA(fill32(7));
    /** X-5: checkpoint and earlier-floor positions beyond W_confirmed (4688 at 8 slots). */
    private static final long BELOW_WINDOW_CHAIN_BEACONS = 4720L;
    private static final long BELOW_WINDOW_CHECKPOINT_CL = 4712L;
    private static final long BELOW_WINDOW_EARLIER_FLOOR_CL = 4704L;
    private static final long BELOW_WINDOW_DEPOSIT_CL = 10L;
    private static final long BELOW_WINDOW_CONFIRMING_CL = 11L;

    private static byte[] fill32(int seed) {
        byte[] out = new byte[32];
        Arrays.fill(out, (byte) seed);
        return out;
    }

    private static PQSignatureProvider.KeyPair key(int seedByte) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) seedByte);
        return PROVIDER.generateKeyPair(PQConstants.ALG_ML_DSA_87, seed);
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    private static byte[] unhex(String s) {
        return HexFormat.of().parseHex(s);
    }

    private Connection connSrc;
    private Connection connTgt;
    private PostgreSQLFullBlockStore sourceStore;
    private PostgreSQLFullBlockStore targetStore;
    private PostgreSQLSnapshotImportStore targetImport;
    private SnapshotImportCoordinator coordinator;
    private TestParams params;
    private Block genesis;
    private List<Block> chainBlocks;
    private final Map<Long, Block> beads = new HashMap<>();
    private Block checkpoint;
    private SnapshotComputation.Result sourceResult;
    private StateSnapshotBuilderHolder builtHolder;
    private byte[] manifestBytes;
    private byte[] qcBytes;
    private TrustAnchorCodec.TrustAnchor anchor;
    private SnapshotServingSource sourceServing;
    private CoverageManifest coverage;
    private final Map<String, CaptureWriter> syntheticWriters = new TreeMap<>();
    private final Map<String, Map<String, byte[]>> syntheticExpected = new TreeMap<>();
    private final Set<String> tableDomains = new HashSet<>();

    private static final class StateSnapshotBuilderHolder {
        final net.bigtai.state.StateSnapshotBuilder.Result built;

        StateSnapshotBuilderHolder(net.bigtai.state.StateSnapshotBuilder.Result built) {
            this.built = built;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        setUpWithSlots(DEFAULT_SLOTS);
    }

    private void setUpWithSlots(long slotsPerEpoch) throws Exception {
        long defaultCheckpoint = slotsPerEpoch <= 8L ? 16L
                : Math.max(16L, 2L * slotsPerEpoch);
        setUpWithChain(slotsPerEpoch, DEFAULT_CHAIN_BEACONS, defaultCheckpoint);
    }

    private void setUpWithChain(long slotsPerEpoch, long chainBeacons,
            long checkpointCl) throws Exception {
        setUpWithChain(slotsPerEpoch, chainBeacons, checkpointCl,
                SnapshotFloor.FLOOR_SOURCE_SNAPSHOT);
    }

    private void setUpWithChain(long slotsPerEpoch, long chainBeacons,
            long checkpointCl, int floorSource) throws Exception {
        this.SLOTS = slotsPerEpoch;
        this.chainBeacons = chainBeacons;
        this.configuredCheckpointCl = checkpointCl;
        this.snapshotFloorSource = floorSource;
        syntheticWriters.clear();
        syntheticExpected.clear();
        tableDomains.clear();
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            for (String db : List.of(DB_SRC, DB_TGT)) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            maintenance.close();
        }
        try {
            connSrc = DriverManager.getConnection(base + DB_SRC, USER, PASSWORD);
            connTgt = DriverManager.getConnection(base + DB_TGT, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open snapshot sync scratch databases: " + e.getMessage());
        }
        params = configuredParams();
        sourceStore = new PostgreSQLFullBlockStore(params, connSrc);
        targetStore = new PostgreSQLFullBlockStore(params, connTgt);
        sourceStore.create();
        targetStore.create();
        ensureIncludeTableSchemas(connSrc);
        ensureIncludeTableSchemas(connTgt);

        chainBlocks = buildBlocks();
        persistChain(sourceStore);
        checkpoint = beads.get(checkpointChainlength());
        populateModuleRows(connSrc, checkpoint.getHash());
        insertSourceOutput(connSrc, checkpoint.getHash());

        buildSourceSnapshot();

        targetImport = new PostgreSQLSnapshotImportStore(targetStore);
        registerSyntheticDomainWriters();
        coordinator = new SnapshotImportCoordinator(targetStore, List.of(targetImport), false,
                SLOTS);
    }

    private SnapshotComputation.Result computeSourceSnapshotAt(Block at, int floorSource)
            throws Exception {
        return SnapshotComputation.compute(sourceStore, params, at.getHash(), ERA,
                genesis.getHash().getBytes(), floorSource,
                (collector, merged, ignored, chainId, eraId, gen, pd, rv) -> {
                    TreeMap<String, Integer> versions = new TreeMap<>();
                    for (String module : merged.moduleLeaves().keySet()) {
                        versions.put(module, 1);
                    }
                    CoverageManifest selected = CoverageManifest.baseline(versions);
                    coverage = selected;
                    return collector.buildBody(merged, selected, chainId, eraId, gen, pd, rv);
                });
    }

    private void buildSourceSnapshot() throws Exception {
        sourceResult = computeSourceSnapshotAt(checkpoint, snapshotFloorSource);
        assertTrue(sourceResult.collected().deferred().isEmpty(),
                "source computation must not defer: " + sourceResult.collected().deferred());
        assertNotNull(coverage);

        List<ValidatorModule.Entry> validatorEntries = sourceResult.validator().entries();
        assertEquals(1, validatorEntries.size(), "fixture seeds one active validator");
        assertArrayEquals(VALIDATOR_KEY.publicKey(), validatorEntries.get(0).pubkey());
        long epoch = sourceResult.collected().checkpoint().epoch();
        long chainlength = sourceResult.collected().checkpoint().chainlength();
        long slot = sourceResult.collected().checkpoint().slot();
        byte[] commitment = sourceResult.body().body().snapshotCommitment();
        manifestBytes = ModuleSelectionManifest.sign(PROVIDER, AUTHORITY.privateKey(),
                params.getChainId(), ERA, genesis.getHash().getBytes(),
                coverage.moduleSetVersion(), coverage.moduleVersions(),
                params.consensusDigest()).encode();
        SnapshotVoteCodec.Vote vote = SnapshotVoteCodec.sign(PROVIDER,
                VALIDATOR_KEY.privateKey(), commitment, checkpoint.getHash().getBytes(),
                chainlength, epoch, VALIDATOR_KEY.publicKey());
        SnapshotVoteCodec.Qc qc = SnapshotVoteCodec.assemble(PROVIDER, validatorEntries,
                List.of(vote), commitment, checkpoint.getHash().getBytes(), chainlength, epoch);
        qcBytes = qc.encode();
        List<TrustAnchorCodec.Validator> anchorValidators = new ArrayList<>();
        for (int i = 0; i < validatorEntries.size(); i++) {
            ValidatorModule.Entry e = validatorEntries.get(i);
            anchorValidators.add(new TrustAnchorCodec.Validator(e.pubkey(), e.weight(), i));
        }
        anchor = new TrustAnchorCodec.TrustAnchor(1, coverage.schemaVersion(),
                params.getSnapshotRuleVersion(), params.getChainId(), ERA,
                genesis.getHash().getBytes(), params.consensusDigest(),
                checkpoint.getHash().getBytes(), chainlength, slot, epoch,
                ValidatorModule.root(validatorEntries), anchorValidators);
        sourceServing = SnapshotServingSource.fromComputation(sourceResult, manifestBytes, qcBytes);
        builtHolder = new StateSnapshotBuilderHolder(sourceResult.body());
    }

    @AfterEach
    void tearDown() {
        closeQuietly(sourceStore);
        closeQuietly(targetStore);
        closeQuietly(connSrc);
        closeQuietly(connTgt);
        dropScratch(DB_SRC);
        dropScratch(DB_TGT);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    private static void closeQuietly(PostgreSQLFullBlockStore store) {
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    private void dropScratch(String db) {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + db);
        } catch (SQLException first) {
            try (Connection maintenance = DriverManager.getConnection(base + "info", USER, PASSWORD);
                    Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
            } catch (SQLException ignored) {
                // best effort
            }
        }
    }

    private Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                return DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
    }

    private void registerSyntheticDomainWriters() {
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_TABLE && !"pos_state".equals(e.name())
                    && (e.classCode() == CoverageEntry.CLASS_INCLUDE
                            || e.classCode() == CoverageEntry.CLASS_MIXED)) {
                tableDomains.add(e.domainTag());
            }
        }
        for (Map.Entry<String, List<StateTree.Leaf>> e : sourceResult.moduleLeaves().entrySet()) {
            for (StateTree.Leaf leaf : e.getValue()) {
                SnapshotServingSource.KeyMaterialParts parts =
                        SnapshotServingSource.splitKeyMaterial(leaf.keyMaterial());
                String domain = parts.domainTag();
                if (domain.startsWith("pos_state:")) {
                    // Exercised by the native PostgreSQLSnapshotImportStore
                    // pos_state writer (canonical framed value -> raw BYTEA).
                    continue;
                }
                if (tableDomains.contains(domain)) {
                    continue;
                }
                if (!syntheticWriters.containsKey(domain)) {
                    CaptureWriter writer = new CaptureWriter();
                    syntheticWriters.put(domain, writer);
                    targetImport.registerDomainWriter(domain, writer);
                }
                syntheticExpected.computeIfAbsent(domain, k -> new LinkedHashMap<>())
                        .put(hex(parts.keyBytes()), leaf.valueBytes().clone());
            }
        }
        assertFalse(syntheticWriters.isEmpty(),
                "real snapshot must carry derived lookback/validator domains");
    }

    private SnapshotSyncService.Config.Builder configBuilder() {
        return SnapshotSyncService.Config.builder(params.getChainId(), ERA,
                genesis.getHash().getBytes(), params.consensusDigest(), PROVIDER)
                .ruleVersion(params.getSnapshotRuleVersion())
                .slotsPerEpoch(SLOTS)
                .moduleSetAuthorityPubkey(AUTHORITY.publicKey())
                .compiledModuleVersions(coverage.moduleVersions())
                .localCoverage(coverage)
                .pinnedAnchor(anchor)
                .requiredModuleSelectionManifest(manifestBytes)
                .absenceCheck("core", StateTree.keyMaterial("outputs",
                        new StateCodec.Writer().u64(9999).toBytes()));
    }

    private SnapshotSyncService.Config defaultConfig() {
        return configBuilder().build();
    }

    private long currentSlot() {
        return sourceResult.collected().checkpoint().slot();
    }

    // ------------------------------------------------------------------
    // End-to-end success path
    // ------------------------------------------------------------------

    @Test
    void realPostgresSnapshotSyncImportsTablesPosStateFloorAndIsIdempotent() throws Exception {
        insertTargetSentinels();
        byte[] oldSid = fill32(0xF0);
        byte[] oldCheckpoint = fill32(0xF1);
        targetImport.writeAppliedMarker(oldSid, oldCheckpoint, 77L);

        Wire wire = new Wire(sourceServing);
        List<SnapshotSyncService.ImportOutcome> outcomes = new ArrayList<>();
        SnapshotSyncService service = new SnapshotSyncService(wire, defaultConfig(), coordinator,
                outcomes::add);

        SnapshotSyncService.Result result = service.sync(currentSlot());
        assertEquals(SnapshotSyncService.Outcome.IMPORTED, result.outcome(), result.reason());
        assertTrue(result.imported());
        assertEquals(1, outcomes.size());
        SnapshotSyncService.ImportOutcome outcome = outcomes.get(0);

        // Real serving-source request handling exercised every A.11 frame.
        for (Command command : List.of(Command.SNAPREQ, Command.SNAPBOD, Command.SNAPQC,
                Command.SNAPMNF, Command.SNAPCHNK, Command.SNAPPRF, Command.SNAPABS)) {
            assertTrue(wire.counts.getOrDefault(command, 0) >= 1,
                    "serving source did not serve " + command);
        }

        SnapshotBody.Body sourceBody = sourceResult.body().body();
        assertEquals(SnapshotSyncService.Outcome.IMPORTED, result.outcome());
        assertArrayEquals(sourceBody.snapshotId(), outcome.floor().snapshotId);
        assertArrayEquals(sourceBody.snapshotCommitment(), outcome.floor().snapshotCommitment);
        assertArrayEquals(sourceBody.stateRoot(), outcome.floor().stateRoot);
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, outcome.floor().floorSource);
        assertEquals(SnapshotFloor.FLAG_VERIFIED, outcome.floor().flags);
        assertEquals(sourceResult.floorBundle().floor().encode() != null, true);
        assertArrayEquals(sourceResult.floorBundle().floor().encode(), outcome.floor().encode(),
                "imported snapshot floor must equal the source snapshot floor bundle");
        assertArrayEquals(sourceResult.floorBundle().membership().encode(),
                outcome.membership().encode(),
                "membership must equal the source floor bundle");
        assertEquals(sourceResult.floorBundle().membershipImages().keySet(),
                outcome.membershipImages().keySet());
        for (String module : sourceResult.floorBundle().membershipImages().keySet()) {
            assertArrayEquals(
                    sourceResult.floorBundle().membershipImages().get(module).encode(),
                    outcome.membershipImages().get(module).encode(),
                    "membership image mismatch for module " + module);
        }
        assertArrayEquals(sourceResult.floorBundle().anchor().encode(),
                outcome.anchor().encode(), "header-chain anchor must equal the source bundle");
        assertArrayEquals(sourceResult.floorBundle().terminator().toBytes(),
                outcome.terminator().toBytes(),
                "floor terminator rows must equal the source bundle (never empty)");
        assertFalse(outcome.terminator().beacons.isEmpty(),
                "imported floor terminator must carry windowed B rows");
        assertArrayEquals(sourceBody.encode(), outcome.body().encode());

        // Persisted target floor, membership, images, anchor and terminator.
        SnapfloorState snapfloor = new SnapfloorState(targetStore);
        SnapshotFloor storedFloor = snapfloor.loadFloor();
        assertNotNull(storedFloor);
        assertArrayEquals(outcome.floor().encode(), storedFloor.encode());
        assertArrayEquals(sourceBody.snapshotCommitment(), storedFloor.snapshotCommitment);
        assertArrayEquals(sourceBody.stateRoot(), storedFloor.stateRoot);
        assertEquals(sourceBody.modules().size(), storedFloor.modules.size());
        Map<String, SnapshotFloor.ModuleEntry> floorModules = new HashMap<>();
        for (SnapshotFloor.ModuleEntry e : storedFloor.modules) {
            floorModules.put(e.name, e);
        }
        for (Map.Entry<String, SnapshotBody.Module> e : sourceBody.modules().entrySet()) {
            SnapshotFloor.ModuleEntry stored = floorModules.get(e.getKey());
            assertNotNull(stored, "stored floor missing module " + e.getKey());
            assertEquals(1, stored.version);
            assertArrayEquals(e.getValue().root(), stored.root);
            assertArrayEquals(e.getValue().chunkManifestRoot(), stored.chunkManifestRoot);
            assertEquals(e.getValue().leafCount(), stored.leafCount);
            assertEquals(e.getValue().chunkCount(), stored.chunkCount);
        }
        FloorMembership storedMembership = snapfloor.loadMembership();
        assertNotNull(storedMembership);
        assertArrayEquals(outcome.membership().encode(), storedMembership.encode());
        Map<String, FloorMembershipImage> storedImages = snapfloor.loadMembershipImages();
        assertEquals(outcome.membershipImages().keySet(), storedImages.keySet());
        for (String module : storedImages.keySet()) {
            assertArrayEquals(outcome.membershipImages().get(module).encode(),
                    storedImages.get(module).encode());
        }
        // At least one selected module carries zero leaves; it must survive
        // computation, serving, sync and PostgreSQL import canonically.
        List<String> zeroLeafModules = new ArrayList<>();
        for (Map.Entry<String, SnapshotBody.Module> e : sourceBody.modules().entrySet()) {
            if (e.getValue().leafCount() == 0) {
                zeroLeafModules.add(e.getKey());
            }
        }
        assertFalse(zeroLeafModules.isEmpty(),
                "fixture must select at least one zero-leaf module: "
                        + sourceBody.modules().keySet());
        for (String module : zeroLeafModules) {
            SnapshotBody.Module m = sourceBody.modules().get(module);
            assertEquals(0L, m.chunkCount(), "zero-leaf module " + module + " chunkCount");
            assertArrayEquals(StateTree.EMPTY_ROOT, m.root(),
                    "zero-leaf module " + module + " root");
            assertArrayEquals(StateTree.chunkManifestRoot(module, List.of()),
                    m.chunkManifestRoot(), "zero-leaf module " + module + " manifest root");
            SnapshotFloor.ModuleEntry fm = floorModules.get(module);
            assertNotNull(fm, "stored floor missing zero-leaf module " + module);
            assertEquals(0L, fm.leafCount);
            assertEquals(0L, fm.chunkCount);
            assertArrayEquals(StateTree.EMPTY_ROOT, fm.root);
            FloorMembershipImage image = storedImages.get(module);
            assertNotNull(image, "stored membership missing zero-leaf module " + module);
            assertEquals(0, image.leafCount);
            assertTrue(image.leaves.isEmpty());
            assertArrayEquals(StateTree.EMPTY_ROOT, image.moduleRoot);
        }
        HeaderChainAnchor storedAnchor = snapfloor.loadHeaderChainAnchor(
                storedFloor.headerAnchorChainlength);
        assertNotNull(storedAnchor);
        assertArrayEquals(outcome.anchor().encode(), storedAnchor.encode());
        byte[] storedTerminator = targetStore.getPosState("ancckpt",
                FloorTerminator.floorKey(storedFloor.checkpointHash));
        assertNotNull(storedTerminator);
        assertArrayEquals(outcome.terminator().toBytes(), storedTerminator);
        AncestryCheckpointIndex.FloorTerminator persistedTerminator =
                AncestryCheckpointIndex.loadFloor(targetStore, checkpoint.getHash());
        assertNotNull(persistedTerminator, "persisted floor terminator must load");
        assertEquals(outcome.terminator().beacons.size(),
                persistedTerminator.beacons().size());
        // C1/I3 is unapproved: a snapshot-imported floor has no live stake
        // history, so a live consensus fold must defer rather than decide with
        // the W_confirmed window.
        assertThrows(TransientCheckException.class,
                () -> AncestryFold.walk(checkpoint.getHash(), -1L, targetStore, params),
                "imported live fold must defer while C1/I3 awaits approval");
        AncestryFold importedWindow = AncestryFold.walkFromVerifiedFloor(checkpoint.getHash(),
                outcome.floor().checkpointChainlength, targetStore, params, 0L);
        assertTrue(importedWindow.isComplete(),
                "snapshot-root fold must terminate at the persisted terminator window");
        assertTrue(importedWindow.beacons().stream().anyMatch(b ->
                        b.hash().equals(checkpoint.getHash())
                                && b.chainlength() == outcome.floor().checkpointChainlength),
                "post-import fold beacons must include the checkpoint position");
        assertNull(snapfloor.loadJournal(), "journal must be cleared after completion");
        SnapshotImportStore.AppliedMarker marker = targetImport.readAppliedMarker();
        assertNotNull(marker);
        assertTrue(marker.matches(sourceBody.snapshotId(), checkpoint.getHash().getBytes(),
                storedFloor.checkpointChainlength));
        assertTrue(targetImport.listStagedSnapshotIds().isEmpty(), "staging must be empty");

        // Derived lookback/validator domains were routed to the registered
        // test writers with the exact source leaf set.
        assertEquals(syntheticExpected.keySet(), syntheticWriters.keySet());
        for (Map.Entry<String, CaptureWriter> e : syntheticWriters.entrySet()) {
            Map<String, byte[]> expected = syntheticExpected.get(e.getKey());
            assertEquals(expected.keySet(), e.getValue().rows.keySet());
            for (Map.Entry<String, byte[]> row : expected.entrySet()) {
                assertArrayEquals(row.getValue(), e.getValue().rows.get(row.getKey()));
            }
        }

        // Live table rows are exactly the source at-C rows (key + manifest
        // columns), including the populated module tables.
        assertTableDomainsMatchSource(List.of("blocks", "txreward", "outputs", "orders",
                "contractevent", "contracteventcancel", "contractresult", "evm_receipt",
                "matching", "orderresult", "security_snapshot", "security_entitlement",
                "userdata", "stake_bonds", "stake_bond_burns", "tokens"));
        assertFalse(exists(connTgt, "blocks", "hash", fill32(0xE1)),
                "sentinel block must be replaced");
        assertFalse(exists(connTgt, "outputs", "hash", fill32(0xE2)));
        assertFalse(exists(connTgt, "orders", "blockhash", fill32(0xE4)));
        assertFalse(exists(connTgt, "contractevent", "blockhash", fill32(0xE6)));
        assertFalse(exists(connTgt, "userdata", "blockhash", fill32(0xE8)));
        assertNull(targetStore.getPosState("ordersettle", "stale-key"));
        // Source-empty Include domains are replaced with zero rows too: stale
        // target rows must not survive an import just because the snapshot
        // carried no leaf for that domain.
        try (Statement st = connTgt.createStatement();
                ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM anchor")) {
            rs.next();
            assertEquals(0, rs.getInt(1),
                    "source-empty Include table anchor must be cleared");
        }
        assertNull(targetStore.getPosState("pos", "stale-pos"),
                "source-empty Include pos_state service must be cleared");

        // pos_state rows imported from real A.1 snapshot leaves are the decoded
        // canonical values, and match the source state for populated services.
        Map<String, Integer> posLeafCounts = new HashMap<>();
        for (List<StateTree.Leaf> leaves : sourceResult.moduleLeaves().values()) {
            for (StateTree.Leaf leaf : leaves) {
                SnapshotServingSource.KeyMaterialParts parts =
                        SnapshotServingSource.splitKeyMaterial(leaf.keyMaterial());
                if (!parts.domainTag().startsWith("pos_state:")) {
                    continue;
                }
                String serviceName = parts.domainTag().substring("pos_state:".length());
                String key = new StateCodec.Reader(parts.keyBytes()).str();
                byte[] expectedValue = decodePositionalValue(leaf.valueBytes());
                byte[] storedValue = targetStore.getPosState(serviceName, key);
                assertArrayEquals(expectedValue, storedValue,
                        "pos_state value mismatch for " + serviceName + "/" + key);
                posLeafCounts.merge(serviceName, 1, Integer::sum);
                if (serviceName.equals("ordersettle")) {
                    assertArrayEquals(expectedValue,
                            sourceStore.getPosState("ordersettle", key));
                }
            }
        }
        assertTrue(posLeafCounts.getOrDefault("ordersettle", 0) >= 1,
                "ordersettle pos_state domain was not imported: " + posLeafCounts);
        assertTrue(posLeafCounts.containsKey("randao"));
        assertTrue(posLeafCounts.containsKey("fee"));
        for (Map.Entry<String, Integer> e : posLeafCounts.entrySet()) {
            assertEquals(e.getValue().intValue(), countPosStateService(e.getKey()),
                    "pos_state service row count mismatch for " + e.getKey());
        }

        // Readiness and serving behavior against the persisted real floor.
        RecordingBinding binding = new RecordingBinding();
        SnapshotRuntimeCoordinator runtime = new SnapshotRuntimeCoordinator(targetStore, binding,
                null, coordinator, null);
        assertTrue(runtime.isReady(SnapshotLiveReadiness.Operation.READS));
        assertTrue(runtime.isReady(SnapshotLiveReadiness.Operation.SERVING));
        assertTrue(runtime.isReady(SnapshotLiveReadiness.Operation.SIGNING));
        runtime.onImportCompleted(outcome, sourceServing, null);
        assertTrue(runtime.isIndexed(), "verified source must be indexed");
        assertTrue(runtime.isAdvertised(), "verified source must be advertised");
        assertTrue(runtime.snapshotServing(), "serving binding must be enabled");
        assertNotNull(binding.installed);
        assertArrayEquals(sourceBody.snapshotId(), binding.installed.snapshotId());
        assertTrue(runtime.isReady(SnapshotLiveReadiness.Operation.SERVING));

        // Idempotent rerun of the same sync must not change live state.
        Map<String, Integer> countsBefore = tableCounts(List.of("blocks", "outputs", "orders",
                "contractevent", "userdata", "stake_deposits"));
        SnapshotSyncService.Result rerun = service.sync(currentSlot());
        assertEquals(SnapshotSyncService.Outcome.IMPORTED, rerun.outcome(), rerun.reason());
        assertEquals(countsBefore, tableCounts(List.of("blocks", "outputs", "orders",
                "contractevent", "userdata", "stake_deposits")));
        assertArrayEquals(outcome.floor().encode(), snapfloor.loadFloor().encode());
        assertTrue(targetImport.readAppliedMarker().matches(sourceBody.snapshotId(),
                checkpoint.getHash().getBytes(), storedFloor.checkpointChainlength));
        assertTrue(targetImport.listStagedSnapshotIds().isEmpty());
        assertTableDomainsMatchSource(List.of("blocks", "outputs", "orders", "contractevent",
                "userdata"));

        // No-journal recovery is a clean no-op on a completed import.
        SnapshotImportCoordinator.RecoveryResult noJournal = coordinator.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.NO_JOURNAL_CLEANUP,
                noJournal.action());
        assertArrayEquals(outcome.floor().encode(), snapfloor.loadFloor().encode());

        // PREPARED crash recovery discards orphan staging and keeps the floor.
        byte[] orphanSid = fill32(0xAB);
        byte[] orphanKey = new StateCodec.Writer().str("orphan").toBytes();
        StagedRow orphan = new StagedRow("pos_state:orphan", orphanKey,
                new byte[] {1, 2, 3});
        List<StagedRow> orphanRows = List.of(orphan);
        targetImport.stage(orphanSid, orphanRows);
        snapfloor.saveJournal(new ImportJournal(ImportJournal.PHASE_PREPARED, orphanSid,
                sourceBody.snapshotCommitment(), storedFloor.checkpointChainlength,
                storedFloor.checkpointSlot, storedFloor.checkpointEpoch, sourceBody.stateRoot(),
                sourceBody.stateCoverageDigest(),
                List.of(new ImportJournal.StoreEntry(SnapshotImportStore.CORE_STORE_NAME, 1L,
                        SnapshotRecords.stagedHash(orphanRows)))));
        assertEquals(1, targetImport.listStagedSnapshotIds().size());
        SnapshotImportCoordinator.RecoveryResult prepared = coordinator.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.DISCARDED_PREPARED_IMPORT,
                prepared.action());
        assertNull(snapfloor.loadJournal());
        assertTrue(targetImport.listStagedSnapshotIds().isEmpty());
        assertArrayEquals(outcome.floor().encode(), snapfloor.loadFloor().encode());
        assertNull(targetStore.getPosState("orphan", "orphan"));

        // Post-import fold parity at a later checkpoint: extend the imported
        // target with the source blocks above C, then compare the
        // floor-prefixed target fold with the full-node fold at the same
        // later checkpoint.
        long floorCl = outcome.floor().checkpointChainlength;
        persistLaterBlocksOnTarget(floorCl + 1, chainBeacons);
        // The fixture checkpoint folds at 17/24 carry only their own B row;
        // remove them so the full-node comparison walks the complete ancestry.
        long checkpointCl = outcome.floor().checkpointChainlength;
        for (long cl : new long[] {checkpointCl + 1, chainBeacons}) {
            sourceStore.deletePosState("ancckpt",
                    "fold_" + Utils.HEX.encode(beads.get(cl).getHash().getBytes()));
        }
        Sha256Hash later = beads.get(chainBeacons).getHash();
        AncestryFold fullNodeFold =
                AncestryFold.walk(later, chainBeacons, sourceStore, params);
        assertTrue(fullNodeFold.isComplete(), "full-node fold at later checkpoint incomplete");
        assertThrows(TransientCheckException.class,
                () -> AncestryFold.walk(later, chainBeacons, targetStore, params),
                "post-import live fold must defer while C1/I3 is unapproved");
        AncestryFold importedLaterWindow = AncestryFold.walkFromVerifiedFloor(later,
                chainBeacons, targetStore, params, 0L);
        assertTrue(importedLaterWindow.isComplete(),
                "post-import snapshot-root fold at later checkpoint must end at the floor window");
        assertTrue(importedLaterWindow.beacons().stream()
                .anyMatch(b -> b.chainlength() == floorCl),
                "post-import windowed fold must include the floor checkpoint");
    }

    @Test
    void realPostgresSnapshotSyncPreservesAPreFloorStakeconfRow() throws Exception {
        // W-6: a pre-floor deposit must export its stakeconf/stakeact rows and
        // keep them after a real import. The bond row records the deposit
        // without a lifecycle event, so it does not alter the validator module.
        Block stakeBlock = beads.get(10L);
        Block confirmingBeacon = beads.get(11L);
        String key = stakeBlock.getHash() + ":" + confirmingBeacon.getHash();
        byte[] confirmation = Long.toString(confirmingBeacon.getHeight())
                .getBytes(StandardCharsets.UTF_8);
        byte[] activation = "0".getBytes(StandardCharsets.UTF_8);
        PQKey preFloorDepositor = PQKey.createNew();
        sourceStore.saveStakeBond(new StakeBond(stakeBlock.getHash(),
                Sha256Hash.of(("pre-floor-bond-" + key).getBytes(StandardCharsets.UTF_8)),
                0, preFloorDepositor.getPubKey(), StakeService.MIN_STAKE, 0L));
        sourceStore.savePosState(StakeService.STAKE_CONFIRMATION_SERVICE, key, confirmation);
        sourceStore.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, key, activation);

        buildSourceSnapshot();
        boolean exported = sourceResult.moduleLeaves().values().stream()
                .flatMap(List::stream)
                .anyMatch(leaf -> {
                    SnapshotServingSource.KeyMaterialParts parts =
                            SnapshotServingSource.splitKeyMaterial(leaf.keyMaterial());
                    if (!parts.domainTag()
                            .equals("pos_state:" + StakeService.STAKE_CONFIRMATION_SERVICE)) {
                        return false;
                    }
                    String exportedKey = new StateCodec.Reader(parts.keyBytes()).str();
                    return key.equals(exportedKey);
                });
        assertTrue(exported, "real snapshot export dropped the pre-floor stakeconf row");

        Wire wire = new Wire(sourceServing);
        List<SnapshotSyncService.ImportOutcome> outcomes = new ArrayList<>();
        SnapshotSyncService service = new SnapshotSyncService(wire, defaultConfig(), coordinator,
                outcomes::add);
        SnapshotSyncService.Result result = service.sync(currentSlot());
        assertEquals(SnapshotSyncService.Outcome.IMPORTED, result.outcome(), result.reason());
        assertArrayEquals(confirmation, targetStore.getPosState(
                StakeService.STAKE_CONFIRMATION_SERVICE, key),
                "import dropped the pre-floor stakeconf row");
        assertArrayEquals(activation, targetStore.getPosState(
                StakeService.STAKE_ACTIVATION_SERVICE, key),
                "import dropped the pre-floor stakeact row");
    }

    // ------------------------------------------------------------------
    // X-5: deposits below the confirmed window
    // ------------------------------------------------------------------

    @Test
    void realPostgresBelowWindowDepositSurvivesFirstSnapshotImport() throws Exception {
        tearDown();
        includeBelowWindowStakeFixture = true;
        setUpWithChain(DEFAULT_SLOTS, BELOW_WINDOW_CHAIN_BEACONS,
                BELOW_WINDOW_CHECKPOINT_CL);
        seedBelowWindowDeposit();
        buildSourceSnapshot();
        assertBelowWindowDepositRoundTrip("first snapshot (no earlier floor)");
    }

    @Test
    void y1BelowWindowDepositPresentBeforeTheEarlierFloorSurvives() throws Exception {
        tearDown();
        includeBelowWindowStakeFixture = true;
        setUpWithChain(DEFAULT_SLOTS, BELOW_WINDOW_CHAIN_BEACONS,
                BELOW_WINDOW_CHECKPOINT_CL);
        // Real order: the deposit is confirmed at 11, so its rows exist when
        // the node builds its floor at 4704.
        seedBelowWindowDeposit();
        checkpoint = beads.get(BELOW_WINDOW_EARLIER_FLOOR_CL);
        saveFullFold(sourceStore, chainBlocks, BELOW_WINDOW_EARLIER_FLOOR_CL, 0L, 0L);
        SnapshotComputation.Result earlierFloor = computeSourceSnapshotAt(checkpoint,
                SnapshotFloor.FLOOR_SOURCE_LOCAL);
        assertTrue(earlierFloor.collected().deferred().isEmpty(),
                "earlier-floor computation deferred: " + earlierFloor.collected().deferred());
        new SnapfloorCoreJournal(sourceStore)
                .writeCompletion(earlierFloor.floorBundle().completion());
        assertNotNull(AncestryCheckpointIndex.loadCurrentFloorBaseline(sourceStore, SLOTS, 0L));
        checkpoint = beads.get(BELOW_WINDOW_CHECKPOINT_CL);
        buildSourceSnapshot();
        assertBelowWindowDepositRoundTrip("Y-1 deposit before earlier floor");
    }

    @Test
    void realPostgresInconsistentSourceEarlierFloorBuiltBeforeDepositDropsRows()
            throws Exception {
        tearDown();
        includeBelowWindowStakeFixture = true;
        setUpWithChain(DEFAULT_SLOTS, BELOW_WINDOW_CHAIN_BEACONS,
                BELOW_WINDOW_CHECKPOINT_CL);

        // Characterisation of an INCONSISTENT source, not real chain order:
        // build and persist the earlier local floor BEFORE the below-window
        // deposit rows exist, so the floor membership image does not contain
        // them. Then seed the deposit rows and take the snapshot at C on top of
        // that floor. The exporter drops the below-floor rows silently and the
        // import still succeeds, leaving a short active set on the target.
        checkpoint = beads.get(BELOW_WINDOW_EARLIER_FLOOR_CL);
        saveFullFold(sourceStore, chainBlocks, BELOW_WINDOW_EARLIER_FLOOR_CL, 0L, 0L);
        SnapshotComputation.Result earlierFloor = computeSourceSnapshotAt(checkpoint,
                SnapshotFloor.FLOOR_SOURCE_LOCAL);
        assertTrue(earlierFloor.collected().deferred().isEmpty(),
                "earlier-floor computation must not defer: "
                        + earlierFloor.collected().deferred());
        new SnapfloorCoreJournal(sourceStore)
                .writeCompletion(earlierFloor.floorBundle().completion());
        assertNotNull(AncestryCheckpointIndex.loadCurrentFloorBaseline(sourceStore, SLOTS, 0L),
                "precondition: the earlier local floor baseline verifies");

        seedBelowWindowDeposit();
        checkpoint = beads.get(BELOW_WINDOW_CHECKPOINT_CL);
        buildSourceSnapshot();
        assertInconsistentSourceBelowWindowDrop(
                "inconsistent source: earlier floor built before deposit rows");
    }

    private void assertInconsistentSourceBelowWindowDrop(String label) throws Exception {
        long confirmedWindowStart = SnapshotSelector.confirmedWindowStart(
                sourceResult.collected().checkpoint().chainlength(), SLOTS);
        assertTrue(BELOW_WINDOW_CONFIRMING_CL < confirmedWindowStart,
                "precondition: deposit is below the confirmed window ("
                        + BELOW_WINDOW_CONFIRMING_CL + " < " + confirmedWindowStart + ")");
        Block stakeBlock = belowWindowStakeBlock;
        Block confirmingBeacon = beads.get(BELOW_WINDOW_CONFIRMING_CL);
        String key = stakeBlock.getHash() + ":" + confirmingBeacon.getHash();

        boolean exportedConf = exportedPosStateRow(
                StakeService.STAKE_CONFIRMATION_SERVICE, key);
        boolean exportedAct = exportedPosStateRow(
                StakeService.STAKE_ACTIVATION_SERVICE, key);

        Wire wire = new Wire(sourceServing);
        List<SnapshotSyncService.ImportOutcome> outcomes = new ArrayList<>();
        SnapshotSyncService service = new SnapshotSyncService(wire, defaultConfig(), coordinator,
                outcomes::add);
        SnapshotSyncService.Result result = service.sync(currentSlot());
        byte[] importedConf = targetStore.getPosState(
                StakeService.STAKE_CONFIRMATION_SERVICE, key);
        byte[] importedAct = targetStore.getPosState(
                StakeService.STAKE_ACTIVATION_SERVICE, key);

        long epoch = sourceResult.collected().checkpoint().epoch();
        Sha256Hash anchor = checkpoint.getHash();
        List<StakeRecord> full = sourceStore.getActiveStakeDepositsOnAncestry(epoch, anchor);
        List<StakeRecord> imported = targetStore.getActiveStakeDepositsOnAncestry(epoch, anchor);

        System.out.println(label + ": exported stakeconf=" + exportedConf
                + " stakeact=" + exportedAct
                + "; syncOutcome=" + result.outcome()
                + " imported stakeconf=" + (importedConf != null)
                + " stakeact=" + (importedAct != null)
                + "; fullActive size=" + full.size()
                + " hasValidator=" + hasValidator(full, VALIDATOR_KEY.publicKey())
                + "; importedActive=size=" + imported.size()
                + " hasValidator=" + hasValidator(imported, VALIDATOR_KEY.publicKey()));

        assertEquals(SnapshotSyncService.Outcome.IMPORTED, result.outcome(), result.reason());
        assertFalse(exportedConf,
                label + ": inconsistent source unexpectedly exported the below-floor stakeconf row");
        assertFalse(exportedAct,
                label + ": inconsistent source unexpectedly exported the below-floor stakeact row");
        assertNull(importedConf,
                label + ": import unexpectedly kept the below-floor stakeconf row");
        assertNull(importedAct,
                label + ": import unexpectedly kept the below-floor stakeact row");
        assertEquals(1, full.size(), label + ": full-history active set size");
        assertTrue(hasValidator(full, VALIDATOR_KEY.publicKey()),
                label + ": full-history node must include the below-window validator");
        assertEquals(0, imported.size(),
                label + ": inconsistent-source import silently truncated the active set");
        assertFalse(hasValidator(imported, VALIDATOR_KEY.publicKey()),
                label + ": imported active set unexpectedly contains the below-window validator");
    }

    private void seedBelowWindowDeposit() throws Exception {
        Block stakeBlock = belowWindowStakeBlock;
        assertNotNull(stakeBlock, "below-window STAKE block was not built");
        Block confirmingBeacon = beads.get(BELOW_WINDOW_CONFIRMING_CL);
        String key = stakeBlock.getHash() + ":" + confirmingBeacon.getHash();
        byte[] confirmation = Long.toString(confirmingBeacon.getHeight())
                .getBytes(StandardCharsets.UTF_8);
        byte[] activation = "0".getBytes(StandardCharsets.UTF_8);
        Sha256Hash txHash = stakeBlock.getTransactions().get(0).getHash();
        sourceStore.updateStakeDepositAmount(VALIDATOR_KEY.publicKey(),
                StakeService.MIN_STAKE.longValue(), stakeBlock.getHash(), txHash, 0L);
        sourceStore.updateStakeDepositCredentials(VALIDATOR_KEY.publicKey(), fill32(0x3A));
        sourceStore.updateStakeDepositRandaoCommitment(VALIDATOR_KEY.publicKey(),
                RandaoService.proposerCommitment(
                        RandaoService.validatorSeedMaterial(VALIDATOR_PQKEY),
                        VALIDATOR_KEY.publicKey()));
        sourceStore.saveStakeBond(new StakeBond(stakeBlock.getHash(), txHash, 0,
                VALIDATOR_KEY.publicKey(), StakeService.MIN_STAKE, 0L));
        sourceStore.savePosState(StakeService.STAKE_CONFIRMATION_SERVICE, key, confirmation);
        sourceStore.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, key, activation);
    }

    private void assertBelowWindowDepositRoundTrip(String label) throws Exception {
        long confirmedWindowStart = SnapshotSelector.confirmedWindowStart(
                sourceResult.collected().checkpoint().chainlength(), SLOTS);
        assertTrue(BELOW_WINDOW_CONFIRMING_CL < confirmedWindowStart,
                "precondition: deposit is below the confirmed window ("
                        + BELOW_WINDOW_CONFIRMING_CL + " < " + confirmedWindowStart + ")");
        Block stakeBlock = belowWindowStakeBlock;
        Block confirmingBeacon = beads.get(BELOW_WINDOW_CONFIRMING_CL);
        String key = stakeBlock.getHash() + ":" + confirmingBeacon.getHash();
        byte[] confirmation = Long.toString(confirmingBeacon.getHeight())
                .getBytes(StandardCharsets.UTF_8);
        byte[] activation = "0".getBytes(StandardCharsets.UTF_8);

        boolean exportedConf = exportedPosStateRow(
                StakeService.STAKE_CONFIRMATION_SERVICE, key);
        boolean exportedAct = exportedPosStateRow(
                StakeService.STAKE_ACTIVATION_SERVICE, key);

        Wire wire = new Wire(sourceServing);
        List<SnapshotSyncService.ImportOutcome> outcomes = new ArrayList<>();
        SnapshotSyncService service = new SnapshotSyncService(wire, defaultConfig(), coordinator,
                outcomes::add);
        SnapshotSyncService.Result result = service.sync(currentSlot());
        boolean importedConf = Arrays.equals(confirmation, targetStore.getPosState(
                StakeService.STAKE_CONFIRMATION_SERVICE, key));
        boolean importedAct = Arrays.equals(activation, targetStore.getPosState(
                StakeService.STAKE_ACTIVATION_SERVICE, key));

        // Active set against a full-history node. A valid import must not
        // silently shorten the set: it either matches or visibly defers.
        long epoch = sourceResult.collected().checkpoint().epoch();
        Sha256Hash anchor = checkpoint.getHash();
        List<StakeRecord> full = sourceStore.getActiveStakeDepositsOnAncestry(epoch, anchor);
        boolean fullHasValidator = hasValidator(full, VALIDATOR_KEY.publicKey());
        List<StakeRecord> imported;
        String importedActive;
        boolean importedMatchesFull = false;
        try {
            imported = targetStore.getActiveStakeDepositsOnAncestry(epoch, anchor);
            importedMatchesFull = imported != null && sameActiveSet(full, imported);
            importedActive = imported == null ? "null"
                    : ("size=" + imported.size() + " matchesFullHistory="
                            + importedMatchesFull);
        } catch (TransientCheckException stall) {
            imported = null; // observable deferral, never a silent truncation
            importedActive = "deferred: " + stall.getMessage();
        }
        System.out.println(label + ": exported stakeconf=" + exportedConf
                + " stakeact=" + exportedAct
                + "; syncOutcome=" + result.outcome()
                + " imported stakeconf=" + importedConf
                + " stakeact=" + importedAct
                + "; fullActive size=" + full.size()
                + " hasValidator=" + fullHasValidator
                + "; importedActive=" + importedActive);

        assertEquals(SnapshotSyncService.Outcome.IMPORTED, result.outcome(), result.reason());
        assertTrue(exportedConf,
                label + ": real snapshot export dropped the below-window stakeconf row");
        assertTrue(exportedAct,
                label + ": real snapshot export dropped the below-window stakeact row");
        assertTrue(importedConf,
                label + ": import dropped the below-window stakeconf row");
        assertTrue(importedAct,
                label + ": import dropped the below-window stakeact row");
        assertTrue(fullHasValidator,
                label + ": full-history node must include the below-window validator");
        if (imported != null) {
            assertTrue(importedMatchesFull,
                    label + ": imported active set diverged from the full-history node");
        }
    }

    private boolean exportedPosStateRow(String serviceName, String lookupKey) {
        for (List<StateTree.Leaf> leaves : sourceResult.moduleLeaves().values()) {
            for (StateTree.Leaf leaf : leaves) {
                SnapshotServingSource.KeyMaterialParts parts =
                        SnapshotServingSource.splitKeyMaterial(leaf.keyMaterial());
                if (!parts.domainTag().equals("pos_state:" + serviceName)) {
                    continue;
                }
                String exportedKey = new StateCodec.Reader(parts.keyBytes()).str();
                if (lookupKey.equals(exportedKey)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasValidator(List<StakeRecord> records, byte[] pubkey) {
        String hex = hex(pubkey);
        return records.stream().anyMatch(r -> r != null && r.getPubkey() != null
                && hex(r.getPubkey()).equals(hex));
    }

    private static boolean sameActiveSet(List<StakeRecord> full, List<StakeRecord> imported) {
        if (full.size() != imported.size()) {
            return false;
        }
        for (int i = 0; i < full.size(); i++) {
            if (!hex(full.get(i).getPubkey()).equals(hex(imported.get(i).getPubkey()))
                    || !full.get(i).getAmount().equals(imported.get(i).getAmount())) {
                return false;
            }
        }
        return true;
    }

    private void persistLaterBlocksOnTarget(long fromCl, long toCl) throws Exception {
        for (long cl = fromCl; cl <= toCl; cl++) {
            Block block = chainBlocks.get((int) cl);
            Block prev = chainBlocks.get((int) cl - 1);
            targetStore.put(block);
            targetStore.updateBlockEvaluationChainlength(block.getHash(), cl);
            targetStore.updateBlockEvaluationConfirmed(block.getHash(), true);
            targetStore.insertReward(block.getHash(), prev.getHash(), cl);
            targetStore.updateRewardConfirmed(block.getHash(), true);
        }
    }

    @Test
    void realPostgresSnapshotSyncAt32SlotsPerEpochMatchesFullSyncAndLaterFold() throws Exception {
        tearDown();
        setUpWithSlots(32L);
        assertTrue(SLOTS == 32L);
        realPostgresSnapshotSyncImportsTablesPosStateFloorAndIsIdempotent();
    }

    // ------------------------------------------------------------------
    // Protocol negatives leave the real target store untouched
    // ------------------------------------------------------------------

    @Test
    void refusedQcManifestAndChunkLeaveRealPostgresTargetUntouched() throws Exception {
        insertTargetSentinels();
        byte[] oldSid = fill32(0xF0);
        byte[] oldCheckpoint = fill32(0xF1);
        targetImport.writeAppliedMarker(oldSid, oldCheckpoint, 77L);
        Map<String, Integer> baselineCounts = tableCounts(List.of("blocks", "outputs", "orders",
                "contractevent", "userdata", "stake_deposits"));
        int baselinePosRows = countPosStateService("ordersettle");

        // 1. Bad QC signature/bytes.
        Wire badQcWire = new Wire(sourceServing);
        badQcWire.responseMutator = frame -> {
            if (frame.command() != Command.SNAPQC) {
                return frame;
            }
            SnapshotWireCodec.SnapQcResponse qc =
                    SnapshotWireCodec.SnapQcResponse.decode(frame.payload());
            byte[] bad = qc.qcBytes().clone();
            bad[bad.length - 1] ^= 0x01;
            return mutateFrame(frame, new SnapshotWireCodec.SnapQcResponse(bad).encode());
        };
        SnapshotSyncService.Result badQc = new SnapshotSyncService(badQcWire, defaultConfig(),
                coordinator).sync(currentSlot());
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, badQc.outcome());
        assertTargetUntouched(oldSid, oldCheckpoint, baselineCounts, baselinePosRows);

        // 2. Wrong module-selection authority (manifest signature refusal).
        Wire wrongManifestWire = new Wire(sourceServing);
        SnapshotSyncService.Config wrongAuthority = configBuilder()
                .moduleSetAuthorityPubkey(OTHER_AUTHORITY.publicKey()).build();
        SnapshotSyncService.Result wrongManifest = new SnapshotSyncService(wrongManifestWire,
                wrongAuthority, coordinator).sync(currentSlot());
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, wrongManifest.outcome());
        assertTargetUntouched(oldSid, oldCheckpoint, baselineCounts, baselinePosRows);

        // 3. Malformed/chunk-hash-tampered chunk.
        Wire badChunkWire = new Wire(sourceServing);
        badChunkWire.responseMutator = frame -> {
            if (frame.command() != Command.SNAPCHNK) {
                return frame;
            }
            SnapshotWireCodec.SnapChunkResponse chunk =
                    SnapshotWireCodec.SnapChunkResponse.decode(frame.payload());
            byte[] bad = chunk.chunkBytes().clone();
            bad[bad.length - 1] ^= 0x01;
            return mutateFrame(frame, new SnapshotWireCodec.SnapChunkResponse(chunk.moduleName(),
                    chunk.chunkIndex(), chunk.rawBytes(), chunk.leafCount(), chunk.chunkHash(),
                    bad).encode());
        };
        SnapshotSyncService.Result badChunk = new SnapshotSyncService(badChunkWire,
                defaultConfig(), coordinator).sync(currentSlot());
        assertEquals(SnapshotSyncService.Outcome.REFUSED_FULL_SYNC, badChunk.outcome());
        assertTargetUntouched(oldSid, oldCheckpoint, baselineCounts, baselinePosRows);
        for (CaptureWriter writer : syntheticWriters.values()) {
            assertTrue(writer.rows.isEmpty(), "refused sync must not write derived domains");
        }
    }

    private void assertTargetUntouched(byte[] oldSid, byte[] oldCheckpoint,
            Map<String, Integer> baselineCounts, int baselinePosRows) throws Exception {
        SnapshotImportStore.AppliedMarker marker = targetImport.readAppliedMarker();
        assertNotNull(marker);
        assertTrue(marker.matches(oldSid, oldCheckpoint, 77L),
                "applied marker changed on refused sync");
        assertTrue(exists(connTgt, "blocks", "hash", fill32(0xE1)));
        assertTrue(exists(connTgt, "outputs", "hash", fill32(0xE2)));
        assertTrue(exists(connTgt, "orders", "blockhash", fill32(0xE4)));
        assertTrue(exists(connTgt, "contractevent", "blockhash", fill32(0xE6)));
        assertTrue(exists(connTgt, "userdata", "blockhash", fill32(0xE8)));
        assertNotNull(targetStore.getPosState("ordersettle", "stale-key"));
        assertEquals(baselineCounts, tableCounts(List.of("blocks", "outputs", "orders",
                "contractevent", "userdata", "stake_deposits")));
        assertEquals(baselinePosRows, countPosStateService("ordersettle"));
        SnapfloorState snapfloor = new SnapfloorState(targetStore);
        assertNull(snapfloor.loadFloor());
        assertNull(snapfloor.loadJournal());
        assertTrue(targetImport.listStagedSnapshotIds().isEmpty());
    }

    // ------------------------------------------------------------------
    // In-process transport and synthetic-domain capture
    // ------------------------------------------------------------------

    private static final class Wire implements SnapshotSyncService.Transport {
        final SnapshotServingSource source;
        Function<SnapshotWireCodec.Frame, SnapshotWireCodec.Frame> responseMutator;
        final Map<Command, Integer> counts = new HashMap<>();

        Wire(SnapshotServingSource source) {
            this.source = source;
        }

        @Override
        public SnapshotSyncService.TransportReply send(Command requestCommand,
                byte[] requestFrameBytes) throws Exception {
            counts.merge(requestCommand, 1, Integer::sum);
            SnapshotWireCodec.Frame request =
                    SnapshotWireCodec.Frame.decode(requestFrameBytes);
            SnapshotWireCodec.Frame response = source.handleOrReject(requestCommand, request);
            if (responseMutator != null) {
                response = responseMutator.apply(response);
            }
            return new SnapshotSyncService.TransportReply(response.command(),
                    response.encode());
        }
    }

    private static SnapshotWireCodec.Frame mutateFrame(SnapshotWireCodec.Frame frame,
            byte[] payload) {
        return new SnapshotWireCodec.Frame(frame.command(), frame.frameKind(),
                frame.requestId(), frame.snapshotId(), payload);
    }

    private static final class CaptureWriter
            implements PostgreSQLSnapshotImportStore.LiveDomainWriter {
        final Map<String, byte[]> rows = new LinkedHashMap<>();

        @Override
        public void replace(Connection connection, String domain, List<StagedRow> staged) {
            Map<String, byte[]> next = new LinkedHashMap<>();
            for (StagedRow row : staged) {
                String key = hex(row.leafKey);
                if (next.put(key, row.leafValue.clone()) != null) {
                    throw new IllegalStateException("duplicate synthetic key for " + domain);
                }
            }
            rows.clear();
            rows.putAll(next);
        }
    }

    private static final class RecordingBinding implements SnapshotServingLifecycle.Binding {
        SnapshotServingSource installed;
        boolean serving;
        int installs;

        @Override
        public void installSnapshotSource(SnapshotServingSource source,
                SnapshotVoteCollector voteCollector) {
            this.installed = source;
            this.installs++;
        }

        @Override
        public void setSnapshotServing(boolean serving) {
            this.serving = serving;
        }

        @Override
        public boolean snapshotServing() {
            return serving;
        }
    }

    // ------------------------------------------------------------------
    // Fixture builders
    // ------------------------------------------------------------------

    private TestParams configuredParams() {
        TestParams p = new TestParams();
        p.setSlotsPerEpoch(SLOTS);
        p.setModuleSetAuthorityPubkey(AUTHORITY.publicKey());
        return p;
    }

    /** Checkpoint chainlength with enough epochs for complete finality at this slots value. */
    private long checkpointChainlength() {
        return configuredCheckpointCl;
    }

    private static final long TIMING_FLOOR_CL = 3712L;
    private static final long TIMING_FIRST_TIP_CL = 4720L;
    private static final long TIMING_EXTENSION_TIP_CL = 4721L;

    @Test
    void z6LateLeakBelowTheFloorIsRefusedNotDroppedOnExport() throws Exception {
        tearDown();
        includeBelowWindowStakeFixture = true;
        setUpWithChain(DEFAULT_SLOTS, BELOW_WINDOW_CHAIN_BEACONS,
                BELOW_WINDOW_CHECKPOINT_CL);
        seedBelowWindowDeposit();
        checkpoint = beads.get(BELOW_WINDOW_EARLIER_FLOOR_CL);
        saveFullFold(sourceStore, chainBlocks, BELOW_WINDOW_EARLIER_FLOOR_CL, 0L, 0L);
        SnapshotComputation.Result floor = computeSourceSnapshotAt(checkpoint,
                SnapshotFloor.FLOOR_SOURCE_LOCAL);
        assertTrue(floor.collected().deferred().isEmpty());
        new SnapfloorCoreJournal(sourceStore).writeCompletion(floor.floorBundle().completion());

        // The rows applyLeakBondSwap writes, for a boundary at 4696 (leak epoch
        // 586) that is applied only after the floor at 4704 was built.
        long boundaryCl = 4696L;
        long leakEpoch = boundaryCl / SLOTS - 1L;
        Block boundary = beads.get(boundaryCl);
        Sha256Hash stake = belowWindowStakeBlock.getHash();
        Sha256Hash stakeTx = belowWindowStakeBlock.getTransactions().get(0).getHash();
        sourceStore.markStakeBondBurned(stake, stakeTx, 0, boundaryCl, boundary.getHash());
        sourceStore.saveStakeBond(new StakeBond(boundary.getHash(),
                CasperService.leakMintTxHash(leakEpoch, VALIDATOR_KEY.publicKey()),
                CasperService.LEAK_MINT_OUTPUT_INDEX, VALIDATOR_KEY.publicKey(),
                StakeService.MIN_STAKE.subtract(BigInteger.ONE), 0L));
        String key = boundary.getHash() + ":" + boundary.getHash();
        sourceStore.savePosState(StakeService.STAKE_CONFIRMATION_SERVICE, key,
                Long.toString(boundaryCl).getBytes(StandardCharsets.UTF_8));
        sourceStore.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, key,
                "0".getBytes(StandardCharsets.UTF_8));

        checkpoint = beads.get(BELOW_WINDOW_CHECKPOINT_CL);
        String outcome;
        boolean refused;
        try {
            sourceResult = computeSourceSnapshotAt(checkpoint, snapshotFloorSource);
            refused = !sourceResult.collected().deferred().isEmpty();
            outcome = "deferred=" + sourceResult.collected().deferred() + " mintConfExported="
                    + exportedPosStateRow(StakeService.STAKE_CONFIRMATION_SERVICE, key);
        } catch (TransientCheckException e) {
            refused = true;
            outcome = "threw " + e.getMessage();
        }
        System.out.println("Z-6 " + outcome);
        assertTrue(refused, outcome);
    }

    @Test
    void aa3HeldFloorIsBuiltAfterTheDrainAndKeepsTheCommitment() throws Exception {
        tearDown();
        includeBelowWindowStakeFixture = true;
        setUpWithChain(DEFAULT_SLOTS, BELOW_WINDOW_CHAIN_BEACONS,
                BELOW_WINDOW_CHECKPOINT_CL);
        saveFullFold(sourceStore, chainBlocks, BELOW_WINDOW_EARLIER_FLOOR_CL, 0L, 0L);
        Block beacon = beads.get(BELOW_WINDOW_CONFIRMING_CL);
        String key = belowWindowStakeBlock.getHash() + ":" + beacon.getHash();
        sourceStore.savePosState(StakeService.STAKE_CONFIRMATION_SERVICE, key,
                Long.toString(beacon.getHeight()).getBytes(StandardCharsets.UTF_8));
        sourceStore.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, key,
                "0".getBytes(StandardCharsets.UTF_8));
        String pair = Utils.HEX.encode(beacon.getHash().getBytes()) + "_"
                + Utils.HEX.encode(belowWindowStakeBlock.getHash().getBytes());
        sourceStore.savePosState(PosTransitionService.SERVICE, "p_" + pair,
                java.nio.ByteBuffer.allocate(89).putLong(BELOW_WINDOW_DEPOSIT_CL).putLong(2L)
                        .putLong(1L).put(belowWindowStakeBlock.getHash().getBytes())
                        .put(beacon.getHash().getBytes()).put((byte) 1).array());
        Block at = beads.get(BELOW_WINDOW_EARLIER_FLOOR_CL);
        net.bigtai.store.LocalFloorService floors =
                new net.bigtai.store.LocalFloorService(sourceStore,
                        List.of(new net.bigtai.store.PostgreSQLSnapshotImportStore(sourceStore,
                                net.bigtai.store.SnapshotImportStore.CORE_STORE_NAME)));
        try {
            floors.computeAndAdvanceWithResult(sourceStore, params, at.getHash(), ERA,
                    genesis.getHash().getBytes());
            throw new AssertionError("floor was built while queued");
        } catch (TransientCheckException e) {
            System.out.println("AA3 queued: " + e.getMessage());
        }
        byte[] q0 = computeSourceSnapshotAt(at, SnapshotFloor.FLOOR_SOURCE_LOCAL)
                .body().body().snapshotCommitment();
        seedBelowWindowDeposit();
        sourceStore.deletePosState(PosTransitionService.SERVICE, "p_" + pair);
        byte[] marker = "BLOCKTYPE_STAKE|2".getBytes(StandardCharsets.UTF_8);
        sourceStore.savePosState(PosTransitionService.SERVICE,
                "x_" + belowWindowStakeBlock.getHash(), marker);
        sourceStore.savePosState(PosTransitionService.SERVICE, "b_" + pair, marker);
        byte[] q1 = computeSourceSnapshotAt(at, SnapshotFloor.FLOOR_SOURCE_LOCAL)
                .body().body().snapshotCommitment();
        System.out.println("AA3 no-floor commitment at floor cl queued/drained "
                + Utils.HEX.encode(q0).substring(0, 16) + " "
                + Utils.HEX.encode(q1).substring(0, 16));
        Block c = beads.get(BELOW_WINDOW_CHECKPOINT_CL);
        byte[] none = computeSourceSnapshotAt(c, SnapshotFloor.FLOOR_SOURCE_LOCAL)
                .body().body().snapshotCommitment();
        floors.computeAndAdvanceWithResult(sourceStore, params, at.getHash(), ERA,
                genesis.getHash().getBytes());
        SnapshotComputation.Result with = computeSourceSnapshotAt(c,
                SnapshotFloor.FLOOR_SOURCE_LOCAL);
        System.out.println("AA3 none=" + Utils.HEX.encode(none).substring(0, 16)
                + " with=" + Utils.HEX.encode(with.body().body().snapshotCommitment())
                        .substring(0, 16)
                + " deferred=" + with.collected().deferred());
        assertArrayEquals(none, with.body().body().snapshotCommitment());
    }

    @Test
    void y5PostgresGateTimingProposeAndBuild() throws Exception {
        tearDown();
        setUpWithChain(DEFAULT_SLOTS, TIMING_EXTENSION_TIP_CL, TIMING_FLOOR_CL,
                SnapshotFloor.FLOOR_SOURCE_LOCAL);
        new SnapfloorCoreJournal(sourceStore)
                .writeCompletion(sourceResult.floorBundle().completion());
        assertNotNull(AncestryCheckpointIndex.loadCurrentFloorBaseline(sourceStore, SLOTS, 0L),
                "precondition: the local floor baseline verifies");
        // Remove the two folds above the floor so the first probe walks the
        // near-worst stride distance (4720 - 3712 = 1008) on real PostgreSQL.
        for (long cl : new long[] { TIMING_FLOOR_CL + 1, TIMING_EXTENSION_TIP_CL }) {
            sourceStore.deletePosState("ancckpt",
                    "fold_" + Utils.HEX.encode(beads.get(cl).getHash().getBytes()));
        }
        BranchFactTestSupport.recordConfirmed(beads.get(TIMING_FIRST_TIP_CL), List.of(),
                sourceStore);
        BranchFactTestSupport.recordConfirmed(beads.get(TIMING_EXTENSION_TIP_CL), List.of(),
                sourceStore);

        long slot = (TIMING_FIRST_TIP_CL / SLOTS + 1L) * SLOTS;
        Block[] tip = { beads.get(TIMING_FIRST_TIP_CL) };
        int[] readProofs = new int[2];
        ImportedFloorValidatorGate gate = new ImportedFloorValidatorGate()
                .setConfirmedTipReader(store -> tip[0])
                .setReadProbe((store, slotNow, slots, era, role) -> {
                    if (role == ImportedFloorValidatorGate.DutyRole.PROPOSE) {
                        readProofs[0]++;
                    } else if (role == ImportedFloorValidatorGate.DutyRole.BUILD) {
                        readProofs[1]++;
                    }
                    // Run the production-style reads, not a mock skip: the
                    // election validator query and ancestry seed derivation.
                    try {
                        SlotService.selectionValidators(slotNow, tip[0], store, slots);
                        if (RandaoService.seedForAncestry(tip[0], slotNow, slots, store) == null) {
                            return "timing election seed is unavailable";
                        }
                    } catch (Exception e) {
                        throw new TransientCheckException("timing read deferred", e);
                    }
                    return null;
                });

        long t0 = System.nanoTime();
        ImportedFloorValidatorGate.Decision firstPropose = gate.evaluate(sourceStore, SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        double firstProposeMs = (System.nanoTime() - t0) / 1_000_000.0;
        assertTrue(firstPropose.allowed(), firstPropose.toString());

        t0 = System.nanoTime();
        ImportedFloorValidatorGate.Decision cachedPropose = gate.evaluate(sourceStore, SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        double cachedProposeMs = (System.nanoTime() - t0) / 1_000_000.0;
        assertTrue(cachedPropose.allowed(), cachedPropose.toString());

        t0 = System.nanoTime();
        ImportedFloorValidatorGate.Decision firstBuild = gate.evaluate(sourceStore, SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.BUILD);
        double firstBuildMs = (System.nanoTime() - t0) / 1_000_000.0;
        assertTrue(firstBuild.allowed(), firstBuild.toString());

        t0 = System.nanoTime();
        ImportedFloorValidatorGate.Decision cachedBuild = gate.evaluate(sourceStore, SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.BUILD);
        double cachedBuildMs = (System.nanoTime() - t0) / 1_000_000.0;
        assertTrue(cachedBuild.allowed(), cachedBuild.toString());

        tip[0] = beads.get(TIMING_EXTENSION_TIP_CL);
        t0 = System.nanoTime();
        ImportedFloorValidatorGate.Decision extensionPropose = gate.evaluate(sourceStore, SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.PROPOSE);
        double extensionProposeMs = (System.nanoTime() - t0) / 1_000_000.0;
        assertTrue(extensionPropose.allowed(), extensionPropose.toString());

        t0 = System.nanoTime();
        ImportedFloorValidatorGate.Decision extensionBuild = gate.evaluate(sourceStore, SLOTS,
                null, slot, ImportedFloorValidatorGate.DutyRole.BUILD);
        double extensionBuildMs = (System.nanoTime() - t0) / 1_000_000.0;
        assertTrue(extensionBuild.allowed(), extensionBuild.toString());

        System.out.println("GATE_TIMING_PG tip=" + TIMING_FIRST_TIP_CL
                + " extensionTip=" + TIMING_EXTENSION_TIP_CL
                + " floor=" + TIMING_FLOOR_CL + " slot=" + slot
                + " firstProposeMs=" + firstProposeMs
                + " cachedProposeMs=" + cachedProposeMs
                + " extensionProposeMs=" + extensionProposeMs
                + " firstBuildMs=" + firstBuildMs
                + " cachedBuildMs=" + cachedBuildMs
                + " extensionBuildMs=" + extensionBuildMs
                + " proposeReadProofs=" + readProofs[0]
                + " buildReadProofs=" + readProofs[1]);
        assertEquals(1, readProofs[0], "PROPOSE read proof ran once across the extension");
        assertEquals(1, readProofs[1], "BUILD read proof ran once across the extension");
    }

    private List<Block> buildBlocks() throws Exception {
        genesis = UtilGeneseBlock.createGenesis(params);
        List<Block> blocks = new ArrayList<>();
        blocks.add(genesis);
        Block prev = genesis;
        for (long cl = 1; cl <= chainBeacons; cl++) {
            if (includeBelowWindowStakeFixture && cl == BELOW_WINDOW_CONFIRMING_CL) {
                belowWindowStakeBlock = belowWindowStakeBlock(prev);
            }
            Set<Sha256Hash> refs = belowWindowStakeBlock != null
                    && cl == BELOW_WINDOW_CONFIRMING_CL
                            ? Set.of(belowWindowStakeBlock.getHash()) : Set.of();
            Block beacon = beacon(prev, cl, refs);
            blocks.add(beacon);
            prev = beacon;
        }
        return blocks;
    }

    private void persistChain(PostgreSQLFullBlockStore store) throws Exception {
        boolean ownBatch = !store.isDatabaseBatchWrite();
        if (ownBatch) {
            store.beginDatabaseBatchWrite();
        }
        try {
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.insertReward(genesis.getHash(), Sha256Hash.ZERO_HASH, 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
        beads.put(0L, genesis);
        StakeRecord active = new StakeRecord(VALIDATOR_KEY.publicKey(), StakeService.MIN_STAKE,
                null);
        active.setActivatedEpoch(0);
        store.saveStakeDeposit(active);
        for (long cl = 1; cl <= chainBeacons; cl++) {
            Block beacon = chainBlocks.get((int) cl);
            Block prev = chainBlocks.get((int) cl - 1);
            store.put(beacon);
            store.updateBlockEvaluationChainlength(beacon.getHash(), cl);
            store.updateBlockEvaluationConfirmed(beacon.getHash(), true);
            store.insertReward(beacon.getHash(), prev.getHash(), cl);
            store.updateRewardConfirmed(beacon.getHash(), true);
            long checkpointCl = checkpointChainlength();
            if (cl == checkpointCl) {
                saveFullFold(store, chainBlocks, cl, 0L, 0L);
            } else if (cl == checkpointCl + 1) {
                saveFold(store, beacon, cl, 0L, 0L);
            } else if (cl == chainBeacons) {
                saveFold(store, beacon, cl, 2L, 2L);
            }
            beads.put(cl, beacon);
        }
        if (belowWindowStakeBlock != null) {
            store.put(belowWindowStakeBlock);
            store.updateBlockEvaluationChainlength(belowWindowStakeBlock.getHash(),
                    BELOW_WINDOW_DEPOSIT_CL);
            store.updateBlockEvaluationConfirmed(belowWindowStakeBlock.getHash(), true);
            store.updateBlockEvaluationSolid(belowWindowStakeBlock.getHash(), 0L);
            BranchFactTestSupport.materializeSummary(
                    chainBlocks.get((int) BELOW_WINDOW_CONFIRMING_CL), store);
        }
        if (ownBatch) {
            store.commitDatabaseBatchWrite();
        }
        } catch (Exception e) {
            if (ownBatch) {
                try {
                    store.abortDatabaseBatchWrite();
                } catch (Exception ignored) {
                    // best effort rollback
                }
            }
            throw e;
        }
    }

    private Block belowWindowStakeBlock(Block parent) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(BELOW_WINDOW_DEPOSIT_CL);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = VALIDATOR_KEY.publicKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = fill32(0x3A);
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0);
            byte[] commitment = RandaoService.proposerCommitment(
                    RandaoService.validatorSeedMaterial(VALIDATOR_PQKEY),
                    VALIDATOR_KEY.publicKey());
            out.writeInt(commitment == null ? 0 : commitment.length);
            if (commitment != null) {
                out.write(commitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(StakeService.MIN_STAKE,
                NetworkParameters.BIGT_AI_TOKENID), VALIDATOR_PQKEY);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block beacon(Block parent, long chainlength) throws Exception {
        return beacon(parent, chainlength, Set.of());
    }

    private Block beacon(Block parent, long chainlength, Set<Sha256Hash> refs)
            throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        RewardInfo ri = new RewardInfo(parent.getHash(), new HashSet<>(refs), chainlength);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(ri.toByteArray());
        block.addTransaction(rewardTx);
        SlotData sd = new SlotData(chainlength, chainlength / SLOTS, 0L, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        block.addTransaction(SlotDataCodec.toTransaction(params, sd));
        block.invalidateTransactionHashes();
        return block;
    }

    private void saveFold(PostgreSQLFullBlockStore store, Block beacon, long chainlength,
            long finalizedEpoch, long highestFinalizedEpoch) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("V|2\n");
        sb.append("H|").append(beacon.getHash()).append('|').append(chainlength).append('|')
                .append(finalizedEpoch).append('|').append(highestFinalizedEpoch)
                .append("|1\n");
        sb.append("G|1\n");
        sb.append("B|").append(beacon.getHash()).append('|').append(chainlength).append('|')
                .append(chainlength / SLOTS).append('|')
                .append(chainlength % SLOTS == 0L ? '1' : '0').append('\n');
        appendStakeConfirmation(sb, chainlength);
        store.savePosState("ancckpt",
                "fold_" + Utils.HEX.encode(beacon.getHash().getBytes()),
                sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void saveFullFold(PostgreSQLFullBlockStore store, List<Block> chainBlocks,
            long chainlength, long finalizedEpoch, long highestFinalizedEpoch) throws Exception {
        Block beacon = chainBlocks.get((int) chainlength);
        StringBuilder sb = new StringBuilder();
        sb.append("V|2\n");
        sb.append("H|").append(beacon.getHash()).append('|').append(chainlength).append('|')
                .append(finalizedEpoch).append('|').append(highestFinalizedEpoch)
                .append("|1\n");
        sb.append("G|1\n");
        for (int i = 0; i <= (int) chainlength; i++) {
            Block b = chainBlocks.get(i);
            sb.append("B|").append(b.getHash()).append('|').append(i).append('|')
                    .append(i / SLOTS).append('|')
                    .append(i % SLOTS == 0 ? '1' : '0').append('\n');
        }
        appendStakeConfirmation(sb, chainlength);
        store.savePosState("ancckpt",
                "fold_" + Utils.HEX.encode(beacon.getHash().getBytes()),
                sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void appendStakeConfirmation(StringBuilder sb, long chainlength) {
        if (belowWindowStakeBlock == null || chainlength < BELOW_WINDOW_CONFIRMING_CL) {
            return;
        }
        Block confirming = beads.get(BELOW_WINDOW_CONFIRMING_CL);
        if (confirming == null) {
            confirming = chainBlocks.get((int) BELOW_WINDOW_CONFIRMING_CL);
        }
        sb.append("C|").append(belowWindowStakeBlock.getHash()).append('|')
                .append(BELOW_WINDOW_CONFIRMING_CL).append('|')
                .append(confirming.getHash()).append('\n');
        Transaction tx = belowWindowStakeBlock.getTransactions().get(0);
        sb.append("E|").append(BELOW_WINDOW_CONFIRMING_CL).append('|')
                .append(belowWindowStakeBlock.getHash()).append("|S|")
                .append(Utils.HEX.encode(VALIDATOR_KEY.publicKey())).append('|')
                .append(StakeService.MIN_STAKE).append('|')
                .append(Utils.HEX.encode(fill32(0x3A))).append('|')
                .append(tx.getHash()).append("|0|")
                .append(BELOW_WINDOW_DEPOSIT_CL / SLOTS).append('|')
                .append(confirming.getHash()).append("|0|1\n");
    }

    private static void populateModuleRows(Connection conn, Sha256Hash owner) throws SQLException {
        byte[] ownerBytes = owner.getBytes();
        byte[] zero32 = new byte[32];
        byte[] txHash = fill32(0x31);
        byte[] bondPubkey = fill32(0x32);
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO contractevent (blockhash, collectinghash, contracttokenid,"
                        + " targetcoinvalue, targettokenid, beneficiaryaddress, confirmed,"
                        + " spent, spenderblockhash) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, ownerBytes);
            ps.setBytes(2, zero32);
            ps.setString(3, "ctok1");
            ps.setBytes(4, new byte[] {1, 2, 3});
            ps.setString(5, "ttok1");
            ps.setString(6, "beneficiary1");
            ps.setBoolean(7, false);
            ps.setBoolean(8, false);
            ps.setBytes(9, null);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO contracteventcancel (blockhash, eventblockhash, confirmed, spent,"
                        + " spenderblockhash, time) VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, ownerBytes);
            ps.setBytes(2, fill32(0x33));
            ps.setBoolean(3, false);
            ps.setBoolean(4, false);
            ps.setBytes(5, null);
            ps.setLong(6, 7L);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO contractresult (blockhash, contracttokenid, contractresult,"
                        + " prevblockhash, confirmed, spent, spenderblockhash, rewardchainlength,"
                        + " chainlength, inserttime) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, ownerBytes);
            ps.setString(2, "ctok1");
            ps.setBytes(3, fill32(0x34));
            ps.setBytes(4, ownerBytes);
            ps.setBoolean(5, false);
            ps.setBoolean(6, false);
            ps.setBytes(7, null);
            ps.setLong(8, 16L);
            ps.setLong(9, 16L);
            ps.setLong(10, 7L);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO evm_receipt (blockhash, contracttokenid, receipt, inserttime)"
                        + " VALUES (?, ?, ?, ?)")) {
            ps.setBytes(1, ownerBytes);
            ps.setString(2, "evm-token");
            ps.setBytes(3, fill32(0x35));
            ps.setLong(4, 7L);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO orderresult (blockhash, orderresult, prevblockhash, confirmed,"
                        + " spent, spenderblockhash, rewardchainlength, chainlength, inserttime)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, ownerBytes);
            ps.setBytes(2, fill32(0x36));
            ps.setBytes(3, ownerBytes);
            ps.setBoolean(4, false);
            ps.setBoolean(5, false);
            ps.setBytes(6, null);
            ps.setLong(7, 16L);
            ps.setLong(8, 16L);
            ps.setLong(9, 7L);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO security_snapshot (actionid, tokenid, recordchainlength, blockhash,"
                        + " holdercount, totalamount, merkleroot, registrarsignature, createdtime)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, "sec-action-1");
            ps.setString(2, "ttok1");
            ps.setLong(3, 16L);
            ps.setBytes(4, ownerBytes);
            ps.setLong(5, 1L);
            ps.setBytes(6, fill32(0x37));
            ps.setString(7, "root1");
            ps.setString(8, "sig1");
            ps.setLong(9, 7L);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO security_entitlement (actionid, addresshash, address, amount,"
                        + " proof, claimed, claimblockhash, claimtxhash)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, "sec-action-1");
            ps.setString(2, "addr-hash-1");
            ps.setString(3, "addr1");
            ps.setBytes(4, fill32(0x38));
            ps.setString(5, "proof1");
            ps.setBoolean(6, false);
            ps.setBytes(7, null);
            ps.setBytes(8, null);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO orders (blockhash, collectinghash, offercoinvalue, offertokenid,"
                        + " targetcoinvalue, targettokenid, side, beneficiaryaddress,"
                        + " beneficiarypubkey, validToTime, validFromTime, orderbasetoken,"
                        + " tokendecimals, price, confirmed, spent, spenderblockhash)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, ownerBytes);
            ps.setBytes(2, zero32);
            ps.setLong(3, 1000L);
            ps.setString(4, "ctok1");
            ps.setLong(5, 2000L);
            ps.setString(6, "ttok1");
            ps.setString(7, "BUY");
            ps.setString(8, "beneficiary1");
            ps.setBytes(9, fill32(0x39));
            ps.setLong(10, 2000L);
            ps.setLong(11, 1L);
            ps.setString(12, "ttok1");
            ps.setInt(13, 8);
            ps.setLong(14, 42L);
            ps.setBoolean(15, false);
            ps.setBoolean(16, false);
            ps.setBytes(17, null);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO matching (txhash, tokenid, basetokenid, price, executedQuantity,"
                        + " inserttime, blockhash, chainlength)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, "tx-match-1");
            ps.setString(2, "ttok1");
            ps.setString(3, "ctok1");
            ps.setLong(4, 42L);
            ps.setLong(5, 7L);
            ps.setLong(6, 7L);
            ps.setBytes(7, ownerBytes);
            ps.setLong(8, 16L);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO userdata (blockhash, dataclassname, data, pubKey, blocktype)"
                        + " VALUES (?, ?, ?, ?, ?)")) {
            ps.setBytes(1, ownerBytes);
            ps.setString(2, "UserData");
            ps.setBytes(3, fill32(0x40));
            ps.setString(4, "user-pubkey");
            ps.setLong(5, 1L);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO stake_bonds (blockhash, txhash, outputindex, pubkey, amount,"
                        + " activated_epoch, burned_at, burned_by)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, ownerBytes);
            ps.setBytes(2, txHash);
            ps.setLong(3, 0L);
            ps.setBytes(4, bondPubkey);
            ps.setLong(5, 1000L);
            ps.setLong(6, 0L);
            ps.setObject(7, null);
            ps.setBytes(8, null);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO stake_bond_burns (blockhash, txhash, outputindex, burned_by,"
                        + " burned_at) VALUES (?, ?, ?, ?, ?)")) {
            ps.setBytes(1, ownerBytes);
            ps.setBytes(2, txHash);
            ps.setLong(3, 0L);
            ps.setBytes(4, ownerBytes);
            ps.setLong(5, 16L);
            ps.executeUpdate();
        }
        insertPosState(conn, "ordersettle", owner.toString(),
                "settled-1".getBytes(StandardCharsets.UTF_8));
        // The bridge module is intentionally left with zero Include leaves
        // (anchor/vault empty, no bridge_confirm rows) so computation/serving/
        // sync/import exercise the canonical zero-leaf module rule.
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO tokens (blockhash, confirmed, tokenid, tokenindex, amount,"
                        + " tokenname, description, domainname, signnumber, tokentype,"
                        + " tokenstop, prevblockhash, spent, spenderblockhash, tokenkeyvalues,"
                        + " revoked, language, classification, domainpredblockhash, decimals)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, ownerBytes);
            ps.setBoolean(2, true);
            ps.setString(3, "ttok1");
            ps.setLong(4, 0L);
            ps.setBytes(5, fill32(0x53));
            ps.setString(6, "token1");
            ps.setString(7, "desc");
            ps.setString(8, "domain");
            ps.setLong(9, 1L);
            ps.setInt(10, 1);
            ps.setBoolean(11, false);
            ps.setBytes(12, null);
            ps.setBoolean(13, false);
            ps.setBytes(14, null);
            ps.setBytes(15, null);
            ps.setBoolean(16, false);
            ps.setString(17, "en");
            ps.setString(18, "credit");
            ps.setString(19, "");
            ps.setInt(20, 8);
            ps.executeUpdate();
        }
    }

    private static void insertPosState(Connection conn, String service, String key,
            byte[] value) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO pos_state (service, key, value, service_key_md5)"
                        + " VALUES (?, ?, ?, ?)")) {
            ps.setString(1, service);
            ps.setString(2, key);
            ps.setBytes(3, value);
            ps.setObject(4, UUID.nameUUIDFromBytes(
                    (service + "\0" + key).getBytes(StandardCharsets.UTF_8)));
            ps.executeUpdate();
        }
    }

    /** Inserts one confirmed, unspent output owned by the checkpoint block. */
    private static void insertSourceOutput(Connection conn, Sha256Hash owner)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO outputs (blockhash, hash, outputindex, coinvalue, scriptbytes,"
                        + " toaddress, addresstargetable, coinbase, tokenid, fromaddress,"
                        + " memo, minimumsign, time, spent, spenderblockhash, confirmed,"
                        + " spendpending) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                        + " ?, ?)")) {
            ps.setBytes(1, owner.getBytes());
            ps.setBytes(2, fill32(0x51));
            ps.setLong(3, 0L);
            ps.setBytes(4, fill32(0x52));
            ps.setBytes(5, new byte[] {2});
            ps.setString(6, "output-addr");
            ps.setNull(7, Types.BIGINT);
            ps.setBoolean(8, false);
            ps.setString(9, "ttok1");
            ps.setString(10, null);
            ps.setString(11, null);
            ps.setLong(12, 1L);
            ps.setLong(13, 7L);
            ps.setBoolean(14, false);
            ps.setBytes(15, null);
            ps.setBoolean(16, true);
            ps.setBoolean(17, false);
            ps.executeUpdate();
        }
    }

    /** Sentinel live rows that a successful import must replace/remove. */
    private void insertTargetSentinels() throws SQLException {
        try (PreparedStatement ps = connTgt.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash,"
                        + " blocktype, chainlength, chainlengthlastupdate, confirmed, solid,"
                        + " inserttime, confirmingbeacon, slot)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, fill32(0xE1));
            ps.setLong(2, 5L);
            ps.setBytes(3, new byte[0]);
            ps.setBytes(4, fill32(0xE0));
            ps.setBytes(5, fill32(0xDF));
            ps.setString(6, "BLOCKTYPE_BEACON");
            ps.setLong(7, 5L);
            ps.setLong(8, 0L);
            ps.setBoolean(9, true);
            ps.setLong(10, 0L);
            ps.setLong(11, 0L);
            ps.setBytes(12, null);
            ps.setLong(13, 5L);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = connTgt.prepareStatement(
                "INSERT INTO outputs (blockhash, hash, outputindex, coinvalue, scriptbytes,"
                        + " toaddress, addresstargetable, coinbase, tokenid, fromaddress,"
                        + " memo, minimumsign, time, spent, spenderblockhash, confirmed,"
                        + " spendpending) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                        + " ?, ?)")) {
            ps.setBytes(1, fill32(0xE3));
            ps.setBytes(2, fill32(0xE2));
            ps.setLong(3, 0L);
            ps.setBytes(4, new byte[] {1});
            ps.setBytes(5, new byte[] {2});
            ps.setString(6, "stale");
            ps.setNull(7, Types.BIGINT);
            ps.setBoolean(8, false);
            ps.setString(9, "stale");
            ps.setString(10, null);
            ps.setString(11, null);
            ps.setLong(12, 1L);
            ps.setNull(13, Types.BIGINT);
            ps.setBoolean(14, false);
            ps.setBytes(15, null);
            ps.setBoolean(16, true);
            ps.setBoolean(17, false);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = connTgt.prepareStatement(
                "INSERT INTO orders (blockhash, collectinghash, offercoinvalue, offertokenid,"
                        + " targetcoinvalue, targettokenid, side, beneficiaryaddress,"
                        + " beneficiarypubkey, validToTime, validFromTime, orderbasetoken,"
                        + " tokendecimals, price, confirmed, spent, spenderblockhash)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, fill32(0xE4));
            ps.setBytes(2, new byte[32]);
            ps.setLong(3, 1L);
            ps.setString(4, "stale");
            ps.setLong(5, 1L);
            ps.setString(6, "stale");
            ps.setString(7, "BUY");
            ps.setString(8, "stale");
            ps.setBytes(9, null);
            ps.setLong(10, 1L);
            ps.setLong(11, 1L);
            ps.setString(12, "stale");
            ps.setInt(13, 8);
            ps.setLong(14, 1L);
            ps.setBoolean(15, true);
            ps.setBoolean(16, false);
            ps.setBytes(17, null);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = connTgt.prepareStatement(
                "INSERT INTO contractevent (blockhash, collectinghash, contracttokenid,"
                        + " targetcoinvalue, targettokenid, beneficiaryaddress, confirmed,"
                        + " spent, spenderblockhash) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, fill32(0xE6));
            ps.setBytes(2, new byte[32]);
            ps.setString(3, "stale");
            ps.setBytes(4, new byte[] {1});
            ps.setString(5, "stale");
            ps.setString(6, "stale");
            ps.setBoolean(7, true);
            ps.setBoolean(8, false);
            ps.setBytes(9, null);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = connTgt.prepareStatement(
                "INSERT INTO userdata (blockhash, dataclassname, data, pubKey, blocktype)"
                        + " VALUES (?, ?, ?, ?, ?)")) {
            ps.setBytes(1, fill32(0xE8));
            ps.setString(2, "Stale");
            ps.setBytes(3, new byte[] {9});
            ps.setString(4, "stale-pub");
            ps.setLong(5, 1L);
            ps.executeUpdate();
        }
        insertPosState(connTgt, "ordersettle", "stale-key", new byte[] {9});
        insertPosState(connTgt, "pos", "stale-pos", new byte[] {10});
        try (PreparedStatement ps = connTgt.prepareStatement(
                "INSERT INTO anchor (blockhash, chainid, eventid, l1rewardheadhash, l1height)"
                        + " VALUES (?, ?, ?, ?, ?)")) {
            ps.setString(1, "stale-anchor");
            ps.setString(2, "stale-chain");
            ps.setString(3, "stale-event");
            ps.setString(4, "stale-head");
            ps.setLong(5, 1L);
            ps.executeUpdate();
        }
    }

    private static boolean exists(Connection conn, String table, String column, byte[] value)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM \"" + table + "\" WHERE \"" + column + "\" = ? LIMIT 1")) {
            ps.setBytes(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private Map<String, Integer> tableCounts(List<String> tables) throws SQLException {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String table : tables) {
            try (Statement st = connTgt.createStatement();
                    ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM \"" + table + "\"")) {
                rs.next();
                counts.put(table, rs.getInt(1));
            }
        }
        return counts;
    }

    private int countPosStateService(String service) throws SQLException {
        try (PreparedStatement ps = connTgt.prepareStatement(
                "SELECT COUNT(*) FROM pos_state WHERE service = ?")) {
            ps.setString(1, service);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /**
     * Verifies that live target rows (manifest key + included columns) exactly
     * equal the source rows that produced leaves at checkpoint C.
     */
    private void assertTableDomainsMatchSource(List<String> tables) throws Exception {
        Map<String, Map<String, byte[]>> leavesByDomain = new HashMap<>();
        for (List<StateTree.Leaf> moduleLeaves : sourceResult.moduleLeaves().values()) {
            for (StateTree.Leaf leaf : moduleLeaves) {
                SnapshotServingSource.KeyMaterialParts parts =
                        SnapshotServingSource.splitKeyMaterial(leaf.keyMaterial());
                leavesByDomain.computeIfAbsent(parts.domainTag(), k -> new HashMap<>())
                        .put(hex(parts.keyBytes()), leaf.valueBytes().clone());
            }
        }
        PostgreSQLSnapshotStateRowSource sourceRows =
                new PostgreSQLSnapshotStateRowSource(connSrc);
        PostgreSQLSnapshotStateRowSource targetRows =
                new PostgreSQLSnapshotStateRowSource(connTgt);
        for (String table : tables) {
            CoverageEntry entry = tableEntry(table);
            SnapshotStateRowSource.TableSnapshot src =
                    sourceRows.readTable(table, SnapshotStateRowSource.RowFilter.none());
            SnapshotStateRowSource.TableSnapshot tgt =
                    targetRows.readTable(table, SnapshotStateRowSource.RowFilter.none());
            assertTrue(src.present, "source table absent: " + table);
            assertTrue(tgt.present, "target table absent: " + table);
            Map<String, byte[]> expectedLeaves = leavesByDomain.getOrDefault(table, Map.of());
            List<String> expected = new ArrayList<>();
            for (SnapshotStateRowSource.Row row : src.rows) {
                String descriptor = rowDescriptor(src, entry, row);
                String keyHex = descriptor.substring(0, descriptor.indexOf(':'));
                byte[] valueBytes = unhex(descriptor.substring(descriptor.indexOf(':') + 1));
                byte[] leafValue = expectedLeaves.get(keyHex);
                if (leafValue != null && Arrays.equals(leafValue, valueBytes)) {
                    expected.add(descriptor);
                }
            }
            List<String> actual = new ArrayList<>();
            for (SnapshotStateRowSource.Row row : tgt.rows) {
                actual.add(rowDescriptor(tgt, entry, row));
            }
            expected.sort(String::compareTo);
            actual.sort(String::compareTo);
            assertEquals(expected, actual, "live rows mismatch for table " + table);
            assertFalse(actual.isEmpty(), "expected imported rows for table " + table);
        }
    }

    private static CoverageEntry tableEntry(String table) {
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_TABLE && e.name().equals(table)) {
                return e;
            }
        }
        throw new IllegalArgumentException("no coverage entry for table " + table);
    }

    private static String rowDescriptor(SnapshotStateRowSource.TableSnapshot snap,
            CoverageEntry entry, SnapshotStateRowSource.Row row) {
        boolean rowHash = entry.keyEncoding().toUpperCase().contains("ROW_HASH");
        byte[] value = StateRows.encodeValue(snap.includedColumns, row.includedValues);
        byte[] key = rowHash
                ? StateRows.rowHash(snap.includedColumns, row.includedValues)
                : StateRows.encodeKey(snap.keyColumns, row.keyValues);
        return hex(key) + ":" + hex(value);
    }

    /** Decodes the canonical nullable BYTEA value framing of a pos_state leaf. */
    private static byte[] decodePositionalValue(byte[] leafValue) {
        StateCodec.Reader reader = new StateCodec.Reader(leafValue);
        int tag = reader.u8();
        if (tag == 0) {
            return null;
        }
        assertEquals(1, tag, "non-canonical nullable tag");
        byte[] value = reader.bytes();
        reader.requireFinished();
        return value;
    }

    /** Exact DDL for the module Include tables a bare core store does not create. */
    private static void ensureIncludeTableSchemas(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            for (CoverageEntry e : CoverageEntries.allEntries()) {
                if (e.kind() != CoverageEntry.KIND_TABLE
                        || (e.classCode() != CoverageEntry.CLASS_INCLUDE
                                && e.classCode() != CoverageEntry.CLASS_MIXED)) {
                    continue;
                }
                if (tableExists(conn, e.name())) {
                    continue;
                }
                String ddl = missingIncludeTableDdl(e.name());
                if (ddl != null) {
                    st.execute(ddl);
                    continue;
                }
                Set<String> columns = new LinkedHashSet<>();
                columns.addAll(e.keyColumns());
                columns.addAll(e.includedColumns());
                StringBuilder sql = new StringBuilder("CREATE TABLE \"")
                        .append(e.name()).append("\" (");
                boolean first = true;
                for (String col : columns) {
                    if (!first) {
                        sql.append(", ");
                    }
                    first = false;
                    sql.append('"').append(col.toLowerCase()).append("\" TEXT");
                }
                sql.append(')');
                st.execute(sql.toString());
            }
        }
    }

    private static String missingIncludeTableDdl(String table) {
        return switch (table) {
            case "contractevent" -> "CREATE TABLE contractevent ("
                    + " blockhash BYTEA NOT NULL,"
                    + " collectinghash BYTEA NOT NULL,"
                    + " contracttokenid TEXT NOT NULL,"
                    + " targetcoinvalue BYTEA,"
                    + " targettokenid TEXT,"
                    + " beneficiaryaddress varchar(255) NOT NULL,"
                    + " confirmed boolean NOT NULL,"
                    + " spent boolean NOT NULL,"
                    + " spenderblockhash BYTEA,"
                    + " CONSTRAINT contractevent_pk PRIMARY KEY (blockhash, collectinghash))";
            case "contracteventcancel" -> "CREATE TABLE contracteventcancel ("
                    + " blockhash BYTEA NOT NULL,"
                    + " eventblockhash BYTEA NOT NULL,"
                    + " confirmed boolean NOT NULL,"
                    + " spent boolean NOT NULL,"
                    + " spenderblockhash BYTEA,"
                    + " time bigint NOT NULL,"
                    + " PRIMARY KEY (blockhash))";
            case "contractresult" -> "CREATE TABLE contractresult ("
                    + " blockhash BYTEA NOT NULL,"
                    + " contracttokenid TEXT NOT NULL,"
                    + " contractresult BYTEA NOT NULL,"
                    + " prevblockhash BYTEA NOT NULL,"
                    + " confirmed boolean NOT NULL,"
                    + " spent boolean NOT NULL,"
                    + " spenderblockhash BYTEA,"
                    + " rewardchainlength bigint NOT NULL,"
                    + " chainlength bigint NOT NULL,"
                    + " inserttime bigint NOT NULL,"
                    + " PRIMARY KEY (blockhash))";
            case "evm_receipt" -> "CREATE TABLE evm_receipt ("
                    + " blockhash BYTEA NOT NULL,"
                    + " contracttokenid TEXT NOT NULL,"
                    + " receipt BYTEA NOT NULL,"
                    + " inserttime bigint NOT NULL,"
                    + " PRIMARY KEY (blockhash))";
            case "orderresult" -> "CREATE TABLE orderresult ("
                    + " blockhash BYTEA NOT NULL,"
                    + " orderresult BYTEA NOT NULL,"
                    + " prevblockhash BYTEA NOT NULL,"
                    + " confirmed boolean NOT NULL,"
                    + " spent boolean NOT NULL,"
                    + " spenderblockhash BYTEA,"
                    + " rewardchainlength bigint NOT NULL,"
                    + " chainlength bigint NOT NULL,"
                    + " inserttime bigint NOT NULL,"
                    + " PRIMARY KEY (blockhash))";
            case "security_snapshot" -> "CREATE TABLE security_snapshot ("
                    + " actionid TEXT PRIMARY KEY,"
                    + " tokenid TEXT NOT NULL,"
                    + " recordchainlength BIGINT NOT NULL,"
                    + " blockhash BYTEA,"
                    + " holdercount BIGINT NOT NULL,"
                    + " totalamount BYTEA NOT NULL,"
                    + " merkleroot TEXT NOT NULL,"
                    + " registrarsignature TEXT,"
                    + " createdtime BIGINT NOT NULL)";
            case "security_entitlement" -> "CREATE TABLE security_entitlement ("
                    + " actionid TEXT NOT NULL,"
                    + " addresshash TEXT NOT NULL,"
                    + " address TEXT,"
                    + " amount BYTEA NOT NULL,"
                    + " proof TEXT,"
                    + " claimed boolean NOT NULL DEFAULT false,"
                    + " claimblockhash BYTEA,"
                    + " claimtxhash BYTEA,"
                    + " PRIMARY KEY (actionid, addresshash))";
            default -> null;
        };
    }

    private static boolean tableExists(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(
                        "SELECT to_regclass('" + table + "') IS NOT NULL")) {
            return rs.next() && rs.getBoolean(1);
        }
    }
}
