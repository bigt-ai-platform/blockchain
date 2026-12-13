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

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;

/**
 * 2026-12-21 review item 33: the EXIT nonce was bound only to the wrapper's
 * parent chainlength +/-1, so the same signed exit could be replayed inside
 * that window. The applied nonce is a chain fact now.
 */
public class ExitNonceReplayDbTest {

    private static final String DB = "bigtangle_exit_nonce_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private PostgreSQLFullBlockStore store;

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
        NetworkParameters params = TestParams.get();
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
    public void aUsedExitNonceCannotBeReplayedFromAnotherBlock() throws Exception {
        String pubkey = "ab".repeat(32);
        long nonce = 42L;
        Sha256Hash first = Sha256Hash.of("exit-block-1".getBytes());
        Sha256Hash replay = Sha256Hash.of("exit-block-2".getBytes());
        store.savePosState(StakeService.EXIT_NONCE_SERVICE, pubkey + ":" + nonce, first.getBytes());

        assertFalse(StakeService.exitNonceAlreadyUsed(store, pubkey, nonce, first),
                "re-validating the applying block stays idempotent");
        assertTrue(StakeService.exitNonceAlreadyUsed(store, pubkey, nonce, replay),
                "the same signed exit in another block is a replay");
        assertFalse(StakeService.exitNonceAlreadyUsed(store, pubkey, nonce + 1, replay),
                "a different nonce is a different request");
    }
}
