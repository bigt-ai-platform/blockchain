package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * C6 storage contract: bonds are a SET of outputs, keyed by
 * {@code (blockhash, txhash, outputindex)}.
 *
 * <p>
 * The behavioural bug this schema exists to fix is that a top-up overwrote the
 * single row's {@code blockhash}/{@code txhash}, so the ORIGINAL deposit output
 * became spendable. The store contract is therefore: every bonded output is
 * addressable on its own, writing the same outpoint twice is a no-op, and a
 * reorg removes exactly one block's bonds.
 *
 * <p>
 * Runs against a scratch database and is skipped when no PostgreSQL is
 * reachable (same convention as {@link AdditiveSchemaMigrationDbTest}).
 */
public class StakeBondStoreDbTest {

    private static final String SCRATCH_DB = "bigtangle_stake_bonds_it";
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
    public void schemaIsAdditiveSoAnExistingDatabaseGetsIt() throws Exception {
        // A brand-new store creates the table from getCreateTablesSQL().
        assertTrue(store.columnExists("stake_bonds", "outputindex"));
        // getCreateTablesSQL() does not run for an existing database, so the
        // table must also be ensured from updateDatabse().
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE stake_bonds");
        }
        store.updateDatabse();
        assertTrue(store.columnExists("stake_bonds", "outputindex"),
                "an upgraded node must not fail on a missing stake_bonds table");
        // Idempotent.
        store.updateDatabse();
        assertTrue(store.columnExists("stake_bonds", "amount"));
    }

    @Test
    public void everyBondedOutputIsAddressableAndDoublesAreNoOps() throws Exception {
        byte[] pubkey = new byte[33];
        pubkey[0] = 9;
        Sha256Hash depositBlock = Sha256Hash.of(new byte[] { 1 });
        Sha256Hash depositTx = Sha256Hash.of(new byte[] { 2 });
        Sha256Hash topUpBlock = Sha256Hash.of(new byte[] { 3 });
        Sha256Hash topUpTx = Sha256Hash.of(new byte[] { 4 });

        StakeBond deposit = new StakeBond(depositBlock, depositTx, 0, pubkey, BigInteger.valueOf(32), 5);
        StakeBond topUp = new StakeBond(topUpBlock, topUpTx, 0, pubkey, BigInteger.valueOf(8), 9);
        Sha256Hash orphanBlock = Sha256Hash.of(new byte[] { 5 });
        StakeBond orphan = new StakeBond(orphanBlock, Sha256Hash.of(new byte[] { 6 }), 0, pubkey,
                BigInteger.valueOf(99), 9);

        blockRow(depositBlock, 10, true);
        blockRow(topUpBlock, 20, true);
        blockRow(orphanBlock, 15, false);

        store.saveStakeBond(deposit);
        store.saveStakeBond(topUp);
        store.saveStakeBond(orphan);
        // Re-apply / backfill overlap: same outpoint, same amount, one row.
        store.saveStakeBond(deposit);

        List<StakeBond> bonds = store.getStakeBonds(pubkey);
        assertEquals(2, bonds.size(),
                "a top-up ADDS a bond; a bond whose block never confirmed is not part of the set");
        assertEquals(depositBlock, bonds.get(0).getBlockHash(), "ordered by deposit height: earliest first");

        // The original deposit stays addressable at its own outpoint — this is
        // the property the legacy single row lost on a top-up.
        assertNotNull(store.getStakeBondByOutput(depositBlock, depositTx, 0));
        assertNotNull(store.getStakeBondByOutput(topUpBlock, topUpTx, 0));
        // An index that is not bonded is not guarded.
        assertNull(store.getStakeBondByOutput(depositBlock, depositTx, 1));

        // Reorg of ONE block removes only that block's bond.
        store.deleteStakeBondsByBlock(topUpBlock);
        assertEquals(0, store.getStakeBondsByBlock(topUpBlock).size(), "top-up bond removed");
        assertEquals(1, store.getStakeBonds(pubkey).size());
        assertNotNull(store.getStakeBondByOutput(depositBlock, depositTx, 0));
    }

    /** A minimal {@code blocks} row: the bond set joins on it for confirmation and order. */
    private void blockRow(Sha256Hash hash, long height, boolean confirmed) throws SQLException {
        try (java.sql.PreparedStatement s = conn.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash, blocktype, "
                        + "chainlength, chainlengthlastupdate, confirmed, solid, inserttime) "
                        + "VALUES (?, ?, ?, ?, ?, 'BLOCKTYPE_STAKE', 0, 0, ?, 2, 0)")) {
            s.setBytes(1, hash.getBytes());
            s.setLong(2, height);
            s.setBytes(3, new byte[] { 0 });
            s.setBytes(4, Sha256Hash.ZERO_HASH.getBytes());
            s.setBytes(5, Sha256Hash.ZERO_HASH.getBytes());
            s.setBoolean(6, confirmed);
            s.executeUpdate();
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
}
