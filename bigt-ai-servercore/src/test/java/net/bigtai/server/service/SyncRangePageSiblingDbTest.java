package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * 2026-12-20 review item 4: the range page is selected by HEIGHT, not by
 * chainlength, so an honest page can contain a sibling beacon and an older
 * referenced block. The old validator required every beacon to be in the
 * window and linked in page order; every honest peer then looked invalid, was
 * quarantined after three cycles, and the node could not sync past that
 * chainlength.
 *
 * <p>Database-backed: the page is produced by the real
 * {@code blocksFromChainLength} query against a store holding a sibling beacon
 * and an older block in the height window.
 */
public class SyncRangePageSiblingDbTest {

    private static final String DB = "bigtangle_sync_page_it";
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
    public void anHonestPageWithASiblingAndAnOlderBlockIsValid() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);

        Block b10 = beacon(genesis, 10L, 20L, 0L);
        Block b11 = beacon(b10, 11L, 21L, 0L);
        Block sibling11 = beacon(b10, 11L, 21L, 1L); // same parent, different bytes
        Block b12 = beacon(b11, 12L, 22L, 0L);

        // An older referenced block whose height is inside the window but whose
        // chainlength is below start.
        Block older = Block.createBlock(params, b10, b10);
        older.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        older.setHeight(20L);
        older.setTime(older.getTimeSeconds() + 5);
        store.put(older);
        store.updateBlockEvaluationChainlength(older.getHash(), 9L);

        List<Block> page = page(10L, 12L);

        assertTrue(page.stream().anyMatch(b -> b.getBlockType() == BlockType.BLOCKTYPE_BEACON
                        && b.getHash().equals(sibling11.getHash())),
                "precondition: the page really contains the sibling beacon");
        assertTrue(page.stream().anyMatch(b -> b.getHash().equals(older.getHash())),
                "precondition: the height window really pulls in the older block");

        assertTrue(SyncBlockService.isValidRangePage(page, 10L, 12L),
                "a linked canonical run must be accepted even with siblings and older blocks present");
    }

    @Test
    public void aPageWithNoInWindowBeaconIsNotProgress() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        Block older = Block.createBlock(params, genesis, genesis);
        older.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        store.put(older);
        // In the requested chainlength window but NOT a beacon: the page has a
        // block inside the window and still carries no beacon progress.
        store.updateBlockEvaluationChainlength(older.getHash(), 11L);

        List<Block> page = page(10L, 12L);
        assertFalse(SyncBlockService.isValidRangePage(page, 10L, 12L));
    }

    private List<Block> page(long start, long end) throws Exception {
        List<Block> page = new ArrayList<>();
        for (byte[] raw : store.blocksFromChainLength(start, end)) {
            page.add(params.getDefaultSerializer().makeBlock(raw));
        }
        page.sort((a, b) -> {
            int byHeight = Long.compare(a.getHeight(), b.getHeight());
            return byHeight != 0 ? byHeight
                    : a.getHash().toString().compareTo(b.getHash().toString());
        });
        return page;
    }

    private Block beacon(Block prev, long chainlength, long height, long timeOffset) throws Exception {
        Block block = Block.createBlock(params, prev, prev);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(height);
        block.setTime(block.getTimeSeconds() + timeOffset);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prev.getHash(), new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        return block;
    }
}
