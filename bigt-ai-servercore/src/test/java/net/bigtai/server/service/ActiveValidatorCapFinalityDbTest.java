package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.TestParams;
import net.bigtai.store.GenesisValidatorSeeds;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * F2 (2026-12-25 review) acceptance evidence: with 65 funded deposits the
 * capped active set still produces the epoch-boundary beacon commitment and
 * the 64-validator denominator reaches finality. 43 votes are enough against
 * the capped 64 (3*43 > 2*64) but would fail against an uncapped 65
 * (3*43 < 2*65), so this checks the cap is what keeps finality advancing.
 */
public class ActiveValidatorCapFinalityDbTest {

    private static final String DB = "bigtangle_active_cap_finality";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private TestParams params;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } finally {
            maintenance.close();
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        CasperService.useAttestationPolicy(null);
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void sixtyFiveDepositsStillCommitAtTheBoundaryAndJustify() throws Exception {
        long slots = params.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = beacon(genesis, 1L, null);
        store.put(genesis);
        store.put(anchor);
        BranchFactTestSupport.materializeSummary(anchor, store);

        List<StakeRecord> seeded = new ArrayList<>();
        for (int i = 0; i < 65; i++) {
            PQKey key = PQKey.createNew();
            StakeRecord record = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                    key.getPubKeyHash());
            record.setBlockHash(null);
            record.setTxHash(GenesisValidatorSeeds.seedMarker(key.getPubKey()));
            record.setActivatedEpoch(0);
            store.saveStakeDeposit(record);
            seeded.add(record);
        }
        List<StakeRecord> active = store.getActiveStakeDeposits(0);
        assertEquals(64, active.size(), "the active set must stay capped at 64");

        Sha256Hash setHash = BridgeValidatorSetCommitment.hashStakeRecords(active);
        Block boundary = beacon(anchor, slots, setHash);
        store.put(boundary);
        BranchFactTestSupport.materializeSummary(boundary, store);
        store.insertReward(boundary.getHash(), anchor.getHash(), slots);
        store.updateRewardConfirmed(boundary.getHash(), true);

        Sha256Hash commitment = BridgeLightClientCommitments.validatorSetHashForBoundary(
                store, 1L, anchor.getHash(), slots);
        assertEquals(setHash, commitment,
                "the boundary commitment over a 65-deposit chain is the capped 64-validator set");
        BridgeLightClientCommitments.CheckpointFields fields =
                BridgeLightClientCommitments.fieldsForBoundary(store, params, 1L,
                        boundary.getHash());
        assertNotNull(fields, "F2: the boundary beacon commitment is derivable");
        assertEquals(setHash, fields.getValidatorSetHash());
        assertEquals(64, fields.getActiveValidators().size());

        // 43 votes against the capped 64-validator denominator: 3*43 > 2*64.
        // Against an uncapped 65 it would be 129 <= 130 and finality would stall.
        CasperService.useAttestationPolicy(null);
        long foldChainlength = (1L + 1L) * slots - 1L;
        CasperService.IncludedVotes votes = new CasperService.IncludedVotes();
        int cast = 0;
        for (StakeRecord voter : active) {
            if (cast >= 43) {
                break;
            }
            AttestationData att = new AttestationData();
            att.setSlot(slots);
            att.setEpoch(0L);
            att.setSourceEpoch(0L);
            att.setTargetEpoch(1L);
            att.setSourceCheckpoint(genesis.getHash());
            att.setTargetCheckpoint(boundary.getHash());
            att.setBeaconBlockHash(boundary.getHash());
            att.setValidatorPubkey(voter.getPubkey());
            votes.record(att, foldChainlength, boundary.getHash());
            cast++;
        }
        assertEquals(43, cast);

        Map<Long, Sha256Hash> boundaries = new HashMap<>();
        boundaries.put(0L, genesis.getHash());
        boundaries.put(1L, boundary.getHash());
        CasperService.VoteFoldResult fold = CasperService.foldVotes(votes, Set.of(0L),
                boundary.getHash(), foldChainlength, slots, store, null, boundaries);
        assertTrue(fold.justified.contains(1L),
                "F2: finality advances on a 65-deposit chain with the capped denominator");
        assertEquals(43, fold.chosen(1L).size());
        Set<String> counted = new HashSet<>(fold.chosen(1L).keySet());
        assertTrue(counted.size() <= 64);
        assertTrue(seeded.size() == 65);
    }

    private Block beacon(Block parent, long chainlength, Sha256Hash setHash) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        RewardInfo info = new RewardInfo(parent.getHash(), new HashSet<>(), chainlength);
        if (setHash != null) {
            info.setValidatorSetHash(setHash);
        }
        tx.setData(info.toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }
}
