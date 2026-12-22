package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * C-2 (2026-12-23 re-review): GHOST weights, proposer boost and the confirmed
 * tip used by executeGhost must not depend on node-local stake rows, local
 * confirmation progress, or the wall clock. Two stores with identical blocks
 * but different local stake rows, confirmed tips and clock-derived slotsight
 * rows must compute the same head and the same expected proposer. An
 * unconfirmed local STAKE row must not change fork choice.
 */
public class GhostForkChoiceLocalStateDbTest {

    private static final String DB_X = "bigtangle_ghost_local_x";
    private static final String DB_Y = "bigtangle_ghost_local_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private Block genesis;
    private Block branchA;
    private Block branchB;
    private Block childA;
    private Block childB;
    private PQKey voterOnA;
    private PQKey voterOnB;
    private final List<PQKey> passive = new ArrayList<>();
    private final List<PostgreSQLFullBlockStore> observerStores = new ArrayList<>();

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
        params = new TestParams();
        storeX = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();
        CasperService.useAttestationPolicy(params);
        buildFixture();
    }

    @AfterEach
    public void tearDown() throws Exception {
        for (PostgreSQLFullBlockStore observer : observerStores) {
            try {
                observer.close();
            } catch (Exception ignored) {
                // already closed by observeBeacon
            }
        }
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    public void ghostHeadAndExpectedProposerIgnoreLocalStakeTipAndWallClock() throws Exception {
        GhostService ghostX = ghost(slotServiceAt(111L));
        GhostService ghostY = ghost(slotServiceAt(222L));

        Sha256Hash headX = ghostX.executeGhost(genesis.getHash(), storeX);
        Sha256Hash headY = ghostY.executeGhost(genesis.getHash(), storeY);
        assertEquals(childB.getHash(), headX,
                "the branch carrying the branch-derived vote must win on node X");
        assertEquals(headX, headY,
                "different local stake rows, confirmed tips and wall clocks must not change GHOST");

        // An unconfirmed local stake row cannot change fork choice: removing the
        // local difference from a fresh ghost over the same store yields the
        // same head.
        GhostService fresh = ghost(slotServiceAt(999L));
        assertEquals(headX, fresh.executeGhost(genesis.getHash(), storeY),
                "a different wall clock must not change the GHOST head");

        SlotService selector = selector();
        long slot = params.getSlotsPerEpoch();
        long proposerX = selector.selectProposer(slot, storeX);
        long proposerY = selector.selectProposer(slot, storeY);
        assertEquals(proposerY, proposerX,
                "the expected proposer must not depend on node-local confirmation state");
    }

    @Test
    public void unstoredAndRejectedSourceBeaconsCannotChangeGhost() throws Exception {
        GhostService ghost = ghost(slotServiceAt(333L));
        set(ghost, "storeService", observerStore(DB_X));
        Sha256Hash expected = ghost.executeGhost(genesis.getHash(), storeX);
        assertEquals(childB.getHash(), expected, "precondition: branch B wins on stored votes");

        AttestationData newer = vote(voterOnB, genesis, 2L);
        newer.setBeaconBlockHash(branchA.getHash());
        AttestationSigner.sign(newer, voterOnB, params);

        // A queued/gossip beacon whose bytes were never connected into the
        // stored reward DAG must not contribute its embedded vote.
        Block queued = beaconWithVote(genesis, 1L, newer.getSlot(), 31, newer);
        ghost.observeBeacon(queued);
        assertEquals(expected, ghost.executeGhost(genesis.getHash(), storeX),
                "a queued beacon outside the stored DAG must not change GHOST");

        // A stored beacon that was rejected (solid < 0) must not contribute
        // either, even though its bytes and a reward row exist.
        Block rejected = beaconWithVote(genesis, 1L, newer.getSlot(), 32, newer);
        storeX.put(rejected);
        storeX.updateBlockEvaluationChainlength(rejected.getHash(), 1L);
        storeX.updateBlockEvaluationSolid(rejected.getHash(), -1L);
        storeX.insertReward(rejected.getHash(), genesis.getHash(), 1L);
        ghost.observeBeacon(rejected);
        assertEquals(expected, ghost.executeGhost(genesis.getHash(), storeX),
                "a rejected source beacon must not change GHOST");
    }

    private GhostService ghost(SlotService slotService) throws Exception {
        GhostService ghost = new GhostService();
        set(ghost, "networkParameters", params);
        StakeService stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        set(ghost, "stakeService", stakeService);
        set(ghost, "slotService", slotService);
        @SuppressWarnings("unchecked")
        ObjectProvider<ValidatorDutyService> provider = mock(ObjectProvider.class);
        set(ghost, "validatorDutyServiceProvider", provider);
        return ghost;
    }

    private SlotService slotServiceAt(long slot) throws Exception {
        SlotService service = new SlotService() {
            @Override
            public long getCurrentSlot() {
                return slot;
            }
        };
        set(service, "networkParameters", params);
        CacheBlockService cache = new CacheBlockService();
        set(cache, "jsonmapper", Json.jsonmapper());
        set(service, "cacheBlockService", cache);
        return service;
    }

    private SlotService selector() throws Exception {
        SlotService service = new SlotService();
        set(service, "networkParameters", params);
        CacheBlockService cache = new CacheBlockService();
        set(cache, "jsonmapper", Json.jsonmapper());
        set(service, "cacheBlockService", cache);
        return service;
    }

    private StoreService observerStore(String db) throws Exception {
        StoreService service = mock(StoreService.class);
        when(service.getStore()).thenAnswer(inv -> {
            PostgreSQLFullBlockStore observer = new PostgreSQLFullBlockStore(params,
                    DriverManager.getConnection("jdbc:postgresql://" + HOST + ":" + PORT + "/" + db,
                            USER, PASSWORD));
            observerStores.add(observer);
            return observer;
        });
        return service;
    }

    private void buildFixture() throws Exception {
        genesis = UtilGeneseBlock.createGenesis(params);
        voterOnA = PQKey.createNew();
        voterOnB = PQKey.createNew();
        for (int i = 0; i < 5; i++) {
            passive.add(PQKey.createNew());
        }
        for (PQKey key : List.of(voterOnA, voterOnB)) {
            ValidatorPubkeyIndex.register(key.getPubKey());
        }
        for (PQKey key : passive) {
            ValidatorPubkeyIndex.register(key.getPubKey());
        }

        // The votes sit in children of the competing forks so their signed
        // beacon hash names an already-known block (no circular self-hash).
        branchA = beaconWithVote(genesis, 1L, params.getSlotsPerEpoch(), 11, null);
        branchB = beaconWithVote(genesis, 1L, params.getSlotsPerEpoch() + 1, 12, null);
        AttestationData voteForFinalA = vote(voterOnA, genesis, 0L);
        voteForFinalA.setBeaconBlockHash(branchA.getHash());
        AttestationSigner.sign(voteForFinalA, voterOnA, params);
        AttestationData voteForFinalB = vote(voterOnB, genesis, 1L);
        voteForFinalB.setBeaconBlockHash(branchB.getHash());
        AttestationSigner.sign(voteForFinalB, voterOnB, params);
        childA = beaconWithVote(branchA, 2L, params.getSlotsPerEpoch() + 2, 21, voteForFinalA);
        childB = beaconWithVote(branchB, 2L, params.getSlotsPerEpoch() + 3, 22, voteForFinalB);

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
            store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
            store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
            store.updateRewardConfirmed(genesis.getHash(), true);
            for (Block block : List.of(branchA, branchB)) {
                store.put(block);
                store.updateBlockEvaluationChainlength(block.getHash(), 1L);
                store.updateBlockEvaluationSolid(block.getHash(), 1L);
                store.insertReward(block.getHash(), genesis.getHash(), 1L);
            }
            for (Block block : List.of(childA, childB)) {
                store.put(block);
                store.updateBlockEvaluationChainlength(block.getHash(), 2L);
                store.updateBlockEvaluationSolid(block.getHash(), 1L);
                store.insertReward(block.getHash(), block.getPrevBlockHash(), 2L);
            }
            saveSeed(store, voterOnB, StakeService.MIN_STAKE);
            for (PQKey key : passive) {
                saveSeed(store, key, StakeService.MIN_STAKE);
            }
        }

        // Node X: a different confirmed tip (child of branch A), an unconfirmed
        // local STAKE row for voterOnA, and a clock-derived slotsight for A.
        storeX.updateRewardConfirmed(childA.getHash(), true);
        storeX.updateBlockEvaluationConfirmed(childA.getHash(), true);
        storeY.updateRewardConfirmed(childB.getHash(), true);
        storeY.updateBlockEvaluationConfirmed(childB.getHash(), true);

        StakeRecord unconfirmed = new StakeRecord(voterOnA.getPubKey(), StakeService.MIN_STAKE,
                voterOnA.getPubKeyHash());
        unconfirmed.setBlockHash(Sha256Hash.of("unconfirmed-local-stake".getBytes()));
        unconfirmed.setActivatedEpoch(0L);
        storeX.saveStakeDeposit(unconfirmed);

        storeX.savePosState("pos", "slotsight_111", Utils.HEX.encode(branchA.getHash().getBytes()).getBytes());
        storeY.savePosState("pos", "slotsight_222", Utils.HEX.encode(branchB.getHash().getBytes()).getBytes());
    }

    private void saveSeed(PostgreSQLFullBlockStore store, PQKey key, BigInteger amount) throws Exception {
        StakeRecord record = new StakeRecord(key.getPubKey(), amount, key.getPubKeyHash());
        record.setActivatedEpoch(0L);
        store.saveStakeDeposit(record);
    }

    private AttestationData vote(PQKey key, Block genesis, long epoch) {
        long spe = params.getSlotsPerEpoch();
        AttestationData att = new AttestationData();
        att.setSlot(AttestationData.assignedSlot(key.getPubKey(), epoch, spe));
        att.setEpoch(epoch);
        att.setSourceEpoch(0L);
        att.setTargetEpoch(epoch);
        att.setSourceCheckpoint(genesis.getHash());
        att.setTargetCheckpoint(genesis.getHash());
        att.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(att, key, params);
        return att;
    }

    private Block beaconWithVote(Block parent, long chainlength, long slot, int discriminator,
            AttestationData vote) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        block.setLastMiningRewardBlock(chainlength);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(new RewardInfo(parent.getHash(), new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(rewardTx);
        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), discriminator, parent.getHash());
        List<AttestationData> votes = vote == null ? new ArrayList<>() : new ArrayList<>(List.of(vote));
        sd.setAttestations(votes);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(votes));
        block.addTransaction(SlotDataCodec.toTransaction(params, sd));
        block.invalidateTransactionHashes();
        return block;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                // keep walking
            }
        }
        throw new NoSuchFieldException(name + " on " + target.getClass());
    }

    private static Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            throw new IllegalStateException("unreachable");
        }
    }
}
