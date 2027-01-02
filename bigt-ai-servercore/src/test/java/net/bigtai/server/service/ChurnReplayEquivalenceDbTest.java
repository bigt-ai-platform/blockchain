package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.LocalFloorService;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.store.PostgreSQLSnapshotImportStore;
import net.bigtai.store.SnapshotImportStore;

/**
 * Phase 6b churn-replay equivalence: the reference replay must produce the same
 * per-STAKE activation as the real {@link PosTransitionService} apply path for a
 * deferral chain. Three joins at one epoch with cap 1 force two deferrals.
 */
public class ChurnReplayEquivalenceDbTest {

    private static final String SCRATCH_DB = "bigtangle_churn_replay_it";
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
    public void z1RealQueueHoldsDepositsPastTheFinalityLag() throws Exception {
        final int joins = Integer.getInteger("z1.joins", 80);
        long slots = 8L;
        Block genesis = UtilGeneseBlock.createGenesis(params);
        put(genesis, 0);
        Block parent = beacon(genesis, genesis.getHash(), 64L, Set.of());
        put(parent, 64);
        List<Block> stakes = new ArrayList<>();
        List<Sha256Hash> hashes = new ArrayList<>();
        for (int i = 0; i < joins; i++) {
            Block stake = stakeBlock(parent, PQKey.createNew(), 65L);
            stakes.add(stake);
            hashes.add(stake.getHash());
        }
        Block confirming = beacon(parent, parent.getHash(), 65L, new HashSet<>(hashes));
        put(confirming, 65);
        store.updateBlockEvaluationConfirmedBatch(hashes,
                java.util.Collections.nCopies(joins, 65L),
                java.util.Collections.nCopies(joins, confirming.getHash()));
        List<BlockWrap> wraps = new ArrayList<>();
        for (Block b : stakes) {
            wraps.add(wrap(b));
        }
        PosTransitionService.applyConfirmed(stakeService, wraps, 65L / slots, slots, -1L,
                confirming, store);
        StringBuilder out = new StringBuilder("Q joins=" + joins + " waiting at beacon +0:" + waiting());
        int conf = store.getPosStateByServicePrefix(StakeService.STAKE_CONFIRMATION_SERVICE, "").size();
        LocalFloorService floors = new LocalFloorService(store,
                List.of(new PostgreSQLSnapshotImportStore(store,
                        SnapshotImportStore.CORE_STORE_NAME)));
        TransientCheckException held = assertThrows(TransientCheckException.class,
                () -> floors.computeAndAdvanceWithResult(store, params, confirming.getHash(), 0L,
                        genesis.getHash().getBytes()),
                "a queued deposit at or below the checkpoint holds the local floor");
        assertTrue(held.getMessage().contains("queued PoS transition"), held.getMessage());
        Block prev = confirming;
        long afterLag = -1;
        for (int i = 1; i <= 24; i++) {
            Block next = beacon(prev, prev.getHash(), 65L + i, Set.of());
            put(next, 65L + i);
            PosTransitionService.applyConfirmed(stakeService, List.of(), (65L + i) / slots, slots, -1L,
                    next, store);
            long w = waiting();
            if (i == 16) {
                afterLag = w;
            }
            out.append(" +" + i + ":" + w);
            prev = next;
        }
        System.out.println(out + " stakeconfRowsAtConfirm=" + conf);
        assertTrue(afterLag >= 0);
        assertTrue(afterLag > 0, "the real queue still holds deposits at the finality lag");
        assertEquals(0L, waiting(), "the queue drains afterwards");
    }

    private long waiting() throws Exception {
        return store.getPosStateByServicePrefix(PosTransitionService.SERVICE,
                "p_").size();
    }

