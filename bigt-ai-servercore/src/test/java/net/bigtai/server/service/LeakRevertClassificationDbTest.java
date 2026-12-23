package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * 2026-12-22 review R-4: the inactivity-leak revert must classify its local
 * owner row deterministically. An unreadable store aborts before any
 * destructive write, a malformed owner value is dropped instead of retried
 * forever as a "transient" failure, and a missing owner row is an explicit
 * idempotent no-op.
 */
public class LeakRevertClassificationDbTest {

    private static final String DB = "bigtangle_leak_revert_classification";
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
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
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
    public void aMalformedOwnerRowIsDroppedInsteadOfRetriedForever() throws Exception {
        String ownerKey = "owner_" + boundary.getHashAsString();
        store.savePosState(CasperService.LEAK_SERVICE, ownerKey, "not-a-number".getBytes(StandardCharsets.UTF_8));
        store.savePosState(CasperService.LEAK_SERVICE, "owner_other",
                "7".getBytes(StandardCharsets.UTF_8));

        assertDoesNotThrow(() -> casper.revertInactivityLeak(boundary, store),
                "a deterministic malformed owner row must not abort the unconfirm batch forever");
        assertNull(store.getPosState(CasperService.LEAK_SERVICE, ownerKey),
                "the corrupt alias is removed once it cannot name an epoch");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "owner_other"),
                "another beacon's owner row is untouched");
    }

    @Test
    public void aMissingOwnerRowWithAnAppliedMarkerDefers() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, "applied_epoch_5",
                "1".getBytes(StandardCharsets.UTF_8));
        byte[] delta = "delta-value".getBytes(StandardCharsets.UTF_8);
        store.savePosState(CasperService.LEAK_SERVICE, "delta_5_aa", delta);

        assertThrows(TransientCheckException.class,
                () -> casper.revertInactivityLeak(boundary, store),
                "a missing owner row with durable applied leak state is ambiguous and must defer");
        assertArrayEquals("1".getBytes(StandardCharsets.UTF_8),
                store.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_5"));
        assertArrayEquals(delta, store.getPosState(CasperService.LEAK_SERVICE, "delta_5_aa"));
    }

    @Test
    public void aMissingOwnerRowWithNoLeakStateIsAnIdempotentNoOp() throws Exception {
        assertDoesNotThrow(() -> casper.revertInactivityLeak(boundary, store),
                "with no durable leak marker there is nothing this beacon can own");
        assertNull(store.getPosState(CasperService.LEAK_SERVICE,
                "owner_" + boundary.getHashAsString()));
    }

    @Test
    public void anUnreadableOwnerReadAbortsBeforeAnyDestructiveWrite() throws Exception {
        String ownerKey = "owner_" + boundary.getHashAsString();
        store.savePosState(CasperService.LEAK_SERVICE, ownerKey, "5".getBytes(StandardCharsets.UTF_8));
        store.savePosState(CasperService.LEAK_SERVICE, "applied_epoch_5",
                "1".getBytes(StandardCharsets.UTF_8));

        AtomicInteger destructiveWrites = new AtomicInteger();
        BlockStoreInterface unreadable = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if ("getPosState".equals(method.getName()) && args != null && args.length == 2
                            && CasperService.LEAK_SERVICE.equals(args[0])
                            && String.valueOf(args[1]).startsWith("owner_")) {
                        throw new BlockStoreException("injected owner-read failure");
                    }
                    if ("deletePosState".equals(method.getName())
                            || "savePosState".equals(method.getName())) {
                        destructiveWrites.incrementAndGet();
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause() == null ? e : e.getCause();
                    }
                });

        assertThrows(TransientCheckException.class,
                () -> casper.revertInactivityLeak(boundary, unreadable),
                "an unreadable owner row is missing chain state and must defer");
        assertEquals(0, destructiveWrites.get(),
                "no destructive write may run before the owner row is resolved");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, ownerKey));
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_5"));
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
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
