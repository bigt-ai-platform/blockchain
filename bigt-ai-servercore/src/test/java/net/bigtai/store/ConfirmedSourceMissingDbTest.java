package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;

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
        // Confirmation is durable provenance from a canonically confirmed
        // beacon, not the node-local blocks.confirmed flag.
        Sha256Hash beacon = confirmedReward(1L);
        store.updateBlockEvaluationConfirmedBatch(List.of(source.getHash()), List.of(2L),
                List.of(beacon));
        store.updateBlockEvaluationConfirmed(source.getHash(), false);

        TransactionOutPoint fabricated = TransactionOutPoint.fromTransactionOutPoint4(params, 0,
                source.getHash(), Sha256Hash.of("fabricated-tx".getBytes()));
        assertTrue(ServiceBaseCheck.confirmedSourceMissing(fabricated, store),
                "a canonically confirmed source is still confirmed when the local flag is stale");
    }

    @Test
    public void aStaleLocalConfirmedFlagAloneDoesNotMakeASourceConfirmed() throws Exception {
        Block source = Block.setBlock7(params, Sha256Hash.of("prev2".getBytes()),
                Sha256Hash.of("branch2".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        store.put(source);
        store.updateBlockEvaluationConfirmed(source.getHash(), true);

        TransactionOutPoint fabricated = TransactionOutPoint.fromTransactionOutPoint4(params, 0,
                source.getHash(), Sha256Hash.of("fabricated-tx-2".getBytes()));
        assertFalse(ServiceBaseCheck.confirmedSourceMissing(fabricated, store),
                "a stale node-local blocks.confirmed flag must not fabricate a confirmed source");
    }

    @Test
    public void anUnreadableConfirmationDefersInsteadOfBecomingFalse() throws Exception {
        Block source = Block.setBlock7(params, Sha256Hash.of("prev3".getBytes()),
                Sha256Hash.of("branch3".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        store.put(source);
        Sha256Hash beacon = confirmedReward(1L);
        store.updateBlockEvaluationConfirmedBatch(List.of(source.getHash()), List.of(2L),
                List.of(beacon));
        store.updateBlockEvaluationConfirmed(source.getHash(), false);

        BlockStoreInterface unreadable = intercept(store, (name, args) -> {
            if ("getConfirmingBeacon".equals(name) && source.getHash().equals(args[0])) {
                throw new BlockStoreException("injected confirmation read failure");
            }
            return DELEGATE;
        });
        TransactionOutPoint fabricated = TransactionOutPoint.fromTransactionOutPoint4(params, 0,
                source.getHash(), Sha256Hash.of("fabricated-tx-3".getBytes()));
        assertThrows(TransientCheckException.class,
                () -> ServiceBaseCheck.confirmedSourceMissing(fabricated, unreadable),
                "an unreadable canonical confirmation must defer, not become Invalid");
    }

    @Test
    public void anUnknownSourceIsAMissingDependency() throws Exception {
        TransactionOutPoint unknown = TransactionOutPoint.fromTransactionOutPoint4(params, 0,
                Sha256Hash.of("unknown-block".getBytes()), Sha256Hash.of("tx".getBytes()));
        assertFalse(ServiceBaseCheck.confirmedSourceMissing(unknown, store));
    }

    private Sha256Hash confirmedReward(long chainlength) throws Exception {
        Sha256Hash beacon = Sha256Hash.of(("beacon-" + chainlength).getBytes(StandardCharsets.UTF_8));
        store.insertReward(beacon, Sha256Hash.ZERO_HASH, chainlength);
        store.updateRewardConfirmed(beacon, true);
        return beacon;
    }

    private interface Interceptor {
        Object intercept(String method, Object[] args) throws Throwable;
    }

    private static final Object DELEGATE = new Object();

    private static BlockStoreInterface intercept(BlockStoreInterface delegate, Interceptor interceptor) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                ConfirmedSourceMissingDbTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    Object override = interceptor.intercept(method.getName(), args);
                    if (override != DELEGATE) {
                        return override;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
