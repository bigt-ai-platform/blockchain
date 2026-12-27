package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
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
import net.bigtai.store.PostgreSQLFullBlockStore;

/** 2026-12-23 review item 4: sequential branch-local vote fold over PostgreSQL. */
public class VoteFirstValidFoldIT {

    private static final String DB_A = "bigtangle_vote_fold_a";
    private static final String DB_B = "bigtangle_vote_fold_b";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long spe;
    private final List<PostgreSQLFullBlockStore> stores = new ArrayList<>();
    private final List<PQKey> validators = new ArrayList<>();
    private Block genesis;

    @BeforeEach
    public void setUp() throws Exception {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        CasperService.useAttestationPolicy(params);
        CasperService.clearJustifiedOnAncestryCache();
        CasperService.resetEquivocationState();
        genesis = UtilGeneseBlock.createGenesis(params);
        for (int i = 0; i < 5; i++) {
            validators.add(PQKey.createNew());
        }
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore s : stores) {
            try {
                s.close();
            } catch (Exception ignore) {
                // best effort
            }
        }
    }

    @Test
    public void firstValidVoteWinsAtItsBranchPositionAndReplaysEquallyOnTwoNodes() throws Exception {
        PostgreSQLFullBlockStore storeA = openStore(DB_A);
        PostgreSQLFullBlockStore storeB = openStore(DB_B);

        // C1 epoch-end stake snapshots require the chain to reach the fixed end
        // of epoch 2 ((2+1)*spe - 1) before epoch 2 can justify.
        long tipChainlength = 3L * spe + 3L;
        Map<Long, Block> blocks = buildChain(tipChainlength);
        Block tip = blocks.get(tipChainlength);
        for (Block b : blocks.values()) {
            storeA.put(b);
            storeB.put(b);
        }
        saveActiveStakes(storeA);
        saveActiveStakes(storeB);

        Map<String, AttestationData> includedA = CasperService.includedAttestationsFrom(
                tip.getHash(), storeA, spe);
        CasperService.VoteFoldResult foldA = CasperService.voteFoldOnAncestry(tip.getHash(),
                tipChainlength, includedA, tip.getHash(), spe, storeA);
        Map<String, AttestationData> includedB = CasperService.includedAttestationsFrom(
                tip.getHash(), storeB, spe);
        CasperService.VoteFoldResult foldB = CasperService.voteFoldOnAncestry(tip.getHash(),
                tipChainlength, includedB, tip.getHash(), spe, storeB);

        assertTrue(foldA.justified.contains(1L), "epoch 1 is justified by the first five valid votes");
        assertTrue(foldA.justified.contains(2L),
                "epoch 2's later valid copies count even though an earlier copy was invalid at its position");
        assertEquals(foldA.justified, foldB.justified, "two nodes replaying the branch agree");
        assertEquals(foldA.chosen(1L).keySet(), foldB.chosen(1L).keySet());
        String v0 = Utils.HEX.encode(validators.get(0).getPubKey());
        assertEquals(Sha256Hash.of("valid-1".getBytes()),
                foldA.chosen(1L).get(v0).getBeaconBlockHash(),
                "a later adversarial same-target copy must not replace the first valid copy");
        for (int i = 0; i < validators.size(); i++) {
            String voter = Utils.HEX.encode(validators.get(i).getPubKey());
            assertEquals(Sha256Hash.of("valid-2".getBytes()),
                    foldA.chosen(2L).get(voter).getBeaconBlockHash(),
                    "the later branch-position-valid copy counts for epoch 2");
        }
        assertEquals(CasperService.votersForEpoch(1L, tip.getHash(), storeA, spe).size(),
                CasperService.votersForEpoch(1L, tip.getHash(), storeB, spe).size());
    }

    @Test
    public void laterConflictingTargetIsSlashEvidenceOnlyAndDoesNotRemoveCountedWeight() throws Exception {
        PostgreSQLFullBlockStore storeA = openStore(DB_A);
        PostgreSQLFullBlockStore storeB = openStore(DB_B);

        // Three equal validators: all three first votes are needed to exceed
        // 2/3, so excluding validator 0 retroactively would make epoch 1
        // unjustified. Under the sequential first-valid rule it stays counted.
        List<PQKey> three = validators.subList(0, 3);
        long tipChainlength = 2L * spe + 3L;
        Map<Long, Block> blocks = new HashMap<>();
        blocks.put(0L, genesis);
        Block prev = genesis;
        for (long cl = 1; cl <= tipChainlength; cl++) {
            List<AttestationData> votes = new ArrayList<>();
            if (cl == 2L * spe + 2L) {
                Sha256Hash boundary1 = blocks.get(spe).getHash();
                for (PQKey key : three) {
                    votes.add(vote(key, 1, 0, genesis.getHash(), boundary1,
                            Sha256Hash.of("valid-1".getBytes())));
                }
            } else if (cl == 2L * spe + 3L) {
                // Later signed copy for the same validator/epoch with a
                // different target checkpoint. It must stay as slash evidence
                // and never erase validator 0's already counted first vote.
                votes.add(vote(three.get(0), 1, 0, genesis.getHash(),
                        Sha256Hash.of("rival-target".getBytes()),
                        Sha256Hash.of("conflicting-copy".getBytes())));
            }
            Block b = beacon(prev, cl, votes);
            blocks.put(cl, b);
            prev = b;
        }
        Block tip = blocks.get(tipChainlength);
        for (Block b : blocks.values()) {
            storeA.put(b);
            storeB.put(b);
        }
        saveActiveStakes(storeA, three);
        saveActiveStakes(storeB, three);

        Map<String, AttestationData> includedA = CasperService.includedAttestationsFrom(
                tip.getHash(), storeA, spe);
        Map<String, AttestationData> includedB = CasperService.includedAttestationsFrom(
                tip.getHash(), storeB, spe);
        CasperService.VoteFoldResult foldA = CasperService.voteFoldOnAncestry(tip.getHash(),
                tipChainlength, includedA, tip.getHash(), spe, storeA);
        CasperService.VoteFoldResult foldB = CasperService.voteFoldOnAncestry(tip.getHash(),
                tipChainlength, includedB, tip.getHash(), spe, storeB);

        String v0 = Utils.HEX.encode(three.get(0).getPubKey());
        Sha256Hash boundary1 = blocks.get(spe).getHash();
        assertTrue(foldA.justified.contains(1L),
                "a later conflicting target must not remove validator 0's counted first valid vote");
        assertEquals(foldA.justified, foldB.justified,
                "two nodes seeing the same branch agree on the first-valid fold");
        assertEquals(three.size(), foldA.chosen(1L).size());
        assertEquals(boundary1, foldA.chosen(1L).get(v0).getTargetCheckpoint(),
                "the first valid copy remains the counted copy");
        Set<String> conflicts = CasperService.chainEquivocators(includedA).get(1L);
        assertTrue(conflicts != null && conflicts.contains(v0),
                "the later conflicting target remains available as slash evidence");
    }

    private Map<Long, Block> buildChain(long tipChainlength) throws Exception {
        Map<Long, Block> byCl = new HashMap<>();
        byCl.put(0L, genesis);
        Block prev = genesis;
        for (long cl = 1; cl <= tipChainlength; cl++) {
            List<AttestationData> votes = new ArrayList<>();
            if (cl == 2L * spe + 1L) {
                Sha256Hash boundary1 = byCl.get(spe).getHash();
                Sha256Hash boundary2 = byCl.get(2L * spe).getHash();
                // Early epoch-2 copies are embedded BEFORE epoch 1 is justified
                // by a later beacon: their source becomes justified only later.
                for (PQKey key : validators) {
                    votes.add(vote(key, 2, 1, boundary1, boundary2,
                            Sha256Hash.of("early-2".getBytes())));
                }
            } else if (cl == 2L * spe + 2L) {
                Sha256Hash boundary1 = byCl.get(spe).getHash();
                for (PQKey key : validators) {
                    votes.add(vote(key, 1, 0, genesis.getHash(), boundary1,
                            Sha256Hash.of("valid-1".getBytes())));
                }
                // Later adversarial same-target copy: cannot replace the first valid copy.
                votes.add(vote(validators.get(0), 1, 0, Sha256Hash.of("wrong-source".getBytes()),
                        boundary1, Sha256Hash.of("adversarial".getBytes())));
            } else if (cl == 2L * spe + 3L) {
                Sha256Hash boundary1 = byCl.get(spe).getHash();
                Sha256Hash boundary2 = byCl.get(2L * spe).getHash();
                for (PQKey key : validators) {
                    votes.add(vote(key, 2, 1, boundary1, boundary2,
                            Sha256Hash.of("valid-2".getBytes())));
                }
            }
            Block b = beacon(prev, cl, votes);
            byCl.put(cl, b);
            prev = b;
        }
        return byCl;
    }

    private AttestationData vote(PQKey key, long targetEpoch, long sourceEpoch, Sha256Hash source,
            Sha256Hash target, Sha256Hash marker) {
        net.bigtai.core.ValidatorPubkeyIndex.register(key.getPubKey());
        AttestationData a = new AttestationData();
        long slot = AttestationData.assignedSlot(key.getPubKey(), targetEpoch, spe);
        a.setSlot(slot);
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(source);
        a.setTargetCheckpoint(target);
        a.setValidatorPubkey(key.getPubKey());
        a.setBeaconBlockHash(marker != null ? marker : Sha256Hash.of(("head-" + targetEpoch).getBytes()));
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private Block beacon(Block prev, long chainlength, List<AttestationData> votes) throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(1_700_000_000L + chainlength);
        RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(), chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(chainlength, chainlength / spe, 0L, prev.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    private void saveActiveStakes(PostgreSQLFullBlockStore store) throws Exception {
        saveActiveStakes(store, validators);
    }

    private void saveActiveStakes(PostgreSQLFullBlockStore store, List<PQKey> keys) throws Exception {
        for (PQKey key : keys) {
            StakeRecord r = new StakeRecord(key.getPubKey(),
                    net.bigtai.core.StakeWeights.MIN_STAKE, key.getPubKeyHash());
            r.setActivatedEpoch(0L);
            store.saveStakeDeposit(r);
        }
    }

    private PostgreSQLFullBlockStore openStore(String database) throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance;
        try {
            maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                maintenance = DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + database + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + database);
            s.execute("CREATE DATABASE " + database);
        } finally {
            maintenance.close();
        }
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + database, USER, PASSWORD));
        store.create();
        stores.add(store);
        return store;
    }
}
