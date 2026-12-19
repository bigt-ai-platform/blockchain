package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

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
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * F2 regression: a store failure injected after the first write of an EXIT
 * transition must abort the enclosing confirmation transaction and roll back
 * every partial write (lifecycle pre-image, exit ledger, applied marker). The
 * old catch-all recorded a pending continuation and let the batch commit, so a
 * node could persist a partial transition and then retry from corrupted state.
 */
public class PosTransitionStoreFailureRollbackDbTest {

    private static final String DB_X = "bigtangle_postx_rollback_x";
    private static final String DB_Y = "bigtangle_postx_rollback_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long spe;
    private PostgreSQLFullBlockStore storeX;
    private FailingStore storeY;
    private StakeService stakeService;
    private PQKey validator;
    private Block genesis;
    private Block confirming;
    private Block exit;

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
        storeY = new FailingStore(params, DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();
        stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        set(stakeService, "serverConfiguration", null);

        genesis = UtilGeneseBlock.createGenesis(params);
        confirming = beacon(genesis, 64L);
        validator = PQKey.createNew();
        exit = exitBlock(confirming, validator.getPubKey());
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            put(store, genesis, 0L);
            put(store, confirming, 64L);
            store.put(exit);
            store.updateBlockEvaluationChainlength(exit.getHash(), 64L);
            store.updateBlockEvaluationConfirmed(exit.getHash(), true);
            StakeRecord row = new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                    validator.getPubKeyHash());
            row.setActivatedEpoch(0L);
            store.saveStakeDeposit(row);
        }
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
    public void aStoreFailureAfterTheFirstWriteRollsBackAndRetryMatchesACleanNode() throws Exception {
        storeY.beginDatabaseBatchWrite();
        storeY.failOnSecondUpdateStakeExit = true;
        assertThrows(TransientCheckException.class,
                () -> PosTransitionService.applyTransition(stakeService, exit, 7L, 7L, spe,
                        null, false, storeY),
                "F2: a store failure inside a transition must abort the confirmation");
        storeY.abortDatabaseBatchWrite();
        storeY.failOnSecondUpdateStakeExit = false;

        StakeRecord rolledBack = storeY.getStakeDeposit(validator.getPubKey());
        assertNotNull(rolledBack);
        assertFalse(rolledBack.isExiting(), "partial exit state must be rolled back");
        assertEquals(-1L, rolledBack.getWithdrawableEpoch(), "partial withdrawable epoch must be rolled back");
        assertNull(storeY.getPosState(StakeService.STAKE_PREIMAGE_SERVICE,
                Utils.HEX.encode(exit.getHash().getBytes())),
                "the lifecycle pre-image written before the failure must be rolled back");
        assertNull(storeY.getPosState(StakeService.EXIT_LEDGER_SERVICE,
                Utils.HEX.encode(validator.getPubKey())),
                "the exit position ledger written before the failure must be rolled back");
        assertNull(storeY.getPosState(PosTransitionService.SERVICE, PosTransitionService.key(exit)),
                "no applied marker may survive an aborted transition");
        assertTrue(storeY.getPosStateByServicePrefix(PosTransitionService.SERVICE,
                PosTransitionService.PENDING_PREFIX).isEmpty(),
                "F2 removes the partial-pending continuation path");
        assertFalse(storeY.isDatabaseBatchWrite(), "test must have closed its transaction");

        // Clean node applies once.
        storeX.beginDatabaseBatchWrite();
        PosTransitionService.applyTransition(stakeService, exit, 7L, 7L, spe, null, false, storeX);
        storeX.commitDatabaseBatchWrite();

        // Retry on Y from the rolled-back clean state.
        storeY.beginDatabaseBatchWrite();
        PosTransitionService.applyTransition(stakeService, exit, 7L, 7L, spe, null, false, storeY);
        storeY.commitDatabaseBatchWrite();

        assertEquals(storeX.getStakeDeposit(validator.getPubKey()).isExiting(),
                storeY.getStakeDeposit(validator.getPubKey()).isExiting());
        assertEquals(storeX.getStakeDeposit(validator.getPubKey()).getWithdrawableEpoch(),
                storeY.getStakeDeposit(validator.getPubKey()).getWithdrawableEpoch(),
                "retry after rollback must produce the clean node's withdrawable epoch");
        for (String service : new String[] { PosTransitionService.SERVICE, StakeService.STAKE_PREIMAGE_SERVICE,
                StakeService.EXIT_LEDGER_SERVICE }) {
            assertEquals(dump(storeX.getPosStateByServicePrefix(service, "")),
                    dump(storeY.getPosStateByServicePrefix(service, "")),
                    "retry state must equal the clean node for service " + service);
        }
        assertNotNull(storeY.getPosState(PosTransitionService.SERVICE, PosTransitionService.key(exit)));
        assertTrue(storeY.getStakeDeposit(validator.getPubKey()).isExiting());
    }

    /**
     * F2 write point: the lifecycle pre-image is written before the exit state.
     * A failure there must abort the transition; nothing (not even the
     * pre-image) may survive the rolled-back batch.
     */
    @Test
    public void failureAtLifecyclePreimageWriteRollsBackExitTransition() throws Exception {
        storeY.beginDatabaseBatchWrite();
        storeY.failSavePosStateService = StakeService.STAKE_PREIMAGE_SERVICE;
        assertThrows(TransientCheckException.class,
                () -> PosTransitionService.applyTransition(stakeService, exit, 7L, 7L, spe,
                        null, false, storeY),
                "F2: a lifecycle pre-image write failure must propagate out of the transition");
        storeY.abortDatabaseBatchWrite();
        storeY.failSavePosStateService = null;

        assertExitRolledBack(storeY);
        assertNull(storeY.getPosState(StakeService.STAKE_PREIMAGE_SERVICE,
                Utils.HEX.encode(exit.getHash().getBytes())),
                "the failed pre-image write must leave no partial pre-image row");
    }

    /**
     * F2 write point: recordExitAt writes the chain position ledger AFTER the
     * local exit flag. Swallowing that failure committed the exit flag with no
     * ledger, so this node excluded a validator peers did not.
     */
    @Test
    public void failureAtExitLedgerWriteRollsBackExitTransition() throws Exception {
        storeY.beginDatabaseBatchWrite();
        storeY.failSavePosStateService = StakeService.EXIT_LEDGER_SERVICE;
        assertThrows(TransientCheckException.class,
                () -> PosTransitionService.applyTransition(stakeService, exit, 7L, 7L, spe,
                        null, false, storeY),
                "F2: an exit-ledger write failure must propagate out of the transition");
        storeY.abortDatabaseBatchWrite();
        storeY.failSavePosStateService = null;

        assertExitRolledBack(storeY);
        assertNull(storeY.getPosState(StakeService.EXIT_LEDGER_SERVICE,
                Utils.HEX.encode(validator.getPubKey())),
                "the exit ledger must be rolled back with the exit state");
    }

    /**
     * F2 write point: recordSeedReplacement marks a genesis seed's first real
     * STAKE. The bond row is written before this marker; a failure must roll
     * back the bond row and the seed row and write no applied marker.
     */
    @Test
    public void failureAtSeedReplacementWriteRollsBackStakeTransition() throws Exception {
        PQKey seedKey = PQKey.createNew();
        StakeRecord seed = new StakeRecord(seedKey.getPubKey(), StakeService.MIN_STAKE,
                seedKey.getPubKeyHash());
        seed.setBlockHash(null);
        seed.setTxHash(Sha256Hash.of("genesis-seed".getBytes(StandardCharsets.UTF_8)));
        seed.setActivatedEpoch(0L);
        storeY.saveStakeDeposit(seed);
        Block stake = BranchFactTestSupport.stakeBlock(params, confirming, seedKey,
                StakeService.MIN_STAKE, 65L);
        storeY.put(stake);
        storeY.updateBlockEvaluationChainlength(stake.getHash(), 64L);
        storeY.updateBlockEvaluationConfirmed(stake.getHash(), true);

        storeY.beginDatabaseBatchWrite();
        storeY.failSavePosStateService = StakeService.SEED_REPLACEMENT_SERVICE;
        assertThrows(TransientCheckException.class,
                () -> PosTransitionService.applyTransition(stakeService, stake, 7L, 7L, spe,
                        null, false, storeY),
                "F2: a seed-replacement write failure must propagate out of the transition");
        storeY.abortDatabaseBatchWrite();
        storeY.failSavePosStateService = null;

        StakeRecord after = storeY.getStakeDeposit(seedKey.getPubKey());
        assertNotNull(after);
        assertNull(after.getBlockHash(), "the replacing STAKE must not commit without its seed marker");
        assertTrue(storeY.getStakeBonds(seedKey.getPubKey()).isEmpty(),
                "the bond row written before the failed marker must roll back");
        assertTrue(storeY.getPosStateByServicePrefix(StakeService.SEED_REPLACEMENT_SERVICE, "").isEmpty(),
                "no partial seed-replacement marker may survive");
        assertNull(storeY.getPosState(PosTransitionService.SERVICE, PosTransitionService.key(stake)),
                "no applied marker may survive an aborted STAKE transition");
    }

    /**
     * F2 write point: recordSlashAt writes the slash ledger after the local
     * slashing flag. The old catch swallowed the failure and committed a
     * slashed row with no ledger position, diverging this node's penalty window
     * from every peer.
     */
    @Test
    public void failureAtSlashLedgerWriteRollsBackSlashTransition() throws Exception {
        Block slashing = slashingBlock(confirming, validator);
        storeY.put(slashing);
        storeY.updateBlockEvaluationChainlength(slashing.getHash(), 64L);
        storeY.updateBlockEvaluationConfirmed(slashing.getHash(), true);

        storeY.beginDatabaseBatchWrite();
        storeY.failSavePosStateService = StakeService.SLASH_LEDGER_SERVICE;
        assertThrows(TransientCheckException.class,
                () -> PosTransitionService.applyTransition(stakeService, slashing, 7L, 7L, spe,
                        confirming, false, storeY),
                "F2: a slash-ledger write failure must propagate out of the transition");
        storeY.abortDatabaseBatchWrite();
        storeY.failSavePosStateService = null;

        StakeRecord after = storeY.getStakeDeposit(validator.getPubKey());
        assertNotNull(after);
        assertFalse(after.isSlashed(), "the slashing flag written before the failed ledger must roll back");
        assertEquals(-1L, after.getWithdrawableEpoch(), "the withdrawable epoch must roll back");
        assertNull(storeY.getPosState(StakeService.SLASH_LEDGER_SERVICE,
                Utils.HEX.encode(validator.getPubKey())),
                "no slash ledger row may survive");
        assertTrue(storeY.getPosStateByServicePrefix(StakeService.SLASH_LEDGER_SERVICE, "").isEmpty(),
                "the slash ledger must be empty after rollback");
        assertNull(storeY.getPosState(PosTransitionService.SERVICE, PosTransitionService.key(slashing)),
                "no applied marker may survive an aborted SLASHING transition");
        assertTrue(storeY.getPosStateByServicePrefix(PosTransitionService.SERVICE,
                PosTransitionService.PENDING_PREFIX).isEmpty(),
                "F2 removes the partial-pending continuation path");
    }

    private void assertExitRolledBack(FailingStore store) throws Exception {
        StakeRecord rolledBack = store.getStakeDeposit(validator.getPubKey());
        assertNotNull(rolledBack);
        assertFalse(rolledBack.isExiting(), "partial exit state must be rolled back");
        assertEquals(-1L, rolledBack.getWithdrawableEpoch(), "partial withdrawable epoch must be rolled back");
        assertNull(store.getPosState(StakeService.STAKE_PREIMAGE_SERVICE,
                Utils.HEX.encode(exit.getHash().getBytes())),
                "the lifecycle pre-image written before the failure must be rolled back");
        assertNull(store.getPosState(StakeService.EXIT_LEDGER_SERVICE,
                Utils.HEX.encode(validator.getPubKey())),
                "the exit position ledger must be rolled back");
        assertNull(store.getPosState(PosTransitionService.SERVICE, PosTransitionService.key(exit)),
                "no applied marker may survive an aborted transition");
        assertTrue(store.getPosStateByServicePrefix(PosTransitionService.SERVICE,
                PosTransitionService.PENDING_PREFIX).isEmpty(),
                "F2 removes the partial-pending continuation path");
        assertFalse(store.isDatabaseBatchWrite(), "test must have closed its transaction");
    }

    private Block slashingBlock(Block parent, PQKey key) throws Exception {
        long slot = AttestationData.assignedSlot(key.getPubKey(), 1L, spe);
        AttestationData a1 = vote(key, slot, "slash-head-a");
        AttestationData a2 = vote(key, slot, "slash-head-b");
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(65L);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(
                Map.of("attestation1", a1, "attestation2", a2)));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private AttestationData vote(PQKey key, long slot, String head) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(0L);
        a.setTargetEpoch(1L);
        a.setSourceCheckpoint(Sha256Hash.of("source".getBytes(StandardCharsets.UTF_8)));
        a.setTargetCheckpoint(Sha256Hash.of("target".getBytes(StandardCharsets.UTF_8)));
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(StandardCharsets.UTF_8)));
        a.setValidatorPubkey(key.getPubKey());
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        return a;
    }

    private static String dump(Map<String, byte[]> rows) {
        StringBuilder sb = new StringBuilder();
        rows.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> sb.append(e.getKey())
                .append('=').append(Utils.HEX.encode(e.getValue())).append(';'));
        return sb.toString();
    }

    private Block beacon(Block parent, long chainlength) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block exitBlock(Block parent, byte[] pubkey) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(64L);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + Utils.HEX.encode(pubkey) + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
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

    private static final class FailingStore extends PostgreSQLFullBlockStore {
        boolean failOnSecondUpdateStakeExit;
        int updateStakeExitCalls;
        String failSavePosStateService;

        FailingStore(NetworkParameters params, Connection connection) {
            super(params, connection);
        }

        @Override
        public void updateStakeExit(byte[] pubkey, long withdrawableEpoch) throws BlockStoreException {
            updateStakeExitCalls++;
            if (failOnSecondUpdateStakeExit && updateStakeExitCalls == 2) {
                throw new BlockStoreException("injected store failure after first exit write");
            }
            super.updateStakeExit(pubkey, withdrawableEpoch);
        }

        @Override
        public void savePosState(String service, String key, byte[] value) throws BlockStoreException {
            if (failSavePosStateService != null && failSavePosStateService.equals(service)) {
                throw new BlockStoreException("injected store failure on " + service + "/" + key);
            }
            super.savePosState(service, key, value);
        }
    }
}
