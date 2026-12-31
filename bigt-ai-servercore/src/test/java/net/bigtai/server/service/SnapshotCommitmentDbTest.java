package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.store.LocalFloorService;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.store.PostgreSQLSnapshotImportStore;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.SnapshotComputation;

/**
 * End-to-end real-PostgreSQL coverage of the production snapshot commitment
 * provider ({@link SnapshotCommitmentService#computePostgreSqlSnapshotCommitment})
 * and the default {@link SnapshotCommitmentService} selector/proposal paths.
 *
 * <p>The fixture builds a real contiguous reward chain (genesis + 24 signed
 * epoch-boundary beacons with retained {@code blocks.slot} and {@code txreward}
 * rows), seeds one active validator and durable ancestry-checkpoint folds at
 * the checkpoints used by the selector. It runs against two independent scratch
 * PostgreSQL databases so parity across stores is real, not mocked.</p>
 *
 * <p>DB-optional: skipped cleanly when no local PostgreSQL is reachable.</p>
 */
class SnapshotCommitmentDbTest {

    private static final String DB_A = "bigtangle_snapshot_commitment_it_a";
    private static final String DB_B = "bigtangle_snapshot_commitment_it_b";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final long SLOTS = 8L;
    private static final int CHAIN_BEACONS = 24;

