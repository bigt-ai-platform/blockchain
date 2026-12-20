package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.math.BigInteger;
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
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;

/**
 * STK-N16 (2026-12-13 review): a key that withdraws and re-stakes is a NEW
 * generation. The re-stake must activate on its own epoch (not inherit the old
 * one), and an offence recorded against the old bond must not mark or be
 * re-applied to the new one.
 *
 * <p>Runs against a scratch PostgreSQL database and is skipped when none is
 * reachable.
 */
public class ReStakeGenerationDbTest {

    private static final String SCRATCH_DB = "bigtangle_restake_gen_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private Connection conn;
    private PostgreSQLFullBlockStore store;
    private StakeService stakeService;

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
            } catch (SQLException e) {
                // best effort
            }
        }
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params, conn);
        store.create();
        stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        set(stakeService, "serverConfiguration", null);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aReStakeIsANewGenerationWithItsOwnActivation() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block confirming = beacon(genesis, genesis.getHash(), 100L);
        Block anchor = beacon(confirming, confirming.getHash(), 200L);
        put(genesis, 0);
        put(confirming, 100);
        put(anchor, 200);

        PQKey key = PQKey.createNew();
        Block first = stakeBlock(confirming, key, 10L);
        stakeService.applyStakeBlock(first, store);
        long firstActivation = store.getStakeDeposit(key.getPubKey()).getActivatedEpoch();
        assertTrue(firstActivation > 0, "precondition: the first deposit has a real activation delay");

        // An offence and an exit recorded against the first generation.
        StakeService.recordSlashConfirmedAt(key.getPubKey(), 100L, confirming, store);
        StakeService.recordExitConfirmedAt(key.getPubKey(), 100L, confirming.getHash(),
                first.getHash(), store);
        assertTrue(StakeService.isSlashedOnAncestry(key.getPubKey(), anchor.getHash(), 200L, store),
                "the first generation is slashed");
        assertTrue(StakeService.isExitedOnAncestry(key.getPubKey(), anchor.getHash(), 200L, store),
                "the first generation has exited");

        // Confirm an EXIT on a branch fact chain and let the deterministic
        // release queue withdraw the first generation.
        long spe = params.getSlotsPerEpoch();
        Block exit = net.bigtai.server.service.BranchFactTestSupport.exitBlock(
                params, confirming, key.getPubKey(), 3);
        store.put(exit);
        long eventChainlength = 5L * spe;
        Block eventBeacon = net.bigtai.server.service.BranchFactTestSupport.beacon(
                params, genesis, genesis.getHash(), eventChainlength, new HashSet<>());
        put(eventBeacon, eventChainlength);
        net.bigtai.server.service.BranchFactTestSupport.recordConfirmed(eventBeacon,
                List.of(first, exit), store);
        long withdrawable = (eventChainlength - 1) / spe
                + StakeService.withdrawalDelayEpochs(spe);
        long tipChainlength = (withdrawable + 2L) * spe;
        Block releaseTip = net.bigtai.server.service.BranchFactTestSupport.beacon(
                params, eventBeacon, eventBeacon.getHash(), tipChainlength, new HashSet<>());
        put(releaseTip, tipChainlength);
        net.bigtai.server.service.BranchFactTestSupport.recordConfirmed(releaseTip, List.of(), store);
        stakeService.processWithdrawalsForConfirmingBeacon(withdrawable + 2L, releaseTip, store);
        assertNotNull(first, "fixture guard");
        org.junit.jupiter.api.Assertions.assertNull(store.getStakeDeposit(key.getPubKey()),
                "precondition: the withdrawn generation is gone");

        // Re-stake at a later parent. H6 allows it only because the old row is
        // gone; the new generation must activate on its OWN epoch.
        Block second = stakeBlock(anchor, key, 11L);
        stakeService.applyStakeBlock(second, store);
        long secondActivation = store.getStakeDeposit(key.getPubKey()).getActivatedEpoch();
        assertTrue(secondActivation > 0, "the re-stake has a fresh activation delay");
        assertTrue(secondActivation > firstActivation,
                "the re-stake must not inherit the old (earlier) activation");

        assertFalse(StakeService.isSlashedOnAncestry(key.getPubKey(), anchor.getHash(), 200L, store),
                "STK-N16: the old generation's offence must not mark the re-staked key");
        assertFalse(StakeService.isExitedOnAncestry(key.getPubKey(), anchor.getHash(), 200L, store),
                "STK-N16: the old generation's exit must not mark the re-staked key");
    }

    private void put(Block block, long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
        if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
            store.insertReward(block.getHash(), block.getHash(), 0L);
            store.updateRewardConfirmed(block.getHash(), true);
        } else if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
            store.insertReward(block.getHash(), ri.getPrevRewardHash(), chainlength);
            store.updateRewardConfirmed(block.getHash(), true);
        }
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block stakeBlock(Block parent, PQKey depositor, long height) throws Exception {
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
            out.writeInt(depositor.getPubKeyHash().length);
            out.write(depositor.getPubKeyHash());
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(BigInteger.valueOf(StakeService.MIN_STAKE.longValue()),
                NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), height);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        return block;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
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
