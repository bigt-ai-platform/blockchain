package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.ServiceBaseConfirmation;

/**
 * VAL-N12 storage contract: a confirmed spend is recorded durably, keyed by the
 * spent outpoint, so the conflict check still sees it after the spender's bytes
 * are blanked by {@code fullpruned} and after the 40-beacon reward window has
 * moved on. The row is removed by the matching unconfirm (or by the same
 * below-finality prune that drops the spent output), never by the reward-window
 * prune.
 *
 * <p>Runs against a scratch PostgreSQL database and is skipped when none is
 * reachable, matching the other DB suites.
 */
public class SpendIndexDbTest {

    private static final String SCRATCH_DB = "bigtangle_spend_index_it";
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
    public void schemaIsAdditiveSoAnExistingDatabaseGetsIt() throws Exception {
        assertTrue(store.columnExists("spend_index", "spenderblockhash"));
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE spend_index");
        }
        store.updateDatabse();
        assertTrue(store.columnExists("spend_index", "spenderblockhash"),
                "an upgraded node must not fail on a missing spend_index table");
        // Idempotent.
        store.updateDatabse();
        assertTrue(store.columnExists("spend_index", "confirmedchainlength"));
    }

    @Test
    public void aDeepSpendSurvivesSpenderPruningAndIsRemovedOnUnwind() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block spender = Block.createBlock(params, genesis, genesis);
        spender.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        spender.setTime(genesis.getTimeSeconds() + 1);
        store.put(spender);
        store.updateBlockEvaluationChainlength(spender.getHash(), 500);
        store.updateBlockEvaluationConfirmed(spender.getHash(), true);
        store.updateBlockEvaluationSolid(spender.getHash(), 0);

        Sha256Hash sourceBlock = Sha256Hash.of("source-block".getBytes());
        Sha256Hash sourceTx = Sha256Hash.of("source-tx".getBytes());
        Sha256Hash beacon = Sha256Hash.of("confirming-beacon".getBytes());
        BlockStoreInterface.SpendIndexRow row = new BlockStoreInterface.SpendIndexRow(sourceBlock, sourceTx, 0,
                spender.getHash(), 500, beacon);
        store.saveSpendIndexBatch(java.util.List.of(row));

        store.pruneBlockBytes(1, 1000);
        assertTrue(store.isBlockPruned(spender.getHash()), "precondition: the spender body is pruned");

        BlockStoreInterface.SpendIndexEntry kept = store.getSpendIndex(sourceBlock, sourceTx, 0);
        assertNotNull(kept, "the durable index must outlive the reward-window / body prune");
        assertEquals(spender.getHash(), kept.spenderBlockHash());
        assertEquals(500L, kept.confirmedChainlength());
        assertEquals(beacon, kept.confirmingBeaconHash());
        assertEquals(500L, store.getBlockEvaluationsByhashs(spender.getHash()).getChainlength(),
                "the durable block row still names the position");

        store.deleteSpendIndexBatch(java.util.List.of(row));
        assertNull(store.getSpendIndex(sourceBlock, sourceTx, 0),
                "the matching unconfirm removes the record so the outpoint is spendable again");
    }

    @Test
    public void theIndexIsPrunedOnlyWithTheSpentOutputBelowFinality() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block oldSpender = transferBlock(genesis, 1, 300);
        Block newSpender = transferBlock(genesis, 2, 3000);

        Sha256Hash oldSource = Sha256Hash.of("old-source".getBytes());
        Sha256Hash newSource = Sha256Hash.of("new-source".getBytes());
        store.saveSpendIndexBatch(java.util.List.of(
                new BlockStoreInterface.SpendIndexRow(oldSource, Sha256Hash.of("old-tx".getBytes()), 0,
                        oldSpender.getHash(), 300, Sha256Hash.of("old-beacon".getBytes())),
                new BlockStoreInterface.SpendIndexRow(newSource, Sha256Hash.of("new-tx".getBytes()), 0,
                        newSpender.getHash(), 3000, Sha256Hash.of("new-beacon".getBytes()))));

        store.prunedHistoryUTXO(1000L);

        assertNull(store.getSpendIndex(oldSource, Sha256Hash.of("old-tx".getBytes()), 0),
                "a spend below the finalized output floor follows its output row out");
        assertNotNull(store.getSpendIndex(newSource, Sha256Hash.of("new-tx".getBytes()), 0),
                "a spend above the floor is still needed for the deep-double-spend check");
    }

    @Test
    public void releaseSpendsByBlockFreesTheOutputsAndIndexRows() throws Exception {
        Sha256Hash spenderHash = Sha256Hash.of("pruned-spender".getBytes());
        Sha256Hash sourceBlock = Sha256Hash.of("release-source".getBytes());
        Sha256Hash sourceTx = Sha256Hash.of("release-tx".getBytes());
        BlockStoreInterface.SpendIndexRow row = new BlockStoreInterface.SpendIndexRow(sourceBlock, sourceTx, 0,
                spenderHash, 500, Sha256Hash.of("release-beacon".getBytes()));
        store.saveSpendIndexBatch(java.util.List.of(row));

        UTXO utxo = new UTXO();
        utxo.setBlockHash(sourceBlock);
        utxo.setHash(sourceTx);
        utxo.setIndex(0);
        utxo.setValue(new net.bigtai.core.Coin(BigInteger.TEN, NetworkParameters.BIGT_AI_TOKENID));
        utxo.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        utxo.setScript(new net.bigtai.script.Script(new byte[] { 0x51 }));
        store.addUnspentTransactionOutput(java.util.List.of(utxo));
        store.updateTransactionOutputSpent(sourceBlock, sourceTx, 0, true, spenderHash);

        store.releaseSpendsByBlock(spenderHash);

        UTXO released = store.getTransactionOutput(sourceBlock, sourceTx, 0);
        assertNotNull(released);
        assertFalse(released.isSpent(), "N21: a pruned spender's outputs are released by hash");
        assertNull(store.getSpendIndex(sourceBlock, sourceTx, 0),
                "N21: the index rows for the pruned spender are removed");
    }

    /**
     * R-1 (2026-12-15 review): the referenced blocks are confirmed inside the
     * beacon's confirm batch, before the beacon's reward row exists. The old
     * lookup by chainlength therefore returned null and the row was silently
     * skipped, so the deep-spend check read an empty index. The production
     * confirm path must carry the beacon it is being confirmed with.
     */
    @Test
    public void theConfirmPathWritesTheBeaconScopedRow() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);

        Sha256Hash sourceBlock = Sha256Hash.of("confirm-path-source-block".getBytes());
        Sha256Hash sourceTx = Sha256Hash.of("confirm-path-source-tx".getBytes());

        Block spender = Block.createBlock(params, genesis, genesis);
        spender.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        Transaction spendTx = new Transaction(params);
        spendTx.addInput(sourceBlock, sourceTx, 0, new Script(new byte[] { 0x51 }));
        spender.addTransaction(spendTx);
        spender.invalidateTransactionHashes();
        store.put(spender);

        Block beacon = Block.createBlock(params, spender, spender);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(new RewardInfo(spender.getHash(),
                new HashSet<>(Set.of(spender.getHash())), 5L).toByteArray());
        beacon.addTransaction(rewardTx);
        beacon.invalidateTransactionHashes();
        store.put(beacon);

        ServiceBaseConfirmation service = new ServiceBaseConfirmation(null, params, null, null) {
            @Override
            public void confirmReward(BlockWrap block, boolean confirm, BlockStoreInterface blockStore) {
                // The regression is in the spend row, not the reward writes.
            }

            @Override
            public void evictTransactionsAndBlockEva(Block block, BlockStoreInterface blockStore) {
            }

            @Override
            public void connectTypeSpecificUTXOs(Block block, BlockStoreInterface blockStore) {
            }

            @Override
            public void connectUTXOs(Block block, BlockStoreInterface blockStore) {
            }

            @Override
            public void connectUTXOs(Block block, java.util.List<Transaction> transactions,
                    BlockStoreInterface blockStore) {
            }

            @Override
            public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface blockStore) {
            }
        };

        service.confirmBlocksSorted(store, 5L, beacon.getHash(),
                Set.of(new BlockWrap(spender, BlockEvaluation.buildInitial(spender), params),
                        new BlockWrap(beacon, BlockEvaluation.buildInitial(beacon), params)),
                new HashSet<>());

        BlockStoreInterface.SpendIndexEntry row = store.getSpendIndex(sourceBlock, sourceTx, 0);
        assertNotNull(row, "the production confirm path must persist the spend");
        assertEquals(beacon.getHash(), row.confirmingBeaconHash(),
                "the row must name the beacon that confirmed it, not a reward row read too late");
        assertEquals(spender.getHash(), row.spenderBlockHash());
        assertEquals(5L, row.confirmedChainlength());
    }

    /**
     * R-10 (2026-12-15 review): a pruned block has no body, so the unwind can
     * only reach it by hash. Releasing its inputs is not enough; its own
     * outputs must be unconfirmed too, or the unwound branch created value.
     */
    @Test
    public void aPrunedBlockUnwindUnconfirmsItsOwnOutputs() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);

        Block pruned = Block.createBlock(params, genesis, genesis);
        pruned.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        Transaction tx = new Transaction(params);
        tx.addOutput(new net.bigtai.core.Coin(BigInteger.TEN, NetworkParameters.BIGT_AI_TOKENID),
                new net.bigtai.script.Script(new byte[] { 0x51 }));
        pruned.addTransaction(tx);
        pruned.invalidateTransactionHashes();
        store.put(pruned);
        store.updateBlockEvaluationChainlength(pruned.getHash(), 10L);
        store.updateBlockEvaluationConfirmed(pruned.getHash(), true);
        store.updateBlockEvaluationSolid(pruned.getHash(), 0);

        UTXO own = new UTXO();
        own.setBlockHash(pruned.getHash());
        own.setHash(tx.getHash());
        own.setIndex(0);
        own.setValue(new net.bigtai.core.Coin(BigInteger.TEN, NetworkParameters.BIGT_AI_TOKENID));
        own.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        own.setScript(new net.bigtai.script.Script(new byte[] { 0x51 }));
        own.setConfirmed(true);
        store.addUnspentTransactionOutput(java.util.List.of(own));

        store.pruneBlockBytes(1, 1000);
        assertTrue(store.isBlockPruned(pruned.getHash()), "precondition: the block body is pruned");

        net.bigtai.server.service.base.ServiceVerifyReward service =
                new net.bigtai.server.service.base.ServiceVerifyReward(null, params, null, null) {
                    @Override
                    public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface s)
                            throws net.bigtai.exception.BlockStoreException {
                        Block block = s.get(hash);
                        if (block == null) {
                            return null;
                        }
                        return new BlockWrap(block, s.getBlockEvaluationsByhashs(hash), params);
                    }
                };
        java.lang.reflect.Method method = net.bigtai.server.service.base.ServiceVerifyReward.class
                .getDeclaredMethod("unconfirmBlocks", BlockStoreInterface.class, java.util.List.class);
        method.setAccessible(true);
        method.invoke(service, store, java.util.List.of(pruned.getHash()));

        UTXO after = store.getTransactionOutput(pruned.getHash(), tx.getHash(), 0);
        assertNotNull(after, "the output row still exists");
        assertFalse(after.isConfirmed(), "R-10: the pruned block's own outputs are unconfirmed on unwind");
    }

    private Block transferBlock(Block genesis, long nonce, long chainlength) throws Exception {
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        b.setTime(genesis.getTimeSeconds() + nonce);
        store.put(b);
        store.updateBlockEvaluationChainlength(b.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(b.getHash(), true);
        store.updateBlockEvaluationSolid(b.getHash(), 0);
        return b;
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
