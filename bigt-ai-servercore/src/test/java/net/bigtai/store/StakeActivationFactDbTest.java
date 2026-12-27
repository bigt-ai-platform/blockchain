package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.PosTransitionService;
import net.bigtai.server.service.StakeService;

/**
 * Phase 6b confirmation fact: when a STAKE's transition is applied (including a
 * churn-deferred apply at a later epoch), the node records the CHURN-ADJUSTED
 * activation keyed by the STAKE block. The fold can then use it on a pruned
 * node instead of recomputing the churn schedule from beacon bodies it no
 * longer has.
 *
 * <p>Drives the real {@link PosTransitionService} apply path with five
 * same-epoch joins (minimum churn cap 4), so one is deferred.
 */
public class StakeActivationFactDbTest {

    private static final String SCRATCH_DB = "bigtangle_stake_act_it";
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
    public void aDeferredJoinRecordsItsOwnActivationFact() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        put(genesis, 0);
        Block beacon = beacon(genesis, genesis.getHash(), 64L);
        put(beacon, 64);
        List<PQKey> keys = new ArrayList<>();
        List<Block> stakes = new ArrayList<>();
        List<BlockWrap> batch = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            PQKey key = PQKey.createNew();
            Block stake = stakeBlock(beacon, key, 65L + i);
            keys.add(key);
            stakes.add(stake);
            batch.add(wrap(stake));
        }
        long slots = params.getSlotsPerEpoch();
        long confirmEpoch = 64L / Math.max(1, slots);

        PosTransitionService.applyConfirmed(stakeService, batch, confirmEpoch, slots, -1L, beacon, store);

        // The minimum churn cap is 4, so four joins apply and one is deferred.
        int appliedIndex = -1;
        int deferredIndex = -1;
        int applied = 0;
        for (int i = 0; i < keys.size(); i++) {
            if (store.getStakeDeposit(keys.get(i).getPubKey()) != null) {
                applied++;
                if (appliedIndex < 0) {
                    appliedIndex = i;
                }
            } else if (deferredIndex < 0) {
                deferredIndex = i;
            }
        }
        assertEquals(4, applied, "four joins apply at the minimum churn limit");
        assertTrue(deferredIndex >= 0, "one join is churn-deferred");
        Block first = stakes.get(appliedIndex);
        Block second = stakes.get(deferredIndex);
        StakeRecord firstRow = store.getStakeDeposit(keys.get(appliedIndex).getPubKey());
        assertNotNull(firstRow);
        assertEquals(confirmEpoch + 5, firstRow.getActivatedEpoch(), "non-deferred activation = depositEpoch + 5");
        assertEquals(firstRow.getActivatedEpoch(),
                StakeService.stakeActivationOf(first.getHash(), store),
                "the fact equals the applied row for the non-deferred join");
        assertEquals(-1L, StakeService.stakeActivationOf(second.getHash(), store),
                "a deferred join has no activation until it is applied");

        // Drain the deferred queue at the next epoch.
        PosTransitionService.applyConfirmed(stakeService, List.of(), confirmEpoch + 1, slots, -1L, beacon, store);

        StakeRecord secondRow = store.getStakeDeposit(keys.get(deferredIndex).getPubKey());
        assertNotNull(secondRow, "the deferred join applies on the drain");
        assertEquals(confirmEpoch + 6, secondRow.getActivatedEpoch(), "deferred activation = applyEpoch + 5");
        assertEquals(secondRow.getActivatedEpoch(),
                StakeService.stakeActivationOf(second.getHash(), store),
                "the fact records the deferred apply epoch, not the base delay");

        // The fold reads the fact for both, so a pruned node derives the same
        // churn-adjusted activations from the STAKE blocks alone.
        java.util.Set<Sha256Hash> refs = new java.util.HashSet<>();
        for (Block stake : stakes) {
            refs.add(stake.getHash());
        }
        Block confirming = beacon(beacon, beacon.getHash(), 65L, refs);
        put(confirming, 65);
        net.bigtai.server.service.BranchFactTestSupport.recordConfirmed(confirming,
                stakes, store);
        net.bigtai.server.service.AncestryFold fold = net.bigtai.server.service.AncestryFold.walk(
                confirming.getHash(), 65L, store, params);
        Map<String, StakeRecord> folded = fold.stakeDeposits(store, params);
        assertEquals(confirmEpoch + 5,
                folded.get(net.bigtai.core.Utils.HEX.encode(keys.get(appliedIndex).getPubKey()))
                        .getActivatedEpoch(),
                "the fold uses the recorded fact for the applied join");
        assertEquals(confirmEpoch + 6,
                folded.get(net.bigtai.core.Utils.HEX.encode(keys.get(deferredIndex).getPubKey()))
                        .getActivatedEpoch(),
                "the fold uses the recorded fact for the deferred join");
    }

    /**
     * SX-1 (2026-12-17 review): activation and churn come from the CONFIRMING
     * beacon's chain epoch, not the STAKE submitter's {@code prevBlockHash}.
     * A deposit that names genesis would otherwise derive epoch 0 (the
     * bootstrap window) and skip both the activation delay and the churn cap.
     */
    @Test
    public void aStakeNamingGenesisStillActivatesFromTheConfirmingBeacon() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        put(genesis, 0);
        Block confirming = beacon(genesis, genesis.getHash(), 64L);
        put(confirming, 64);
        PQKey depositor = PQKey.createNew();
        // Parent is GENESIS: the old per-block derivation returns activation 0.
        Block stake = stakeBlock(genesis, depositor, 1L);

        long slots = params.getSlotsPerEpoch();
        long confirmEpoch = 64L / Math.max(1, slots);
        PosTransitionService.applyConfirmed(stakeService,
                List.of(wrap(stake)), confirmEpoch, slots, -1L, confirming, store);

        StakeRecord row = store.getStakeDeposit(depositor.getPubKey());
        assertNotNull(row, "the deposit applies");
        assertEquals(confirmEpoch + 5, row.getActivatedEpoch(),
                "SX-1: activation comes from the confirming beacon, not the submitter's prev=genesis");
    }

    private BlockWrap wrap(Block block) throws Exception {
        return new BlockWrap(block, store.getBlockEvaluationsByhashs(block.getHash()), params);
    }

    private void put(Block block, long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
        if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            RewardInfo ri = new RewardInfo().parseChecked(
                    block.getTransactions().get(0).getData());
            store.insertReward(block.getHash(), ri.getPrevRewardHash(), chainlength);
            store.updateRewardConfirmed(block.getHash(), true);
        }
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength) {
        return beacon(parent, prevReward, chainlength, java.util.Set.of());
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength,
            java.util.Set<Sha256Hash> refs) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new java.util.HashSet<>(refs), chainlength).toByteArray());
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
        put(block, height);
        store.updateBlockEvaluationConfirmedBatch(List.of(block.getHash()),
                List.of(height), List.of(parent.getHash()));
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
