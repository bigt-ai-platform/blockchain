package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.StakeService;

/**
 * Two stores with the same branch facts but different local stake-row
 * withdrawable epochs must release the same set and record the same branch
 * tranche marker. Runs against scratch PostgreSQL databases.
 */
public class WithdrawalBranchDeterminismDbTest {

    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final String BASE = "jdbc:postgresql://" + HOST + ":" + PORT + "/";

    @Test
    public void differentLocalWithdrawableEpochsReleaseTheSameSet() throws Exception {
        NetworkParameters params = new TestParams();
        params.setSlotsPerEpoch(8192L);
        long slots = params.getSlotsPerEpoch();
        PQKey key = PQKey.createNew();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, key, StakeService.MIN_STAKE, 1);
        Block exit = BranchFactTestSupport.exitBlock(params, genesis, key.getPubKey(), 2);
        long eventChainlength = 5L * slots;
        Block eventBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                eventChainlength, List.of());
        long releaseEpoch = 4L + StakeService.withdrawalDelayEpochs(slots) + 10L;
        long tipChainlength = (releaseEpoch + 2L) * slots;
        Block tip = BranchFactTestSupport.beacon(params, eventBeacon, eventBeacon.getHash(),
                tipChainlength, List.of());
        Released a = runStore("bigtangle_wd_det_a", params, key, releaseEpoch, 100L,
                genesis, stake, exit, eventBeacon, tip);
        Released b = runStore("bigtangle_wd_det_b", params, key, releaseEpoch, 3L,
                genesis, stake, exit, eventBeacon, tip);

        assertEquals(a.released, b.released, "the release verdict must not depend on the local row");
        assertEquals(true, a.released, "the branch exit makes the deposit releasable");
        assertNotNull(a.marker, "store A records the deterministic tranche");
        assertEquals(a.marker, b.marker, "both stores record the same release set");
    }

    private static final class Released {
        boolean released;
        String marker;
    }

    private Released runStore(String db, NetworkParameters params, PQKey key, long releaseEpoch,
            long localWithdrawableEpoch, Block genesis, Block stake, Block exit,
            Block eventBeacon, Block tip) throws Exception {
        Connection maintenance = openOrSkip();
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + db);
            s.execute("CREATE DATABASE " + db);
        } finally {
            maintenance.close();
        }
        try (Connection conn = DriverManager.getConnection(BASE + db, USER, PASSWORD)) {
            PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params, conn);
            store.create();
            try {
                putReward(store, conn, genesis, genesis.getHash(), 0L);
                store.put(stake);
                store.put(exit);
                long eventChainlength = 5L * params.getSlotsPerEpoch();
                putReward(store, conn, eventBeacon, genesis.getHash(), eventChainlength);
                BranchFactTestSupport.recordConfirmed(eventBeacon, List.of(stake, exit), store);
                long tipChainlength = (releaseEpoch + 2L) * params.getSlotsPerEpoch();
                putReward(store, conn, tip, eventBeacon.getHash(), tipChainlength);
                BranchFactTestSupport.recordConfirmed(tip, List.of(), store);

                StakeRecord row = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                        key.getPubKeyHash());
                row.setBlockHash(stake.getHash());
                row.setActivatedEpoch(0);
                row.setWithdrawableEpoch(localWithdrawableEpoch);
                store.saveStakeDeposit(row);

                StakeService service = new StakeService();
                set(service, "networkParameters", params);
                service.processWithdrawalsForConfirmingBeacon(releaseEpoch, tip, store);

                Released out = new Released();
                out.released = store.getStakeDeposit(key.getPubKey()) == null;
                byte[] marker = store.getPosState(StakeService.WITHDRAW_SERVICE,
                        "relb_" + tip.getHash() + "_" + releaseEpoch);
                out.marker = marker == null ? null : new String(marker, StandardCharsets.UTF_8);
                return out;
            } finally {
                store.close();
            }
        }
    }

    private static void putReward(PostgreSQLFullBlockStore store, Connection conn, Block block,
            Sha256Hash prevReward, long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
        store.insertReward(block.getHash(), prevReward, chainlength);
        store.updateRewardConfirmed(block.getHash(), true);
    }

    private static Connection openOrSkip() {
        try {
            return DriverManager.getConnection(BASE + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                return DriverManager.getConnection(BASE + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
