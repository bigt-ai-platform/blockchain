package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * C1 (2026-12-22 consensus review): slashing-evidence proposer authentication
 * must never fall back to the node-local {@code validators_<epoch>} row. Two
 * real stores on the same chain holding different shared rows must BOTH defer
 * when the ancestry boundary is unavailable, never accept on one and reject on
 * the other.
 */
public class SlashingEvidenceNoLocalSnapshotFallbackDbTest {

    private static final String DB_A = "bigtangle_slash_evidence_a";
    private static final String DB_B = "bigtangle_slash_evidence_b";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long spe;
    private PostgreSQLFullBlockStore storeA;
    private PostgreSQLFullBlockStore storeB;
    private Block container;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_A, DB_B }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = new TestParams();
        spe = params.getSlotsPerEpoch();
        storeA = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_A, USER, PASSWORD));
        storeB = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_B, USER, PASSWORD));
        storeA.create();
        storeB.create();

        Block genesis = UtilGeneseBlock.createGenesis(params);
        container = beacon(genesis, 3 * spe + 1, Sha256Hash.of("missing-boundary-parent".getBytes()));
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeA, storeB }) {
            store.put(genesis);
            store.put(container);
        }
        // Different node-local shared rows, as after a reorg unwind on one node.
        storeA.savePosState("posvalidators", "validators_1",
                "01:10::".getBytes(StandardCharsets.UTF_8));
        storeB.savePosState("posvalidators", "validators_1",
                "02:10::".getBytes(StandardCharsets.UTF_8));
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeA, storeB }) {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignored) {
                    // best effort
                }
            }
        }
    }

    @Test
    public void bothStoresDeferWhenTheChainBoundaryIsUnavailable() {
        assertThrows(TransientCheckException.class,
                () -> StakeService.expectedProposerPubkeyForEvidence(container, 3 * spe + 1,
                        storeA, spe),
                "store A must defer rather than reading its node-local validators_1 row");
        assertThrows(TransientCheckException.class,
                () -> StakeService.expectedProposerPubkeyForEvidence(container, 3 * spe + 1,
                        storeB, spe),
                "store B must defer rather than reading its node-local validators_1 row");
    }

    @Test
    public void hasEvidenceSnapshotDoesNotFallBackToTheSharedRow() {
        assertThrows(TransientCheckException.class,
                () -> StakeService.hasEvidenceSnapshot(container, 3 * spe + 1, storeA, spe),
                "snapshot presence must be a chain fact, not the shared local row");
    }

    private Block beacon(Block parent, long slot, Sha256Hash prevRewardHash) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(slot);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(slot);
        ri.setPrevRewardHash(prevRewardHash);
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / spe, 0, parent.getHash());
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }
}
