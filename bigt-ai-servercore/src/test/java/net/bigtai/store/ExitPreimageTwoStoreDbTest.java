package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;

/**
 * H-6 two-store PostgreSQL check: the lifecycle pre-image is a chain fact, so
 * two nodes holding the same EXIT history reach the same
 * {@code exiting}/{@code withdrawable} state after the duplicate EXIT is
 * reorged away — even when their local tip/timing differs.
 */
public class ExitPreimageTwoStoreDbTest {

    private static final String DB_X = "bigtangle_exit_preimg_x";
    private static final String DB_Y = "bigtangle_exit_preimg_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private StakeService stakeService;
    private byte[] pubkey;
    private long withdrawableAfterFirst;

    @BeforeEach
    public void setUp() throws Exception {
        params = TestParams.get();
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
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
        storeX = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();
        stakeService = new StakeService();
        setField(stakeService, "networkParameters", params);
        pubkey = new byte[] { 4, 2, 4, 2 };
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeX, storeY }) {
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
    public void bothStoresKeepTheFirstExitsLifecycleAfterTheDuplicateIsReverted() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block first = exitBlock(genesis, "first", 1);
        Block duplicate = exitBlock(genesis, "duplicate", 2);
        long delay = StakeService.withdrawalDelayEpochs(params.getSlotsPerEpoch());

        for (PostgreSQLFullBlockStore store : java.util.List.of(storeX, storeY)) {
            store.put(genesis);
            store.put(first);
            store.put(duplicate);
            StakeRecord r = new StakeRecord(pubkey, StakeService.MIN_STAKE, null);
            r.setActivatedEpoch(0);
            store.saveStakeDeposit(r);
        }
        // Node Y has a different confirmed tip (timing) but the SAME EXIT history.
        Block yTip = beacon(genesis, params.getSlotsPerEpoch());
        storeY.put(yTip);
        storeY.insertReward(yTip.getHash(), genesis.getHash(), params.getSlotsPerEpoch());
        storeY.updateRewardConfirmed(yTip.getHash(), true);

        for (PostgreSQLFullBlockStore store : java.util.List.of(storeX, storeY)) {
            stakeService.applyExitBlock(first, store);
            stakeService.applyExitConfirmed(first, 5L, store);
            stakeService.applyExitBlock(duplicate, store);
            stakeService.applyExitConfirmed(duplicate, 7L, store);
        }
        withdrawableAfterFirst = 5L + delay;
        assertEquals(7L + delay, storeX.getStakeDeposit(pubkey).getWithdrawableEpoch(),
                "precondition: the duplicate moved its own withdrawable epoch");
        assertEquals(7L + delay, storeY.getStakeDeposit(pubkey).getWithdrawableEpoch());

        for (PostgreSQLFullBlockStore store : java.util.List.of(storeX, storeY)) {
            assertNotNull(store.getPosState(StakeService.STAKE_PREIMAGE_SERVICE,
                    Utils.HEX.encode(duplicate.getHash().getBytes())),
                    "the duplicate's pre-image must be a durable row");
            stakeService.revertExitBlock(duplicate, store);
        }

        for (PostgreSQLFullBlockStore store : java.util.List.of(storeX, storeY)) {
            StakeRecord after = store.getStakeDeposit(pubkey);
            assertTrue(after.isExiting(), "the first EXIT still stands");
            assertEquals(withdrawableAfterFirst, after.getWithdrawableEpoch(),
                    "the duplicate's revert restores the first EXIT's withdrawable epoch");
        }
        assertEquals(storeX.getStakeDeposit(pubkey).getWithdrawableEpoch(),
                storeY.getStakeDeposit(pubkey).getWithdrawableEpoch(),
                "two stores with different tips reach the same lifecycle state");
        assertEquals(storeX.getStakeDeposit(pubkey).isExiting(),
                storeY.getStakeDeposit(pubkey).isExiting());
        assertEquals(storeX.getStakeDeposit(pubkey).isSlashed(),
                storeY.getStakeDeposit(pubkey).isSlashed());
    }

    private Block exitBlock(Block parent, String nonce, long timeOffset) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_EXIT);
        b.setTime(parent.getTimeSeconds() + timeOffset);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + Utils.HEX.encode(pubkey) + "\",\"nonce\":\"" + nonce + "\"}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private Block beacon(Block parent, long chainlength) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(), chainlength).toByteArray());
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
