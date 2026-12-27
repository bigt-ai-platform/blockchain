package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * R1 (2026-12-04 review): the election set was built from THIS node's stake
 * table. A validator that staked only on another branch has no local row
 * (applyStakeBlock never ran for it), so it was invisible and that branch could
 * never win an election — the network could stay split.
 *
 * <p>The fix enumerates STAKE blocks from the branch-keyed confirmation ledger,
 * a chain fact independent of the local table and confirmed flags. This test
 * proves a deposit with NO local stake row is still in the active set, and that
 * adding the local row does not double-count it.
 */
public class SideBranchStakeElectionTest {

    private static final String SCRATCH_DB = "bigtangle_side_branch_stake";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final long AMOUNT =
            net.bigtai.core.StakeWeights.MIN_STAKE.longValue();

    private NetworkParameters params;
    private Connection conn;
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
            } catch (SQLException e) {
                // best effort
            }
        }
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params, conn);
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aDepositWithoutALocalRowIsStillInTheElectionSet() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, 64);
        PQKey validator = PQKey.createNew();
        Block deposit = stakeBlock(beacon, validator, AMOUNT, 10);

        // The branch confirmed this STAKE, but this node never applied it. A
        // branch node still records the activation fact (keyed by the STAKE
        // block); S1 requires it before the deposit is visible.
        StakeService.recordStakeConfirmation(deposit, beacon, 64L, store);
        StakeRecord decoded = StakeService.stakeRecordFromBlock(deposit, store, params);
        store.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, deposit.getHash().toString(),
                Long.toString(decoded.getActivatedEpoch())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertNull(store.getStakeDeposit(validator.getPubKey()),
                "precondition: the local stake table does not know this validator");

        List<StakeRecord> active = store.getActiveStakeDepositsOnAncestry(1000L, beacon.getHash());
        StakeRecord found = find(active, validator);
        assertNotNull(found, "R1: a branch-confirmed deposit must be visible without a local row");
        assertEquals(0, found.getAmount().compareTo(BigInteger.valueOf(AMOUNT)),
                "the weight is the bonded output on the branch");

        // A second node that DID apply the same branch must agree, and must not
        // count the validator twice.
        StakeRecord local = new StakeRecord(validator.getPubKey(), BigInteger.valueOf(AMOUNT),
                validator.getPubKeyHash());
        local.setBlockHash(deposit.getHash());
        local.setActivatedEpoch(0);
        store.saveStakeDeposit(local);
        List<StakeRecord> withLocal = store.getActiveStakeDepositsOnAncestry(1000L, beacon.getHash());
        long count = withLocal.stream().filter(r -> java.util.Arrays.equals(r.getPubkey(),
                validator.getPubKey())).count();
        assertEquals(1, count, "the ledger candidate must not duplicate the local row");
        assertEquals(0, find(withLocal, validator).getAmount().compareTo(BigInteger.valueOf(AMOUNT)),
                "both stores derive the same weight for the same anchor");
    }

    private static StakeRecord find(List<StakeRecord> list, PQKey validator) {
        for (StakeRecord r : list) {
            if (r != null && java.util.Arrays.equals(r.getPubkey(), validator.getPubKey())) {
                return r;
            }
        }
        return null;
    }

    private Connection openOrSkip(String base) throws SQLException {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL is not available: " + e.getMessage());
            return null;
        }
    }

    private Block beacon(Block parent, long chainlength) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        return block;
    }

    private Block stakeBlock(Block parent, PQKey depositor, long amount, long height) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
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
        tx.addOutput(new Coin(BigInteger.valueOf(amount), NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), height);
        return block;
    }
}
