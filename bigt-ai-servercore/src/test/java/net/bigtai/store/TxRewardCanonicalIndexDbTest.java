package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * K3 (2026-12-07 review): the schema refuses two CONFIRMED reward blocks at the
 * same chainlength. Parallel (unconfirmed) siblings may still share one while
 * fork choice decides.
 *
 * <p>Runs against a scratch PostgreSQL database; skipped when none is
 * reachable.
 */
public class TxRewardCanonicalIndexDbTest {

    private static final String DB = "bigtangle_txreward_canonical";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance;
        try {
            maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                maintenance = DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        NetworkParameters params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() {
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    @Test
    public void twoConfirmedRowsAtOneChainlengthAreRefused() throws Exception {
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash a = Sha256Hash.of("a".getBytes());
        Sha256Hash b = Sha256Hash.of("b".getBytes());
        store.insertReward(a, prev, 7L);
        store.updateRewardConfirmed(a, true);

        store.insertReward(b, prev, 7L);
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> store.updateRewardConfirmed(b, true),
                "a second confirmed sibling at one chainlength must be deferred by the schema");
    }

    @Test
    public void aReorgUnconfirmsTheOldBlockBeforeConfirmingTheNew() throws Exception {
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash oldHead = Sha256Hash.of("old-head".getBytes());
        Sha256Hash newHead = Sha256Hash.of("new-head".getBytes());
        store.insertReward(oldHead, prev, 9L);
        store.updateRewardConfirmed(oldHead, true);

        // A reorg unconfirms the abandoned block on the same position first...
        store.updateRewardConfirmed(oldHead, false);
        // ... then confirms the winner. The canonical index must allow this.
        store.insertReward(newHead, prev, 9L);
        store.updateRewardConfirmed(newHead, true);

        assertTrue(store.getRewardConfirmed(newHead));
        assertFalse(store.getRewardConfirmed(oldHead));
    }

    @Test
    public void parallelUnconfirmedSiblingsMayShareAChainlength() throws Exception {
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        store.insertReward(Sha256Hash.of("x".getBytes()), prev, 8L);
        store.insertReward(Sha256Hash.of("y".getBytes()), prev, 8L);
        assertTrue(store.getRewardConfirmed(Sha256Hash.of("x".getBytes())) == false);
    }
}
