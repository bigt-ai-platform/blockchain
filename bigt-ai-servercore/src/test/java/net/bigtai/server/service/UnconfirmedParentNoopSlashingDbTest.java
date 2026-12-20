package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * A no-op SLASHING reference (the bond generation was already released before
 * the evidence) on an unconfirmed parent must not exclude the live re-staked
 * generation when the SLASHING body is missing locally. Missing chain state
 * must defer instead of producing a speculative branch outcome.
 */
public class UnconfirmedParentNoopSlashingDbTest {

    private static final String DB_X = "bigtangle_unconf_noop_slash_x";
    private static final String DB_Y = "bigtangle_unconf_noop_slash_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long spe;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private PQKey offender;
    private PQKey other;
    private Block genesis;
    private Chain chain;

    @BeforeEach
    public void setUp() throws Exception {
        params = new TestParams();
        params.setSlotsPerEpoch(8192L);
        spe = params.getSlotsPerEpoch();
        CasperService.useAttestationPolicy(params);
        CasperService.clearJustifiedOnAncestryCache();
        genesis = UtilGeneseBlock.createGenesis(params);
        offender = PQKey.createNew();
        other = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(offender.getPubKey());
        net.bigtai.core.ValidatorPubkeyIndex.register(other.getPubKey());
        resetDatabases();
        storeX = newStore(DB_X);
        storeY = newStore(DB_Y);
        chain = buildChain();
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignore) {
                    // best effort
                }
            }
        }
    }

    @Test
    public void missingNoopSlashingBodyDefersInsteadOfExcludingTheLiveGeneration() throws Exception {
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            installBaseChain(store);
        }
        // Parent P is confirmed on Y (the no-op outcome is recorded) and stays
        // unconfirmed on X. Both stores carry P's raw admission fact and the
        // accepted reference summary; only X is missing the SLASHING body.
        Block parent = chain.parent;
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(parent);
            store.updateBlockEvaluationChainlength(parent.getHash(), chain.parentChainlength);
            store.updateBlockEvaluationConfirmed(parent.getHash(), false);
            store.updateBlockEvaluationSolid(parent.getHash(), 0L);
            store.insertReward(parent.getHash(), chain.b5.getHash(), chain.parentChainlength);
            store.updateRewardConfirmed(parent.getHash(), false);
            BranchFactTestSupport.materializeSummary(parent, store);
        }
        confirmNoopParentOnY(parent);

        // Precondition: Y keeps the re-staked generation active after the
        // deterministic no-op SLASHING is consumed.
        List<StakeRecord> activeY = storeY.getActiveStakeDepositsOnAncestry(12L, parent.getHash());
        assertTrue(activeY.stream().anyMatch(r -> java.util.Arrays.equals(r.getPubkey(),
                offender.getPubKey())), "precondition: the live generation stays active on Y");
        assertFalse(activeY.isEmpty());

        // X has no SLASHING block body (the action/branch facts survive, as
        // on a partial/pruned store). Missing evidence with no recorded
        // applied/no-op outcome must defer, not assume the slash applied.
        try (java.sql.PreparedStatement blank = storeX.getConnection().prepareStatement(
                "UPDATE blocks SET block = '' WHERE hash = ?")) {
            blank.setBytes(1, chain.slashing.getHash().getBytes());
            assertEquals(1, blank.executeUpdate(), "precondition: X slashing row blanked");
        }
        assertNull(storeX.get(chain.slashing.getHash()), "precondition: X has no slashing body");
        assertEquals(Boolean.FALSE, StakeService.slashAppliedOnBranch(parent.getHash(),
                chain.slashing.getHash(), storeY),
                "precondition: Y recorded the deterministic no-op outcome");

        ServiceBaseCheck checkX = check();
        assertThrows(TransientCheckException.class,
                () -> ReferenceVerdicts.validationView(storeX, checkX)
                        .getActiveStakeDepositsOnAncestry(12L, parent.getHash()),
                "a missing SLASHING body on an unconfirmed parent must defer");
    }

    private void confirmNoopParentOnY(Block parent) throws Exception {
        StakeService stakeService = newStakeService();
        storeY.updateBlockEvaluationConfirmed(parent.getHash(), true);
        storeY.updateRewardConfirmed(parent.getHash(), true);
        BlockWrap wrap = new BlockWrap(chain.slashing,
                BlockEvaluation.buildInitial(chain.slashing), params);
        PosTransitionService.applyConfirmed(stakeService, List.of(wrap),
                chain.parentChainlength / spe, spe, -1L, parent, storeY);
    }

    private void installBaseChain(PostgreSQLFullBlockStore store) throws Exception {
        for (Block b : chain.blocks) {
            store.put(b);
            if (b.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                BranchFactTestSupport.materializeSummary(b, store);
            }
        }
        store.updateBlockEvaluationChainlength(chain.b5.getHash(), chain.b5Chainlength);
        store.updateBlockEvaluationSolid(chain.b5.getHash(), 0L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.insertReward(chain.b5.getHash(), chain.b4.getHash(), chain.b5Chainlength);
        store.updateRewardConfirmed(chain.b5.getHash(), true);

        StakeRecord first = new StakeRecord(offender.getPubKey(), StakeService.MIN_STAKE,
                offender.getPubKeyHash());
        first.setBlockHash(chain.stakeOne.getHash());
        first.setActivatedEpoch(0L);
        first.setExiting(true);
        first.setWithdrawableEpoch(2L);
        store.saveStakeDeposit(first);
        store.saveStakeDeposit(seedRecord(other));
        store.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, chain.stakeOne.getHash().toString(),
                "0".getBytes(StandardCharsets.UTF_8));

        StakeService stakeService = newStakeService();
        stakeService.processWithdrawalsForConfirmingBeacon(2L, chain.b4, store);
        assertNull(store.getStakeDeposit(offender.getPubKey()),
                "precondition: the old bond generation is released");

        // The second stake is confirmed by b5 (chainlength 5*spe) and becomes
        // the active generation by epoch 10.
        store.updateBlockEvaluationChainlength(chain.stakeTwo.getHash(), chain.b5Chainlength);
        store.updateBlockEvaluationConfirmed(chain.stakeTwo.getHash(), true);
        store.updateBlockEvaluationSolid(chain.stakeTwo.getHash(), 0L);
        BranchFactTestSupport.recordConfirmed(chain.b5, List.of(chain.stakeTwo), store);
        stakeService.applyStakeBlockOnBranch(chain.stakeTwo, store, 10L, chain.b5);
        assertNotNull(store.getStakeDeposit(offender.getPubKey()),
                "precondition: the re-staked generation row exists");
        assertEquals(chain.stakeTwo.getHash(),
                store.getStakeDeposit(offender.getPubKey()).getBlockHash(),
                "precondition: the live bond is the new generation");

        // The old evidence is accepted as a reference (the old generation
        // existed at offence epoch 1) but is a deterministic no-op because the
        // old generation was released before the confirming parent.
        assertTrue(StakeService.slashingAppliesOnBranch(chain.slashing, chain.b5.getHash(), store),
                "precondition: the released-generation evidence is an accepted reference");
        assertFalse(StakeService.slashingWouldApplyOnBranch(chain.slashing, chain.b5.getHash(), store),
                "precondition: consuming it is a deterministic no-op");
        assertTrue(StakeService.bondReleasedOnAncestry(offender.getPubKey(),
                chain.stakeOne.getHash(), chain.b5.getHash(), store),
                "precondition: the old generation release is a branch fact");
    }

    private ServiceBaseCheck check() throws Exception {
        CacheBlockService cache = new CacheBlockService();
        Field mapperField = CacheBlockService.class.getDeclaredField("jsonmapper");
        mapperField.setAccessible(true);
        mapperField.set(cache, Json.jsonmapper());
        return new ServiceBaseCheck(mock(ServerConfiguration.class), params, cache, Json.jsonmapper());
    }

    private StakeService newStakeService() throws Exception {
        StakeService service = new StakeService();
        Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
    }

    private StakeRecord seedRecord(PQKey key) {
        StakeRecord r = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE, key.getPubKeyHash());
        r.setActivatedEpoch(0L);
        return r;
    }

    private static final class Chain {
        final List<Block> blocks = new ArrayList<>();
        Block stakeOne;
        Block exit;
        Block stakeTwo;
        Block slashing;
        Block b1;
        Block b2;
        Block b3;
        Block b4;
        Block b5;
        Block parent;
        long b5Chainlength;
        long parentChainlength;
    }

    private Chain buildChain() throws Exception {
        Chain c = new Chain();
        c.blocks.add(genesis);
        c.stakeOne = stakeBlock(genesis, offender);
        c.blocks.add(c.stakeOne);
        c.b1 = beacon(genesis, 1, spe, Set.of(c.stakeOne.getHash()), Collections.emptyList(), 11);
        c.blocks.add(c.b1);
        c.exit = exitBlock(genesis, offender);
        c.blocks.add(c.exit);
        List<AttestationData> votes1 = votesForEpoch(1, genesis.getHash(), c.b1.getHash(), 21);
        c.b2 = beacon(c.b1, 2, 2L * spe, Set.of(c.exit.getHash()), votes1, 12);
        c.blocks.add(c.b2);
        List<AttestationData> votes2 = votesForEpoch(2, c.b1.getHash(), c.b2.getHash(), 22);
        c.b3 = beacon(c.b2, 3, 3L * spe, Set.of(), votes2, 13);
        c.blocks.add(c.b3);
        List<AttestationData> votes3 = votesForEpoch(3, c.b2.getHash(), c.b3.getHash(), 23);
        c.b4 = beacon(c.b3, 4, 4L * spe, Set.of(), votes3, 14);
        c.blocks.add(c.b4);

        c.b5Chainlength = 5L * spe;
        c.stakeTwo = stakeBlock(c.b4, offender);
        c.blocks.add(c.stakeTwo);
        List<AttestationData> votes4 = votesForEpoch(4, c.b3.getHash(), c.b4.getHash(), 24);
        c.b5 = beacon(c.b4, 5, c.b5Chainlength, Set.of(c.stakeTwo.getHash()), votes4, 15);
        c.blocks.add(c.b5);

        AttestationData a1 = vote(offender, 1, c.b1.getHash(), genesis.getHash(),
                Sha256Hash.of("head-a".getBytes()), 101);
        AttestationData a2 = vote(offender, 1, c.b1.getHash(), genesis.getHash(),
                Sha256Hash.of("head-b".getBytes()), 101);
        c.slashing = slashingBlock(c.b5, 20, a1, a2);
        c.blocks.add(c.slashing);

        c.parentChainlength = 12L * spe;
        Set<Sha256Hash> refs = new HashSet<>();
        refs.add(c.slashing.getHash());
        c.parent = beacon(c.b5, 12, c.parentChainlength, refs, Collections.emptyList(), 16);
        return c;
    }

    private List<AttestationData> votesForEpoch(long targetEpoch, Sha256Hash source, Sha256Hash target,
            int salt) {
        List<AttestationData> out = new ArrayList<>();
        for (PQKey key : List.of(offender, other)) {
            out.add(vote(key, targetEpoch, target, source,
                    Sha256Hash.of(("head-" + targetEpoch + "-" + salt).getBytes()), salt));
        }
        return out;
    }

    private AttestationData vote(PQKey key, long targetEpoch, Sha256Hash target, Sha256Hash source,
            Sha256Hash head, int salt) {
        AttestationData a = new AttestationData();
        long slot = AttestationData.assignedSlot(key.getPubKey(), targetEpoch, spe);
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(Math.max(0L, targetEpoch - 1));
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(source);
        a.setTargetCheckpoint(target);
        a.setBeaconBlockHash(head);
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private Block beacon(Block prev, long epochIndex, long chainlength, Set<Sha256Hash> refs,
            List<AttestationData> votes, int salt) throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(1_700_000_000L + salt * 10_000L + chainlength);
        RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(refs), chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(chainlength, epochIndex, salt, prev.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    private Block stakeBlock(Block parent, PQKey key) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(1);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = key.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = key.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(key);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(StakeService.MIN_STAKE, NetworkParameters.BIGT_AI_TOKENID), key);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block exitBlock(Block parent, PQKey key) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(2);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + Utils.HEX.encode(key.getPubKey()) + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block slashingBlock(Block parent, long height, AttestationData a1, AttestationData a2)
            throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        Map<String, Object> data = new HashMap<>();
        data.put("attestation1", a1);
        data.put("attestation2", a2);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private void resetDatabases() throws Exception {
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
    }

    private PostgreSQLFullBlockStore newStore(String db) throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + db, USER, PASSWORD));
        store.create();
        return store;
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
