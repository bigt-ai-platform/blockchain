package net.bigtai.server.service.base;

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
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * Review 2026-12-22 follow-up: the order-funding veto walk must anchor on
 * canonical confirmation, never the node-local {@code blocks.confirmed} flag.
 * A stale local flag otherwise changes whether an order spends vetoed value on
 * one node only; unreadable evidence must defer.
 */
class OrderFundingSupportDbTest {

    private static final String DB = "bigtangle_order_funding_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private Block genesis;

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
        genesis = UtilGeneseBlock.createGenesis(params);
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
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
    public void canonicallyConfirmedFundingAnchorsEvenWhenTheLocalFlagIsClear() throws Exception {
        Block vetoed = blockWithInput(BlockType.BLOCKTYPE_TRANSFER, Sha256Hash.ZERO_HASH, "vetoed-1", 1);
        store.put(vetoed);
        store.updateBlockEvaluationChainlength(vetoed.getHash(), 1L);
        store.updateBlockEvaluationSolid(vetoed.getHash(), -10L);

        Block transfer = blockWithInput(BlockType.BLOCKTYPE_TRANSFER, vetoed.getHash(), "transfer-1", 2);
        store.put(transfer);
        store.updateBlockEvaluationChainlength(transfer.getHash(), 2L);
        store.updateBlockEvaluationSolid(transfer.getHash(), 0L);
        Sha256Hash beacon = confirmedReward(1L);
        store.updateBlockEvaluationConfirmedBatch(List.of(transfer.getHash()), List.of(2L),
                List.of(beacon));
        store.updateBlockEvaluationConfirmed(transfer.getHash(), false);

        Block order = blockWithInput(BlockType.BLOCKTYPE_ORDER_OPEN, transfer.getHash(), "order-1", 3);
        assertFalse(OrderFundingSupport.spendsVetoedFunding(order, store),
                "a canonically confirmed funding block anchors the walk despite a stale local flag");
    }

    @Test
    public void aStaleLocalConfirmedFlagDoesNotAnchorAVetoedFundingChain() throws Exception {
        Block vetoed = blockWithInput(BlockType.BLOCKTYPE_TRANSFER, Sha256Hash.ZERO_HASH, "vetoed-2", 4);
        store.put(vetoed);
        store.updateBlockEvaluationChainlength(vetoed.getHash(), 1L);
        store.updateBlockEvaluationSolid(vetoed.getHash(), -10L);

        Block transfer = blockWithInput(BlockType.BLOCKTYPE_TRANSFER, vetoed.getHash(), "transfer-2", 5);
        store.put(transfer);
        store.updateBlockEvaluationChainlength(transfer.getHash(), 2L);
        store.updateBlockEvaluationConfirmed(transfer.getHash(), true);

        Block order = blockWithInput(BlockType.BLOCKTYPE_ORDER_OPEN, transfer.getHash(), "order-2", 6);
        assertTrue(OrderFundingSupport.spendsVetoedFunding(order, store),
                "a stale local confirmed flag must not hide an unconfirmed funding source's vetoed ancestor");
    }

    @Test
    public void anUnreadableFundingEvaluationDefers() throws Exception {
        Block transfer = blockWithInput(BlockType.BLOCKTYPE_TRANSFER, Sha256Hash.ZERO_HASH, "transfer-3", 7);
        store.put(transfer);
        store.updateBlockEvaluationChainlength(transfer.getHash(), 2L);
        Block order = blockWithInput(BlockType.BLOCKTYPE_ORDER_OPEN, transfer.getHash(), "order-3", 8);

        BlockStoreInterface failing = intercept(store, (name, args) -> {
            if ("getBlockEvaluationsByhashs".equals(name) && transfer.getHash().equals(args[0])) {
                throw new BlockStoreException("injected funding evaluation read failure");
            }
            return DELEGATE;
        });
        assertThrows(TransientCheckException.class,
                () -> OrderFundingSupport.spendsVetoedFunding(order, failing),
                "an unreadable funding evaluation must defer, not become a non-veto verdict");
    }

    @Test
    public void anUnreadableCanonicalFundingConfirmationDefers() throws Exception {
        Block vetoed = blockWithInput(BlockType.BLOCKTYPE_TRANSFER, Sha256Hash.ZERO_HASH, "vetoed-4", 9);
        store.put(vetoed);
        store.updateBlockEvaluationChainlength(vetoed.getHash(), 1L);
        store.updateBlockEvaluationSolid(vetoed.getHash(), -10L);

        Block transfer = blockWithInput(BlockType.BLOCKTYPE_TRANSFER, vetoed.getHash(), "transfer-4", 10);
        store.put(transfer);
        store.updateBlockEvaluationChainlength(transfer.getHash(), 2L);
        store.updateBlockEvaluationConfirmed(transfer.getHash(), true);

        Block order = blockWithInput(BlockType.BLOCKTYPE_ORDER_OPEN, transfer.getHash(), "order-4", 11);
        BlockStoreInterface failing = intercept(store, (name, args) -> {
            if ("getConfirmingBeacon".equals(name) && transfer.getHash().equals(args[0])) {
                throw new BlockStoreException("injected canonical confirmation read failure");
            }
            return DELEGATE;
        });
        assertThrows(TransientCheckException.class,
                () -> OrderFundingSupport.spendsVetoedFunding(order, failing),
                "an unreadable canonical funding confirmation must defer");
    }

    private Block blockWithInput(BlockType type, Sha256Hash dependency, String salt, int ordinal)
            throws Exception {
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(type);
        block.setHeight(2);
        block.setTime(1_700_000_000L + ordinal * 1_000L);
        Transaction tx = new Transaction(params);
        if (!Sha256Hash.ZERO_HASH.equals(dependency)) {
            tx.addInput(dependency, Sha256Hash.of(("tx-" + salt).getBytes(StandardCharsets.UTF_8)), 0,
                    new Script(new byte[] {}));
        }
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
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
                OrderFundingSupportDbTest.class.getClassLoader(),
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
