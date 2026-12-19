package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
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
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.StakeService;

/**
 * F4 regression: confirming an EXIT must scope the branch/legacy posexit
 * records to the generation derived from the confirming branch, never to this
 * node's mutable local stake row. Two nodes with the same chain but different
 * local stake generations must reach the same exit exclusion and withdrawable
 * epoch, and a reorg unwind must clear the branch record without consulting
 * local generation.
 */
public class ExitConfirmationGenerationDbTest {

    private static final String DB_X = "bigtangle_exit_gen_x";
    private static final String DB_Y = "bigtangle_exit_gen_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long spe;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private StakeService stakeService;
    private PQKey validator;
    private Block genesis;
    private Block stakeBlock;
    private Block stakeBeacon;
    private Block exit;
    private Block confirmingBeacon;
    private long confirmingPosition;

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
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        storeX = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();
        stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        set(stakeService, "serverConfiguration", null);

        validator = PQKey.createNew();
        genesis = UtilGeneseBlock.createGenesis(params);
        stakeBlock = BranchFactTestSupport.stakeBlock(params, genesis, validator,
                StakeService.MIN_STAKE, 10L);
        stakeBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 100L,
                List.of(stakeBlock.getHash()));
        exit = BranchFactTestSupport.exitBlock(params, stakeBeacon, validator.getPubKey(), 11L);
        confirmingBeacon = BranchFactTestSupport.beacon(params, stakeBeacon, stakeBeacon.getHash(), 200L,
                List.of(exit.getHash()));
        confirmingPosition = 199L;

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            put(store, genesis, 0L);
            put(store, stakeBlock, 10L);
            put(store, stakeBeacon, 100L);
            put(store, exit, 100L);
            put(store, confirmingBeacon, 200L);
            BranchFactTestSupport.recordConfirmed(stakeBeacon, List.of(stakeBlock), store);
            BranchFactTestSupport.recordConfirmed(confirmingBeacon, List.of(exit), store);
        }

        // Node X's local row names the branch generation; node Y's row is a
        // competing re-stake generation that is NOT the branch's generation.
        StakeRecord rowX = localRow(stakeBlock.getHash());
        StakeRecord rowY = localRow(Sha256Hash.of("competing-local-restake".getBytes()));
        storeX.saveStakeDeposit(rowX);
        storeY.saveStakeDeposit(rowY);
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
    public void confirmingTheSameExitOnTwoStoresWithDifferentLocalRowsIsIdentical() throws Exception {
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            stakeService.applyExitConfirmed(exit, confirmingPosition / spe, confirmingBeacon,
                    confirmingPosition, store);
        }

        Sha256Hash branchGeneration = stakeBlock.getHash();
        String expectedLedger = confirmingPosition + ":" + branchGeneration;
        String legacyKey = net.bigtai.core.Utils.HEX.encode(validator.getPubKey());
        String branchKey = legacyKey + ":" + confirmingBeacon.getHash();
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            byte[] branch = store.getPosState(StakeService.EXIT_LEDGER_SERVICE, branchKey);
            byte[] legacy = store.getPosState(StakeService.EXIT_LEDGER_SERVICE, legacyKey);
            assertNotNull(branch, "branch posexit record must be written");
            assertNotNull(legacy, "legacy posexit record must be written");
            assertEquals(expectedLedger, new String(branch, java.nio.charset.StandardCharsets.UTF_8),
                    "branch record must be scoped to the branch generation, not the local row");
            assertEquals(expectedLedger, new String(legacy, java.nio.charset.StandardCharsets.UTF_8),
                    "legacy posexit row must carry the same branch generation");
            assertTrue(StakeService.isExitedOnAncestry(validator.getPubKey(), branchGeneration,
                    confirmingBeacon.getHash(), 200L, store),
                    "the branch generation must be excluded on the confirming branch");
            assertFalse(StakeService.isExitedOnAncestry(validator.getPubKey(),
                    Sha256Hash.of("competing-local-restake".getBytes()),
                    confirmingBeacon.getHash(), 200L, store),
                    "the local competing generation must not inherit the exit");
        }
        assertEquals(storeX.getStakeDeposit(validator.getPubKey()).getWithdrawableEpoch(),
                storeY.getStakeDeposit(validator.getPubKey()).getWithdrawableEpoch(),
                "withdrawable epoch must be identical on both nodes");
        long expectedWithdrawable = confirmingPosition / spe
                + StakeService.withdrawalDelayEpochs(spe);
        assertEquals(expectedWithdrawable,
                storeX.getStakeDeposit(validator.getPubKey()).getWithdrawableEpoch());

        // Reorg unwind clears the branch-keyed record without reading local
        // generation.
        StakeService.clearBranchLedgersForBeacon(confirmingBeacon.getHash(), storeX);
        StakeService.clearBranchLedgersForBeacon(confirmingBeacon.getHash(), storeY);
        assertFalse(storeX.getPosStateKeysByServicePrefix(StakeService.EXIT_LEDGER_SERVICE, "")
                .stream().anyMatch(k -> k.endsWith(":" + confirmingBeacon.getHash())),
                "reorg unwind must clear the branch posexit record on X");
        assertFalse(storeY.getPosStateKeysByServicePrefix(StakeService.EXIT_LEDGER_SERVICE, "")
                .stream().anyMatch(k -> k.endsWith(":" + confirmingBeacon.getHash())),
                "reorg unwind must clear the branch posexit record on Y");
    }

    private StakeRecord localRow(Sha256Hash generation) {
        StakeRecord row = new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                validator.getPubKeyHash());
        row.setBlockHash(generation);
        row.setActivatedEpoch(0L);
        return row;
    }

    private void put(PostgreSQLFullBlockStore store, Block block, long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
        if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
            store.insertReward(block.getHash(), block.getHash(), 0L);
            store.updateRewardConfirmed(block.getHash(), true);
        } else if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
            store.insertReward(block.getHash(), ri.getPrevRewardHash(), chainlength);
            store.updateRewardConfirmed(block.getHash(), true);
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Connection openOrSkip(String base) {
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
