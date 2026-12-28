package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.StakeRecord;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.ordermatch.MatchResult;

/**
 * Regression for the 2026-11-17 L0 upgrade: the slashing release added
 * {@code stake_deposits.refund_lock} to {@code getCreateTablesSQL()}, which
 * runs only when the database is brand new. Existing prod databases never got
 * the column, and every stake read threw {@code PSQLException: The column name
 * refund_lock was not found in this ResultSet}, stalling block production.
 *
 * <p>
 * This simulates an older database (settings table present, additive columns
 * missing), runs the startup migration, and proves both that the columns are
 * added and that the stake read path works. It also covers the two older
 * additive columns, which had the same latent defect.
 *
 * <p>
 * Runs against a scratch database and is skipped when no PostgreSQL is
 * reachable (same convention as {@link OutputsIdempotencyDbTest}).
 */
public class AdditiveSchemaMigrationDbTest {

    private static final String SCRATCH_DB = "bigtangle_schema_migration_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private Connection conn;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            // A previous failed run can leave the scratch database behind; make
            // sure we always start from a genuinely empty one.
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        }
        try {
            maintenance.close();
        } catch (SQLException e) {
            // best effort
        }
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params, conn);
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void existingDatabaseGetsAdditiveColumnsOnStartup() throws Exception {
        // A fresh store has the columns (created by CREATE TABLE).
        assertTrue(store.columnExists("stake_deposits", "refund_lock"));
        assertTrue(store.columnExists("vault", "pegInBlockHash"));
        assertTrue(store.columnExists("anchor", "signatureHexList"));

        // Simulate a database created by an earlier release.
        try (Statement s = conn.createStatement()) {
            s.execute("ALTER TABLE stake_deposits DROP COLUMN refund_lock");
            s.execute("ALTER TABLE vault DROP COLUMN pegInBlockHash");
            s.execute("ALTER TABLE anchor DROP COLUMN signatureHexList");
        }
        assertFalse(store.columnExists("stake_deposits", "refund_lock"));
        assertFalse(store.columnExists("vault", "pegInBlockHash"));
        assertFalse(store.columnExists("anchor", "signatureHexList"));

        // Startup migration for an existing store (BeforeStartup calls this).
        store.updateDatabse();

        assertTrue(store.columnExists("stake_deposits", "refund_lock"),
                "an upgraded L0 must not read a column the old database lacks");
        assertTrue(store.columnExists("vault", "pegInBlockHash"));
        assertTrue(store.columnExists("anchor", "signatureHexList"));

        // The read path that failed in prod must work again.
        byte[] pubkey = new byte[33];
        for (int i = 0; i < pubkey.length; i++) {
            pubkey[i] = (byte) (i + 1);
        }
        StakeRecord deposit = new StakeRecord(pubkey, BigInteger.valueOf(1_000_000), new byte[] { 7 });
        store.saveStakeDeposit(deposit);
        StakeRecord loaded = store.getStakeDeposit(pubkey);
        assertNotNull(loaded);
        assertEquals(0, deposit.getAmount().compareTo(loaded.getAmount()));
        assertFalse(loaded.isRefundLock());
        assertEquals(1, store.getAllStakeDeposits().size());

        // Idempotent: a second start must be a no-op.
        store.updateDatabse();
        assertTrue(store.columnExists("stake_deposits", "refund_lock"));
        assertEquals(1, store.getAllStakeDeposits().size());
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

    @Test
    public void phase1AdditiveColumnsAndSnapshotTablesMigrateAndSlotIsPopulated()
            throws Exception {
        // Simulate an existing database that predates the Phase 1 additive
        // schema: drop the new columns/tables, then run the startup migration.
        try (Statement s = conn.createStatement()) {
            s.execute("ALTER TABLE blocks DROP COLUMN slot");
            s.execute("ALTER TABLE matching DROP COLUMN blockhash");
            s.execute("ALTER TABLE matching DROP COLUMN chainlength");
            s.execute("DROP TABLE snapshot_staging");
            s.execute("DROP TABLE snapshot_apply_state");
        }
        store.updateDatabse();
        assertTrue(store.columnExists("blocks", "slot"));
        assertTrue(store.columnExists("matching", "blockhash"));
        assertTrue(store.columnExists("matching", "chainlength"));
        assertTrue(store.tableExists("snapshot_staging"));
        assertTrue(store.tableExists("snapshot_apply_state"));
        store.updateDatabse(); // idempotent

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = Block.createBlock(params, genesis, genesis);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo reward = new RewardInfo();
        reward.setChainlength(1L);
        reward.setPrevRewardHash(genesis.getHash());
        reward.setBlocks(new HashSet<>());
        net.bigtai.core.Transaction rewardTx = new net.bigtai.core.Transaction(params);
        rewardTx.setData(reward.toByteArray());
        beacon.addTransaction(rewardTx);
        beacon.addTransaction(SlotDataCodec.toTransaction(params,
                new SlotData(4242L, 530L, 0L, genesis.getHash())));
        store.putUpdateStoredBlock(beacon, BlockEvaluation.buildInitial(beacon));

        Block nonBeacon = Block.createBlock(params, genesis, genesis);
        nonBeacon.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        nonBeacon.addTransaction(SlotDataCodec.toTransaction(params,
                new SlotData(7L, 0L, 0L, genesis.getHash())));
        store.putUpdateStoredBlock(nonBeacon, BlockEvaluation.buildInitial(nonBeacon));

        try (PreparedStatement ps = conn.prepareStatement("SELECT slot FROM blocks WHERE hash = ?")) {
            ps.setBytes(1, beacon.getHash().getBytes());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(4242L, rs.getLong(1), "BEACON stores the signed SlotData slot");
            }
            ps.setBytes(1, nonBeacon.getHash().getBytes());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(-1L, rs.getLong(1), "non-BEACON stores exactly -1");
            }
        }

        // Legacy/direct matching insert without an owner keeps null owner
        // columns (columns are additive and nullable).
        store.insertMatchingEvent(List.of(new MatchResult("tx-legacy", "tok", "base",
                BigInteger.ONE, BigInteger.ONE, 1L)));
        try (Statement s = conn.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT blockhash, chainlength FROM matching WHERE txhash = 'tx-legacy'")) {
            assertTrue(rs.next());
            assertEquals(null, rs.getBytes(1));
            assertEquals(0L, rs.getLong(2));
            assertTrue(rs.wasNull());
        }
    }
}
