package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * Phase 0.5: {@code pruneBlockBytes} covers every eligible body type. Only
 * confirmed TRANSFER and BEACON bodies below the floor are blanked; every other
 * body type stays untouched because later validation re-reads it.
 */
public class PruneBlockBytesCoverageTest {

    private static final String SCRATCH_DB = "bigtangle_prune_coverage_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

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
        NetworkParameters params = TestParams.get();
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
    public void pruneBlockBytesBlanksOnlyConfirmedTransferAndBeaconBodies() throws Exception {
        List<Sha256Hash> expectedBlanked = new ArrayList<>();
        List<Sha256Hash> expectedKept = new ArrayList<>();
        for (BlockType type : BlockType.values()) {
            Sha256Hash hash = insert(type, 5, true);
            if (type == BlockType.BLOCKTYPE_TRANSFER || type == BlockType.BLOCKTYPE_BEACON) {
                expectedBlanked.add(hash);
            } else {
                expectedKept.add(hash);
            }
        }
        Sha256Hash unconfirmedTransfer = insert(BlockType.BLOCKTYPE_TRANSFER, 5, false);
        Sha256Hash unconfirmedBeacon = insert(BlockType.BLOCKTYPE_BEACON, 5, false);
        expectedKept.add(unconfirmedTransfer);
        expectedKept.add(unconfirmedBeacon);

        int pruned = store.pruneBlockBytes(1L, 10L);

        assertEquals(expectedBlanked.size(), pruned);
        for (Sha256Hash hash : expectedBlanked) {
            assertTrue(store.isBlockPruned(hash), "eligible body must be blanked: " + hash);
        }
        for (Sha256Hash hash : expectedKept) {
            assertFalse(store.isBlockPruned(hash), "ineligible body must be untouched: " + hash);
        }
    }

    private Sha256Hash insert(BlockType type, long chainlength, boolean confirmed) throws Exception {
        Sha256Hash hash = Sha256Hash.of((type.name() + ":"
                + chainlength + ":" + confirmed).getBytes());
        try (PreparedStatement s = conn.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash, blocktype, "
                        + "chainlength, chainlengthlastupdate, confirmed, solid, inserttime) "
                        + "VALUES (?, 0, ?, ?, ?, ?, ?, ?, ?, 2, 0)")) {
            s.setBytes(1, hash.getBytes());
            s.setBytes(2, new byte[] { 1, 2, 3, 4 });
            s.setBytes(3, Sha256Hash.ZERO_HASH.getBytes());
            s.setBytes(4, Sha256Hash.ZERO_HASH.getBytes());
            s.setString(5, type.name());
            s.setLong(6, chainlength);
            s.setLong(7, chainlength);
            s.setBoolean(8, confirmed);
            s.executeUpdate();
        }
        return hash;
    }

    private static Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            return null;
        }
    }
}
