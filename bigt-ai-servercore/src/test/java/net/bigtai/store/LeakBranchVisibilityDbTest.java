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
 * FIN-N1 (2026-12-11 review): an inactivity-leak weight reduction was applied
 * from whatever delta rows this node happened to hold, without checking the
 * branch that produced them. A node that saw a losing branch's leak reduced the
 * same validator's weight at the shared anchor; a node that never saw that
 * branch did not. The two then elected different proposers.
 *
 * <p>Each applied leak now records its boundary ({@code leakb_<epoch>}); the
 * ancestry read subtracts a delta only when that boundary is confirmed on the
 * reading anchor's reward ancestry.
 *
 * <p>Runs against scratch PostgreSQL databases; skipped when none is reachable.
 */
public class LeakBranchVisibilityDbTest {

    private static final String DB_X = "bigtangle_leak_branch_x";
    private static final String DB_Y = "bigtangle_leak_branch_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private Block shared;
    private byte[] pubkey;
    private BigInteger seedAmount;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_X, DB_Y }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        params = TestParams.get();
        storeX = newStore(base + DB_X);
        storeY = newStore(base + DB_Y);

        Block genesis = UtilGeneseBlock.createGenesis(params);
        pubkey = Sha256Hash.of("fin-n1-seed".getBytes()).getBytes();
        seedAmount = net.bigtai.core.StakeWeights.MIN_STAKE;
        System.setProperty(GenesisValidatorSeeds.PROPERTY,
                Utils.HEX.encode(pubkey) + ":" + seedAmount);
        StakeRecord seed = new StakeRecord(pubkey, seedAmount, null);
        seed.setActivatedEpoch(0);

        shared = beacon(genesis, 640);
        // A sibling branch block in the SAME epoch as the leak (bound 191) but
        // NOT on the shared anchor's ancestry.
        Block losingBranch = beacon(genesis, 160);

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
            store.put(shared);
            store.updateBlockEvaluationChainlength(shared.getHash(), 640);
            store.updateBlockEvaluationConfirmed(shared.getHash(), true);
            store.saveStakeDeposit(seed);
        }
        // X saw the losing branch and recorded its leak; Y never saw it.
        storeX.put(losingBranch);
        storeX.updateBlockEvaluationChainlength(losingBranch.getHash(), 160);
        storeX.savePosState(CasperService.LEAK_SERVICE,
                "leakb_" + 5L, losingBranch.getHash().getBytes());
        storeX.savePosState(CasperService.LEAK_SERVICE,
                "delta_" + 5L + "_" + Utils.HEX.encode(pubkey),
                ("v2:" + seedAmount + ":0:" + seedAmount).getBytes(StandardCharsets.UTF_8));
    }

    @AfterEach
    public void tearDown() throws Exception {
        System.clearProperty(GenesisValidatorSeeds.PROPERTY);
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    public void anOffBranchLeakDoesNotReduceTheSharedAnchorWeight() throws Exception {
        assertEquals(0, weight(storeY, 5L).compareTo(seedAmount),
                "the node that never saw the losing branch starts at full weight");
        assertEquals(0, weight(storeX, 5L).compareTo(weight(storeY, 5L)),
                "a leak recorded on another branch must not reduce this anchor's weight");
    }

    /**
     * 2026-12-12 review: a node that has not received the leak's boundary block
     * yet must DEFER, not answer "not visible". The old false verdict skipped
     * the reduction on the lagging node while peers applied it, so the two
     * elected different proposers. Once the boundary arrives, both stores must
     * produce the same weight.
     */
    @Test
    public void aMissingBoundaryBlockDefersUntilBothStoresAgree() throws Exception {
        // A chain on which the seed's epoch-5 leak boundary (160) sits below the
        // shared anchor (640) and below that epoch's end (191).
        Block boundary = beacon(genesis(), 160);
        Block sharedAnchor = beacon(boundary, 640);
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(sharedAnchor);
            store.updateBlockEvaluationChainlength(sharedAnchor.getHash(), 640);
            store.updateBlockEvaluationConfirmed(sharedAnchor.getHash(), true);
            store.savePosState(CasperService.LEAK_SERVICE,
                    "delta_" + 5L + "_" + Utils.HEX.encode(pubkey),
                    ("v2:" + seedAmount + ":0:" + seedAmount).getBytes(StandardCharsets.UTF_8));
            store.savePosState(CasperService.LEAK_SERVICE,
                    "leakb_" + 5L, boundary.getHash().getBytes());
        }
        // X has the boundary block; Y is still syncing it.
        storeX.put(boundary);
        storeX.updateBlockEvaluationChainlength(boundary.getHash(), 160);
        storeX.updateBlockEvaluationConfirmed(boundary.getHash(), true);

        assertEquals(0, weightAt(storeX, 5L, sharedAnchor.getHash()).compareTo(BigInteger.ZERO),
                "the fully-synced store applies the reduction");
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> weightAt(storeY, 5L, sharedAnchor.getHash()),
                "the lagging store must defer, not hide the leak");

        // The sync gap closes: both stores now derive the same weight.
        storeY.put(boundary);
        storeY.updateBlockEvaluationChainlength(boundary.getHash(), 160);
        storeY.updateBlockEvaluationConfirmed(boundary.getHash(), true);
        assertEquals(0, weightAt(storeX, 5L, sharedAnchor.getHash())
                .compareTo(weightAt(storeY, 5L, sharedAnchor.getHash())),
                "two stores with the same chain must reach the same leaked weight");
    }

    private Block genesis() throws Exception {
        return UtilGeneseBlock.createGenesis(params);
    }

    private BigInteger weight(PostgreSQLFullBlockStore store, long epoch) throws Exception {
        return weightAt(store, epoch, shared.getHash());
    }

    private BigInteger weightAt(PostgreSQLFullBlockStore store, long epoch, Sha256Hash anchor)
            throws Exception {
        List<StakeRecord> set = store.getActiveStakeDepositsOnAncestry(epoch, anchor);
        for (StakeRecord r : set) {
            if (java.util.Arrays.equals(r.getPubkey(), pubkey)) {
                return r.getAmount();
            }
        }
        // A leak that reduces the seed to zero effective balance removes it
        // from the capped active set; absent therefore means weight zero.
        return BigInteger.ZERO;
    }

    private PostgreSQLFullBlockStore newStore(String url) throws Exception {
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(url, USER, PASSWORD));
        store.create();
        return store;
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
