package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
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
import net.bigtai.core.Address;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * C3: an unreadable/pruned ancestry block during unconfirm must defer the
 * unwind. It must not be treated as "the SLASHING container is absent from the
 * surviving branch" and delete its mint outputs and refund lock.
 */
public class UnwindAncestryReadFailureDbTest {

    private static final String DB = "bigtangle_unwind_ancestry_failure_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long spe;
    private PostgreSQLFullBlockStore store;
    private StakeService stakeService;
    private Block genesis;
    private Block b1;
    private Block b2;
    private Block slash;
    private Sha256Hash mintHash;
    private StakeRecord lock;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = new TestParams();
        params.setSlotsPerEpoch(8192L);
        spe = params.getSlotsPerEpoch();
        genesis = UtilGeneseBlock.createGenesis(params);
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        stakeService = new StakeService();
        Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(stakeService, params);
    }

    @AfterEach
    public void tearDown() {
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignore) {
                // best effort
            }
        }
    }

    @Test
    public void missingAncestryBodyDefersUnwindAndPreservesMintOutputsAndLock() throws Exception {
        buildChain();
        seedSlashMint();
        byte[] originalBody = blockBody(b1.getHash());
        try (PreparedStatement blank = store.getConnection().prepareStatement(
                "UPDATE blocks SET block = '' WHERE hash = ?")) {
            blank.setBytes(1, b1.getHash().getBytes());
            assertEquals(1, blank.executeUpdate());
        }
        assertNull(store.get(b1.getHash()), "precondition: surviving ancestry body is unreadable");

        assertThrows(TransientCheckException.class,
                () -> stakeService.reconcileUnwoundBranchStakeState(List.of(b2, slash), store),
                "an unreadable ancestry block must defer, not delete the mint rows/lock");
        assertNotNull(store.getTransactionOutput(slash.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX));
        assertNotNull(store.getTransactionOutput(slash.getHash(), mintHash, 2L));
        assertNotNull(store.getTransactionOutput(slash.getHash(), mintHash,
                StakeService.SLASHING_SINK_OUTPUT_INDEX));
        assertEquals(slash.getHash(), store.getStakeDeposit(mintHash.getBytes()).getBlockHash(),
                "the refund lock belongs to the slash and must survive the deferred unwind");
        assertEquals(lock.getAmount(), store.getStakeDeposit(mintHash.getBytes()).getAmount());

        try (PreparedStatement restore = store.getConnection().prepareStatement(
                "UPDATE blocks SET block = ? WHERE hash = ?")) {
            restore.setBytes(1, originalBody);
            restore.setBytes(2, b1.getHash().getBytes());
            assertEquals(1, restore.executeUpdate());
        }
        assertDoesNotThrow(
                () -> stakeService.reconcileUnwoundBranchStakeState(List.of(b2, slash), store),
                "once the ancestry body is restored the unwind completes");
        assertNull(store.getTransactionOutput(slash.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX),
                "a fresh replay of the surviving branch has no mint rows for an unconfirmed slash");
        assertNull(store.getStakeDeposit(mintHash.getBytes()));
        assertNull(store.getTransactionOutput(slash.getHash(), mintHash, 2L));
        assertNull(store.getTransactionOutput(slash.getHash(), mintHash,
                StakeService.SLASHING_SINK_OUTPUT_INDEX));
    }

    private void buildChain() throws Exception {
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 0L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);

        b1 = beacon(genesis, genesis.getHash(), spe);
        putBeacon(b1, genesis.getHash(), spe, true);
        b2 = beacon(b1, b1.getHash(), 2L * spe);
        putBeacon(b2, b1.getHash(), 2L * spe, true);
        // The surviving branch anchor is the confirmed reward tip b2; its
        // reward ancestry walk needs b1's body to prove the slash is absent.
        store.updateRewardConfirmed(b2.getHash(), true);

        slash = Block.createBlock(params, b2, b2);
        slash.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        slash.setHeight(2);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData("{\"probe\":\"unwind\"}".getBytes(StandardCharsets.UTF_8));
        slash.addTransaction(tx);
        slash.invalidateTransactionHashes();
        store.put(slash);
        mintHash = slash.getTransactions().get(0).getHash();
    }

    private void seedSlashMint() throws Exception {
        Address owner = Address.fromHash160(params, new byte[20]);
        for (long index : new long[] { StakeService.SLASHING_REFUND_OUTPUT_INDEX, 2L,
                StakeService.SLASHING_SINK_OUTPUT_INDEX }) {
            UTXO utxo = new UTXO();
            utxo.setBlockHash(slash.getHash());
            utxo.setHash(mintHash);
            utxo.setIndex(index);
            utxo.setValue(new Coin(BigInteger.TEN, NetworkParameters.BIGT_AI_TOKENID));
            utxo.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
            utxo.setScript(ScriptBuilder.createOutputScript(owner));
            utxo.setAddress(owner.toBase58());
            utxo.setCoinbase(false);
            utxo.setConfirmed(true);
            utxo.setSpent(false);
            store.addUnspentTransactionOutput(List.of(utxo));
        }
        lock = new StakeRecord(mintHash.getBytes(), BigInteger.TEN, new byte[20]);
        lock.setBlockHash(slash.getHash());
        lock.setTxHash(mintHash);
        lock.setActivatedEpoch(-1);
        lock.setSlashed(true);
        lock.setRefundLock(true);
        lock.setWithdrawableEpoch(-1);
        store.saveStakeDeposit(lock);
    }

    private Block beacon(Block dagParent, Sha256Hash prevReward, long chainlength) {
        Block block = Block.setBlock7(params, dagParent.getHash(), dagParent.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        block.setTime(block.getTimeSeconds() + chainlength + 1);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        return block;
    }

    private void putBeacon(Block block, Sha256Hash prevReward, long chainlength, boolean confirmed)
            throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), confirmed);
        store.updateBlockEvaluationSolid(block.getHash(), 0L);
        store.insertReward(block.getHash(), prevReward, chainlength);
        store.updateRewardConfirmed(block.getHash(), confirmed);
    }

    private byte[] blockBody(Sha256Hash hash) throws Exception {
        try (PreparedStatement select = store.getConnection().prepareStatement(
                "SELECT block FROM blocks WHERE hash = ?")) {
            select.setBytes(1, hash.getBytes());
            try (java.sql.ResultSet rs = select.executeQuery()) {
                rs.next();
                return rs.getBytes(1);
            }
        }
    }
}
