package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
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
import net.bigtai.core.PQKey;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.PosTransitionService;
import net.bigtai.server.service.StakeService;

/**
 * K2/F-02 branch-fold convergence: two stores with the same immutable branch
 * facts, one confirming once and one confirming N times at the same branch
 * epoch, must release the same deterministic tranche set and record the same
 * branch marker.
 */
public class WithdrawalChurnConvergenceDbTest {

    private static final String DB_X = "bigtangle_churn_node_x";
    private static final String DB_Y = "bigtangle_churn_node_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final int DEPOSITS = 10;
    private static final long EPOCH = 10;

    private NetworkParameters params;
    private Connection connX;
    private Connection connY;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private StakeService stakeService;
    private final List<PQKey> keys = new ArrayList<>();
    private Block genesis;
    private Block tip;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_X, DB_Y }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        connX = DriverManager.getConnection(base + DB_X, USER, PASSWORD);
        connY = DriverManager.getConnection(base + DB_Y, USER, PASSWORD);
        params = new TestParams();
        params.setSlotsPerEpoch(8192L);
        storeX = new PostgreSQLFullBlockStore(params, connX);
        storeY = new PostgreSQLFullBlockStore(params, connY);
        storeX.create();
        storeY.create();
        stakeService = newStakeService();

        buildSharedBranch();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    public void oneBulkConfirmAndNConfirmationsProduceTheSameStore() throws Exception {
        long slotsPerEpoch = params.getSlotsPerEpoch();

        PosTransitionService.applyConfirmed(stakeService,
                List.of(), EPOCH, slotsPerEpoch, EPOCH, tip, storeX);
        for (int i = 0; i < DEPOSITS; i++) {
            PosTransitionService.applyConfirmed(stakeService,
                    List.of(), EPOCH, slotsPerEpoch, EPOCH, tip, storeY);
        }

        long churn = StakeService.churnLimit(DEPOSITS);
        assertEquals(DEPOSITS - churn, storeX.getAllStakeDeposits().size(),
                "only the churn-admitted EXITs are withdrawable at epoch " + EPOCH);
        assertEquals(digest(storeX), digest(storeY),
                "batch shape must not change the released set");
        assertEquals(0L, releasedAfterAnotherConfirm(storeX, slotsPerEpoch),
                "a second call at the same epoch releases nothing");
        assertEquals(0L, releasedAfterAnotherConfirm(storeY, slotsPerEpoch),
                "a second call at the same epoch releases nothing");
        assertNotNull(storeX.getPosState(StakeService.WITHDRAW_SERVICE,
                "relb_" + tip.getHash() + "_" + EPOCH));
    }

    @Test
    public void aFinalityJumpProcessesEveryIntermediateEpoch() throws Exception {
        long slots = params.getSlotsPerEpoch();
        PosTransitionService.applyConfirmed(stakeService,
                List.of(), 10L, slots, 10L, tip, storeX);
        PosTransitionService.applyConfirmed(stakeService,
                List.of(), 12L, slots, 12L, tip, storeX);
        PosTransitionService.applyConfirmed(stakeService,
                List.of(), 12L, slots, 12L, tip, storeY);

        assertEquals(digest(storeX), digest(storeY),
                "a finality jump must not change which epoch tranches are released");
        assertNotNull(storeX.getPosState(StakeService.WITHDRAW_SERVICE,
                "relb_" + tip.getHash() + "_11"),
                "the intermediate epoch a jumping node skipped is still processed");
        assertNotNull(storeY.getPosState(StakeService.WITHDRAW_SERVICE,
                "relb_" + tip.getHash() + "_11"));
        assertNotNull(storeX.getPosState(StakeService.WITHDRAW_SERVICE,
                "relb_" + tip.getHash() + "_12"));
    }

    @Test
    public void eachEpochReleasesAtMostChurnAndTheRemainderReleasesLater() throws Exception {
        long churn = StakeService.churnLimit(DEPOSITS);
        // C5: the 10 EXITs share one confirm position and the exit-admission
        // cap is churn per epoch, so the remainder becomes withdrawable later.
        long remaining = DEPOSITS;
        for (long epoch = EPOCH; remaining > 0; epoch++) {
            stakeService.processWithdrawalsForConfirmingBeacon(epoch, tip, storeX);
            remaining = Math.max(0L, remaining - churn);
            assertEquals(remaining, storeX.getAllStakeDeposits().size(),
                    "at most churn EXITs release at epoch " + epoch);
            String marker = new String(storeX.getPosState(StakeService.WITHDRAW_SERVICE,
                    "relb_" + tip.getHash() + "_" + epoch), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(marker.split(";").length <= churn,
                    "the recorded release set is bounded by churnLimit at epoch " + epoch);
        }
        assertEquals(0L, remaining, "every churn-limited EXIT eventually becomes withdrawable");
    }

    @Test
    public void aLocalUnconfirmedStakeRowDoesNotChangeConfirmState() throws Exception {
        long slots = params.getSlotsPerEpoch();
        PQKey local = PQKey.createNew();
        Block staleStake = BranchFactTestSupport.stakeBlock(params, genesis, local,
                StakeService.MIN_STAKE, 77);
        storeX.put(staleStake);
        storeX.updateBlockEvaluationChainlength(staleStake.getHash(), 0L);
        storeX.updateBlockEvaluationConfirmed(staleStake.getHash(), false);
        storeX.updateBlockEvaluationSolid(staleStake.getHash(), 0L);
        StakeRecord staleRow = new StakeRecord(local.getPubKey(), StakeService.MIN_STAKE,
                local.getPubKeyHash());
        staleRow.setBlockHash(staleStake.getHash());
        staleRow.setActivatedEpoch(0L);
        staleRow.setWithdrawableEpoch(-1L);
        storeX.saveStakeDeposit(staleRow);

        PosTransitionService.applyConfirmed(stakeService,
                List.of(), EPOCH, slots, EPOCH, tip, storeX);
        PosTransitionService.applyConfirmed(stakeService,
                List.of(), EPOCH, slots, EPOCH, tip, storeY);

        long churn = StakeService.churnLimit(DEPOSITS);
        assertEquals(DEPOSITS - churn,
                storeX.getAllStakeDeposits().size() - 1,
                "store X releases the same branch rows as store Y; the local stale row is separate");
        StakeRecord after = storeX.getStakeDeposit(local.getPubKey());
        assertEquals(0L, after.getActivatedEpoch(),
                "confirmation must not mutate unrelated node-local stake rows");
        assertEquals(-1L, after.getWithdrawableEpoch());
        assertEquals(activeDigest(storeX), activeDigest(storeY),
                "branch-derived active stake rows must be identical");
        assertEquals(bondDigest(storeX), bondDigest(storeY),
                "bond state for the branch rows must be identical");
    }

    private String activeDigest(PostgreSQLFullBlockStore store) throws Exception {
        List<StakeRecord> rows = new ArrayList<>(
                store.getActiveStakeDepositsOnAncestry(EPOCH, tip.getHash()));
        rows.sort(Comparator.comparing(r -> Utils.HEX.encode(r.getPubkey())));
        StringBuilder sb = new StringBuilder();
        for (StakeRecord r : rows) {
            sb.append(Utils.HEX.encode(r.getPubkey())).append(':').append(r.getAmount()).append(';');
        }
        return sb.toString();
    }

    private String bondDigest(PostgreSQLFullBlockStore store) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (PQKey key : keys) {
            for (net.bigtai.core.StakeBond bond : store.getStakeBonds(key.getPubKey())) {
                sb.append(Utils.HEX.encode(key.getPubKey())).append(':')
                        .append(bond.getBlockHash()).append(':').append(bond.getAmount()).append(';');
            }
        }
        return sb.toString();
    }

    private void buildSharedBranch() throws Exception {
        long slots = params.getSlotsPerEpoch();
        genesis = UtilGeneseBlock.createGenesis(params);
        putReward(storeX, genesis, genesis.getHash(), 0L);
        putReward(storeY, genesis, genesis.getHash(), 0L);

        List<Block> accepted = new ArrayList<>();
        List<Block> stakes = new ArrayList<>();
        for (int i = 0; i < DEPOSITS; i++) {
            PQKey key = PQKey.createNew();
            keys.add(key);
            Block stake = BranchFactTestSupport.stakeBlock(params, genesis, key,
                    StakeService.MIN_STAKE, i + 1);
            Block exit = BranchFactTestSupport.exitBlock(params, genesis, key.getPubKey(), i + 1);
            storeX.put(stake);
            storeX.put(exit);
            storeY.put(stake);
            storeY.put(exit);
            accepted.add(stake);
            accepted.add(exit);
            stakes.add(stake);
        }
        long eventChainlength = EPOCH * slots;
        Block eventBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                eventChainlength, List.of());
        putReward(storeX, eventBeacon, genesis.getHash(), eventChainlength);
        putReward(storeY, eventBeacon, genesis.getHash(), eventChainlength);
        BranchFactTestSupport.recordConfirmed(eventBeacon, accepted, storeX);
        BranchFactTestSupport.recordConfirmed(eventBeacon, accepted, storeY);

        long tipChainlength = (EPOCH + DEPOSITS + 1L) * slots;
        tip = BranchFactTestSupport.beacon(params, eventBeacon, eventBeacon.getHash(),
                tipChainlength, List.of());
        putReward(storeX, tip, eventBeacon.getHash(), tipChainlength);
        putReward(storeY, tip, eventBeacon.getHash(), tipChainlength);
        BranchFactTestSupport.recordConfirmed(tip, List.of(), storeX);
        BranchFactTestSupport.recordConfirmed(tip, List.of(), storeY);

        for (int i = 0; i < DEPOSITS; i++) {
            StakeRecord row = new StakeRecord(keys.get(i).getPubKey(), StakeService.MIN_STAKE, null);
            row.setBlockHash(stakes.get(i).getHash());
            row.setActivatedEpoch(0L);
            row.setWithdrawableEpoch(EPOCH);
            storeX.saveStakeDeposit(row);
            storeY.saveStakeDeposit(row);
        }
    }

    private void putReward(PostgreSQLFullBlockStore store, Block block, net.bigtai.core.Sha256Hash prevReward,
            long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
        store.insertReward(block.getHash(), prevReward, chainlength);
        store.updateRewardConfirmed(block.getHash(), true);
    }

    private long releasedAfterAnotherConfirm(PostgreSQLFullBlockStore store, long slotsPerEpoch) throws Exception {
        int before = store.getAllStakeDeposits().size();
        PosTransitionService.applyConfirmed(stakeService,
                List.of(), EPOCH, slotsPerEpoch, EPOCH, tip, store);
        return before - (long) store.getAllStakeDeposits().size();
    }

    private String digest(PostgreSQLFullBlockStore store) throws Exception {
        List<StakeRecord> rows = new ArrayList<>(store.getAllStakeDeposits());
        rows.sort(Comparator.comparing(r -> Utils.HEX.encode(r.getPubkey())));
        StringBuilder sb = new StringBuilder();
        for (StakeRecord r : rows) {
            sb.append(Utils.HEX.encode(r.getPubkey())).append(':').append(r.getAmount())
                    .append(':').append(r.getWithdrawableEpoch()).append(';');
        }
        sb.append("rel=").append(new String(store.getPosState(StakeService.WITHDRAW_SERVICE,
                "relb_" + tip.getHash() + "_" + EPOCH), java.nio.charset.StandardCharsets.UTF_8));
        return sb.toString();
    }

    private StakeService newStakeService() throws Exception {
        StakeService service = new StakeService();
        set(service, "networkParameters", params);
        set(service, "serverConfiguration", null);
        return service;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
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
