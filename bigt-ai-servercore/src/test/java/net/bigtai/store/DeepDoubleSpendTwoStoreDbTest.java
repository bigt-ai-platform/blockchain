package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.SettlementReferences;
import net.bigtai.server.service.BranchFactTestSupport;

/**
 * N1/VAL-N12-R1 (2026-12-14 review): a spend older than the 40-beacon reward
 * window is still rejected by beacon validation through the durable, per-beacon
 * spend index, while a spend confirmed only on a sibling branch is not a
 * conflict. Two independent PostgreSQL stores.
 */
public class DeepDoubleSpendTwoStoreDbTest {

    private static final String DB_X = "bigtangle_deep_spend_x";
    private static final String DB_Y = "bigtangle_deep_spend_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;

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
        storeX = newStore(base + DB_X);
        storeY = newStore(base + DB_Y);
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
    public void aDeepSameBranchSpendIsRejectedOnBothStores() throws Exception {
        runAgainstBoth(true);
    }

    @Test
    public void aSiblingBranchSpendIsNotAConflictOnBothStores() throws Exception {
        runAgainstBoth(false);
    }

    private void runAgainstBoth(boolean sameBranch) throws Exception {
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            Chain c = chain(store, sameBranch);
            boolean conflictFree = SettlementReferences.validateDeclared(Set.of(c.declared().getHash()),
                    c.anchor().getHash(), c.beacon().getHash(), store);
            if (sameBranch) {
                assertFalse(conflictFree, "a deep same-branch re-spend must be Invalid");
            } else {
                assertTrue(conflictFree, "a sibling-branch spend is not a conflict here");
            }
        }
    }

    private record Chain(Block anchor, Block beacon, Block declared) {
    }

    private Chain chain(PostgreSQLFullBlockStore store, boolean sameBranch) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        put(store, genesis, 0, null, false);

        Block source = Block.createBlock(params, genesis, genesis);
        source.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        Transaction sourceTxObj = new Transaction(params);
        source.addTransaction(sourceTxObj);
        source.invalidateTransactionHashes();
        Sha256Hash sourceBlock = source.getHash();
        Sha256Hash sourceTx = sourceTxObj.getHash();
        put(store, source, 1, null, false);

        Block spender = Block.createBlock(params, genesis, genesis);
        spender.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        Transaction spendTx = new Transaction(params);
        spendTx.addInput(sourceBlock, sourceTx, 0,
                new net.bigtai.script.Script(new byte[] { 0x51 }));
        spender.addTransaction(spendTx);
        spender.invalidateTransactionHashes();
        put(store, spender, 2, null, false);

        // R-4: the funding block must also be a fact on this beacon's ancestry.
        Block confirming = beacon(genesis, 5L, Set.of(spender.getHash(), source.getHash()));
        put(store, confirming, 5, genesis.getHash(), true);
        Block sibling = beacon(genesis, 5L, Set.of());
        // A sibling branch's beacon is stored but not the confirmed reward row at
        // this chainlength (the canonical index allows only one). It must differ
        // from the confirmed beacon, so it references no block.
        put(store, sibling, 5, null, true);

        Block anchor = confirming;
        for (long cl = 6; cl <= 54; cl++) {
            Sha256Hash prev = anchor.getHash();
            anchor = beacon(anchor, cl, Set.of());
            put(store, anchor, cl, prev, true);
        }

        Block declared = Block.createBlock(params, anchor, anchor);
        declared.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        Transaction redeclare = new Transaction(params);
        redeclare.addInput(sourceBlock, sourceTx, 0, new net.bigtai.script.Script(new byte[] { 0x51 }));
        declared.addTransaction(redeclare);
        declared.invalidateTransactionHashes();
        put(store, declared, 54, null, false);

        Block beacon = beacon(anchor, 55L, Set.of(declared.getHash()));
        put(store, beacon, 55, anchor.getHash(), true);

        // The spend row names the real confirming beacon (same branch) or a
        // sibling beacon (different branch).
        Sha256Hash indexBeacon = sameBranch ? confirming.getHash() : sibling.getHash();
        store.saveSpendIndexBatch(List.of(new BlockStoreInterface.SpendIndexRow(sourceBlock, sourceTx, 0,
                spender.getHash(), 5L, indexBeacon)));

        UTXO spent = new UTXO();
        spent.setBlockHash(sourceBlock);
        spent.setHash(sourceTx);
        spent.setIndex(0);
        spent.setSpenderBlockHash(spender.getHash());
        spent.setSpent(true);
        spent.setConfirmed(true);
        spent.setValue(new Coin(BigInteger.TEN, NetworkParameters.BIGT_AI_TOKENID));
        spent.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        spent.setScript(new net.bigtai.script.Script(new byte[] { 0x51 }));
        store.addUnspentTransactionOutput(List.of(spent));
        store.updateTransactionOutputSpent(sourceBlock, sourceTx, 0, true, spender.getHash());

        return new Chain(anchor, beacon, declared);
    }

    private void put(PostgreSQLFullBlockStore store, Block block, long chainlength, Sha256Hash prevReward,
            boolean confirmed) throws Exception {
        store.put(block);
        if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            BranchFactTestSupport.materializeSummary(block, store);
        }
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), confirmed);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
        if (prevReward != null) {
            store.insertReward(block.getHash(), prevReward, chainlength);
            store.updateRewardConfirmed(block.getHash(), true);
        }
    }

    private Block beacon(Block parent, long chainlength, Set<Sha256Hash> refs) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private PostgreSQLFullBlockStore newStore(String url) throws Exception {
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(url, USER, PASSWORD));
        store.create();
        return store;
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
