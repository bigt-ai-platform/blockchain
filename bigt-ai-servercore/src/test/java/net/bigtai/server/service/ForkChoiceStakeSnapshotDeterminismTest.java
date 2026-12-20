package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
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
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * K9 (2026-12-01 review): the hybrid gate's stake weight must be a pure function
 * of the branch's own blocks/outputs. Two stores holding identical blocks must
 * compute the same branch stake, and a local-only stake-table mutation on one
 * of them must not move it.
 *
 * <p>Uses the H12 fixture shape (no {@code stake_bonds} rows, weight derived
 * from the STAKE block's bonded output). Runs against a scratch PostgreSQL
 * database; skipped when none is reachable.
 */
class ForkChoiceStakeSnapshotDeterminismTest {

    private static final String DB_X = "bigtangle_forkstake_x";
    private static final String DB_Y = "bigtangle_forkstake_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private GhostService ghost;

    @BeforeEach
    void setUp() throws Exception {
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
        ghost = new GhostService();
        Field f = GhostService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(ghost, params);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    void identicalBlocksComputeIdenticalBranchStake() throws Exception {
        PQKey validator = PQKey.createNew();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block stake = stakeBlock(genesis, validator, 1, StakeService.MIN_STAKE);
        Block tip = beacon(genesis, 1, stake.getHash());

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.put(stake);
            store.put(tip);
            BranchFactTestSupport.materializeSummary(tip, store);
            saveDeposit(store, stake, validator, StakeService.MIN_STAKE);
        }

        GhostService.BranchStake x = ghost.branchStake(storeX, tip.getHash());
        GhostService.BranchStake y = ghost.branchStake(storeY, tip.getHash());
        assertEquals(x.total, y.total, "identical blocks must produce identical branch stake");
        assertEquals(StakeService.MIN_STAKE, x.total,
                "the weight is the bonded output stored on the branch");
        assertEquals(x.weightOf(net.bigtai.core.Utils.HEX.encode(validator.getPubKey())),
                y.weightOf(net.bigtai.core.Utils.HEX.encode(validator.getPubKey())),
                "per-validator branch weight is deterministic across stores");

        // Store Y applies a local-only aggregate update that no block/output on
        // the branch carries. The hybrid gate must not see it.
        storeY.updateStakeDepositAmount(validator.getPubKey(),
                StakeService.MIN_STAKE.multiply(BigInteger.valueOf(3)).longValue(),
                stake.getHash(), stake.getTransactions().get(0).getHash(), 0);

        GhostService.BranchStake yAfter = ghost.branchStake(storeY, tip.getHash());
        assertEquals(x.total, yAfter.total,
                "a local-only stake-table mutation must not change the branch stake");
    }

    // ---- fixture (H12 shape) ------------------------------------------------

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
