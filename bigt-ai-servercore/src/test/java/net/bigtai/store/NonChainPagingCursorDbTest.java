package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * 2026-12-23 review item 23: non-chain paging must use a stable (height, hash)
 * cursor so more blocks at one height than the page limit are not skipped, and
 * it must propagate store errors instead of returning a silent partial page.
 */
public class NonChainPagingCursorDbTest {

    private static final String SCRATCH_DB = "bigtangle_nonchain_paging_it";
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
            } catch (SQLException ignored) {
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
    public void cursorPagesReachEveryBlockAtOneHeightBeyondThePageLimit() throws Exception {
        int count = 7;
        Map<String, Sha256Hash> hashByBody = new HashMap<>();
        try (PreparedStatement s = conn.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash,"
                        + " blocktype, chainlength, chainlengthlastupdate, confirmed, solid, inserttime)"
                        + " VALUES (?, 5, ?, ?, ?, 'BLOCKTYPE_TRANSFER', -1, 1000, false, 1, 1000)")) {
            byte[] zero = new byte[32];
            for (int i = 0; i < count; i++) {
                Sha256Hash h = Sha256Hash.of(("same-height-" + i).getBytes());
                hashByBody.put("block-" + i, h);
                s.setBytes(1, h.getBytes());
                s.setBytes(2, ("block-" + i).getBytes());
                s.setBytes(3, zero);
                s.setBytes(4, zero);
                s.executeUpdate();
            }
        }

        List<byte[]> all = new ArrayList<>();
        long afterHeight = 4;
        byte[] afterHash = null;
        // Ask for pages of 2: the old height-only cursor advanced to 6 and
        // skipped the remaining blocks at height 5.
        for (int page = 0; page < 10; page++) {
            List<byte[]> p = store.blocksFromNonChainHeigth(0, Long.MAX_VALUE, afterHeight,
                    afterHash, 2);
            if (p.isEmpty()) {
                break;
            }
            assertTrue(p.size() <= 2);
            all.addAll(p);
            // Continue after the last returned row's (height, hash).
            Sha256Hash last = hashByBody.get(new String(p.get(p.size() - 1)));
            afterHeight = 5;
            afterHash = last.getBytes();
        }
        assertEquals(count, all.size(), "every block at the shared height must be paged");

        List<byte[]> onePage = store.blocksFromNonChainHeigth(0, Long.MAX_VALUE, 2);
        assertEquals(2, onePage.size(), "legacy callers keep the bounded page size");
    }

    @Test
    public void storeFailureIsPropagatedNotSwallowedIntoPartialResult() throws Exception {
        store.close();
        assertThrows(BlockStoreException.class,
                () -> store.blocksFromNonChainHeigth(0, Long.MAX_VALUE, 2));
    }

    private Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                return DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("PostgreSQL not reachable for DB test: " + first.getMessage());
                return null;
            }
        }
    }
}
