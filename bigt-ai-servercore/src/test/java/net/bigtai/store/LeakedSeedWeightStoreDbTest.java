package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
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

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.CasperService;

/**
 * H3 (2026-12-09 review): the store-derived ancestry set is the PRE-leak value
 * for a weight-only leak (a genesis seed has no bond to replace), so a leaked
 * seed kept full weight in the fold, {@code isEpochFinalized} and
 * {@code evaluateLeakEpoch} and finality could never reach 2/3. The store now
 * applies those deltas, bounded by the read epoch.
 *
 * <p>Runs against a scratch PostgreSQL database; skipped when none is reachable.
 */
public class LeakedSeedWeightStoreDbTest {

    private static final String SCRATCH_DB = "bigtangle_leaked_seed_h3";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private Block anchor;
    private byte[] pubkey;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        try {
            store = new PostgreSQLFullBlockStore(params = TestParams.get(),
                    DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD));
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        store.create();

        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        anchor = beacon(genesis, 640);
        store.put(anchor);
        store.updateBlockEvaluationChainlength(anchor.getHash(), 640);
        store.updateBlockEvaluationConfirmed(anchor.getHash(), true);

        pubkey = Sha256Hash.of("h3-seed".getBytes()).getBytes();
        StakeRecord seed = new StakeRecord(pubkey, BigInteger.valueOf(40), null);
        seed.setActivatedEpoch(0);
        store.saveStakeDeposit(seed);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aWeightOnlyLeakIsSubtractedFromTheAncestryRead() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, deltaKey(5L),
                "v2:40:0:40".getBytes(StandardCharsets.UTF_8));

        assertEquals(0, seedAmount(5L).compareTo(BigInteger.ZERO),
                "the weight-only leak must reduce the chain-derived weight");
    }

    @Test
    public void aLeakAfterTheReadEpochIsNotApplied() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, deltaKey(5L),
                "v2:40:0:40".getBytes(StandardCharsets.UTF_8));

        assertEquals(0, seedAmount(4L).compareTo(BigInteger.valueOf(40)),
                "a later leak is not part of an earlier epoch's set");
    }

    @Test
    public void aValueRealLeakIsNotSubtractedAgain() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, deltaKey(5L),
                "v3:40:0:40:aa:bb:0:0:cc:dd:0".getBytes(StandardCharsets.UTF_8));

        assertEquals(0, seedAmount(5L).compareTo(BigInteger.valueOf(40)),
                "a value-real leak already reduced the bonds; do not subtract again");
    }

    private BigInteger seedAmount(long epoch) throws Exception {
        List<StakeRecord> set = store.getActiveStakeDepositsOnAncestry(epoch, anchor.getHash());
        for (StakeRecord r : set) {
            if (java.util.Arrays.equals(r.getPubkey(), pubkey)) {
                return r.getAmount();
            }
        }
        return BigInteger.valueOf(-1);
    }

    private String deltaKey(long epoch) {
        return "delta_" + epoch + "_" + Utils.HEX.encode(pubkey);
    }

    private Block beacon(Block parent, long chainlength) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                return DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
    }
}
