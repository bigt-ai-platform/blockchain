package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.StakeService;

/**
 * H2 / STK-N20: bond release is a chain fact evaluated at the SPENDING block's
 * height, and the fact is the RECORDED BRANCH TRANCHE, not the nominal
 * withdrawable epoch. Runs against PostgreSQL and skips when unreachable.
 */
public class BondReleaseFinalityHeightDbTest {

    private static final String SCRATCH_DB = "bigtangle_bond_release_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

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
        params = new TestParams();
        params.setSlotsPerEpoch(8192L);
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
    public void theReleaseVerdictFollowsTheRecordedTrancheNotTheNominalEpoch() throws Exception {
        long slots = params.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);

        List<PQKey> keys = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            keys.add(PQKey.createNew());
        }
        keys.sort(Comparator.comparing(k -> Utils.HEX.encode(k.getPubKey())));
        PQKey target = keys.get(keys.size() - 1);

        List<Block> accepted = new ArrayList<>();
        Block targetStake = null;
        for (PQKey key : keys) {
            Block stake = BranchFactTestSupport.stakeBlock(params, genesis, key,
                    StakeService.MIN_STAKE, 1);
            Block exit = BranchFactTestSupport.exitBlock(params, genesis, key.getPubKey(), 2);
            store.put(stake);
            store.put(exit);
            accepted.add(stake);
            accepted.add(exit);
            if (key == target) {
                targetStake = stake;
            }
        }
        // Events at chainlength 5*slots have effective epoch 4 -> nominal
        // withdrawable epoch 5. The churn cap releases 4 at epoch 5 and the
        // fifth at epoch 6; the later beacon extends the branch epoch to 6.
        long eventChainlength = 5L * slots;
        Block eventBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                eventChainlength, List.of());
        putBeacon(eventBeacon, genesis.getHash(), eventChainlength);
        BranchFactTestSupport.recordConfirmed(eventBeacon, accepted, store);

        long finalChainlength = 6L * slots;
        Block tip = BranchFactTestSupport.beacon(params, eventBeacon, eventBeacon.getHash(),
                finalChainlength, List.of());
        putBeacon(tip, eventBeacon.getHash(), finalChainlength);
        BranchFactTestSupport.recordConfirmed(tip, List.of(), store);

        Sha256Hash depositBlock = targetStake.getHash();
        Sha256Hash depositTx = targetStake.getTransactions().get(0).getHash();
        BigInteger amount = StakeService.MIN_STAKE;
        long nominalWithdrawableEpoch = 5;

        StakeRecord record = new StakeRecord(target.getPubKey(), amount, target.getPubKeyHash());
        record.setBlockHash(depositBlock);
        record.setTxHash(depositTx);
        record.setActivatedEpoch(0);
        record.setWithdrawableEpoch(nominalWithdrawableEpoch);
        store.saveStakeDeposit(record);

        assertEquals(-1L, StakeService.bondReleaseEpoch(depositBlock, depositTx, 0, store),
                "an unrecorded release is not a release");
        assertTrue(StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                slots, nominalWithdrawableEpoch - 1),
                "below the nominal epoch the branch tranche is still guarded");
        assertTrue(StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                slots, nominalWithdrawableEpoch),
                "the nominal epoch is before the recorded tranche, so it is still guarded");

        StakeService service = new StakeService();
        java.lang.reflect.Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        service.processWithdrawalsForConfirmingBeacon(nominalWithdrawableEpoch + 1, tip, store);
        assertNull(store.getStakeDeposit(target.getPubKey()), "precondition: the released row is gone");
        assertEquals(nominalWithdrawableEpoch + 1,
                StakeService.bondReleaseEpoch(depositBlock, depositTx, 0, store),
                "the marker names the recorded tranche, not the nominal withdrawable epoch");

        assertTrue(StakeService.isGuardedBondOutputAtPosition(depositBlock, depositTx, 0, store,
                slots, nominalWithdrawableEpoch),
                "a deferred tranche must not make a spend at the nominal epoch valid");
        // Spending-side finality is a separate branch query (covered by the
        // finality tests); this fixture has no embedded votes, so the guard
        // stays conservative here even past the recorded tranche.
    }

    private void putBeacon(Block beacon, Sha256Hash prevReward, long chainlength) throws Exception {
        store.put(beacon);
        store.updateBlockEvaluationChainlength(beacon.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(beacon.getHash(), true);
        store.updateBlockEvaluationSolid(beacon.getHash(), 0);
        store.insertReward(beacon.getHash(), prevReward, chainlength);
        store.updateRewardConfirmed(beacon.getHash(), true);
    }

    private static Connection openOrSkip(String base) throws SQLException {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot reach PostgreSQL at " + base + ": " + e.getMessage());
            throw e; // unreachable
        }
    }
}
