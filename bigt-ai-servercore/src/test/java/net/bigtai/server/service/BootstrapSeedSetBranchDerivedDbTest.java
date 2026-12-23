package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.math.BigInteger;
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
import net.bigtai.core.PQKey;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.GenesisValidatorSeeds;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * C2 (2026-12-22 consensus review): the bootstrap seed set must be a function
 * of the immutable genesis configuration plus the beacon's branch lifecycle
 * facts, never of which local stake rows happen to exist. Two real stores with
 * different local rows must derive the same seed set.
 */
public class BootstrapSeedSetBranchDerivedDbTest {

    private static final String DB_A = "bigtangle_bootstrap_seed_a";
    private static final String DB_B = "bigtangle_bootstrap_seed_b";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeA;
    private PostgreSQLFullBlockStore storeB;
    private Block genesis;
    private PQKey seedKey;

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
        seedKey = PQKey.createNew();
        System.setProperty(GenesisValidatorSeeds.PROPERTY,
                Utils.HEX.encode(seedKey.getPubKey()) + ":1000");
        storeA = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_A, USER, PASSWORD));
        storeB = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_B, USER, PASSWORD));
        storeA.create();
        storeB.create();
        genesis = UtilGeneseBlock.createGenesis(params);
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeA, storeB }) {
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        }
        // Different node-local rows: A has a stale/extra seed row, B has none.
        StakeRecord local = new StakeRecord(seedKey.getPubKey(), BigInteger.valueOf(1000), null);
        local.setActivatedEpoch(0L);
        storeA.saveStakeDeposit(local);
        PQKey unrelated = PQKey.createNew();
        StakeRecord extra = new StakeRecord(unrelated.getPubKey(), BigInteger.valueOf(500), null);
        extra.setActivatedEpoch(0L);
        storeB.saveStakeDeposit(extra);
    }

    @AfterEach
    public void tearDown() {
        System.clearProperty(GenesisValidatorSeeds.PROPERTY);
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
    public void differentLocalSeedRowsYieldTheSameBranchDerivedSeedSet() throws Exception {
        List<StakeRecord> a = seedSet(storeA);
        List<StakeRecord> b = seedSet(storeB);
        assertNotNull(a);
        assertNotNull(b);
        assertEquals(1, a.size(), "the configured genesis seed must be present regardless of local rows");
        assertEquals(1, b.size());
        assertTrue(Utils.HEX.encode(a.get(0).getPubkey()).equals(Utils.HEX.encode(seedKey.getPubKey())),
                "the configured seed identity is derived from configuration, not the local row");
        assertEquals(Utils.HEX.encode(a.get(0).getPubkey()), Utils.HEX.encode(b.get(0).getPubkey()));
        assertEquals(a.get(0).getAmount(), b.get(0).getAmount());
    }

    @SuppressWarnings("unchecked")
    private List<StakeRecord> seedSet(PostgreSQLFullBlockStore store) throws Exception {
        Method m = ServiceBaseCheck.class.getDeclaredMethod("genesisSeedDeposits",
                net.bigtai.store.BlockStoreInterface.class, Block.class, long.class);
        m.setAccessible(true);
        return (List<StakeRecord>) m.invoke(null, store, genesis, params.getSlotsPerEpoch());
    }
}