    @Test
    public void theReplayMatchesTheRealApplyPathAcrossDeferredEpochs() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        put(genesis, 0);
        Block depositParent = beacon(genesis, genesis.getHash(), 64L, Set.of());
        put(depositParent, 64);
        List<Block> stakes = new ArrayList<>();
        List<Sha256Hash> stakeHashes = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Block stake = stakeBlock(depositParent, PQKey.createNew(), 65L + i);
            stakes.add(stake);
            stakeHashes.add(stake.getHash());
        }
        // A confirmed block's stored chainlength is the CONFIRMING beacon's
        // position, so the apply order is (100, hash) — the same key the replay
        // uses. The deposit epoch still comes from the stake's DAG parent (64).
        Block confirming = beacon(depositParent, depositParent.getHash(), 100L,
                new HashSet<>(stakeHashes));
        put(confirming, 100);
        for (Block block : stakes) {
            store.updateBlockEvaluationChainlength(block.getHash(), 100L);
        }
        // Confirmation provenance: each STAKE was confirmed by this beacon, so
        // canonical confirmation is derived from durable facts, not a local flag.
        store.updateBlockEvaluationConfirmedBatch(
                stakeHashes,
                List.of(100L, 100L, 100L, 100L, 100L),
                List.of(confirming.getHash(), confirming.getHash(), confirming.getHash(),
                        confirming.getHash(), confirming.getHash()));
        long slots = params.getSlotsPerEpoch();
        // 2026-12-21 item 5: the live path buckets at the CONFIRMING beacon's
        // epoch (chainlength 100), not the STAKE parent's 64.
        long applyEpoch = 100L / Math.max(1, slots);

        PosTransitionService.applyConfirmed(stakeService,
                stakes.stream().map(block -> {
                    try {
                        return wrap(block);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }).toList(), applyEpoch, slots, -1L, confirming, store);
        // Drain the deferred join at the following epoch (minimum churn cap 4).
        PosTransitionService.applyConfirmed(stakeService, List.of(), applyEpoch + 1, slots, -1L, confirming, store);

        assertEquals(5, count(stakes.toArray(new Block[0])),
                "all five joins apply across the deferral chain");
        List<AncestryChurnReplay.Transition> transitions = new ArrayList<>();
        for (Block block : stakes) {
            StakeRecord decoded = StakeService.stakeRecordFromBlock(block, store, params);
            assertNotNull(decoded);
            // The replay uses the confirming epoch and the APPLIED base, the
            // same inputs the production activationFromWindow sees.
            StakeRecord applied = store.getStakeDeposit(decoded.getPubkey());
            transitions.add(new AncestryChurnReplay.Transition(block.getHash(), decoded.getPubkey(),
                    confirming.getHeight(), applyEpoch, true, applied.getActivatedEpoch()));
        }
        Map<Sha256Hash, Long> replay = AncestryChurnReplay.stakeActivations(transitions);

        Set<Long> activations = new HashSet<>();
        for (Block block : stakes) {
            long applied = StakeService.stakeActivationOf(block.getHash(), store);
            assertTrue(applied >= 0, "the apply path recorded an activation for " + block.getHash());
            assertEquals(applied, replay.get(block.getHash()),
                    "the replay must match the apply path for " + block.getHash());
            activations.add(applied);
        }
        assertEquals(Set.of(applyEpoch + 5, applyEpoch + 6), activations,
                "the minimum churn cap defers the fifth join to the next epoch");
    }

    private long count(Block... blocks) throws Exception {
        long n = 0;
        for (Block block : blocks) {
            if (StakeService.stakeActivationOf(block.getHash(), store) >= 0) {
                n++;
            }
        }
        return n;
    }

    private BlockWrap wrap(Block block) throws Exception {
        return new BlockWrap(block, store.getBlockEvaluationsByhashs(block.getHash()), params);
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
            RewardInfo ri = new RewardInfo().parseChecked(
                    block.getTransactions().get(0).getData());
            store.insertReward(block.getHash(), ri.getPrevRewardHash(), chainlength);
            store.updateRewardConfirmed(block.getHash(), true);
            BranchFactTestSupport.materializeSummary(block, store);
        }
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength, Set<Sha256Hash> refs) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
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
