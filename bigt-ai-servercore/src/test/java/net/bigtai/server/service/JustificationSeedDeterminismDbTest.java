package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * C-B follow-up (2026-12-08 review) against real PostgreSQL: two branches that
 * share {@code boundary(1)} can carry different votes inside the inclusion
 * window. The frozen seed must be keyed by the block where epoch 1 freezes, so
 * the two branches cannot overwrite each other's row, and the answer must not
 * depend on which branch (or which path) was queried first.
 *
 * <p>Skipped when no PostgreSQL is reachable.
 */
public class JustificationSeedDeterminismDbTest {

    private static final String[] DB = {
            "bigtangle_jstate_det_a", "bigtangle_jstate_det_b" };
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long spe;
    private PQKey validator;
    private final List<PostgreSQLFullBlockStore> stores = new ArrayList<>();

    @BeforeEach
    public void setUp() throws Exception {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        validator = PQKey.createNew();
        CasperService.useAttestationPolicy(params);
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : stores) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    @Test
    public void theSameBranchesProduceTheSameFrozenSeedsInEitherOrder() throws Exception {
        PostgreSQLFullBlockStore storeA = openStore(DB[0]);
        PostgreSQLFullBlockStore storeB = openStore(DB[1]);

        Chain chain = buildChain();
        putAll(storeA, chain);
        putAll(storeB, chain);
        saveDeposit(storeA);
        saveDeposit(storeB);

        // A: branch B first (the old "last writer" that poisoned A), then A.
        Set<Long> aB = justified(storeA, chain.tipB, chain.tipChainlength);
        Set<Long> aA = justified(storeA, chain.tipA, chain.tipChainlength);
        // B: the opposite order.
        Set<Long> bA = justified(storeB, chain.tipA, chain.tipChainlength);
        Set<Long> bB = justified(storeB, chain.tipB, chain.tipChainlength);

        assertFalse(aB.contains(1L), "branch B carries no vote for epoch 1");
        assertFalse(bB.contains(1L), "branch B carries no vote for epoch 1");
        assertTrue(aA.contains(1L),
                "branch A's own in-window vote must survive branch B's seed");
        assertTrue(bA.contains(1L),
                "branch A's answer must not depend on which branch was queried first");

        Map<String, byte[]> seedsA = storeA.getPosStateByServicePrefix("casper", "jstate_");
        Map<String, byte[]> seedsB = storeB.getPosStateByServicePrefix("casper", "jstate_");
        assertEquals(seedsA.keySet(), seedsB.keySet(),
                "the same chain must persist exactly the same branch-keyed seeds");
        for (String key : seedsA.keySet()) {
            assertArrayEquals(seedsA.get(key), seedsB.get(key), "seed value differs for " + key);
        }
    }

    private Set<Long> justified(PostgreSQLFullBlockStore store, Block tip, long tipChainlength)
            throws Exception {
        return CasperService.justifiedOnAncestry(tip.getHash(), tipChainlength,
                new CasperService.IncludedVotes(), tip.getHash(), spe, store);
    }

    private Chain buildChain() throws Exception {
        Chain chain = new Chain();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        chain.blocks.add(genesis);
        chain.byPosition.put("shared:0", genesis);

        Block prev = genesis;
        long sharedThrough = spe;
        for (long cl = 1L; cl <= sharedThrough; cl++) {
            Block b = beacon(prev, "shared", 0L, cl, null);
            chain.blocks.add(b);
            chain.byPosition.put("shared:" + cl, b);
            prev = b;
        }
        Block sharedTip = prev;
        Block target = chain.byPosition.get("shared:" + sharedThrough);
        AttestationData vote = signedVote(target.getHash(), genesis.getHash());

        long tipChainlength = 12L * spe;
        long freezeChainlength = (1L + CasperService.JUSTIFICATION_INCLUSION_WINDOW_EPOCHS) * spe;
        for (String name : List.of("A", "B")) {
            prev = sharedTip;
            for (long cl = sharedThrough + 1L; cl <= tipChainlength; cl++) {
                AttestationData at = "A".equals(name) && cl == freezeChainlength ? vote : null;
                Block b = beacon(prev, name, name.hashCode(), cl, at);
                chain.blocks.add(b);
                chain.byPosition.put(name + ":" + cl, b);
                prev = b;
            }
            if ("A".equals(name)) {
                chain.tipA = prev;
            } else {
                chain.tipB = prev;
            }
        }
        chain.tipChainlength = tipChainlength;
        return chain;
    }

    private AttestationData signedVote(Sha256Hash target, Sha256Hash source) {
        long targetEpoch = 1L;
        AttestationData a = new AttestationData();
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(0L);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(target);
        a.setTargetCheckpoint(target);
        a.setSourceCheckpoint(source);
        a.setValidatorPubkey(validator.getPubKey());
        a.setSlot(AttestationData.assignedSlot(validator.getPubKey(), targetEpoch, spe));
        AttestationSigner.sign(a, validator, params);
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        return a;
    }

    private Block beacon(Block prev, String name, long salt, long chainlength,
            AttestationData vote) throws Exception {
        Block b = Block.setBlock7(params, prev.getHash(), prev.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        b.setTime(1_700_000_000L + salt * 100_000L + chainlength);
        RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(), chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setDataClassName("RewardInfo");
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        if (vote != null) {
            SlotData sd = new SlotData(vote.getSlot(), vote.getEpoch(), 0L, prev.getHash());
            sd.setAttestations(new ArrayList<>(List.of(vote)));
            sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
            b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        }
        b.invalidateTransactionHashes();
        return b;
    }

    private void putAll(PostgreSQLFullBlockStore store, Chain chain) throws Exception {
        for (Block block : chain.blocks) {
            // The branch fixture deliberately keeps BOTH siblings in one store.
            // The txreward table has one confirmed row per chainlength, so the
            // test reads positions from each block's own reward header (the same
            // fallback the production walk uses) and does not insert rewards.
            store.put(block);
        }
    }

    private void saveDeposit(PostgreSQLFullBlockStore store) throws Exception {
        StakeRecord record = new StakeRecord(validator.getPubKey(),
                net.bigtai.core.StakeWeights.MIN_STAKE, null);
        record.setActivatedEpoch(0);
        store.saveStakeDeposit(record);
    }

    private PostgreSQLFullBlockStore openStore(String database) throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + database + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + database);
            s.execute("CREATE DATABASE " + database);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + database, USER, PASSWORD));
        store.create();
        stores.add(store);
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

    private static final class Chain {
        final List<Block> blocks = new ArrayList<>();
        final Map<String, Block> byPosition = new HashMap<>();
        Block tipA;
        Block tipB;
        long tipChainlength;
    }
}
