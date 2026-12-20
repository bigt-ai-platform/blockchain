package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.PQKey;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.BranchFactTestSupport;

/**
 * C2 (latest review): a burn is a fact of the branch that contains the burning
 * beacon. A real {@link PostgreSQLFullBlockStore} is used so the burn-history
 * table and the ancestry walk are exercised together, not a mock map.
 *
 * <p>Runs against a scratch PostgreSQL database; skipped when none is
 * reachable.
 */
public class BondBurnBranchVisibilityDbTest {

    private static final String SCRATCH_DB = "bigtangle_bond_burn_branch_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aBurnOnOneBranchDoesNotRemoveTheBondOnAnother() throws Exception {
        PQKey validator = PQKey.createNew();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block stake = stakeBlock(genesis, validator, 1, StakeService.MIN_STAKE);
        Block branchA = beacon(genesis, 5L, 1L, stake.getHash());
        Block branchB = beacon(genesis, 5L, 2L, stake.getHash());

        store.put(genesis);
        store.put(stake);
        store.put(branchA);
        BranchFactTestSupport.materializeSummary(branchA, store);
        store.put(branchB);
        BranchFactTestSupport.materializeSummary(branchB, store);
        StakeService.recordStakeConfirmation(stake, branchA, 5L, store);
        StakeService.recordStakeConfirmation(stake, branchB, 5L, store);

        StakeBond bond = new StakeBond(stake.getHash(), stake.getTransactions().get(0).getHash(), 0,
                validator.getPubKey(), StakeService.MIN_STAKE, 0);
        store.saveStakeBond(bond);

        // Both branches weigh the live bond.
        assertEquals(StakeService.MIN_STAKE,
                StakeService.historicalBondWeight(validator.getPubKey(), branchA.getHash(), 5L, store));
        assertEquals(StakeService.MIN_STAKE,
                StakeService.historicalBondWeight(validator.getPubKey(), branchB.getHash(), 5L, store));

        // Burn on A only. B must still weigh the bond.
        store.markStakeBondBurned(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex(), 5L,
                branchA.getHash());
        assertEquals(BigInteger.ZERO,
                StakeService.historicalBondWeight(validator.getPubKey(), branchA.getHash(), 5L, store),
                "the burning beacon is on A's ancestry");
        assertEquals(StakeService.MIN_STAKE,
                StakeService.historicalBondWeight(validator.getPubKey(), branchB.getHash(), 5L, store),
                "a burn on a competing branch must not remove B's weight");

        // The single burned_by column must not let B's burn overwrite A's
        // evidence: both branches can carry a burn of the same bond.
        store.markStakeBondBurned(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex(), 5L,
                branchB.getHash());
        assertEquals(2, store.getStakeBondBurns(bond.getBlockHash(), bond.getTxHash(),
                bond.getOutputIndex()).size(), "one row per burning branch");
        assertEquals(BigInteger.ZERO,
                StakeService.historicalBondWeight(validator.getPubKey(), branchA.getHash(), 5L, store));

