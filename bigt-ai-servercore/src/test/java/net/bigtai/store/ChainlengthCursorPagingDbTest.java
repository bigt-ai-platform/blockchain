package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * 2026-12-20 review item 17: one chainlength's height window can hold more rows
 * than the server page cap (cheap sibling blocks at a single height). The
 * unpaged query throws and the sync step cannot be halved below one, so that
 * chainlength was unsyncable forever. The paged query uses a composite
 * {@code (height, hash)} cursor so siblings at the same height still advance.
 */
public class ChainlengthCursorPagingDbTest {

    private static final String DB = "bigtangle_sync_paging_it";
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
    public void sameHeightSiblingsAreAllReachableByCursor() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        Set<String> expected = new HashSet<>();
        int rows = 25;
        for (int i = 0; i < rows; i++) {
            Block block = Block.createBlock(params, genesis, genesis);
            block.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
            block.setHeight(5L); // every sibling shares the height
            block.setTime(block.getTimeSeconds() + i + 1);
            store.put(block);
            store.updateBlockEvaluationChainlength(block.getHash(), 10L);
            expected.add(block.getHash().toString());
        }

        Set<String> seen = new HashSet<>();
        long afterHeight = -1L;
        byte[] afterHash = null;
        int pages = 0;
        while (true) {
            List<byte[]> page = store.blocksFromChainLength(10L, 10L, afterHeight, afterHash, 10);
            if (page.isEmpty()) {
                break;
            }
            pages++;
            Block last = null;
            for (byte[] raw : page) {
                Block block = params.getDefaultSerializer().makeBlock(raw);
                seen.add(block.getHash().toString());
                if (last == null || compare(block, last) > 0) {
                    last = block;
                }
            }
            afterHeight = last.getHeight();
            afterHash = last.getHash().getBytes();
        }

        assertEquals(3, pages, "25 rows at limit 10 are three pages");
        assertEquals(expected, seen, "every same-height sibling is reachable exactly once");
        assertEquals(rows, seen.size());
        assertTrue(seen.containsAll(expected));
    }

    @Test
    public void thePagedEndpointClampsTheRangeAndLimit() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);

        org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> store.blocksFromChainLength(0L, 10_000L, -1L, null, 10),
                "a range larger than the page cap must be rejected");
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                () -> store.blocksFromChainLength(0L, 10L, -1L, null, Integer.MAX_VALUE));
    }

    private static int compare(Block a, Block b) {
        int byHeight = Long.compare(a.getHeight(), b.getHeight());
        return byHeight != 0 ? byHeight : a.getHash().toString().compareTo(b.getHash().toString());
    }
}
