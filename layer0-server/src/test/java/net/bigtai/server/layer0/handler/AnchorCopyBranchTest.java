package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.bridge.LayerAnchor;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * 2026-12-21 review item 1: the anchor-copy rule read a node-local
 * (chain, height) row and rejected every copy, including the one on the branch
 * a node must reorg to. The conflict must be resolved on the candidate's own
 * branch.
 */
public class AnchorCopyBranchTest {

    private static final String DB = "bigtangle_anchor_branch_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final long HEIGHT = 7L;

    private NetworkParameters params;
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
    public void aCopyOnTheSiblingBranchIsNotAConflict() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        Block a1 = beacon(genesis, 1L, java.util.Set.of());
        Block b1 = beacon(genesis, 1L, java.util.Set.of());
        store.put(a1);
        store.put(b1);
        Block anchorA = anchorBlock(a1);
        store.put(anchorA);
        Block refA = beacon(a1, 2L, java.util.Set.of(anchorA.getHash()));
        store.put(refA);

        AnchorRecord recorded = new AnchorRecord("L1", Sha256Hash.of("head".getBytes()), HEIGHT,
                Sha256Hash.of("root".getBytes()), "sig", anchorA.getHash(), true);
        Block candidateB = anchorBlock(b1);

        assertFalse(L0AnchorHandler.anchorCopyOnSameBranch(candidateB, List.of(recorded), store),
                "a copy confirmed only on branch A must not block following branch B");
    }

    @Test
    public void aCopyOnTheSameBranchIsAConflict() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        Block a1 = beacon(genesis, 1L, java.util.Set.of());
        store.put(a1);
        Block anchorA = anchorBlock(a1);
        store.put(anchorA);
        Block refA = beacon(a1, 2L, java.util.Set.of(anchorA.getHash()));
        store.put(refA);
        AnchorRecord recorded = new AnchorRecord("L1", Sha256Hash.of("head".getBytes()), HEIGHT,
                Sha256Hash.of("root".getBytes()), "sig", anchorA.getHash(), true);

        Block sameBeacon = anchorBlock(refA);
        assertTrue(L0AnchorHandler.anchorCopyOnSameBranch(sameBeacon, List.of(recorded), store),
                "the confirmed anchor is on this beacon's ancestry");

        Block a3 = beacon(refA, 3L, java.util.Set.of());
        store.put(a3);
        Block descendant = anchorBlock(a3);
        assertTrue(L0AnchorHandler.anchorCopyOnSameBranch(descendant, List.of(recorded), store),
                "a descendant of the confirming beacon is on the same branch");
    }

    private long beaconNonce;

    private Block beacon(Block parent, long chainlength, java.util.Set<Sha256Hash> referenced) {
        Block block = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        block.setTime(block.getTimeSeconds() + (++beaconNonce));
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(referenced), chainlength).toByteArray());
        block.addTransaction(tx);
        return block;
    }

    private long anchorNonce;

    private Block anchorBlock(Block parent) throws Exception {
        Block block = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        block.setTime(block.getTimeSeconds() + (++anchorNonce));
        LayerAnchor anchor = new LayerAnchor("L1", "L1:" + HEIGHT,
                Sha256Hash.of("head".getBytes()), HEIGHT, Sha256Hash.of("root".getBytes()),
                new byte[] { 1 }, null);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        block.addTransaction(tx);
        return block;
    }
}
