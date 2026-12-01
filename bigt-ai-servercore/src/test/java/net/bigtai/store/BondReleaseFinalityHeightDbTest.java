package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;

/**
 * H2 (2026-12-01 review): bond release must be a chain fact evaluated at the
 * SPENDING block's height, not "is the row still in this node's table".
 *
 * <p>Two nodes confirming the same chain can sit at different tips: one has
 * already run the release tranche and deleted the stake row, the other has not.
 * The old guard read that table, so the same spend below the release height was
 * accepted on the released node and refused on the lagging one. The verdict now
 * comes from the chain-derived release epoch and the spending position:
 *
 * <ul>
 * <li>a release that is valid at the spending height but not yet at the tip is
 * accepted (the row is still present);</li>
 * <li>a release that is valid at the tip but not at the spending height is
 * refused (the row is already gone).</li>
 * </ul>
 *
 * <p>Runs against a scratch database and is skipped when PostgreSQL is not
 * reachable (same convention as {@link StakeBondStoreDbTest}).
 */
public class BondReleaseFinalityHeightDbTest {

    private static final String SCRATCH_DB = "bigtangle_bond_release_it";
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
    public void theReleaseVerdictFollowsTheSpendingHeightNotTheLocalTip() throws Exception {
        byte[] pubkey = new byte[33];
        pubkey[0] = 7;
        Sha256Hash depositBlock = Sha256Hash.of(new byte[] { 1, 2, 3 });
        Sha256Hash depositTx = Sha256Hash.of(new byte[] { 4, 5, 6 });
        BigInteger amount = StakeService.MIN_STAKE;
        long releaseEpoch = 5;
        long slotsPerEpoch = params.getSlotsPerEpoch();

        StakeRecord record = new StakeRecord(pubkey, amount, new byte[] { 9 });
        record.setBlockHash(depositBlock);
        record.setTxHash(depositTx);
        record.setActivatedEpoch(0);
        record.setWithdrawableEpoch(releaseEpoch);
        store.saveStakeDeposit(record);
        store.saveStakeBond(new StakeBond(depositBlock, depositTx, 0, pubkey, amount, 0));

        // The node's tip is still BEHIND the release: the deterministic tranche
        // has not deleted the row yet.
        assertEquals(releaseEpoch,
                StakeService.bondReleaseEpoch(depositBlock, depositTx, 0, store),
                "the release epoch is the chain-derived withdrawable epoch");
        assertTrue(StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                slotsPerEpoch, releaseEpoch - 1),
                "below the release height the bond is still guarded");
        assertFalse(StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                slotsPerEpoch, releaseEpoch),
                "at its own release height the chain verdict is releasable, even though this "
                        + "node's tip has not run the release yet");

        // The node's tip now passes the release; the deterministic tranche
        // deletes the stake row and its bond rows.
        new StakeService().processWithdrawals(releaseEpoch + 1, store);
        assertNull(store.getStakeDeposit(pubkey), "precondition: the released row is gone");

        // The SAME spend at a height BELOW the release must still be refused:
        // the local table has already forgotten the bond, but the chain says it
        // was not releasable there.
        assertTrue(StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                slotsPerEpoch, releaseEpoch - 1),
                "a release reached at the tip must not make a spend below its height valid");
        assertFalse(StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                slotsPerEpoch, releaseEpoch),
                "at or after the release height the spend is valid on every node");
        assertFalse(StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                slotsPerEpoch, releaseEpoch + 1));
    }

    private static Connection openOrSkip(String base) throws SQLException {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot reach PostgreSQL at " + base + ": " + e.getMessage());
            throw e; // unreachable
        }
    }
}
