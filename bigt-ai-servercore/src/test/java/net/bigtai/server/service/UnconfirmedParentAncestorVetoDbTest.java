package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * 2026-12-23 latest review item 1: a child whose reward parent is an
 * unconfirmed beacon must still inherit the nearest confirmed ancestor's
 * accepted, vetoed, deferred and fee outcomes. Otherwise a veto on a confirmed
 * ancestor is accepted again while the intermediate parent is unconfirmed, and
 * the child's recorded summary drops it.
 */
public class UnconfirmedParentAncestorVetoDbTest {

    private static final String DB_X = "bigtangle_unconfirmed_parent_veto_x";
    private static final String DB_Y = "bigtangle_unconfirmed_parent_veto_y";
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
    public void unconfirmedParentChildInheritsConfirmedAncestorVetoAndSummary() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Sha256Hash accepted = Sha256Hash.of("ancestor-accepted".getBytes(StandardCharsets.UTF_8));
        Sha256Hash vetoed = Sha256Hash.of("ancestor-vetoed".getBytes(StandardCharsets.UTF_8));
        Sha256Hash deferred = Sha256Hash.of("ancestor-deferred".getBytes(StandardCharsets.UTF_8));

        Block ancestor = reward(genesis, genesis.getHash(), 1L,
                Set.of(accepted, vetoed, deferred));
        Block parent = reward(ancestor, ancestor.getHash(), 2L, Set.of());
        Block child = reward(parent, parent.getHash(), 3L, Set.of(vetoed));
        String ancestorSummary = new String(ReferenceVerdicts.frameSummary(
                "B|1\nA|" + accepted + "\nF|" + accepted + "|777\nL|" + vetoed
                        + "\nD|" + deferred + "\n"), StandardCharsets.UTF_8);

        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeX, storeY }) {
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
            store.updateBlockEvaluationSolid(genesis.getHash(), 2L);

            putBeacon(store, ancestor, true, 1L);
            store.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                    "sum|" + Utils.HEX.encode(ancestor.getHash().getBytes()),
                    ancestorSummary.getBytes(StandardCharsets.UTF_8));
            putBeacon(store, parent, false, 2L);
            putBeacon(store, child, false, 3L);
        }

        // Node Y has the parent confirmed and its own cumulative summary;
        // node X still has the parent as an unconfirmed candidate beacon.
        ReferenceVerdicts.Result emptyParentVerdict = ReferenceVerdicts.evaluate(2L, List.of(),
                storeY, null, ancestor.getHash(), ancestor.getHash());
        ReferenceVerdicts.recordOutcomes(storeY, parent.getHash(), ancestor.getHash(),
                emptyParentVerdict);
        storeY.updateBlockEvaluationConfirmed(parent.getHash(), true);
        storeY.updateRewardConfirmed(parent.getHash(), true);

        // Both ancestry readers must retain the confirmed ancestor's veto on
        // the unconfirmed-parent node as well.
        ReferenceVerdicts.BranchRecorded recordedX =
                ReferenceVerdicts.recordedOnBranch(storeX, parent.getHash());
        assertTrue(recordedX.isVetoed(vetoed),
                "unconfirmed parent must resolve to nearest confirmed ancestor summary");
        assertTrue(recordedX.isAccepted(accepted));
        assertTrue(recordedX.isDeferred(deferred));
        ReferenceVerdicts.Result childVerdict = ReferenceVerdicts.evaluate(3L, List.of(vetoed),
                storeX, null, parent.getHash(), parent.getHash());
        assertEquals(Set.of(vetoed), childVerdict.vetoed(),
                "a child on an unconfirmed parent must not accept the ancestor's vetoed reference");
        assertFalse(childVerdict.accepted().contains(vetoed));

        // Confirm the child through the production reward/confirmation path on
        // both nodes; the veto must survive confirmation and summary recording.
        confirmOn(storeX, child);
        confirmOn(storeY, child);

        assertTrue(storeX.getBlockEvaluationsByhashs(child.getHash()).isConfirmed());
        assertTrue(storeY.getBlockEvaluationsByhashs(child.getHash()).isConfirmed());
        assertNull(storeX.getBlockEvaluationsByhashs(vetoed),
                "the vetoed reference must not be confirmed on the unconfirmed-parent node");
        assertNull(storeY.getBlockEvaluationsByhashs(vetoed));

        String key = "sum|" + Utils.HEX.encode(child.getHash().getBytes());
        String summaryX = new String(storeX.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, key),
                StandardCharsets.UTF_8);
        String summaryY = new String(storeY.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, key),
                StandardCharsets.UTF_8);
        assertEquals(summaryY, summaryX,
                "unconfirmed-parent and confirmed-parent nodes must record the same child summary");
        ReferenceVerdicts.BranchRecorded atChildX =
                ReferenceVerdicts.recordedOnBranch(storeX, child.getHash());
        assertTrue(atChildX.isVetoed(vetoed), "the inherited veto survives child confirmation");
        assertTrue(atChildX.isAccepted(accepted),
                "the inherited accepted outcome survives child confirmation");
        assertTrue(atChildX.isDeferred(deferred),
                "the inherited deferred outcome survives child confirmation");
        assertFalse(atChildX.isAccepted(vetoed));
        assertTrue(ReferenceVerdicts.acceptedReferencesOnBeacon(storeX, child.getHash(),
                List.of(vetoed)).isEmpty());
    }

    /**
     * 2026-12-23 latest review item 1: when the unconfirmed parent itself
     * declared accepted, vetoed, deferred and fee-bearing references, skipping
     * it dropped those outcomes from the child summary (and let a child accept a
     * hash the parent had vetoed). The child confirmation must defer until the
     * parent has an authoritative summary, then record exactly the same summary
     * as the node where the parent was already confirmed.
     */
    @Test
    public void unconfirmedParentWithOwnOutcomesDefersChildUntilParentSummaryExists() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block acceptedBlock = referenceBlock(genesis, 1_600_000_101L);
        Block vetoedBlock = referenceBlock(genesis, 1_600_000_102L);
        Block deferredBlock = referenceBlock(genesis, 1_600_000_103L);
        Sha256Hash accepted = acceptedBlock.getHash();
        Sha256Hash vetoed = vetoedBlock.getHash();
        Sha256Hash deferred = deferredBlock.getHash();

        Block parent = reward(genesis, genesis.getHash(), 1L, Set.of(accepted, vetoed, deferred));
        Block child = reward(parent, parent.getHash(), 2L, Set.of(vetoed));
        String parentSummary = new String(ReferenceVerdicts.frameSummary(
                "B|1\nA|" + accepted + "\nF|" + accepted + "|777\nL|" + vetoed
                        + "\nD|" + deferred + "\n"), StandardCharsets.UTF_8);

        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeX, storeY }) {
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
            store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
            for (Block ref : new Block[] { acceptedBlock, vetoedBlock, deferredBlock }) {
                store.put(ref);
                store.updateBlockEvaluationChainlength(ref.getHash(), 0L);
                store.updateBlockEvaluationConfirmed(ref.getHash(), false);
                store.updateBlockEvaluationSolid(ref.getHash(), 0L);
            }
            putBeacon(store, parent, false, 1L);
            putBeacon(store, child, false, 2L);
        }

        // Node Y has parent P confirmed and its authoritative cumulative
        // summary (accepted+vetoed+deferred+fee from P's own references).
        storeY.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(parent.getHash().getBytes()),
                parentSummary.getBytes(StandardCharsets.UTF_8));
        storeY.updateBlockEvaluationConfirmed(parent.getHash(), true);
        storeY.updateRewardConfirmed(parent.getHash(), true);

        // On node X the parent is unconfirmed and has no summary yet. Reading
        // the parent position defers, and the production child-confirmation
        // path defers without confirming the child or writing a summary.
        assertThrows(VerificationException.MissingDependencyException.class,
                () -> ReferenceVerdicts.recordedOnBranch(storeX, parent.getHash()),
                "an unconfirmed parent with its own outcomes must not be skipped");
        assertThrows(VerificationException.MissingDependencyException.class,
                () -> ReferenceVerdicts.evaluate(2L, List.of(vetoed), storeX, null,
                        parent.getHash(), parent.getHash()),
                "a child must not accept a hash vetoed by its unconfirmed parent");
        assertThrows(VerificationException.MissingDependencyException.class,
                () -> confirmOn(storeX, child),
                "child confirmation must defer until the parent summary is authoritative");
        assertFalse(storeX.getBlockEvaluationsByhashs(child.getHash()).isConfirmed());
        assertNull(storeX.getPosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(child.getHash().getBytes())),
                "a deferred child must not leave a partial summary");

        // Node Y confirms the child and records P's outcomes in the child summary.
        confirmOn(storeY, child);
        assertTrue(storeY.getBlockEvaluationsByhashs(child.getHash()).isConfirmed());
        assertFalse(storeY.getBlockEvaluationsByhashs(vetoed).isConfirmed(),
                "the parent's veto must survive child confirmation");
        String childSummaryY = new String(storeY.getPosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(child.getHash().getBytes())), StandardCharsets.UTF_8);
        assertTrue(childSummaryY.contains("A|" + accepted + "\n"));
        assertTrue(childSummaryY.contains("F|" + accepted + "|777\n"));
        assertTrue(childSummaryY.contains("L|" + vetoed + "\n"));
        assertTrue(childSummaryY.contains("D|" + deferred + "\n"));

        // Once P becomes authoritative on X, the child confirms and records the
        // identical summary; confirming P later would no longer repair a
        // previously divergent child summary.
        storeX.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(parent.getHash().getBytes()),
                parentSummary.getBytes(StandardCharsets.UTF_8));
        storeX.updateBlockEvaluationConfirmed(parent.getHash(), true);
        storeX.updateRewardConfirmed(parent.getHash(), true);
        confirmOn(storeX, child);
        assertTrue(storeX.getBlockEvaluationsByhashs(child.getHash()).isConfirmed());
        assertFalse(storeX.getBlockEvaluationsByhashs(vetoed).isConfirmed(),
                "the parent's veto must survive child confirmation on the recovered node");
        String childSummaryX = new String(storeX.getPosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(child.getHash().getBytes())), StandardCharsets.UTF_8);
        assertEquals(childSummaryY, childSummaryX,
                "both nodes must record the same cumulative child summary");
    }

    private Block referenceBlock(Block genesis, long timeSeconds) throws Exception {
        Block block = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), timeSeconds, 0);
        block.setTime(timeSeconds);
        block.setHeight(1L);
        block.invalidateTransactionHashes();
        return block;
    }

    private void confirmOn(BlockStoreInterface store, Block beacon) throws Exception {
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.isTxValidated(any(Sha256Hash.class))).thenReturn(false);
        when(cache.isTxValidated(any(Block.class))).thenReturn(false);
        PostgreSQLFullBlockStore backing = (PostgreSQLFullBlockStore) store;
        when(cache.getMaxConfirmedReward(any())).thenReturn(backing.getMaxConfirmedReward());

        ServiceVerifyReward verifier = new ServiceVerifyReward(mock(ServerConfiguration.class), params,
                cache, null) {
            @Override
            public long getRewardCutoffHeight(Sha256Hash prevRewardHash, BlockStoreInterface s) {
                return 0L;
            }

            @Override
            protected SolidityState checkBeaconSolidity(Block b, BlockStoreInterface s) {
                return SolidityState.getSuccessState();
            }

            @Override
            public void solidifyBlocks(RewardInfo info, BlockStoreInterface s) {
            }

            @Override
            public void solidifyBlock(Block block, SolidityState state, boolean setChainlengthSuccess,
                    BlockStoreInterface s) {
            }

            @Override
            public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface s) throws BlockStoreException {
                Block b = s.get(hash);
                if (b == null) {
                    return null;
                }
                return new BlockWrap(b, s.getBlockEvaluationsByhashs(hash), params);
            }

            @Override
            protected SolidityState checkReferencedSolidity(Block b, BlockStoreInterface s,
                    Sha256Hash branchAnchor) {
                return SolidityState.getSuccessState();
            }

            @Override
            public boolean hasSpentInputs(Set<BlockWrap> blocks, boolean checkChainlength,
                    BlockStoreInterface s) {
                return false;
            }

            @Override
            public void confirmBlocksSorted(BlockStoreInterface s, long chainlength, boolean checksum,
                    Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversed) throws BlockStoreException {
                for (BlockWrap w : blocks) {
                    s.updateBlockEvaluationConfirmed(w.getBlockHash(), true);
                }
            }
        };
        verifier.verifyRewardChainConfirmReferenced(beacon, store);
    }

    private void putBeacon(PostgreSQLFullBlockStore store, Block block, boolean confirmed,
            long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), confirmed);
        store.updateBlockEvaluationSolid(block.getHash(), 0L);
        store.insertReward(block.getHash(), block.getPrevBlockHash(), chainlength);
        store.updateRewardConfirmed(block.getHash(), confirmed);
    }

    private Block reward(Block parent, Sha256Hash prevReward, long chainlength,
            Set<Sha256Hash> refs) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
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
