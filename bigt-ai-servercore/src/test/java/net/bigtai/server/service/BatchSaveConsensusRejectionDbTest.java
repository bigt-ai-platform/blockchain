package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.Coin;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.store.BlockStoreService;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * 2026-12-22 review: the producer batch shortcut must reject a consensus fail
 * state BEFORE connect/store.put/broadcast. Previously addNonChain logged the
 * FailState and still connected the block, and saveBatchBlock announced the
 * Invalid block to the mesh.
 *
 * <p>These are real-store producer-path regressions: they build an oversized
 * transaction and an over-sigop transaction, call the real
 * {@code BlockSaveService.saveBatchBlock}, and assert the block is absent from
 * the store and was never announced.</p>
 */
public class BatchSaveConsensusRejectionDbTest {

    private static final String DB = "bigtangle_batch_save_reject";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;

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
        params = TestParams.get();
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
    public void oversizedBatchTransactionIsRejectedBeforePersistenceAndBroadcast() throws Exception {
        Block block = batchBlock();
        Transaction tx = new Transaction(params);
        tx.setData(new byte[NetworkParameters.MAX_TX_BYTES + 1]);
        block.addTransaction(tx);

        assertRejectedBeforePersistence(block);
    }

    @Test
    public void overSigopBatchTransactionIsRejectedBeforePersistenceAndBroadcast() throws Exception {
        Block block = batchBlock();
        int ops = (NetworkParameters.MAX_BLOCK_SIGOPS / 20) + 2;
        byte[] script = new byte[ops];
        Arrays.fill(script, (byte) 0xae); // OP_CHECKMULTISIG (counted as 20 sigops)
        Transaction tx = new Transaction(params);
        tx.addOutput(new TransactionOutput(params, tx, Coin.valueOf(1), script));
        block.addTransaction(tx);
        assertTrue(tx.getSigOpCount() > NetworkParameters.MAX_BLOCK_SIGOPS,
                "fixture must exceed the block sigop ceiling");

        assertRejectedBeforePersistence(block);
    }

    private Block batchBlock() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setTime(genesis.getTimeSeconds() + 1);
        return block;
    }

    private void assertRejectedBeforePersistence(Block block) throws Exception {
        RecordingSaveService service = new RecordingSaveService(params);
        VerificationException thrown = assertThrows(VerificationException.class,
                () -> service.saveBatchBlock(block, store),
                "the batch producer path must reject a consensus-invalid block");
        assertTrue(thrown.getMessage() != null && thrown.getMessage().contains("batch block failed"),
                "unexpected rejection: " + thrown);
        assertNull(store.get(block.getHash()),
                "the rejected batch block must be absent from the store");
        assertNull(store.getBlockEvaluationsByhashs(block.getHash()),
                "no evaluation row may be persisted for a rejected batch block");
        assertTrue(service.broadcasts.isEmpty(),
                "the rejected batch block must never be broadcast");
    }

    private static final class RecordingSaveService extends BlockSaveService {
        final List<Block> broadcasts = new ArrayList<>();

        RecordingSaveService(NetworkParameters params) {
            this.networkParameters = params;
            this.blockgraph = new TestBlockStoreService(params);
        }

        @Override
        public void broadcastBlock(Block block) {
            broadcasts.add(block);
        }
    }

    private static final class TestBlockStoreService extends BlockStoreService {
        TestBlockStoreService(NetworkParameters params) {
            this.networkParameters = params;
            ServerConfiguration cfg = mock(ServerConfiguration.class);
            when(cfg.isPrunedServermode()).thenReturn(false);
            setField(this, "serverConfiguration", cfg);
            CacheBlockService cache = new CacheBlockService();
            ObjectMapper mapper = net.bigtai.utils.Json.jsonmapper();
            cache.jsonmapper = mapper;
            this.cacheBlockService = cache;
            this.jsonmapper = mapper;
        }

        private static void setField(Object target, String name, Object value) {
            Class<?> c = target.getClass();
            while (c != null) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    f.set(target, value);
                    return;
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            }
            throw new IllegalStateException("missing field " + name);
        }
    }
}
