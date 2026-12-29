package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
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
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.LocalFloorService;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.store.PostgreSQLSnapshotImportStore;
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
        sb.append("V|1\n");
        sb.append("H|").append(beacon.getHash()).append('|').append(chainlength).append('|')
                .append(finalizedEpoch).append('|').append(highestFinalizedEpoch)
                .append("|1\n");
        store.savePosState("ancckpt",
                "fold_" + Utils.HEX.encode(beacon.getHash().getBytes()),
                sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The core store owns only core/order tables. SnapshotComputation reads
     * every A.8 Include/Mixed table through the row source, and a bare
     * PostgreSQLFullBlockStore does not create the L1 module tables. Create
     * empty, column-compatible tables for any missing Include table so the
     * production computation can run against a real core store database.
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
