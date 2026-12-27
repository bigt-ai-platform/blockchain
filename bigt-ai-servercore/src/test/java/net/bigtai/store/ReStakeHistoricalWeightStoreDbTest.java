package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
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
import net.bigtai.server.service.StakeService;

/**
 * 2026-12-20 review item 7: the F6 historical-weight rule never fired because
 * it read the legacy single-key confirmation row while normal confirmation
 * writes {@code <stake>:<beacon>}. A re-staked seed therefore changed its
 * weight in epochs before the re-stake. The reader now resolves the earliest
 * branch-keyed position.
 */
public class ReStakeHistoricalWeightStoreDbTest {

    private static final BigInteger SEED_AMOUNT = net.bigtai.core.StakeWeights.MIN_STAKE;
    private static final BigInteger NEW_BOND = SEED_AMOUNT.multiply(BigInteger.TWO);

    private static final String DB = "bigtangle_restake_weight_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private Block anchor;
    private Block stake;
    private byte[] pubkey;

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

        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);

        PQKey key = PQKey.createNew();
        pubkey = key.getPubKey();
        stake = stakeBlock(genesis, key);

        // Anchor BEYOND the re-stake (chainlength 320 = epoch 10).
        anchor = beacon(genesis, 640, Set.of(stake.getHash()));
        store.put(anchor);
        store.updateBlockEvaluationChainlength(anchor.getHash(), 640);
        store.updateBlockEvaluationConfirmed(anchor.getHash(), true);
        net.bigtai.server.service.BranchFactTestSupport.materializeSummary(anchor, store);

        store.put(stake);
        store.updateBlockEvaluationChainlength(stake.getHash(), 320);
        store.updateBlockEvaluationConfirmed(stake.getHash(), true);

        // The row now holds the NEW bond; the seed identity remembers 40.
        StakeRecord row = new StakeRecord(pubkey, NEW_BOND, null);
        row.setActivatedEpoch(0);
        row.setBlockHash(stake.getHash());
        row.setTxHash(stake.getTransactions().get(0).getHash());
        store.saveStakeDeposit(row);
        StakeService.recordSeedReplacement(stake, pubkey, SEED_AMOUNT, store);
        StakeService.recordStakeConfirmation(stake, anchor, 320, store);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aReStakedSeedKeepsItsOldWeightBeforeTheReStake() throws Exception {
        List<StakeRecord> before = store.getActiveStakeDepositsOnAncestry(5L, anchor.getHash());
        StakeRecord seed = find(before);
        assertEquals(0, seed.getAmount().compareTo(SEED_AMOUNT),
                "before the re-stake epoch the seed still weighs its genesis amount");
    }

    @Test
    public void aReStakedSeedUsesTheNewBondFromTheReStakeEpoch() throws Exception {
        List<StakeRecord> after = store.getActiveStakeDepositsOnAncestry(12L, anchor.getHash());
        StakeRecord seed = find(after);
        assertEquals(0, seed.getAmount().compareTo(NEW_BOND),
                "from the re-stake epoch the row's new bond is the weight; actual=" + seed.getAmount());
    }

    private StakeRecord find(List<StakeRecord> records) {
        for (StakeRecord record : records) {
            if (java.util.Arrays.equals(record.getPubkey(), pubkey)) {
                return record;
            }
        }
        throw new AssertionError("the seed is missing from the active set");
    }

    private Block beacon(Block parent, long chainlength, Set<Sha256Hash> referenced) {
        Block block = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(referenced), chainlength).toByteArray());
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
            byte[] key = depositor.getPubKey();
            out.writeInt(key.length);
            out.write(key);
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
        tx.addOutput(new Coin(NEW_BOND, NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }
}
