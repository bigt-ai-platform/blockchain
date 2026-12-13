package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ServiceBaseCheck;

/**
 * 2026-12-21 review item 2 (verifier half): an output absent from a block this
 * node has CONFIRMED is a fabricated spend (Invalid), not a missing dependency
 * that defers forever.
 */
public class ConfirmedSourceMissingDbTest {

    private static final String DB = "bigtangle_confirmed_source_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private PostgreSQLFullBlockStore store;
    private NetworkParameters params;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + DB);
                s.execute("CREATE DATABASE " + DB);
            }
        } catch (SQLException e) {
            Assumptions.assumeTrue(false, "PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aConfirmedSourceMakesAnAbsentOutputInvalid() throws Exception {
        Block source = Block.setBlock7(params, Sha256Hash.of("prev".getBytes()),
                Sha256Hash.of("branch".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        store.put(source);
        store.updateBlockEvaluationConfirmed(source.getHash(), true);

        TransactionOutPoint fabricated = TransactionOutPoint.fromTransactionOutPoint4(params, 0,
                source.getHash(), Sha256Hash.of("fabricated-tx".getBytes()));
        assertTrue(ServiceBaseCheck.confirmedSourceMissing(fabricated, store));
    }

    @Test
    public void anUnknownSourceIsAMissingDependency() throws Exception {
        TransactionOutPoint unknown = TransactionOutPoint.fromTransactionOutPoint4(params, 0,
                Sha256Hash.of("unknown-block".getBytes()), Sha256Hash.of("tx".getBytes()));
        assertFalse(ServiceBaseCheck.confirmedSourceMissing(unknown, store));
    }
}
