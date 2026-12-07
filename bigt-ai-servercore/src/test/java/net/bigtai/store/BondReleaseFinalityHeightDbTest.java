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
 * <p>STK-N20 (2026-12-13 review): the chain fact is the RECORDED RELEASE
 * TRANCHE, not the nominal withdrawable epoch. A churn-deferred withdrawal is
 * released in a later tranche; recording the nominal epoch made the bond
 * spendable before the release queue reached it. The marker is written before
 * the row delete, so it survives on every node that processed that tranche.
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
    public void theReleaseVerdictFollowsTheRecordedTrancheNotTheNominalEpoch() throws Exception {
        byte[] pubkey = new byte[33];
        pubkey[0] = 7;
        Sha256Hash depositBlock = Sha256Hash.of(new byte[] { 1, 2, 3 });
        Sha256Hash depositTx = Sha256Hash.of(new byte[] { 4, 5, 6 });
        BigInteger amount = StakeService.MIN_STAKE;
        long nominalWithdrawableEpoch = 5;
        long slotsPerEpoch = params.getSlotsPerEpoch();

        StakeRecord record = new StakeRecord(pubkey, amount, new byte[] { 9 });
        record.setBlockHash(depositBlock);
        record.setTxHash(depositTx);
        record.setActivatedEpoch(0);
        record.setWithdrawableEpoch(nominalWithdrawableEpoch);
        store.saveStakeDeposit(record);
        store.saveStakeBond(new StakeBond(depositBlock, depositTx, 0, pubkey, amount, 0));

        // STK-N20/N18: the nominal withdrawable epoch is NOT a release. Until the
        // tranche is recorded the spend must DEFER (missing state), never be a
        // permanent FAIL.
        assertEquals(-1L, StakeService.bondReleaseEpoch(depositBlock, depositTx, 0, store),
                "an unrecorded release is not a release");
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                        slotsPerEpoch, nominalWithdrawableEpoch - 1),
                "below the nominal epoch, an unrecorded tranche defers");
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                        slotsPerEpoch, nominalWithdrawableEpoch),
                "at the nominal epoch, an unrecorded tranche defers");

        // The release queue processes epoch 6 (a deferred tranche), so the bond
        // is released in TRANCHE 6, not at its nominal epoch 5.
        new StakeService().processWithdrawals(nominalWithdrawableEpoch + 1, store);
        assertNull(store.getStakeDeposit(pubkey), "precondition: the released row is gone");
        assertEquals(nominalWithdrawableEpoch + 1,
                StakeService.bondReleaseEpoch(depositBlock, depositTx, 0, store),
                "the marker names the recorded tranche, not the nominal withdrawable epoch");

        assertTrue(StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                slotsPerEpoch, nominalWithdrawableEpoch),
                "a deferred tranche must not make a spend at the nominal epoch valid");
        assertFalse(StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                slotsPerEpoch, nominalWithdrawableEpoch + 1),
                "at the recorded tranche the spend is valid on every node");
        assertFalse(StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                slotsPerEpoch, nominalWithdrawableEpoch + 2));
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
