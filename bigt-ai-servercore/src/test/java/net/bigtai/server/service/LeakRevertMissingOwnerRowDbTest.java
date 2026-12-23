package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * C3: a missing owner row is an idempotent no-op only when no durable leak
 * state proves the beacon may have applied one. An applied marker with no owner
 * row is ambiguous and must defer.
 */
public class LeakRevertMissingOwnerRowDbTest {

    private static final String DB = "bigtangle_leak_missing_owner";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private CasperService casper;
    private Block boundary;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = new TestParams();
        store = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        casper = new CasperService();
        set(casper, "networkParameters", params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        boundary = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 1_700_000_000L, 0);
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
    public void missingOwnerRowWithOrphanedDeltaAndDoneRowsDefers() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, "delta_5_aa", "1".getBytes());
        store.savePosState(CasperService.LEAK_SERVICE, "done_5_aa", new byte[] { 1 });
        assertThrows(TransientCheckException.class,
                () -> casper.revertInactivityLeak(boundary, store),
                "orphaned delta/done rows prove a leak may have applied even without an applied marker");
    }

    @Test
    public void missingOwnerRowWithOrphanedRevertRowsDefers() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, "revert_5_aa", "7".getBytes());
        store.savePosState(CasperService.LEAK_SERVICE, "brevert_5_aa", new byte[] { 1 });
        assertThrows(TransientCheckException.class,
                () -> casper.revertInactivityLeak(boundary, store));
    }

    @Test
    public void missingOwnerRowWithAppliedMarkerDefers() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, "applied_epoch_5", new byte[] { 1 });
        store.savePosState(CasperService.LEAK_SERVICE, "delta_5_aa", "1".getBytes());
        assertThrows(TransientCheckException.class,
                () -> casper.revertInactivityLeak(boundary, store));
    }

    @Test
    public void missingOwnerRowWithoutLeakStateIsANoOp() {
        assertDoesNotThrow(() -> casper.revertInactivityLeak(boundary, store));
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