        // Reverting A's leak/slash must restore A's weight without touching B.
        store.clearStakeBondBurnedBy(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex(),
                branchA.getHash());
        assertEquals(StakeService.MIN_STAKE,
                StakeService.historicalBondWeight(validator.getPubKey(), branchA.getHash(), 5L, store),
                "reverting A's burn restores the live set on A");
        assertEquals(BigInteger.ZERO,
                StakeService.historicalBondWeight(validator.getPubKey(), branchB.getHash(), 5L, store),
                "B's burn is still a fact of B");
        assertTrue(store.getStakeBondBurns(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex())
                .contains(branchB.getHash()));
    }

    @Test
    public void aSlashBurnAtALaterPositionDoesNotReweightAnEarlierEpoch() throws Exception {
        PQKey validator = PQKey.createNew();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block stake = stakeBlock(genesis, validator, 1, StakeService.MIN_STAKE);
        Block early = beacon(genesis, 5L, 1L, stake.getHash());
        // The SLASHING container itself has no txreward row; its chain position
        // is recorded on the burn row (C2).
        Block later = beacon(early, 15L, 2L, stake.getHash());

        store.put(genesis);
        store.put(stake);
        store.put(early);
        BranchFactTestSupport.materializeSummary(early, store);
        store.put(later);
        BranchFactTestSupport.materializeSummary(later, store);
        StakeService.recordStakeConfirmation(stake, early, 5L, store);

        StakeBond bond = new StakeBond(stake.getHash(), stake.getTransactions().get(0).getHash(), 0,
                validator.getPubKey(), StakeService.MIN_STAKE, 0);
        store.saveStakeBond(bond);
        store.markStakeBondBurned(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex(),
                15L, later.getHash());

        assertEquals(StakeService.MIN_STAKE,
                StakeService.historicalBondWeight(validator.getPubKey(), early.getHash(), 5L, store),
                "a burn at cl 15 must not reduce the weight re-derived at cl 5");
        assertEquals(BigInteger.ZERO,
                StakeService.historicalBondWeight(validator.getPubKey(), later.getHash(), 15L, store),
                "the same burn is visible at the later anchor");
    }

    @Test
    public void aSlashConfirmedLateBurnsAtTheConfirmingPositionNotItsParent() throws Exception {
        PQKey validator = PQKey.createNew();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block stake = stakeBlock(genesis, validator, 1, StakeService.MIN_STAKE);
        // The SLASHING container is built on the epoch-5 parent ...
        Block early = beacon(genesis, 5L, 1L, stake.getHash());
        Block slash = Block.createBlock(params, early, early);
        slash.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        slash.setHeight(2);
        Transaction slashTx = new Transaction(params);
        slashTx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        slashTx.setData(new byte[] { 1 });
        slash.addTransaction(slashTx);
        slash.invalidateTransactionHashes();
        // ... but is confirmed by the epoch-15 beacon.
        Block late = beacon(early, 15L, 2L, slash.getHash());

        store.put(genesis);
        store.put(stake);
        store.put(early);
        BranchFactTestSupport.materializeSummary(early, store);
        store.put(slash);
        store.put(late);
        BranchFactTestSupport.materializeSummary(late, store);
        StakeService.recordStakeConfirmation(stake, early, 5L, store);

        StakeBond bond = new StakeBond(stake.getHash(), stake.getTransactions().get(0).getHash(), 0,
                validator.getPubKey(), StakeService.MIN_STAKE, 0);
        store.saveStakeBond(bond);

        StakeService stakeService = new StakeService();
        Field field = StakeService.class.getDeclaredField("networkParameters");
        field.setAccessible(true);
        field.set(stakeService, params);
        StakeRecord record = new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                new byte[] { 4 });

        // The confirmation position is supplied by the confirming beacon.
        assertEquals(StakeService.MIN_STAKE,
                stakeService.confiscateBond(validator.getPubKey(), record, slash, 15L, store));
        assertEquals(15L, store.getStakeBondBurnPosition(bond.getBlockHash(), bond.getTxHash(),
                bond.getOutputIndex(), slash.getHash()),
                "the burn must record the confirming position, not the container parent (5)");

        assertEquals(StakeService.MIN_STAKE,
                StakeService.historicalBondWeight(validator.getPubKey(), early.getHash(), 5L, store),
                "a slash confirmed at 15 must not reduce the weight re-derived at 5");
        assertEquals(BigInteger.ZERO,
                StakeService.historicalBondWeight(validator.getPubKey(), late.getHash(), 15L, store),
                "the same slash is visible at its confirming position");
    }

    private Block beacon(Block parent, long chainlength, long branch, Sha256Hash... referenced) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        block.setTime(1_600_000_000L + branch);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(Arrays.asList(referenced)),
                chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block stakeBlock(Block parent, PQKey depositor, long height, BigInteger amount) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(bytes)) {
            byte[] pubkey = depositor.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = depositor.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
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
