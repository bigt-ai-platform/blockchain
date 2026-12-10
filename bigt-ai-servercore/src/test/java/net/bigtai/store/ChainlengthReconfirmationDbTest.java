package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * VAL-N13 (2026-12-13 review): a later epoch-start beacon re-confirming an
 * already-confirmed block must not move its chainlength into the later beacon's
 * interval. The old unconditional update let a reorg of that beacon unconfirm
 * the block on this node only.
 *
 * <p>Skipped when no PostgreSQL is reachable, like the other DB suites.
 */
public class ChainlengthReconfirmationDbTest {

    private static final String SCRATCH_DB = "bigtangle_chainlength_reconfirm_it";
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
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException e) {
                // best effort
            }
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
    public void reConfirmationKeepsTheEarliestChainlength() throws Exception {
        Sha256Hash hash = Sha256Hash.of("already-confirmed".getBytes());
        try (PreparedStatement s = conn.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash,"
                        + " blocktype, chainlength, chainlengthlastupdate, confirmed, solid, inserttime)"
                        + " VALUES (?, 0, ?, ?, ?, 'BEACON', 10, 1000, true, 2, 1000)")) {
            byte[] zero = new byte[32];
            s.setBytes(1, hash.getBytes());
            s.setBytes(2, new byte[] { 1 });
            s.setBytes(3, zero);
            s.setBytes(4, zero);
            s.executeUpdate();
        }

        // The later epoch-start beacon confirms the same block at chainlength 12.
        store.updateBlockEvaluationConfirmedBatch(List.of(hash), List.of(12L));

        try (PreparedStatement s = conn.prepareStatement(
                "SELECT chainlength, chainlengthlastupdate, confirmed FROM blocks WHERE hash = ?")) {
            s.setBytes(1, hash.getBytes());
            try (ResultSet rs = s.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(10L, rs.getLong("chainlength"),
                        "a re-confirmation must not move the block into the later beacon's interval");
                assertEquals(1000L, rs.getLong("chainlengthlastupdate"));
                assertTrue(rs.getBoolean("confirmed"));
            }
        }

        // The interval of the LATER beacon therefore does not contain the block.
        assertTrue(store.getBlocksInChainlengthInterval(12L, 12L).isEmpty());
        assertTrue(store.getBlocksInChainlengthInterval(10L, 10L).contains(hash));
    }

    /**
     * R-9 (2026-12-15 review): a later beacon on the SAME reward ancestry is
     * still the same branch. Only equality with the immediately previous
     * confirming beacon was checked, so a re-reference by a later beacon moved
     * the chainlength and let that beacon's unwind unconfirm the block.
     */
    @Test
    public void aLaterBeaconOnTheSameBranchKeepsTheEarliestChainlength() throws Exception {
        Sha256Hash hash = Sha256Hash.of("same-branch-reconfirmed".getBytes());
        Sha256Hash beacon10 = Sha256Hash.of("beacon-10".getBytes());
        Sha256Hash beacon12 = Sha256Hash.of("beacon-12".getBytes());
        Sha256Hash beacon14OffBranch = Sha256Hash.of("beacon-14-off-branch".getBytes());
        Sha256Hash genesis = Sha256Hash.of("genesis".getBytes());
        try (PreparedStatement s = conn.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash,"
                        + " blocktype, chainlength, chainlengthlastupdate, confirmed, solid, inserttime,"
                        + " confirmingbeacon)"
                        + " VALUES (?, 0, ?, ?, ?, 'BEACON', 10, 1000, true, 2, 1000, ?)")) {
            byte[] zero = new byte[32];
            s.setBytes(1, hash.getBytes());
            s.setBytes(2, new byte[] { 1 });
            s.setBytes(3, zero);
            s.setBytes(4, zero);
            s.setBytes(5, beacon10.getBytes());
            s.executeUpdate();
        }
        store.insertReward(beacon10, genesis, 10);
        store.insertReward(beacon12, beacon10, 12);
        store.insertReward(beacon14OffBranch, genesis, 14);

        store.updateBlockEvaluationConfirmedBatch(List.of(hash), List.of(12L), List.of(beacon12));
        try (PreparedStatement s = conn.prepareStatement(
                "SELECT chainlength, confirmingbeacon FROM blocks WHERE hash = ?")) {
            s.setBytes(1, hash.getBytes());
            try (ResultSet rs = s.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(10L, rs.getLong("chainlength"),
                        "a later same-branch beacon must keep the earliest position");
                assertEquals(beacon10, Sha256Hash.wrap(rs.getBytes("confirmingbeacon")),
                        "R9-BEACON: keeping the earliest position must keep its beacon");
            }
        }

        // A beacon off the block's ancestry is a reorg: it may take the new
        // position.
        store.updateBlockEvaluationConfirmedBatch(List.of(hash), List.of(14L),
                List.of(beacon14OffBranch));
        try (PreparedStatement s = conn.prepareStatement(
                "SELECT chainlength FROM blocks WHERE hash = ?")) {
            s.setBytes(1, hash.getBytes());
            try (ResultSet rs = s.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(14L, rs.getLong("chainlength"),
                        "an off-ancestry re-confirmation takes the winning position");
            }
        }
    }

    @Test
    public void aReorgReconfirmationOnTheWinningBranchTakesTheNewPosition() throws Exception {
        Sha256Hash hash = Sha256Hash.of("reorg-reconfirmed".getBytes());
        Sha256Hash oldBeacon = Sha256Hash.of("old-beacon".getBytes());
        Sha256Hash newBeacon = Sha256Hash.of("new-beacon".getBytes());
        try (PreparedStatement s = conn.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash,"
                        + " blocktype, chainlength, chainlengthlastupdate, confirmed, solid, inserttime,"
                        + " confirmingbeacon)"
                        + " VALUES (?, 0, ?, ?, ?, 'BEACON', 10, 1000, true, 2, 1000, ?)")) {
            byte[] zero = new byte[32];
            s.setBytes(1, hash.getBytes());
            s.setBytes(2, new byte[] { 1 });
            s.setBytes(3, zero);
            s.setBytes(4, zero);
            s.setBytes(5, oldBeacon.getBytes());
            s.executeUpdate();
        }

        // N9: a different (winning-branch) confirming beacon takes the new
        // position instead of keeping the losing branch's LEAST.
        store.updateBlockEvaluationConfirmedBatch(List.of(hash), List.of(12L), List.of(newBeacon));
        try (PreparedStatement s = conn.prepareStatement(
                "SELECT chainlength, confirmingbeacon FROM blocks WHERE hash = ?")) {
            s.setBytes(1, hash.getBytes());
            try (ResultSet rs = s.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(12L, rs.getLong("chainlength"),
                        "a reorg re-confirmation must move to the winning branch's position");
                assertEquals(newBeacon, Sha256Hash.wrap(rs.getBytes("confirmingbeacon")));
            }
        }

        // A same-branch re-reference still keeps the earliest.
        store.updateBlockEvaluationConfirmedBatch(List.of(hash), List.of(14L), List.of(newBeacon));
        try (PreparedStatement s = conn.prepareStatement(
                "SELECT chainlength FROM blocks WHERE hash = ?")) {
            s.setBytes(1, hash.getBytes());
            try (ResultSet rs = s.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(12L, rs.getLong("chainlength"),
                        "a same-branch re-reference keeps the earliest position");
            }
        }
    }

    private static Connection openOrSkip(String base) {        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL is not reachable: " + e.getMessage());
            return null;
        }
    }
}
