package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.BranchFactTestSupport;

/**
 * H12 (2026-12-01 review): a branch's election weight must be a pure function
 * of the stored blocks/outputs on that branch, not of this node's local stake
 * aggregate. Two nodes holding the same blocks must weigh the same validator
 * identically, and a local-only mutation (a top-up that no block on the branch
 * carries) must not move the weight.
 *
 * <p>The row used here has no {@code stake_bonds} rows — the legacy/genesis
 * shape. The old fallback returned {@code record.getAmount()}, the node-local
 * aggregate, so one store's update silently changed the branch weight.
 *
 * <p>Runs against a scratch PostgreSQL database; skipped when none is reachable.
 */
public class SideBranchWeightDbTest {

    private static final String DB_X = "bigtangle_sideweight_x";
    private static final String DB_Y = "bigtangle_sideweight_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;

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
        storeX = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    public void aLocalAggregateMutationDoesNotMoveTheBranchWeight() throws Exception {
        PQKey validator = PQKey.createNew();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block stake = stakeBlock(genesis, validator, 1, StakeService.MIN_STAKE);
        Block anchor = beacon(genesis, 1, stake.getHash());

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.put(stake);
            store.put(anchor);
            BranchFactTestSupport.materializeSummary(anchor, store);
            saveDeposit(store, stake, validator, StakeService.MIN_STAKE);
        }

        List<StakeRecord> x = storeX.getActiveStakeDepositsOnAncestry(0, anchor.getHash());
        List<StakeRecord> y = storeY.getActiveStakeDepositsOnAncestry(0, anchor.getHash());
        assertEquals(1, x.size());
        assertEquals(1, y.size());
        assertEquals(x.get(0).getAmount(), y.get(0).getAmount(),
                "identical blocks must produce identical branch weights");

        // Store Y applies a local-only aggregate update (no block/output on the
        // branch carries it): e.g. a not-yet-confirmed top-up row applied early.
        storeY.updateStakeDepositAmount(validator.getPubKey(),
                StakeService.MIN_STAKE.multiply(BigInteger.valueOf(3)).longValue(),
                stake.getHash(), stake.getTransactions().get(0).getHash(), 0);

        List<StakeRecord> xAfter = storeX.getActiveStakeDepositsOnAncestry(0, anchor.getHash());
        List<StakeRecord> yAfter = storeY.getActiveStakeDepositsOnAncestry(0, anchor.getHash());
        assertEquals(xAfter.get(0).getAmount(), yAfter.get(0).getAmount(),
                "a local-only stake-table mutation must not change the branch weight");
        assertEquals(StakeService.MIN_STAKE, yAfter.get(0).getAmount(),
                "the weight is the bonded output stored on the branch");
    }

    // ---- fixture -------------------------------------------------------------

    private static void saveDeposit(PostgreSQLFullBlockStore store, Block stakeBlock, PQKey key,
            BigInteger amount) throws Exception {
        StakeRecord r = new StakeRecord(key.getPubKey(), amount, key.getPubKeyHash());
        r.setBlockHash(stakeBlock.getHash());
        r.setTxHash(stakeBlock.getTransactions().get(0).getHash());
        r.setActivatedEpoch(0);
        // Deliberately NO stake_bonds rows: the legacy/genesis shape whose
        // weight the old fallback took from the local aggregate.
        store.saveStakeDeposit(r);
    }

    private Block beacon(Block parent, long chainlength, Sha256Hash... referenced) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(),
                new HashSet<>(Arrays.asList(referenced)), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block stakeBlock(Block parent, PQKey depositor, long height, BigInteger amount) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = depositor.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = depositor.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(amount, NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static Connection openOrSkip(String base) throws SQLException {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot reach PostgreSQL at " + base + ": " + e.getMessage());
            throw e; // unreachable
        }
    }
}
