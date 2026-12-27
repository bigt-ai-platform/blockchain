package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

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
 * N4 (2026-12-25 review): a bondless validator with no configured genesis
 * seed derives its weight from its mutable stake row. applyInactivityLeak
 * already lowered that row and wrote the v2 delta for revert/visibility, so
 * the ancestry read must apply the leak ONCE (return the stored lowered
 * amount), not subtract the same delta a second time.
 */
public class BondlessLeakOnceDbTest {

    private static final String SCRATCH_DB = "bigtangle_bondless_leak_once";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private Block anchor;
    private Block leakBoundary;
    private byte[] pubkey;
    private BigInteger loweredAmount;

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
        leakBoundary = beacon(genesis, 160);
        store.put(leakBoundary);
        store.updateBlockEvaluationChainlength(leakBoundary.getHash(), 160);
        store.updateBlockEvaluationConfirmed(leakBoundary.getHash(), true);
        anchor = beacon(leakBoundary, 640);
        store.put(anchor);
        store.updateBlockEvaluationChainlength(anchor.getHash(), 640);
        store.updateBlockEvaluationConfirmed(anchor.getHash(), true);

        pubkey = Sha256Hash.of("bondless-nonseed".getBytes()).getBytes();
        assertNull(GenesisValidatorSeeds.configuredSeed(pubkey),
                "fixture precondition: not a configured genesis seed");
        BigInteger originalAmount = net.bigtai.core.StakeWeights.MIN_STAKE
                .multiply(BigInteger.TEN);
        loweredAmount = originalAmount.multiply(BigInteger.valueOf(6))
                .divide(BigInteger.TEN);
        StakeRecord row = new StakeRecord(pubkey, loweredAmount, null);
        row.setActivatedEpoch(0);
        store.saveStakeDeposit(row);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aStoredLoweredBondlessRowIsLeakedExactlyOnceInTheAncestryRead() throws Exception {
        // applyInactivityLeak wrote this delta and lowered the stored row from
        // 1000 to 600 (applied 400). The active-set read must return 600.
        store.savePosState(CasperService.LEAK_SERVICE, "leakb_" + 5L,
                leakBoundary.getHash().getBytes());
        store.savePosState(CasperService.LEAK_SERVICE, deltaKey(5L),
                ("v2:" + net.bigtai.core.StakeWeights.MIN_STAKE.multiply(BigInteger.TEN)
                        + ":" + loweredAmount + ":"
                        + net.bigtai.core.StakeWeights.MIN_STAKE.multiply(BigInteger.valueOf(4)))
                        .getBytes(StandardCharsets.UTF_8));

        List<StakeRecord> set = store.getActiveStakeDepositsOnAncestry(5L, anchor.getHash());
        StakeRecord found = null;
        for (StakeRecord r : set) {
            if (java.util.Arrays.equals(r.getPubkey(), pubkey)) {
                found = r;
                break;
            }
        }
        assertNotNull(found, "the bondless validator remains active after one leak");
        assertEquals(0, found.getAmount().compareTo(loweredAmount),
                "a bondless non-seed row's stored amount already reflects the leak; "
                        + "subtracting the v2 delta again would apply it twice");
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
