package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import net.bigtai.server.data.AnchorRecord;

/**
 * 2026-12-19 review: an anchor record is identified by its CONTAINING block, not
 * by {@code (chainId, l1Height)}. Two anchors at the same height (a copied one
 * and the original) must coexist, and confirming/unconfirming one must not flip
 * the other.
 */
public class AnchorRecordKeyDbTest {

    private static final String DB = "bigtangle_anchor_key_it";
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
    public void twoAnchorsAtOneHeightCoexistAndConfirmIndependently() throws Exception {
        Sha256Hash blockA = Sha256Hash.of("block-A".getBytes());
        Sha256Hash blockB = Sha256Hash.of("block-B (copied anchor)".getBytes());
        Sha256Hash headA = Sha256Hash.of("head-A".getBytes());
        Sha256Hash headB = Sha256Hash.of("head-B".getBytes());
        Sha256Hash rootA = Sha256Hash.of("root-A".getBytes());
        Sha256Hash rootB = Sha256Hash.of("root-B".getBytes());

        store.saveAnchor(new AnchorRecord("L1", headA, 7, rootA, "sigA", blockA, false));
        store.saveAnchor(new AnchorRecord("L1", headB, 7, rootB, "sigB", blockB, false));

        assertNotNull(store.getAnchorByBlockHash(blockA), "the original record is stored");
        assertNotNull(store.getAnchorByBlockHash(blockB), "the copied record coexists");

        // Confirm the original; unconfirming the copy must not touch it.
        store.updateAnchorConfirmedByBlockHash(blockA, true);
        store.updateAnchorConfirmedByBlockHash(blockB, false);

        AnchorRecord afterA = store.getAnchorByBlockHash(blockA);
        AnchorRecord afterB = store.getAnchorByBlockHash(blockB);
        assertTrue(afterA.isConfirmed(), "the confirmed original stays confirmed");
        assertFalse(afterB.isConfirmed(), "the unconfirmed copy is not confirmed");
        assertEquals(headA, afterA.getL1RewardHeadHash());
        assertEquals(headB, afterB.getL1RewardHeadHash());

        // A height lookup with two rows prefers the confirmed one.
        AnchorRecord byHeight = store.getAnchorByChainIdAndHeight("L1", 7);
        assertNotNull(byHeight);
        assertTrue(byHeight.isConfirmed(), "the height lookup prefers the confirmed record");
        assertEquals(blockA, byHeight.getBlockHash());
    }
}