    private Connection connA;
    private Connection connB;
    private PostgreSQLFullBlockStore storeA;
    private PostgreSQLFullBlockStore storeB;
    private NetworkParameters params;
    private Block genesis;
    private byte[] validatorPubkey;
    private List<Block> chainBlocks;
    private final Map<Long, Block> beads = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            for (String db : List.of(DB_A, DB_B)) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            maintenance.close();
        }
        try {
            connA = DriverManager.getConnection(base + DB_A, USER, PASSWORD);
            connB = DriverManager.getConnection(base + DB_B, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open snapshot commitment scratch databases: " + e.getMessage());
        }
        params = configuredParams();
        storeA = new PostgreSQLFullBlockStore(params, connA);
        storeB = new PostgreSQLFullBlockStore(params, connB);
        storeA.create();
        storeB.create();
        ensureIncludeTableSchemas(connA);
        ensureIncludeTableSchemas(connB);
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 7);
        PQSignatureProvider.KeyPair validatorKey = new BcPQSignatureProvider()
                .generateKeyPair(PQConstants.ALG_ML_DSA_87, seed);
        validatorPubkey = validatorKey.publicKey();
        chainBlocks = buildBlocks();
        persistChain(storeA);
        persistChain(storeB);
    }

    @AfterEach
    void tearDown() {
        if (storeA != null) {
            storeA.close();
        }
        if (storeB != null) {
            storeB.close();
        }
    }

    @Test
    void realPostgresProviderParitySelectorProposalAndDefer() throws Exception {
        Block checkpoint = beads.get(16L);
        long checkpointChainlength = 16L;
        long checkpointSlot = 16L;
        long checkpointEpoch = 2L;
        byte[] genesisHash = genesis.getHash().getBytes();

        // 1. Production provider path, twice on the same store and once on an
        // independent store: deterministic, nonzero 32-byte commitment.
        byte[] directA1 = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpoint.getHash(), checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        byte[] directA2 = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpoint.getHash(), checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        byte[] directB = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeB, params, checkpoint.getHash(), checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        assertNotNull(directA1);
        assertEquals(32, directA1.length);
        assertFalse(allZero(directA1), "provider must return a nonzero 32-byte commitment");
        assertArrayEquals(directA1, directA2, "same checkpoint must be deterministic");
        assertArrayEquals(directA1, directB, "independent PostgreSQL stores must agree");

        // 2. Independent SnapshotComputation result for the same checkpoint C.
        SnapshotComputation.Result independentA = SnapshotComputation.compute(storeA, params,
                checkpoint.getHash(), 0L, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        SnapshotComputation.Result independentB = SnapshotComputation.compute(storeB, params,
                checkpoint.getHash(), 0L, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        byte[] independentCommitment =
                independentA.body().body().snapshotCommitment();
        assertArrayEquals(independentCommitment, directA1,
                "provider must equal independent SnapshotComputation for C");
        assertArrayEquals(independentCommitment,
                independentB.body().body().snapshotCommitment(),
                "independent computations on two stores must agree");

        // 3. Default service selector paths (default PostgreSQL provider and
        // default ancestry selector) converge on the same committed checkpoint C.
        Block storedBeacon = beads.get(24L); // epoch 3, fold says epoch 2 finalized
        Sha256Hash expected = Sha256Hash.wrap(directA1);
        SnapshotCommitmentService storedService = new SnapshotCommitmentService();
        Sha256Hash stored = storedService.expectedCommitmentForStored(storeA, params,
                storedBeacon.getHash(), 24L, 24L);
        assertEquals(expected, stored, "stored selector path must select C and match");

        Block candidateParent = beads.get(24L);
        SnapshotCommitmentService candidateService = new SnapshotCommitmentService();
        Sha256Hash candidate = candidateService.expectedCommitmentForCandidate(storeA, params,
                24L, 25L, candidateParent.getHash());
        assertEquals(expected, candidate, "candidate selector path must match stored path");

        // Proposal assignment for the same circumstances yields the same value.
        net.bigtai.core.SlotData slotData =
                new net.bigtai.core.SlotData(24L, 3L, 0L, candidateParent.getHash());
        SnapshotCommitmentService proposalService = new SnapshotCommitmentService();
        assertTrue(proposalService.assignProposalCommitment(slotData, storeA, params, 24L, 25L,
                candidateParent.getHash()), "configured boundary proposal must be assigned");
        assertEquals(expected, slotData.getSnapshotCommitment(),
                "proposal commitment must equal stored/candidate/provider value");

        // 4. Negative: a different checkpoint (b17, one block past C) yields a
        // different nonzero deterministic commitment, equal to its independent
        // computation.
        Block otherCheckpoint = beads.get(17L);
        byte[] other = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(storeA,
                params, otherCheckpoint.getHash(), 17L, 17L, 2L);
        SnapshotComputation.Result otherIndependent = SnapshotComputation.compute(storeA, params,
                otherCheckpoint.getHash(), 0L, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        assertArrayEquals(otherIndependent.body().body().snapshotCommitment(), other);
        assertFalse(allZero(other));
        assertFalse(Arrays.equals(directA1, other),
                "a different checkpoint state must commit to a different value");

        // 5. Negative: required state missing -> deterministic TransientCheckException
        // (defer), never a fabricated zero/nonzero commitment.
        Sha256Hash unknown = Sha256Hash.of("not-a-stored-checkpoint".getBytes(
                StandardCharsets.UTF_8));
        assertThrows(TransientCheckException.class,
                () -> SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(storeA,
                        params, unknown, 8L, 8L, 1L),
                "missing checkpoint state must defer deterministically");

        // 6. Local floor production path also computes and advances on the same
        // real PostgreSQL state, committing the independent state root.
        LocalFloorService floorService = new LocalFloorService(storeB,
                List.<net.bigtai.store.SnapshotImportStore>of(
                        new PostgreSQLSnapshotImportStore(storeB)));
        SnapshotFloor floor = floorService.computeAndAdvance(storeB, params,
                checkpoint.getHash(), 0L, genesisHash);
        assertNotNull(floor);
        assertEquals(16L, floor.checkpointChainlength);
        assertArrayEquals(checkpoint.getHash().getBytes(), floor.checkpointHash);
        assertArrayEquals(independentB.body().body().stateRoot(), floor.stateRoot,
                "local floor advance must persist the independent state root");
        assertArrayEquals(new byte[32], floor.snapshotCommitment,
                "a local floor carries the zero snapshot commitment");
    }

    /**
     * Provider parity, determinism, Include sensitivity and local/side-branch
     * invariance against populated production-like module tables created with
     * the exact L1 store DDL (contract/EVM/order/security/userdata/staking).
     */
    @Test
    void missedSlotLogicalEpochClaimIsRefusedWithoutAWitness() throws Exception {
        // Block 23 sits below the epoch-3 chainlength boundary (24), but this
        // chain reaches chainlength 24, so block 23 is not that boundary. An
        // unproven one-epoch-forward claim must defer instead of being
        // accepted on a vacuous self-comparison.
        Block checkpoint = beads.get(23L);
        byte[] genesisHash = genesis.getHash().getBytes();
        assertThrows(TransientCheckException.class, () -> SnapshotComputation.compute(storeA,
                params, checkpoint.getHash(), 0L, genesisHash,
                SnapshotFloor.FLOOR_SOURCE_LOCAL, 3L));
        assertThrows(TransientCheckException.class,
                () -> SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(storeA,
                        params, checkpoint.getHash(), 23L, 23L, 3L));

        // The exact chainlength boundary (block 16, epoch 2) still computes with
        // the canonical epoch and verifies against its authenticated lookback
        // evidence.
        Block exact = beads.get(16L);
        SnapshotComputation.Result result = SnapshotComputation.compute(storeA, params,
                exact.getHash(), 0L, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL, 2L);
        SnapshotFloor floor = result.floorBundle().floor();
        assertEquals(2L, floor.checkpointEpoch);
        assertEquals(2L, result.floorBundle().terminator().header.epoch);
        assertArrayEquals(result.body().body().snapshotCommitment(),
                SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(storeA, params,
                        exact.getHash(), 16L, 16L, 2L),
                "provider must use the same canonical logical epoch");
        SnapshotFloorVerifier.verify(floor, result.floorBundle().membership(),
                result.floorBundle().membershipImages(), result.floorBundle().anchor(),
                result.floorBundle().terminator(), result.floorBundle().identity(),
                result.highestFinalizedEpoch(), result.finalityComplete(),
                result.floorBundle().lookbackEvidence());
    }

    /**
     * Finding 2 regression: the production local-floor path threads the
     * canonical logical finalized epoch and a reward-ancestry witness into the
     * computation. A finalized checkpoint sitting below its logical epoch's
     * chainlength threshold (epoch-3 boundary at chainlength 24 was skipped)
     * advances with floor/terminator epoch 3 instead of the derived epoch 2,
     * and a direct missed-slot computation without a proving witness defers.
     */
    @Test
    void localFloorMissedSlotProductionPathUsesCanonicalEpochAndWitness() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        String db = "bigtangle_snapshot_missed_slot_it";
        try (Connection maintenance = openOrSkip(base)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        }
        PostgreSQLFullBlockStore store = null;
        try (Connection conn = DriverManager.getConnection(base + db, USER, PASSWORD)) {
            store = new PostgreSQLFullBlockStore(params, conn);
            store.create();
            ensureIncludeTableSchemas(conn);

            Block genesis = UtilGeneseBlock.createGenesis(params);
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
            store.insertReward(genesis.getHash(), Sha256Hash.ZERO_HASH, 0L);
            store.updateRewardConfirmed(genesis.getHash(), true);
            StakeRecord active = new StakeRecord(validatorPubkey, StakeService.MIN_STAKE, null);
            active.setActivatedEpoch(0);
            store.saveStakeDeposit(active);

            // Chain 1..23 then skips chainlength 24 (the epoch-3 boundary) and
            // continues at 25..26. Block 23 is the canonical boundary of
            // logical epoch 3, while chainlength / 8 is only 2.
            Block prev = genesis;
            Block checkpoint = null;
            for (long cl = 1L; cl <= 26L; cl++) {
                if (cl == 24L) {
                    continue;
                }
                Block b = beacon(prev, cl);
                store.put(b);
                store.updateBlockEvaluationChainlength(b.getHash(), cl);
                store.updateBlockEvaluationConfirmed(b.getHash(), true);
                store.insertReward(b.getHash(), prev.getHash(), cl);
                store.updateRewardConfirmed(b.getHash(), true);
                if (cl == 23L) {
                    checkpoint = b;
                    // A durable fold at the checkpoint anchors finality at the
                    // last completed epoch strictly below the missed-slot
                    // logical epoch.
                    saveFold(store, b, cl, 0L, 0L);
                }
                prev = b;
            }
            assertNotNull(checkpoint, "missed-slot checkpoint block 23 must exist");
            Block missedCheckpoint = checkpoint;
            byte[] genesisHash = genesis.getHash().getBytes();

            // The same production computation without a crossing witness must
            // defer instead of writing a chainlength-derived epoch.
            PostgreSQLFullBlockStore liveStore = store;
            LocalFloorService direct = new LocalFloorService(liveStore,
                    List.<net.bigtai.store.SnapshotImportStore>of(
                            new PostgreSQLSnapshotImportStore(liveStore)));
            assertThrows(TransientCheckException.class,
                    () -> direct.computeAndAdvanceWithResult(liveStore, params,
                            missedCheckpoint.getHash(), 0L, genesisHash, 3L, null),
                    "an unproven missed-slot local floor must defer");
            assertNull(new SnapfloorState(store).loadFloor());

            SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
            settings.setLocalFloorAdvanceEnabled(true);
            LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
            hook.configure(settings, params, null, null);

            LocalFloorAdvanceHook.Result result =
                    hook.onFinalizedCheckpoint(3L, missedCheckpoint.getHash(), store);
            assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, result.outcome(),
                    result.reason());
            SnapshotFloor floor = result.floor();
            assertNotNull(floor);
            assertEquals(3L, floor.checkpointEpoch,
                    "floor epoch must be the canonical logical epoch, not chainlength/8");
            assertEquals(23L, floor.checkpointChainlength);
            assertArrayEquals(missedCheckpoint.getHash().getBytes(), floor.checkpointHash);

            SnapshotFloor persisted = new SnapfloorState(store).loadFloor();
            assertNotNull(persisted);
            assertArrayEquals(floor.encode(), persisted.encode());
            byte[] raw = store.getPosState("ancckpt",
                    FloorTerminator.floorKey(missedCheckpoint.getHash().getBytes()));
            FloorTerminator terminator = FloorTerminator.fromBytes(raw);
            assertEquals(3L, terminator.header.epoch);
            assertEquals(23L, terminator.header.chainlength);
        } finally {
            if (store != null) {
                store.close();
            }
        }
    }

    /**
     * Candidate-path missed-slot regression: the default selector derives the
     * reward-ancestry witness chainlength from the stored reward parent's
     * chain state, not the candidate's declared chainlength. The chain skips
     * chainlength 24 (the epoch-3 boundary), so the finalized anchor is block
     * 23 at logical epoch 3 and the candidate's parent block 33 witnesses it.
     */
    @Test
    void candidateCommitmentOnMissedSlotAncestryUsesActualRewardParentChainlength()
            throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        String db = "bigtangle_snapshot_missed_slot_candidate_it";
        try (Connection maintenance = openOrSkip(base)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        }
        PostgreSQLFullBlockStore store = null;
        try (Connection conn = DriverManager.getConnection(base + db, USER, PASSWORD)) {
            store = new PostgreSQLFullBlockStore(params, conn);
            store.create();
            ensureIncludeTableSchemas(conn);

            Block genesis = UtilGeneseBlock.createGenesis(params);
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
            store.insertReward(genesis.getHash(), Sha256Hash.ZERO_HASH, 0L);
            store.updateRewardConfirmed(genesis.getHash(), true);
            StakeRecord active = new StakeRecord(validatorPubkey, StakeService.MIN_STAKE, null);
            active.setActivatedEpoch(0);
            store.saveStakeDeposit(active);

            Block prev = genesis;
            Block checkpoint = null;
            Block rewardParent = null;
            for (long cl = 1L; cl <= 33L; cl++) {
                if (cl == 24L) {
                    continue;
                }
                Block b = beacon(prev, cl);
                store.put(b);
                store.updateBlockEvaluationChainlength(b.getHash(), cl);
                store.updateBlockEvaluationConfirmed(b.getHash(), true);
                store.insertReward(b.getHash(), prev.getHash(), cl);
                store.updateRewardConfirmed(b.getHash(), true);
                if (cl == 23L) {
                    checkpoint = b;
                    // The historical fold at block 23 records no finalized
                    // epoch above the shared floor yet (the state at that
                    // chain position).
                    saveFold(store, b, cl, 0L, 0L);
                }
                if (cl == 33L) {
                    rewardParent = b;
                    // By chainlength 33 the missed-slot boundary block 23 is
                    // finalized as logical epoch 3; the selection scan from
                    // the candidate parent sees this durable fold.
                    saveFold(store, b, cl, 3L, 3L);
                }
                prev = b;
            }
            assertNotNull(checkpoint, "missed-slot checkpoint block 23 must exist");
            assertNotNull(rewardParent, "reward parent block 33 must exist");
            Block missedCheckpoint = checkpoint;
            Block candidateParent = rewardParent;
            byte[] genesisHash = genesis.getHash().getBytes();

            // Candidate at declared chainlength 34 (epoch 4, validated
            // epoch-start slot 32) selects the latest finalized epoch <= 3:
            // the missed-slot boundary block 23 at logical epoch 3. Its
            // witness chainlength must be the reward parent's actual chain
            // state (33), not the candidate's declared 34.
            SnapshotCommitmentService candidateService = new SnapshotCommitmentService(
                    (s, p, cp, cl, slot, epoch, witness) ->
                            SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(s, p,
                                    cp, cl, slot, epoch, witness),
                    SnapshotCommitmentService.defaultSelector(
                            SnapshotCommitmentService.defaultAncestryProvider()));
            Sha256Hash commitment = candidateService.expectedCommitmentForCandidate(store,
                    params, 32L, 34L, candidateParent.getHash());
            assertFalse(Sha256Hash.ZERO_HASH.equals(commitment),
                    "a proven missed-slot candidate must commit a nonzero snapshot");

            SnapshotSelector.Witness witness =
                    new SnapshotSelector.Witness(candidateParent.getHash().getBytes(), 33L);
            SnapshotComputation.Result independent = SnapshotComputation.compute(store, params,
                    missedCheckpoint.getHash(), 0L, genesisHash,
                    SnapshotFloor.FLOOR_SOURCE_LOCAL, 3L, witness);
            assertEquals(3L, independent.collected().checkpoint().epoch());
            assertArrayEquals(independent.body().body().snapshotCommitment(),
                    commitment.getBytes(),
                    "candidate selector must match the real SnapshotComputation at the missed "
                            + "boundary");
        } finally {
            if (store != null) {
                store.close();
            }
        }
    }

    @Test
    void realPostgresPopulatedModuleTablesProviderParityAndInvariance() throws Exception {
        Block checkpoint = beads.get(16L);
        long checkpointChainlength = 16L;
        long checkpointSlot = 16L;
        long checkpointEpoch = 2L;
        Sha256Hash checkpointHash = checkpoint.getHash();
        byte[] genesisHash = genesis.getHash().getBytes();
        Sha256Hash sideBranchHash = Sha256Hash.of(
                "snapshot-side-branch-row".getBytes(StandardCharsets.UTF_8));

        // Representative populated real Include tables on both independent stores.
        populateModuleRows(connA, checkpointHash);
        populateModuleRows(connB, checkpointHash);

        // Store A carries extra node-local, excluded-column and unconfirmed
        // side-branch residue that must never enter the state-at-C commitment.
        insertLocalAndSideBranchResidue(connA, checkpointHash, sideBranchHash);
        setExcludedMutableColumns(connA, true);
        setExcludedMutableColumns(connB, false);

        byte[] providerA1 = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        byte[] providerA2 = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        byte[] providerB = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeB, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        assertNotNull(providerA1);
        assertEquals(32, providerA1.length);
        assertFalse(allZero(providerA1), "populated module state must commit nonzero");
        assertArrayEquals(providerA1, providerA2, "provider must be deterministic");
        assertArrayEquals(providerA1, providerB,
                "node-local/excluded/side-branch residue must not change the commitment");

        SnapshotComputation.Result independentA = SnapshotComputation.compute(storeA, params,
                checkpointHash, 0L, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        SnapshotComputation.Result independentB = SnapshotComputation.compute(storeB, params,
                checkpointHash, 0L, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        byte[] independentCommitment = independentA.body().body().snapshotCommitment();
        assertArrayEquals(independentCommitment, providerA1,
                "provider must equal independent SnapshotComputation on store A");
        assertArrayEquals(independentA.body().body().stateRoot(),
                independentB.body().body().stateRoot(),
                "populated module state root must agree across independent stores");
        assertArrayEquals(independentCommitment,
                independentB.body().body().snapshotCommitment(),
                "independent computations must agree across populated stores");

        // Prove the populated representative Include tables were actually read
        // and included, and that node-local tables were not.
        Map<String, Long> countsA = independentA.collected().rowCounts();
        Map<String, Long> countsB = independentB.collected().rowCounts();
        assertEquals(countsA, countsB, "local residue must not change included row counts");
        for (String table : List.of("contractevent", "contracteventcancel", "contractresult",
                "evm_receipt", "orderresult", "orders", "matching", "userdata", "stake_bonds",
                "stake_bond_burns", "security_snapshot", "security_entitlement")) {
            assertTrue(countsA.getOrDefault(table, 0L) >= 1L,
                    "populated Include table " + table + " row was not included: " + countsA);
        }
        assertTrue(countsA.getOrDefault("pos_state:ordersettle", 0L) >= 1L,
                "canonical mutable pos_state Include row was not included: " + countsA);
        assertFalse(countsA.containsKey("transactionstatus"),
                "node-local transactionstatus must not be collected");
        assertFalse(countsA.containsKey("pos_state:duty"),
                "node-local duty pos_state row must not be collected");

        // Default service selector/proposal path sees the same populated state.
        SnapshotCommitmentService storedService = new SnapshotCommitmentService();
        Sha256Hash stored = storedService.expectedCommitmentForStored(storeA, params,
                beads.get(24L).getHash(), 24L, 24L);
        assertEquals(Sha256Hash.wrap(providerA1), stored,
                "stored selector path must match populated module commitment");

        // Changing an Include row changes the commitment and keeps independent
        // computation parity; the untouched store B keeps the baseline value.
        byte[] originalTarget = new byte[] {1, 2, 3};
        byte[] changedTarget = new byte[] {9, 8, 7, 6};
        updateContractEventTarget(connA, checkpointHash, changedTarget);
        byte[] changedProvider = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        SnapshotComputation.Result changedIndependent = SnapshotComputation.compute(storeA, params,
                checkpointHash, 0L, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        assertFalse(Arrays.equals(providerA1, changedProvider),
                "changing an Include row must change the commitment");
        assertArrayEquals(changedIndependent.body().body().snapshotCommitment(), changedProvider,
                "changed Include state must still match independent computation");
        assertArrayEquals(providerA1, SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeB, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch), "store B must remain at the baseline commitment");
        updateContractEventTarget(connA, checkpointHash, originalTarget);
        assertArrayEquals(providerA1, SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch), "restoring the Include row must restore the commitment");

        // Cleanup-stage independence: removing the local/side-branch residue
        // from A leaves the canonical commitment unchanged.
        deleteLocalAndSideBranchResidue(connA, checkpointHash, sideBranchHash);
        byte[] afterCleanup = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        assertArrayEquals(providerA1, afterCleanup,
                "cleanup of local/side residue must not change the canonical commitment");
    }

    /**
     * R18/R21 coverage for the {@code stake_deposits} Include table: an
     * on-ancestry row with a non-null owner block is canonicalized and
     * included (and mutation-sensitive), while off-ancestry/null-blockhash
     * rows are excluded and raw lifecycle flags are ignored.
     */
    @Test
    void realPostgresOnAncestryStakeDepositsIncludedAndOffAncestryExcluded() throws Exception {
        Block checkpoint = beads.get(16L);
        long checkpointChainlength = 16L;
        long checkpointSlot = 16L;
        long checkpointEpoch = 2L;
        Sha256Hash checkpointHash = checkpoint.getHash();
        byte[] genesisHash = genesis.getHash().getBytes();
        long stakeConfirmPosition = 10L;

        // Baseline: only the null-blockhash bootstrap validator row exists, so
        // stake_deposits contributes nothing to the commitment.
        byte[] baseline = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        assertArrayEquals(baseline,
                SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(storeB, params,
                        checkpointHash, checkpointChainlength, checkpointSlot, checkpointEpoch),
                "baseline stores must agree");
        SnapshotComputation.Result baselineIndependent = SnapshotComputation.compute(storeA,
                params, checkpointHash, 0L, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        assertEquals(0L,
                baselineIndependent.collected().rowCounts().getOrDefault("stake_deposits", 0L),
                "null-blockhash stake_deposits row must be excluded");

        // Deterministic STAKE block confirmed at position 10 on the reward
        // ancestry of checkpoint C (chainlength 16).
        PQKey depositor = PQKey.fromMLDSA(fill32(0x55));
        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, depositor,
                StakeService.MIN_STAKE, 5L);
        byte[] stakePubkey = depositor.getPubKey();
        byte[] stakeCreds = depositor.getPubKeyHash();
        Sha256Hash stakeTxHash = stake.getTransactions().get(0).getHash();

        for (PostgreSQLFullBlockStore store : List.of(storeA, storeB)) {
            store.put(stake);
            store.updateBlockEvaluationChainlength(stake.getHash(), stakeConfirmPosition);
            store.updateBlockEvaluationConfirmed(stake.getHash(), true);
            addConfirmedStakeToFolds(store, stake, stakeConfirmPosition, 16L, 17L, 24L);
        }

        // Blob with required schema columns and deliberately non-canonical raw
        // lifecycle flags: the collector derives canonical lifecycle/randao
        // from the ancestry generation and ignores the raw mutable flags.
        StakeRecord included = new StakeRecord(stakePubkey, StakeService.MIN_STAKE, stakeCreds);
        included.setBlockHash(stake.getHash());
        included.setTxHash(stakeTxHash);
        included.setActivatedEpoch(999L);
        included.setSlashed(true);
        included.setExiting(true);
        included.setWithdrawableEpoch(999L);
        included.setRefundLock(false);
        included.setRandaoCommitment(fill32(0x61));
        storeA.saveStakeDeposit(included);
        storeB.saveStakeDeposit(included);

        byte[] withStakeA1 = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        byte[] withStakeA2 = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        byte[] withStakeB = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeB, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        assertNotNull(withStakeA1);
        assertEquals(32, withStakeA1.length);
        assertFalse(allZero(withStakeA1));
        assertArrayEquals(withStakeA1, withStakeA2, "on-ancestry row must be deterministic");
        assertArrayEquals(withStakeA1, withStakeB,
                "independent stores must agree on the on-ancestry stake_deposits row");
        assertFalse(Arrays.equals(baseline, withStakeA1),
                "an on-ancestry included stake_deposits row must change the commitment");

        SnapshotComputation.Result independent = SnapshotComputation.compute(storeA, params,
                checkpointHash, 0L, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        assertEquals(1L, independent.collected().rowCounts().getOrDefault("stake_deposits", 0L),
                "exactly the on-ancestry row must be included: "
                        + independent.collected().rowCounts());
        assertTrue(independent.collected().deferred().stream()
                        .noneMatch(d -> d.contains("stake_deposits")),
                "on-ancestry stake_deposits must not defer: "
                        + independent.collected().deferred());
        assertArrayEquals(independent.body().body().snapshotCommitment(), withStakeA1,
                "provider must equal independent computation with stake_deposits");

        // Mutation sensitivity: changing an included canonical column changes
        // the commitment; the untouched store B stays at the baseline value.
        updateStakeAmount(connA, stakePubkey, StakeService.MIN_STAKE.longValue() + 1L);
        byte[] mutated = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        assertFalse(Arrays.equals(withStakeA1, mutated),
                "mutating an included stake_deposits column must change the commitment");
        assertArrayEquals(withStakeA1,
                SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(storeB, params,
                        checkpointHash, checkpointChainlength, checkpointSlot, checkpointEpoch),
                "store B must remain at the on-ancestry baseline commitment");
        updateStakeAmount(connA, stakePubkey, StakeService.MIN_STAKE.longValue());
        assertArrayEquals(withStakeA1,
                SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(storeA, params,
                        checkpointHash, checkpointChainlength, checkpointSlot, checkpointEpoch),
                "restoring the included stake_deposits column must restore the commitment");

        // Canonicalization: raw lifecycle flags are overridden from ancestry
        // (R18/A.6), so toggling them must not change the commitment.
        try (PreparedStatement ps = connA.prepareStatement(
                "UPDATE stake_deposits SET activated_epoch = -1, slashed = false,"
                        + " exiting = false, withdrawable_epoch = -1, refund_lock = true"
                        + " WHERE pubkey = ?")) {
            ps.setBytes(1, stakePubkey);
            ps.executeUpdate();
        }
        assertArrayEquals(withStakeA1,
                SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(storeA, params,
                        checkpointHash, checkpointChainlength, checkpointSlot, checkpointEpoch),
                "raw stake_deposits lifecycle flags must be canonicalized from ancestry");

        // Off-ancestry control row (non-null blockhash not on ancestry(C))
        // must be excluded: adding it and mutating it leaves the commitment and
        // included row count unchanged.
        byte[] offPubkey = fill32(0x72);
        StakeRecord offAncestry = new StakeRecord(offPubkey, StakeService.MIN_STAKE, fill32(0x73));
        offAncestry.setBlockHash(Sha256Hash.wrap(fill32(0x71)));
        offAncestry.setTxHash(Sha256Hash.wrap(fill32(0x74)));
        offAncestry.setActivatedEpoch(-1L);
        offAncestry.setRandaoCommitment(fill32(0x75));
        storeA.saveStakeDeposit(offAncestry);
        byte[] withOffAncestry = SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(
                storeA, params, checkpointHash, checkpointChainlength, checkpointSlot,
                checkpointEpoch);
        assertArrayEquals(withStakeA1, withOffAncestry,
                "off-ancestry stake_deposits row must be excluded");
        SnapshotComputation.Result offIndependent = SnapshotComputation.compute(storeA, params,
                checkpointHash, 0L, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        assertEquals(1L,
                offIndependent.collected().rowCounts().getOrDefault("stake_deposits", 0L),
                "only the on-ancestry row may be counted: "
                        + offIndependent.collected().rowCounts());
        updateStakeAmount(connA, offPubkey, StakeService.MIN_STAKE.longValue() + 5L);
        assertArrayEquals(withStakeA1,
                SnapshotCommitmentService.computePostgreSqlSnapshotCommitment(storeA, params,
                        checkpointHash, checkpointChainlength, checkpointSlot, checkpointEpoch),
                "mutating an excluded off-ancestry row must not change the commitment");
    }

    // ------------------------------------------------------------------
    // Populated module-table fixture (test-only copy of L1 store DDL)
    // ------------------------------------------------------------------

    private static byte[] fill32(int seed) {
        byte[] out = new byte[32];
        Arrays.fill(out, (byte) seed);
        return out;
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
    }

    private static void insertLocalAndSideBranchResidue(Connection conn, Sha256Hash owner,
            Sha256Hash side) throws SQLException {
        // Node-local table row (transactionstatus is Class Node-local).
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO transactionstatus (txhash, status, blockhash, chainlength, address,"
                        + " createdtime, updatedtime) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, fill32(0x41));
            ps.setString(2, "PENDING");
            ps.setBytes(3, owner.getBytes());
            ps.setLong(4, 16L);
            ps.setString(5, "addr-local");
            ps.setLong(6, 7L);
            ps.setLong(7, 8L);
            ps.executeUpdate();
        }
        // Node-local pos_state service row (duty is Class Node-local).
        insertPosState(conn, "duty", "attestation_guard_local",
                "local-only".getBytes(StandardCharsets.UTF_8));
        // Unconfirmed side-branch block header plus an Include-table row owned by it.
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash,"
                        + " blocktype, chainlength, chainlengthlastupdate, confirmed, solid,"
                        + " inserttime, confirmingbeacon, slot)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, side.getBytes());
            ps.setLong(2, 15L);
            ps.setBytes(3, new byte[0]);
            ps.setBytes(4, fill32(0x42));
            ps.setBytes(5, fill32(0x43));
            ps.setString(6, "BLOCKTYPE_BEACON");
            ps.setLong(7, 15L);
            ps.setLong(8, 15L);
            ps.setBoolean(9, false);
            ps.setLong(10, 0L);
            ps.setLong(11, 7L);
            ps.setBytes(12, null);
            ps.setLong(13, 15L);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO contractevent (blockhash, collectinghash, contracttokenid,"
                        + " targetcoinvalue, targettokenid, beneficiaryaddress, confirmed,"
                        + " spent, spenderblockhash) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, side.getBytes());
            ps.setBytes(2, new byte[32]);
            ps.setString(3, "ctok-side");
            ps.setBytes(4, fill32(0x44));
            ps.setString(5, "ttok-side");
            ps.setString(6, "side-beneficiary");
            ps.setBoolean(7, false);
            ps.setBoolean(8, false);
            ps.setBytes(9, null);
            ps.executeUpdate();
        }
    }

    private static void deleteLocalAndSideBranchResidue(Connection conn, Sha256Hash owner,
            Sha256Hash side) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM transactionstatus WHERE txhash = ?")) {
            ps.setBytes(1, fill32(0x41));
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM pos_state WHERE service = ? AND key = ?")) {
            ps.setString(1, "duty");
            ps.setString(2, "attestation_guard_local");
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM contractevent WHERE blockhash = ?")) {
            ps.setBytes(1, side.getBytes());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM blocks WHERE hash = ?")) {
            ps.setBytes(1, side.getBytes());
            ps.executeUpdate();
        }
    }

    private static void setExcludedMutableColumns(Connection conn, boolean confirmed)
            throws SQLException {
        for (String table : List.of("contractevent", "contracteventcancel", "contractresult",
                "orderresult", "orders")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + table + " SET confirmed = ?")) {
                ps.setBoolean(1, confirmed);
                ps.executeUpdate();
            }
        }
    }

    private static void updateContractEventTarget(Connection conn, Sha256Hash owner,
            byte[] target) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE contractevent SET targetcoinvalue = ? WHERE blockhash = ?"
                        + " AND collectinghash = ?")) {
            ps.setBytes(1, target);
            ps.setBytes(2, owner.getBytes());
            ps.setBytes(3, new byte[32]);
            ps.executeUpdate();
        }
    }

    private static void updateStakeAmount(Connection conn, byte[] pubkey, long amount)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE stake_deposits SET amount = ? WHERE pubkey = ?")) {
            ps.setLong(1, amount);
            ps.setBytes(2, pubkey);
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
            ps.setObject(4, java.util.UUID.nameUUIDFromBytes(
                    (service + "\0" + key).getBytes(StandardCharsets.UTF_8)));
            ps.executeUpdate();
        }
    }

    // ------------------------------------------------------------------
    // Fixture
    // ------------------------------------------------------------------

    private static NetworkParameters configuredParams() {
        TestParams p = new TestParams();
        p.setSlotsPerEpoch(SLOTS);
        byte[] key = new byte[net.bigtai.crypto.pq.PQConstants.ML_DSA_87_PUBKEY_BYTES];
        key[0] = 1;
        p.setModuleSetAuthorityPubkey(key);
        return p;
    }

    private List<Block> buildBlocks() throws Exception {
        genesis = UtilGeneseBlock.createGenesis(params);
        List<Block> blocks = new ArrayList<>();
        blocks.add(genesis);
        Block prev = genesis;
        for (long cl = 1; cl <= CHAIN_BEACONS; cl++) {
            Block beacon = beacon(prev, cl);
            blocks.add(beacon);
            prev = beacon;
        }
        return blocks;
    }

    private void persistChain(PostgreSQLFullBlockStore store) throws Exception {
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.insertReward(genesis.getHash(), Sha256Hash.ZERO_HASH, 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
        beads.put(0L, genesis);
        StakeRecord active = new StakeRecord(validatorPubkey, StakeService.MIN_STAKE, null);
        active.setActivatedEpoch(0);
        store.saveStakeDeposit(active);
        for (long cl = 1; cl <= CHAIN_BEACONS; cl++) {
            Block beacon = chainBlocks.get((int) cl);
            Block prev = chainBlocks.get((int) cl - 1);
            store.put(beacon);
            store.updateBlockEvaluationChainlength(beacon.getHash(), cl);
            store.updateBlockEvaluationConfirmed(beacon.getHash(), true);
            store.insertReward(beacon.getHash(), prev.getHash(), cl);
            store.updateRewardConfirmed(beacon.getHash(), true);
            if (cl == 16L || cl == 17L) {
                saveFold(store, beacon, cl, 0L, 0L);
            } else if (cl == 24L) {
                saveFold(store, beacon, cl, 2L, 2L);
            }
            beads.put(cl, beacon);
        }
    }

    private Block beacon(Block parent, long chainlength) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        RewardInfo ri = new RewardInfo(parent.getHash(), new HashSet<>(), chainlength);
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

    private static void saveFold(PostgreSQLFullBlockStore store, Block beacon, long chainlength,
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
        store.savePosState("ancckpt",
                "fold_" + Utils.HEX.encode(beacon.getHash().getBytes()),
                sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Adds a confirmed non-beacon C| row to the durable ancestry checkpoint
     * folds at the requested chainlengths (idempotent). The fold is the R21
     * proof that the owner block is on the reward ancestry of C.
     */
    private void addConfirmedStakeToFolds(PostgreSQLFullBlockStore store, Block stake,
            long confirmPosition, long... foldChainlengths) throws Exception {
        String stakeHash = stake.getHash().toString();
        String confirmingBeacon = beads.get(confirmPosition).getHash().toString();
        String confirmedRow = "C|" + stakeHash + "|" + confirmPosition + "|" + confirmingBeacon + "\n";
        StakeRecord record = StakeService.stakeRecordFromBlock(stake, store, params);
        assertNotNull(record, "stake fixture must derive a stake record");
        long evaluationEpoch = StakeService.evaluationEpoch(stake, store,
                params.getSlotsPerEpoch());
        String eventRow = "E|" + confirmPosition + "|" + stakeHash + "|S|"
                + Utils.HEX.encode(record.getPubkey()) + "|" + record.getAmount() + "|"
                + (record.getWithdrawalCredentials() == null ? "-"
                        : Utils.HEX.encode(record.getWithdrawalCredentials())) + "|"
                + record.getTxHash() + "|" + record.getActivatedEpoch() + "|"
                + evaluationEpoch + "|" + confirmingBeacon + "|0|1\n";
        for (long foldChainlength : foldChainlengths) {
            Block foldBeacon = beads.get(foldChainlength);
            String key = "fold_" + Utils.HEX.encode(foldBeacon.getHash().getBytes());
            byte[] raw = store.getPosState("ancckpt", key);
            assertNotNull(raw, "checkpoint fold missing at chainlength " + foldChainlength);
            String text = new String(raw, StandardCharsets.UTF_8);
            boolean changed = false;
            if (!text.contains(confirmedRow)) {
                if (!text.endsWith("\n")) {
                    text += "\n";
                }
                text += confirmedRow;
                changed = true;
            }
            String beaconRow = "B|" + confirmingBeacon + "|" + confirmPosition + "|"
                    + (confirmPosition / SLOTS) + "|"
                    + (confirmPosition % SLOTS == 0L ? '1' : '0') + "\n";
            if (!text.contains(beaconRow)) {
                if (!text.endsWith("\n")) {
                    text += "\n";
                }
                text += beaconRow;
                changed = true;
            }
            if (!text.contains(eventRow)) {
                if (!text.endsWith("\n")) {
                    text += "\n";
                }
                text += eventRow;
                changed = true;
            }
            if (changed) {
                store.savePosState("ancckpt", key, text.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    /**
     * The core store owns only core/order tables. SnapshotComputation reads
     * every A.8 Include/Mixed table through the row source, and a bare
     * PostgreSQLFullBlockStore does not create the L1 module tables. Create
     * missing module tables with their exact production DDL (copied from
     * ContractStoreBase/OrderPostgreSQLFullBlockStore, test-only because the
     * layer guard forbids servercore from importing L1 module classes) so the
     * production computation runs against production-like SQL types.
     */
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

    /** Exact DDL for the module Include tables a bare core store does not create. */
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

    private static boolean allZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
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
}
