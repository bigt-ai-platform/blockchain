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
 * Acceptance evidence for the 1,024-seat cap: with 1,025 funded deposits the
 * capped active set still produces the epoch-boundary beacon commitment and
 * the 1,024-validator denominator reaches finality. 683 votes clear the strict
 * two-thirds threshold (3*683 > 2*1024), while the one waiting deposit is not
 * counted in the denominator.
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

        int max = net.bigtai.core.StakeWeights.MAX_ACTIVE_VALIDATORS;
        List<StakeRecord> seeded = new ArrayList<>();
        for (int i = 0; i < max + 1; i++) {
            byte[] pubkey = new byte[32];
            pubkey[0] = (byte) (i >>> 8);
            pubkey[1] = (byte) i;
            for (int j = 2; j < pubkey.length; j++) {
                pubkey[j] = (byte) (i * 31 + j);
            }
            StakeRecord record = new StakeRecord(pubkey, StakeService.MIN_STAKE,
                    java.util.Arrays.copyOf(pubkey, 20));
            record.setBlockHash(null);
            record.setTxHash(GenesisValidatorSeeds.seedMarker(pubkey));
            record.setActivatedEpoch(0);
            store.saveStakeDeposit(record);
            seeded.add(record);
        }
        List<StakeRecord> active = store.getActiveStakeDeposits(0);
        assertEquals(max, active.size(), "the active set must stay capped at the consensus maximum");

        Sha256Hash setHash = BridgeValidatorSetCommitment.hashStakeRecords(active);
        Block boundary = beacon(anchor, slots, setHash);
        store.put(boundary);
        BranchFactTestSupport.materializeSummary(boundary, store);
        store.insertReward(boundary.getHash(), anchor.getHash(), slots);
        store.updateRewardConfirmed(boundary.getHash(), true);

        Sha256Hash commitment = BridgeLightClientCommitments.validatorSetHashForBoundary(
                store, 1L, anchor.getHash(), slots);
        assertEquals(setHash, commitment,
                "the boundary commitment over 1,025 deposits is the capped 1,024-validator set");
        BridgeLightClientCommitments.CheckpointFields fields =
                BridgeLightClientCommitments.fieldsForBoundary(store, params, 1L,
                        boundary.getHash());
        assertNotNull(fields, "F2: the boundary beacon commitment is derivable");
        assertEquals(setHash, fields.getValidatorSetHash());
        assertEquals(max, fields.getActiveValidators().size());

        // 683 votes against the capped 1,024-validator denominator:
        // 3*683 = 2049 > 2*1024 = 2048.
        CasperService.useAttestationPolicy(null);
        long foldChainlength = (1L + 1L) * slots - 1L;
        CasperService.IncludedVotes votes = new CasperService.IncludedVotes();
        int quorum = (2 * max) / 3 + 1;
        int cast = 0;
        for (StakeRecord voter : active) {
            if (cast >= quorum) {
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
        assertEquals(683, cast);

        Map<Long, Sha256Hash> boundaries = new HashMap<>();
        boundaries.put(0L, genesis.getHash());
        boundaries.put(1L, boundary.getHash());
        CasperService.VoteFoldResult fold = CasperService.foldVotes(votes, Set.of(0L),
                boundary.getHash(), foldChainlength, slots, store, null, boundaries);
        assertTrue(fold.justified.contains(1L),
                "finality advances with the capped 1,024-validator denominator");
        assertEquals(683, fold.chosen(1L).size());
        Set<String> counted = new HashSet<>(fold.chosen(1L).keySet());
        assertTrue(counted.size() <= max);
        assertTrue(seeded.size() == max + 1);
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
