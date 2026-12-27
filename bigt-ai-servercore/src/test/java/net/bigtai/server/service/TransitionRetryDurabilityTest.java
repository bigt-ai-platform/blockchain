package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * M5 of {@code plan/l0-consensus-review-2026-12-01.md}.
 *
 * <p>{@code PosTransitionService.applyTransition} caught a failed
 * STAKE/SLASHING/EXIT application and only logged it. Nothing recorded the
 * failure, and the block is not necessarily referenced again by a later
 * confirming beacon, so the transition was lost: on restart the validator's
 * deposit (or slash/exit state) never applied.
 *
 * <p>The fix writes a durable pending marker carrying the chain facts (position,
 * chain epoch, block and confirming beacon) and drains it on a later batch. The
 * per-block applied marker keeps the retry exactly-once.
 */
public class TransitionRetryDurabilityTest {

    private static final String SCRATCH_DB = "bigtangle_transition_retry";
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
    public void aFailedTransitionIsRetriedAfterRestartExactlyOnce() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, 64);
        PQKey validator = PQKey.createNew();
        Block deposit = stakeBlock(beacon, validator,
                net.bigtai.core.StakeWeights.MIN_STAKE.longValue(), 10);

        // The first attempt fails inside the transition. Before the fix this
        // failure lived only in the log line: no durable trace, no retry.
        StakeService failing = new FailingStakeService();
        setStakeField(failing, "networkParameters", params);
        setStakeField(failing, "serverConfiguration", null);

        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> PosTransitionService.applyConfirmed(failing,
                List.of(new BlockWrap(deposit, BlockEvaluation.buildInitial(deposit), params)),
                7L, params.getSlotsPerEpoch(), -1L, beacon, store),
                "F2: a failed transition aborts the confirmation batch");

        assertNull(store.getStakeDeposit(validator.getPubKey()),
                "precondition: the simulated failure did not apply the deposit");
        Map<String, byte[]> pending = store.getPosStateByServicePrefix(
                PosTransitionService.SERVICE, PosTransitionService.PENDING_PREFIX);
        assertEquals(0, pending.size(),
                "F2: the failure aborts and rolls back; it never records a partial continuation");

        // A fresh service instance over the SAME store is the restart: the
        // pending marker, not process memory, is the retry source.
        StakeService restarted = new StakeService();
        setStakeField(restarted, "networkParameters", params);
        setStakeField(restarted, "serverConfiguration", null);

        PosTransitionService.applyConfirmed(restarted,
                List.of(new BlockWrap(deposit, BlockEvaluation.buildInitial(deposit), params)),
                7L, params.getSlotsPerEpoch(), -1L, beacon, store);

        assertTrue(store.getPosStateByServicePrefix(
                PosTransitionService.SERVICE, PosTransitionService.PENDING_PREFIX).isEmpty(),
                "M5: a completed retry clears its pending marker");
        assertNotNull(store.getStakeDeposit(validator.getPubKey()),
                "M5: the retried transition completes after the restart");
        assertEquals(0, store.getStakeDeposit(validator.getPubKey()).getAmount()
                .compareTo(net.bigtai.core.StakeWeights.MIN_STAKE),
                "M5: the deposit applied once, at its recorded amount");
        assertEquals(1, store.getStakeBonds(validator.getPubKey()).size(),
                "M5: the retry must not duplicate the bond");

        String appliedKey = "x_" + Utils.HEX.encode(deposit.getHash().getBytes());
        assertNotNull(store.getPosState(PosTransitionService.SERVICE, appliedKey),
                "precondition: the retry recorded the per-block applied marker");

        // A second drain (another confirm batch after the restart) must be a
        // no-op: the transition is already applied exactly once.
        PosTransitionService.applyConfirmed(restarted, List.of(),
                0L, params.getSlotsPerEpoch(), -1L, null, store);

        assertNotNull(store.getPosState(PosTransitionService.SERVICE, appliedKey),
                "M5: the applied marker stays written across repeated drains");
        assertEquals(0, store.getStakeDeposit(validator.getPubKey()).getAmount()
                .compareTo(net.bigtai.core.StakeWeights.MIN_STAKE),
                "M5: a repeated drain must not apply the deposit twice");
        assertEquals(1, store.getStakeBonds(validator.getPubKey()).size(),
                "M5: a repeated drain must not duplicate the bond");
    }

    @Test
    public void aFailedSlashRetryKeepsTheOriginalConfirmingBeacon() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, 64L);
        Block slash = Block.createBlock(params, beacon, beacon);
        slash.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        slash.setHeight(10L);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        slash.addTransaction(tx);
        slash.invalidateTransactionHashes();
        store.put(slash);
        store.updateBlockEvaluationChainlength(slash.getHash(), 10L);
        store.updateBlockEvaluationConfirmed(slash.getHash(), true);

        FailingSlashService failing = new FailingSlashService();
        setStakeField(failing, "networkParameters", params);
        setStakeField(failing, "serverConfiguration", null);
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> PosTransitionService.applyConfirmed(failing,
                List.of(new BlockWrap(slash, BlockEvaluation.buildInitial(slash), params)),
                7L, params.getSlotsPerEpoch(), -1L, beacon, store),
                "F2: a failed slash confirmation aborts the batch");

        RecordingSlashService retry = new RecordingSlashService();
        setStakeField(retry, "networkParameters", params);
        setStakeField(retry, "serverConfiguration", null);
        PosTransitionService.applyConfirmed(retry,
                List.of(new BlockWrap(slash, BlockEvaluation.buildInitial(slash), params)),
                100L, params.getSlotsPerEpoch(), -1L, beacon, store);

        assertEquals(1L, retry.confirmingEpoch,
                "STK-N15: the retry re-derives the epoch from the ORIGINAL confirming "
                        + "beacon's parent (64-1=63 -> epoch 1), not the new batch's 100");
    }

    /** Fails the transition once, as a broken store/service would. */
    private static final class FailingStakeService extends StakeService {
        @Override
        public boolean applyStakeBlockChanged(Block block, BlockStoreInterface store,
                long activationEpochOverride,
                Block confirmingBeacon) throws Exception {
            throw new IllegalStateException("simulated PoS transition failure");
        }
    }

    /** Slash apply fails once; the retry records the confirming epoch it was given. */
    private static class FailingSlashService extends StakeService {
        @Override
        public void applySlashingBlock(Block block, BlockStoreInterface store, long burnPosition) {
            // no bond fixture needed for this epoch-carry test
        }

        @Override
        public void applySlashingBlock(Block block, BlockStoreInterface store, long burnPosition,
                net.bigtai.core.Sha256Hash confirmingAnchor) {
            // no bond fixture needed for this epoch-carry test
        }

        @Override
        public void applySlashingConfirmed(Block block, long chainEpoch, BlockStoreInterface store,
                net.bigtai.core.Sha256Hash confirmingAnchor, long confirmingPosition) throws Exception {
            throw new IllegalStateException("simulated slash confirmation failure");
        }
    }

    private static final class RecordingSlashService extends StakeService {
        long confirmingEpoch = -1L;

        @Override
        public void applySlashingBlock(Block block, BlockStoreInterface store, long burnPosition) {
            // no-op
        }

        @Override
        public void applySlashingBlock(Block block, BlockStoreInterface store, long burnPosition,
                net.bigtai.core.Sha256Hash confirmingAnchor) {
            // no-op
        }

        @Override
        public void applySlashingConfirmed(Block block, long chainEpoch, BlockStoreInterface store,
                net.bigtai.core.Sha256Hash confirmingAnchor, long confirmingPosition) {
            confirmingEpoch = chainEpoch;
        }
    }

    // ---- fixtures --------------------------------------------------------

    private Block beacon(Block parent, long chainlength) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new java.util.HashSet<>(), chainlength).toByteArray());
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
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        return block;
    }

    private static void setStakeField(Object target, String field, Object value) throws Exception {
        Field f = StakeService.class.getDeclaredField(field);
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
