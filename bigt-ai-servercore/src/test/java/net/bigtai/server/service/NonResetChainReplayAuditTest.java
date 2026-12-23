package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * C4 (2026-12-22 consensus review): every surviving chain must be able to
 * replay its own stored history under the current parser/size rules. These
 * tests use real stored bytes, not a mocked store: a clean history passes, a
 * non-minimal header or an over-limit transaction in history refuses startup.
 */
public class NonResetChainReplayAuditTest {

    private static final String DB = "bigtangle_replay_preflight";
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
    public void cleanStoredHistoryPassesTheReplayPreflight() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        assertTrue(store.get(genesis.getHash()) != null,
                "a fresh real store already holds the genesis block to replay");
        assertTrue(ConsensusHistoryPreflight.audit(store, params).isEmpty());
        ConsensusHistoryPreflight.assertReplayCompatible(store, params);
    }

    @Test
    public void nonMinimalStoredHeaderIsReportedAndRefusesStartup() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        byte[] raw = genesis.unsafeBitcoinSerialize();
        int typeLenOffset = 4 + 32 * 3 + 8 + 8;
        byte[] variant = new byte[raw.length + 2];
        System.arraycopy(raw, 0, variant, 0, typeLenOffset);
        variant[typeLenOffset] = (byte) 0xfd;
        variant[typeLenOffset + 1] = 0x10;
        variant[typeLenOffset + 2] = 0x00;
        System.arraycopy(raw, typeLenOffset + 1, variant, typeLenOffset + 3,
                raw.length - typeLenOffset - 1);
        Sha256Hash offendingHash = Sha256Hash.of("non-minimal-history".getBytes());
        insertRawBlock(offendingHash, variant);

        List<ConsensusHistoryPreflight.OffendingBlock> offending =
                ConsensusHistoryPreflight.audit(store, params);
        assertEquals(1, offending.size());
        assertEquals(offendingHash, offending.get(0).hash());
        assertTrue(offending.get(0).reason().contains("parser rejects stored bytes"),
                offending.get(0).reason());
        BlockStoreException rejected = assertThrows(BlockStoreException.class,
                () -> ConsensusHistoryPreflight.assertReplayCompatible(store, params));
        assertTrue(rejected.getMessage().contains("replay preflight FAILED"));
        assertTrue(rejected.getMessage().contains(offendingHash.toString()));
    }

    @Test
    public void historicalOversizedTransactionIsReportedAndRefusesStartup() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block oversized = Block.createBlock(params, genesis, genesis);
        oversized.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        oversized.setTime(1_700_000_001L);
        Transaction tx = new Transaction(params);
        tx.setData(new byte[NetworkParameters.MAX_TX_BYTES + 64]);
        oversized.addTransaction(tx);
        oversized.invalidateTransactionHashes();
        byte[] raw = oversized.unsafeBitcoinSerialize();
        Sha256Hash offendingHash = Sha256Hash.of("oversized-history".getBytes());
        insertRawBlock(offendingHash, raw);

        List<ConsensusHistoryPreflight.OffendingBlock> offending =
                ConsensusHistoryPreflight.audit(store, params);
        assertFalse(offending.isEmpty());
        assertEquals(offendingHash, offending.get(0).hash());
        assertTrue(offending.get(0).reason().contains("MAX_TX_BYTES"),
                offending.get(0).reason());
        assertThrows(BlockStoreException.class,
                () -> ConsensusHistoryPreflight.assertReplayCompatible(store, params));
    }

    @Test
    public void historicalOverSigopBlockIsReportedAndRefusesStartup() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block overSigop = Block.createBlock(params, genesis, genesis);
        overSigop.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        overSigop.setTime(1_700_000_002L);
        int ops = (NetworkParameters.MAX_BLOCK_SIGOPS / 20) + 2;
        byte[] script = new byte[ops];
        Arrays.fill(script, (byte) 0xae); // OP_CHECKMULTISIG (counted as 20 sigops)
        Transaction tx = new Transaction(params);
        tx.addOutput(new TransactionOutput(params, tx, Coin.valueOf(1), script));
        overSigop.addTransaction(tx);
        overSigop.invalidateTransactionHashes();
        assertTrue(tx.getSigOpCount() > NetworkParameters.MAX_BLOCK_SIGOPS,
                "fixture must exceed the consensus sigop ceiling");
        byte[] raw = overSigop.unsafeBitcoinSerialize();
        Sha256Hash offendingHash = Sha256Hash.of("over-sigop-history".getBytes());
        insertRawBlock(offendingHash, raw);

        List<ConsensusHistoryPreflight.OffendingBlock> offending =
                ConsensusHistoryPreflight.audit(store, params);
        assertFalse(offending.isEmpty());
        assertEquals(offendingHash, offending.get(0).hash());
        assertTrue(offending.get(0).reason().contains("MAX_BLOCK_SIGOPS"),
                offending.get(0).reason());
        assertThrows(BlockStoreException.class,
                () -> ConsensusHistoryPreflight.assertReplayCompatible(store, params));
    }

    private void insertRawBlock(Sha256Hash hash, byte[] raw) throws SQLException {
        try (PreparedStatement s = store.getConnection().prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash, blocktype, "
                        + "chainlength, chainlengthlastupdate, confirmed, solid, inserttime) "
                        + "VALUES (?, 0, ?, ?, ?, 'BLOCKTYPE_GENESIS', 0, 0, TRUE, 2, 0)")) {
            s.setBytes(1, hash.getBytes());
            s.setBytes(2, raw);
            s.setBytes(3, Sha256Hash.ZERO_HASH.getBytes());
            s.setBytes(4, Sha256Hash.ZERO_HASH.getBytes());
            s.executeUpdate();
        }
    }
}
