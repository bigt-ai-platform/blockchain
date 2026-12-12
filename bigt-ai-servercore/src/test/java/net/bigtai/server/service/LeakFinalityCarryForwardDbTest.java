package net.bigtai.server.service;

import net.bigtai.store.PostgreSQLFullBlockStore;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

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
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.CasperService;

/**
 * 2026-12-20 review item 8: once finality was more than
 * {@code EVER_FINALIZED_MAX_STEPS} (4096) beacons behind, the ancestry scan hit
 * the cap, found no finality inside it and returned null, so the leak wrote
 * {@code pending_<epoch>} forever — exactly when the leak is needed. The
 * previous epoch's persisted finality state is now carried forward.
 */
public class LeakFinalityCarryForwardDbTest {

    private static final String DB = "bigtangle_leak_carry_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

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
    public void aLeakPastTheFinalityScanCapCarriesThePersistedStateForward() throws Exception {
        long slots = params.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        Block parent = genesis;
        int depth = 4_200;
        Block[] byLength = new Block[depth + 1];
        byLength[0] = genesis;
        for (int cl = 1; cl <= depth; cl++) {
            Block next = beacon(parent, cl);
            store.put(next);
            store.updateBlockEvaluationChainlength(next.getHash(), cl);
            byLength[cl] = next;
            parent = next;
        }

        long epoch = depth / slots - 1; // 524 at 8 slots
        Block boundary = byLength[(int) depth];
        CasperService casper = new CasperService();
        java.lang.reflect.Field f = CasperService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(casper, params);

        // The previous epoch's finality state, keyed exactly as the writer keys it.
        Block previousBoundary = byLength[(int) ((epoch - 1) * slots)];
        casper.getClass();
        String key = casper.leakFinalityKey(epoch - 1, boundary, store);
        store.savePosState(CasperService.LEAK_SERVICE, key,
                (previousBoundary.getHash().toString() + ":false:true:100")
                        .getBytes(StandardCharsets.UTF_8));

        casper.applyInactivityLeak(epoch, boundary, store);

        assertNull(store.getPosState(CasperService.LEAK_SERVICE, "pending_" + epoch),
                "the leak must not defer once the persisted finality state is available");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_" + epoch),
                "the leak applies with the carried-forward finality");
    }

    private Block beacon(Block parent, long chainlength) {
        Block block = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        return block;
    }
}
