package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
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

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * 2026-12-22 review R-3: the reward voter set is a function of the beacon's
 * reward ancestry, not of whether this node still holds the parent's block
 * bytes. A pruned node that still has the durable reward row must compute the
 * same non-empty voter set as an archive node. Missing chain state must defer
 * with a {@link TransientCheckException}, never collapse to an empty set.
 */
public class RewardVoterPrunedParentDbTest {

    private static final String DB_FULL = "bigtangle_voter_parity_full";
    private static final String DB_PRUNED = "bigtangle_voter_parity_pruned";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long spe;
    private PostgreSQLFullBlockStore full;
    private PostgreSQLFullBlockStore pruned;
    private Block genesis;
    private Block parent;
    private Block evaluated;
    private long parentChainlength;
    private long rewardedEpoch;
    private PQKey validator;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_FULL, DB_PRUNED }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = new TestParams();
        spe = params.getSlotsPerEpoch();
        full = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_FULL, USER, PASSWORD));
        pruned = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_PRUNED, USER, PASSWORD));
        full.create();
        pruned.create();

        genesis = UtilGeneseBlock.createGenesis(params);
        validator = PQKey.createNew();
        ValidatorPubkeyIndex.register(validator.getPubKey());
        parentChainlength = 6 * spe;
        rewardedEpoch = parentChainlength / spe - 2;
        parent = beacon(genesis, parentChainlength, 6 * spe, 1,
                vote(validator, rewardedEpoch, 6 * spe - 1, genesis.getHash(),
                        Sha256Hash.of("parent-vote".getBytes(StandardCharsets.UTF_8))));
        evaluated = beacon(parent, parentChainlength + 1, 6 * spe + 1, 3, null);

        for (PostgreSQLFullBlockStore store : List.of(full, pruned)) {
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
            store.put(parent);
            store.updateBlockEvaluationChainlength(parent.getHash(), parentChainlength);
            store.insertReward(parent.getHash(), genesis.getHash(), parentChainlength);
        }
        pruned.updateBlockEvaluationConfirmed(parent.getHash(), true);
        int removed = pruned.pruneBlockBytes(parentChainlength, parentChainlength + 1);
        assertTrue(removed > 0, "precondition: the parent body was pruned");
        assertNull(pruned.get(parent.getHash()), "precondition: the pruned parent body is gone");
        assertTrue(full.get(parent.getHash()) != null, "precondition: the full node keeps the parent body");
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { full, pruned }) {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignored) {
                    // best effort
                }
            }
        }
    }

    @Test
    public void fullAndPrunedStoresReturnTheSameNonEmptyVoterSet() throws Exception {
        Set<String> fullVoters = SlotService.rewardVotersFor(evaluated, full, spe);
        assertFalse(fullVoters.isEmpty(), "precondition: the parent's embedded vote yields a voter");
        assertTrue(fullVoters.contains(Utils.HEX.encode(validator.getPubKey())));

        Set<String> prunedVoters = SlotService.rewardVotersFor(evaluated, pruned, spe);
        assertEquals(fullVoters, prunedVoters,
                "a pruned body with a durable reward row must compute the same voter set as the archive node");
    }

    @Test
    public void aMissingRewardRowDefersInsteadOfProducingAnEmptyVoterSet() throws Exception {
        Block unknownParent = Block.createBlock(params, parent, parent);
        unknownParent.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(parentChainlength + 1);
        ri.setPrevRewardHash(Sha256Hash.of("no-reward-row".getBytes(StandardCharsets.UTF_8)));
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        unknownParent.addTransaction(rtx);
        SlotData sd = new SlotData(6 * spe + 2, 6, 4, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        unknownParent.addTransaction(SlotDataCodec.toTransaction(params, sd));

        assertThrows(TransientCheckException.class,
                () -> SlotService.rewardVotersFor(unknownParent, full, spe),
                "a missing reward position must defer instead of assuming no voters");
    }

    @Test
    public void anUnpositionedAncestryTipDefersInsteadOfAnEmptyVoterSet() {
        Sha256Hash unknownTip = Sha256Hash.of("unknown-ancestry-tip".getBytes(StandardCharsets.UTF_8));
        assertThrows(TransientCheckException.class,
                () -> CasperService.votersForEpoch(rewardedEpoch, unknownTip, full, spe),
                "an ancestry tip with no chain position is missing state, not an empty voter set");
    }

    private AttestationData vote(PQKey key, long targetEpoch, long slot, Sha256Hash canonicalCheckpoint,
            Sha256Hash head) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(slot / Math.max(1, spe));
        a.setSourceEpoch(0);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(head);
        a.setTargetCheckpoint(canonicalCheckpoint);
        a.setSourceCheckpoint(canonicalCheckpoint);
        a.setValidatorPubkey(key.getPubKey());
        ValidatorPubkeyIndex.register(key.getPubKey());
        a.setSlot(AttestationData.assignedSlot(a.getValidatorPubkey(), a.getSlot() / params.getSlotsPerEpoch(),
                params.getSlotsPerEpoch()));
        CasperService.useAttestationPolicy(params);
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private Block beacon(Block parentBlock, long chainlength, long slot, int proposerIndex,
            AttestationData attestation) throws Exception {
        Block b = Block.createBlock(params, parentBlock, parentBlock);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parentBlock.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / Math.max(1, spe), proposerIndex, parentBlock.getHash());
        List<AttestationData> atts = new ArrayList<>();
        if (attestation != null) {
            atts.add(attestation);
        }
        sd.setAttestations(atts);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(atts));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return b;
    }
}
