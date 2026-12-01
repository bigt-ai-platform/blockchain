package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.core.ConflictCandidate;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.utils.Json;

/**
 * H7 of {@code plan/l0-consensus-review-2026-12-01.md}, against two REAL
 * PostgreSQL stores.
 *
 * <p>The parked-source rule ("an output whose creating block is conflict-parked
 * is not spendable") read {@code BlockEvaluation.solid}, a per-node flag that is
 * set on conflict detection and periodically reset by rehabilitation. Two nodes
 * holding the same chain but different local flags therefore disagreed about
 * the SAME child spend: the node that had already parked the loser refused it,
 * the other accepted it.
 *
 * <p>The rule must be derived from the persisted conflict marker — the
 * {@code chainlength} written by conflict resolution, which both stores share —
 * not from the mutable flag. A merely unreferenced block (chainlength -1) stays
 * spendable: the bridge's permissive blocks and in-window transaction chains
 * rely on it.
 */
public class ParkedSourceTwoStoreDbTest {

    private static final String DB_X = "bigtangle_parkedsrc_x";
    private static final String DB_Y = "bigtangle_parkedsrc_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private ServiceBaseConfirmation service;
    private CacheBlockService cache;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_X, DB_Y }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        }
        params = TestParams.get();
        storeX = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();

        cache = mock(CacheBlockService.class);
        when(cache.getBlock(any(), any())).thenAnswer(inv -> {
            BlockStoreInterface store = inv.getArgument(1);
            return store.getByte(inv.getArgument(0));
        });
        when(cache.getBlockEvaluation(any(), any())).thenAnswer(inv -> {
            BlockStoreInterface store = inv.getArgument(1);
            BlockEvaluation eval = store.getBlockEvaluationsByhashs(inv.getArgument(0));
            return eval == null ? null : Json.jsonmapper().writeValueAsBytes(eval);
        });
        when(cache.getTransactionOutput(any(), any())).thenAnswer(inv -> {
            BlockStoreInterface store = inv.getArgument(1);
            UTXO key = inv.getArgument(0);
            UTXO row = store.getTransactionOutput(key.getBlockHash(), key.getTxHash(), key.getIndex());
            return row == null ? null : Json.jsonmapper().writeValueAsBytes(row);
        });

        service = new ServiceBaseConfirmation(null, params, cache, Json.jsonmapper()) {
            @Override
            protected void confirm(BlockWrap blockWrap, HashSet<Sha256Hash> traversedBlockHashes, long chainlength,
                    boolean confirmation, BlockStoreInterface store) {
            }

            @Override
            protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface blockStore) {
            }

            @Override
            protected void connectUTXOs(Block block, BlockStoreInterface blockStore) {
            }

            @Override
            protected void connectUTXOs(Block block, List<Transaction> transactions,
                    BlockStoreInterface blockStore) {
            }

            @Override
            public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface blockStore) {
            }
        };
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
        ServiceBaseConfirmation.clearParsedBlockCache();
    }

    /**
     * Node X has parked the loser ({@code solid = -1}); node Y never updated its
     * flag (still 2). Same chain, same persisted conflict marker. The child
     * spend must get the SAME verdict on both.
     */
    @Test
    public void aConflictParkedSourceIsRefusedOnBothStoresWhateverTheSolidFlagSays() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block loser = outputBlock(genesis, "loser");
        Sha256Hash loserTx = loser.getTransactions().get(0).getHash();

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(loser);
            store.addUnspentTransactionOutput(List.of(loserOutput(loser, loserTx)));
        }
        // Same chain fact: the loser was conflict-parked by consensus, so its
        // chainlength marker is persisted on both stores.
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.updateBlockEvaluationChainlength(loser.getHash(), -2);
        }
        storeX.updateBlockEvaluationSolid(loser.getHash(), -1); // parked this slot
        storeY.updateBlockEvaluationSolid(loser.getHash(), 2); // never updated here

        Block child = spendBlock(genesis, loser.getHash(), loserTx);
        long verdictX = verdict(child, storeX);
        long verdictY = verdict(child, storeY);
        assertTrue(service.hasConflictDependency(verdictX, false),
                "H7: a spend of a conflict-parked block's output must be refused on node X, got "
                        + verdictX);
        assertEquals(service.hasConflictDependency(verdictX, false),
                service.hasConflictDependency(verdictY, false),
                "H7: the verdict must not depend on this node's mutable solid flag (X=" + verdictX
                        + ", Y=" + verdictY + ")");
        assertTrue(service.hasConflictDependency(verdictY, false),
                "H7: node Y must reach the same refusal from the persisted chain marker, got " + verdictY);
    }

    /** Once the creating block is confirmed on the branch, the spend is allowed on both stores. */
    @Test
    public void aConfirmedSourceIsSpendableOnBothStores() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block source = outputBlock(genesis, "source");
        Sha256Hash sourceTx = source.getTransactions().get(0).getHash();

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(source);
            store.addUnspentTransactionOutput(List.of(loserOutput(source, sourceTx)));
            store.updateBlockEvaluationConfirmed(source.getHash(), true);
            store.updateBlockEvaluationSolid(source.getHash(), 2);
        }
        storeX.updateBlockEvaluationSolid(source.getHash(), 1);
        storeY.updateBlockEvaluationSolid(source.getHash(), 2);

        Block child = spendBlock(genesis, source.getHash(), sourceTx);
        long verdictX = verdict(child, storeX);
        long verdictY = verdict(child, storeY);
        assertEquals(false, service.hasConflictDependency(verdictX, false),
                "a confirmed source output is spendable (X), got " + verdictX);
        assertEquals(false, service.hasConflictDependency(verdictY, false),
                "a confirmed source output is spendable (Y), got " + verdictY);
    }

    private long verdict(Block claimant, BlockStoreInterface store) throws Exception {
        ServiceBaseConfirmation.clearParsedBlockCache();
        ServiceBaseConfirmation.clearConflictCache();
        TransactionOutPoint op = TransactionOutPoint.fromTransactionOutPoint4(params, 0,
                claimant.getTransactions().get(0).getInput(0).getOutpoint().getBlockHash(),
                claimant.getTransactions().get(0).getInput(0).getOutpoint().getTxHash());
        ConflictCandidate c = ConflictCandidate.fromTransactionOutpoint(new BlockWrap(claimant,
                BlockEvaluation.buildInitial(claimant), params), op);
        return service.hasConflictDependencyChainlength(c, false, store);
    }

    private UTXO loserOutput(Block block, Sha256Hash txHash) throws Exception {
        return new UTXO(txHash, 0, new Coin(BigInteger.TEN, NetworkParameters.BIGT_AI_TOKENID),
                false, new net.bigtai.script.Script(new byte[] { 0x51 }), "addr", block.getHash(), "", "",
                NetworkParameters.BIGT_AI_TOKENID_STRING, false, false, false, 1, 0,
                block.getTimeSeconds(), null);
    }

    private Block outputBlock(Block parent, String tag) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setTime(parent.getTimeSeconds() + tag.length());
        Transaction tx = new Transaction(params);
        tx.addOutput(new Coin(BigInteger.TEN, NetworkParameters.BIGT_AI_TOKENID),
                new net.bigtai.script.Script(new byte[] { 0x51 }));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block spendBlock(Block parent, Sha256Hash sourceBlock, Sha256Hash sourceTx) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setTime(parent.getTimeSeconds() + 100);
        Transaction tx = new Transaction(params);
        tx.addInput(sourceBlock, sourceTx, 0, new net.bigtai.script.Script(new byte[] { 0x51 }));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }
}
