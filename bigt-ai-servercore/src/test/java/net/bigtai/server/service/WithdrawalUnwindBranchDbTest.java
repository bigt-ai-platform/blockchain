package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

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
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * 2026-12-23 review item 11: a withdrawal release is reversible with the
 * confirming beacon that produced it. Confirming the releasing beacon deletes
 * the bond; unconfirming it restores the exact pre-release row/bond/markers so
 * the node matches one that never confirmed that beacon; re-confirming releases
 * again.
 */
public class WithdrawalUnwindBranchDbTest {

    private static final String DB = "bigtangle_withdraw_unwind_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long spe;
    private PostgreSQLFullBlockStore store;
    private CasperService casper;
    private StakeService stakeService;
    private Block genesis;
    private Block stakeBlock;
    private Block exitBlock;
    private Block b1Ref;
    private Block tip;
    private PQKey offender;
    private PQKey other;
    private Sha256Hash stakeHash;
    private Sha256Hash stakeTx;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = new TestParams();
        params.setSlotsPerEpoch(8192L); // 8192-slot epoch: withdrawal delay = 1 epoch
        spe = params.getSlotsPerEpoch();
        CasperService.useAttestationPolicy(params);
        CasperService.clearJustifiedOnAncestryCache();
        genesis = UtilGeneseBlock.createGenesis(params);
        offender = PQKey.createNew();
        other = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(offender.getPubKey());
        net.bigtai.core.ValidatorPubkeyIndex.register(other.getPubKey());
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        stakeService = new StakeService();
        Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(stakeService, params);
        casper = new CasperService();
        Field cnp = CasperService.class.getDeclaredField("networkParameters");
        cnp.setAccessible(true);
        cnp.set(casper, params);
    }

    @AfterEach
    public void tearDown() {
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignore) {
                // best effort
            }
        }
    }

    @Test
    public void unconfirmingTheReleasingBeaconRestoresThePreReleaseStateAndReconfirmReleasesAgain()
            throws Exception {
        buildChain();
        seedPreReleaseState();

        assertEquals(StakeService.MIN_STAKE, store.getStakeDeposit(offender.getPubKey()).getAmount());
        assertNotNull(store.getStakeBondByOutput(stakeHash, stakeTx, 0));

        // Node A confirms the beacon whose ancestry finalizes the exit epoch.
        PosTransitionService.applyConfirmed(stakeService, casper, List.of(), 4L, spe, 3L, tip, store);
        assertNull(store.getStakeDeposit(offender.getPubKey()), "the release deletes the validated bond");
        assertEquals(2L, StakeService.bondReleaseEpoch(stakeHash, stakeTx, 0, store));
        assertNotNull(store.getPosState(StakeService.WITHDRAW_SERVICE,
                "relb_" + tip.getHash() + "_2"),
                "the deterministic tranche is recorded for the confirming beacon");

        // Orphan it: the exact pre-release state comes back and no release
        // marker/cursor/effect remains.
        BlockWrap tipWrap = new BlockWrap(tip, store.getBlockEvaluationsByhashs(tip.getHash()), params);
        PosTransitionService.applyUnconfirmed(stakeService, casper, List.of(tipWrap), spe, store);
        StakeRecord restored = store.getStakeDeposit(offender.getPubKey());
        assertNotNull(restored, "the withdrawn row is restored with its confirming beacon");
        assertEquals(stakeHash, restored.getBlockHash());
        assertEquals(stakeTx, restored.getTxHash());
        assertEquals(0, restored.getAmount().compareTo(StakeService.MIN_STAKE));
        assertEquals(2L, restored.getWithdrawableEpoch());
        assertEquals(true, restored.isExiting());
        assertNotNull(store.getStakeBondByOutput(stakeHash, stakeTx, 0));
        assertEquals(false, store.getStakeBonds(offender.getPubKey()).isEmpty(),
                "the bond is live again");
        assertEquals(-1L, StakeService.bondReleaseEpoch(stakeHash, stakeTx, 0, store),
                "the release marker is removed on unwind");
        assertNull(store.getPosState(StakeService.WITHDRAW_SERVICE, "rel_2"),
                "the epoch release set is removed on unwind");
        assertEquals(null, store.getPosState(StakeService.WITHDRAW_SERVICE, "cursor"),
                "the cursor is recomputed from the remaining branch");
        for (String key : store.getPosStateKeysByServicePrefix(StakeService.WITHDRAW_SERVICE, "weff_")) {
            throw new AssertionError("effect row survived unwind: " + key);
        }
        for (String key : store.getPosStateKeysByServicePrefix(StakeService.WITHDRAW_SERVICE, "wep_")) {
            throw new AssertionError("epoch marker survived unwind: " + key);
        }

        // Re-confirm the original beacon: release happens exactly as before.
        PosTransitionService.applyConfirmed(stakeService, casper, List.of(), 4L, spe, 3L, tip, store);
        assertNull(store.getStakeDeposit(offender.getPubKey()));
        assertNotNull(store.getPosState(StakeService.WITHDRAW_SERVICE,
                "relb_" + tip.getHash() + "_2"));
        assertEquals(2L, StakeService.bondReleaseEpoch(stakeHash, stakeTx, 0, store));
    }

    private void buildChain() throws Exception {
        store.put(genesis);
        updateCl(genesis, 0L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);

        stakeBlock = stakeBlock(genesis, offender);
        put(stakeBlock, 1L);
        stakeHash = stakeBlock.getHash();
        stakeTx = stakeBlock.getTransactions().get(0).getHash();

        Block b1 = beacon(genesis, 1, spe, Set.of(stakeHash), Collections.emptyList(), 11);
        put(b1, spe);
        Sha256Hash boundary1 = b1.getHash();
        b1Ref = b1;

        exitBlock = exitBlock(genesis, offender);
        put(exitBlock, 2L);
        List<AttestationData> votes1 = votesForEpoch(1, genesis.getHash(), boundary1, 21);
        Block b2 = beacon(b1, 2, 2L * spe, Set.of(exitBlock.getHash()), votes1, 12);
        put(b2, 2L * spe);
        Sha256Hash boundary2 = b2.getHash();

        List<AttestationData> votes2 = votesForEpoch(2, boundary1, boundary2, 22);
        Block b3 = beacon(b2, 3, 3L * spe, Set.of(), votes2, 13);
        put(b3, 3L * spe);
        Sha256Hash boundary3 = b3.getHash();

        List<AttestationData> votes3 = votesForEpoch(3, boundary2, boundary3, 23);
        Block b4 = beacon(b3, 4, 4L * spe, Set.of(), votes3, 14);
        put(b4, 4L * spe);
        tip = b4;
    }

    private void seedPreReleaseState() throws Exception {
        StakeRecord row = new StakeRecord(offender.getPubKey(), StakeService.MIN_STAKE,
                offender.getPubKeyHash());
        row.setBlockHash(stakeHash);
        row.setTxHash(stakeTx);
        row.setActivatedEpoch(0L);
        row.setExiting(true);
        row.setWithdrawableEpoch(2L);
        store.saveStakeDeposit(row);
        store.setStakeLifecycleState(offender.getPubKey(), false, true, 2L);
        store.saveStakeBond(new StakeBond(stakeHash, stakeTx, 0, offender.getPubKey(),
                StakeService.MIN_STAKE, 0L));
        StakeService.recordStakeConfirmation(stakeBlock, b1Ref, spe, store);
        // No branch exit ledger row: branchDerivedCandidates keeps the stored
        // withdrawable epoch (legacy row fallback, same fixture shape as the
        // released-validator integration test).
    }

    private void put(Block block, long chainlength) throws Exception {
        store.put(block);
        updateCl(block, chainlength);
        if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            BranchFactTestSupport.materializeSummary(block, store);
        }
    }

    private void updateCl(Block block, long chainlength) throws Exception {
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
        if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON
                && block != genesis) {
            RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
            store.insertReward(block.getHash(), ri.getPrevRewardHash(), chainlength);
            store.updateRewardConfirmed(block.getHash(), true);
        }
    }

    private List<AttestationData> votesForEpoch(long targetEpoch, Sha256Hash source, Sha256Hash target,
            int salt) {
        List<AttestationData> out = new ArrayList<>();
        for (PQKey key : List.of(offender, other)) {
            AttestationData a = new AttestationData();
            long slot = AttestationData.assignedSlot(key.getPubKey(), targetEpoch, spe);
            a.setSlot(slot);
            a.setEpoch(params.getEpochForSlot(slot));
            a.setSourceEpoch(Math.max(0L, targetEpoch - 1));
            a.setTargetEpoch(targetEpoch);
            a.setSourceCheckpoint(source);
            a.setTargetCheckpoint(target);
            a.setBeaconBlockHash(target);
            a.setValidatorPubkey(key.getPubKey());
            AttestationSigner.sign(a, key, params);
            out.add(a);
        }
        return out;
    }

    private Block beacon(Block prev, long epochIndex, long chainlength, java.util.Set<Sha256Hash> refs,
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

    private Block exitBlock(Block parent, PQKey key) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(2);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + net.bigtai.core.Utils.HEX.encode(key.getPubKey()) + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }
}
