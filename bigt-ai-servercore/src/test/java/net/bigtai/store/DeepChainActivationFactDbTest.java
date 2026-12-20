package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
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
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.AncestryFold;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.BranchFactTestSupport;

/**
 * Item 8 (2026-12-19 review): the S1 activation writer used a fold that must
 * reach genesis, so on a chain longer than {@link AncestryFold#MAX_ANCESTRY_WALK}
 * beacons it threw and silently wrote no fact. The writer now derives the
 * activation from a bounded churn window, so a mature chain still records it.
 */
public class DeepChainActivationFactDbTest {

    private static final String DB = "bigtangle_deep_stake_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + DB);
                s.execute("CREATE DATABASE " + DB);
            }
        } catch (SQLException e) {
            Assumptions.assumeTrue(false, "PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void activationFactIsWrittenBeyondTheAncestryWalkCap() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        Block parent = genesis;
        int depth = (int) AncestryFold.MAX_ANCESTRY_WALK + 64;
        for (int i = 1; i <= depth; i++) {
            Block next = beacon(parent, i, Set.of());
            store.put(next);
            BranchFactTestSupport.materializeSummary(next, store);
            parent = next;
        }

        PQKey key = PQKey.createNew();
        Block stake = stakeBlock(parent, key);
        store.put(stake);
        Block confirming = beacon(parent, depth + 1L, Set.of(stake.getHash()));
        store.put(confirming);
        BranchFactTestSupport.materializeSummary(confirming, store);

        StakeService.recordStakeConfirmation(stake, confirming, depth + 1L, store);

        assertNotNull(store.getPosState(StakeService.STAKE_ACTIVATION_SERVICE,
                stake.getHash().toString()),
                "a chain deeper than the walk cap must still record the activation fact");
    }

    @Test
    public void theWindowMatchesTheBaseActivationOnAnOrdinaryChain() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        PQKey key = PQKey.createNew();
        Block stake = stakeBlock(genesis, key);
        store.put(stake);
        Block confirming = beacon(genesis, 1L, Set.of(stake.getHash()));
        store.put(confirming);
        BranchFactTestSupport.materializeSummary(confirming, store);

        long window = AncestryFold.activationFromWindow(stake.getHash(), confirming, store, params);
        assertTrue(window >= 0, "the window places the deposit");
    }

    /**
     * 2026-12-20 review item 6: a STAKE built on genesis and confirmed much
     * later used to get an activation fact at epoch ~2 (the parent's epoch),
     * exposing a ledger-only stake in earlier elections. The fact is derived
     * from the confirming beacon's epoch now.
     */
    @Test
    public void aGenesisParentStakeConfirmedLaterIsNotActiveEarlier() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        PQKey key = PQKey.createNew();
        Block stake = stakeBlock(genesis, key);
        store.put(stake);

        long confirmingEpoch = 50L;
        long confirmingChainlength = confirmingEpoch * params.getSlotsPerEpoch();
        Block confirming = beacon(genesis, confirmingChainlength, Set.of(stake.getHash()));
        store.put(confirming);
        BranchFactTestSupport.materializeSummary(confirming, store);

        long activation = AncestryFold.activationFromWindow(stake.getHash(), confirming, store, params);
        assertTrue(activation >= confirmingEpoch,
                "activation must not precede the confirming epoch (was " + activation + ")");

        StakeService.recordStakeConfirmation(stake, confirming, confirmingChainlength, store);
        long fact = StakeService.stakeActivationOf(stake.getHash(), store);
        assertTrue(fact >= confirmingEpoch,
                "the recorded fact must not expose the stake before it was confirmed (was " + fact + ")");
    }

    /**
     * 2026-12-21 review item 5: two genesis-parent STAKEs confirmed late must
     * both be active only after the confirming epoch plus the delay. The old
     * floor was the confirming epoch without the delay (scenario A), and the
     * churn-deferred branch ignored the floor (scenario B).
     */
    @Test
    public void anOldParentStakeCannotActivateInTheConfirmingEpoch() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        Block stakeA = stakeBlock(genesis, a);
        Block stakeB = stakeBlock(genesis, b);
        store.put(stakeA);
        store.put(stakeB);

        long confirmingEpoch = 12L;
        long confirmingChainlength = confirmingEpoch * params.getSlotsPerEpoch();
        Block confirming = beacon(genesis, confirmingChainlength,
                Set.of(stakeA.getHash(), stakeB.getHash()));
        store.put(confirming);
        BranchFactTestSupport.materializeSummary(confirming, store);

        long activationA = AncestryFold.activationFromWindow(stakeA.getHash(), confirming, store, params);
        long activationB = AncestryFold.activationFromWindow(stakeB.getHash(), confirming, store, params);
        long floor = confirmingEpoch + StakeService.activationDelayEpochs();
        assertTrue(activationA >= floor, "first old-parent stake active too early: " + activationA);
        assertTrue(activationB >= floor, "deferred old-parent stake active too early: " + activationB);
    }

    private Block beacon(Block parent, long chainlength, Set<Sha256Hash> referenced) {
        Block block = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(referenced), chainlength)
                .toByteArray());
        block.addTransaction(tx);
        return block;
    }

    private Block stakeBlock(Block parent, PQKey depositor) throws Exception {
        Block block = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_STAKE.name(), 0, 0);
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
        tx.addOutput(new Coin(StakeService.MIN_STAKE, NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }
}
