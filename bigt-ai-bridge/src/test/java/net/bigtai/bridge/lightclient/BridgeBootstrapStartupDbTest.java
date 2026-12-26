package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.TestParams;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * Finding 5 (2026-12-26 review): the startup bootstrap guard's empty-prefix
 * key scan must work against the real PostgreSQL pos_state table, not only an
 * in-memory proxy. Skipped when no PostgreSQL is reachable.
 */
class BridgeBootstrapStartupDbTest {

    private static final String DB = "bigtangle_bridge_bootstrap_guard";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private PostgreSQLFullBlockStore store;
    private ValidatorSetSnapshot set;

    @BeforeEach
    void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + DB);
                s.execute("CREATE DATABASE " + DB);
            }
        } catch (Exception e) {
            Assumptions.assumeTrue(false,
                    "PostgreSQL is required for the bridge bootstrap DB test (" + e.getMessage() + ")");
            throw new IllegalStateException(e);
        }
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(PQKey.createNew().getPubKey(), BigInteger.TEN)));
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    private static TestParams paramsWith(String checkpointHex) {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setBridgeBootstrapStates(Map.of("L0",
                "0:" + checkpointHex + ":" + Utils.HEX.encode(
                        ValidatorSetSnapshot.of(List.of(
                                new ValidatorSetSnapshot.Validator(PQKey.createNew().getPubKey(),
                                        BigInteger.TEN))).toByteArray())));
        return params;
    }

    @Test
    void emptyRealStorePassesWithNoBootstrapSpecs() {
        TestParams empty = new TestParams();
        empty.setBridgeLightClientEnabled(true);
        empty.setBridgeBootstrapStates(Map.of());
        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(store, empty));
    }

    @Test
    void storedCurrentStateWithoutConfiguredBootstrapIsRefusedByRealSqlScan() throws Exception {
        Sha256Hash checkpoint = Sha256Hash.of("db-bootstrap-current".getBytes());
        BridgeLightClientState state = new BridgeLightClientState("L0", 1, checkpoint,
                Sha256Hash.of("db-bootstrap-root".getBytes()), set);
        store.savePosState(BridgeLightClientStore.SERVICE,
                BridgeLightClientStore.currentKey("L0"), BridgeLightClientStore.encode(state));

        TestParams missing = new TestParams();
        missing.setBridgeLightClientEnabled(true);
        missing.setBridgeBootstrapStates(Map.of());
        BlockStoreException error = assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store, missing),
                "the real empty-prefix pos_state scan must find the stored L0 state");
        assertTrue(error.getMessage().contains("bridge bootstrap preflight FAILED for L0"),
                error.getMessage());

        TestParams configured = paramsWith(
                Sha256Hash.of("db-bootstrap-origin".getBytes()).toString());
        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(store, configured),
                "a configured bootstrap for the stored source chain must pass");
    }
}
