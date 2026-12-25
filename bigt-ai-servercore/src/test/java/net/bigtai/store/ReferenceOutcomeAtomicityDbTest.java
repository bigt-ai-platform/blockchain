package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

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
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.BridgeLightClientCommitments;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.server.service.base.handler.BridgeBeaconSnapshotHookRegistry;

/**
 * Crash before vs after the outcome summary is written must leave the same
 * verdict as an uninterrupted node: either the beacon and its branch summary
 * are both committed, or neither is. Retrying completes the confirmation.
 */
public class ReferenceOutcomeAtomicityDbTest {

    private static final String DB_X = "bigtangle_refout_atomic_x";
    private static final String DB_Y = "bigtangle_refout_atomic_y";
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
    public void crashAtOutcomeRowOrSummaryWriteRollsBackConfirmationThenRetryConverges()
            throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block parent = reward(genesis, null, 5);
        Block reference = transfer(parent);
        Block beacon = reward(parent, reference, 6);
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeX, storeY }) {
            put(store, parent, true, 5);
            put(store, reference, false, -1);
            put(store, beacon, false, 6);
        }

        confirmOn(storeY, beacon, null);

        // Crash after the first per-outcome refout row write.
        AtomicInteger writes = new AtomicInteger();
        BlockStoreInterface crashAfterRow = failAfterRefoutWrite(storeX, writes, 1);
        assertThrows(RuntimeException.class, () -> confirmOn(crashAfterRow, beacon, storeX));
        assertUnconfirmed(storeX, beacon, reference);

        // Crash after the summary write.
        writes.set(0);
        BlockStoreInterface crashAfterSummary = failAfterRefoutWrite(storeX, writes, 2);
        assertThrows(RuntimeException.class, () -> confirmOn(crashAfterSummary, beacon, storeX));
        assertUnconfirmed(storeX, beacon, reference);

        // A clean retry reaches the uninterrupted node's exact branch state.
        confirmOn(storeX, beacon, null);
        assertTrue(storeX.getBlockEvaluationsByhashs(beacon.getHash()).isConfirmed());
        assertTrue(storeX.getBlockEvaluationsByhashs(reference.getHash()).isConfirmed());
        String key = "sum|" + Utils.HEX.encode(beacon.getHash().getBytes());
        assertEquals(new String(storeY.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, key),
                        java.nio.charset.StandardCharsets.UTF_8),
                new String(storeX.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, key),
                        java.nio.charset.StandardCharsets.UTF_8),
                "retry must record the same branch summary as an uninterrupted node");
        String beaconHex = Utils.HEX.encode(beacon.getHash().getBytes());
        Map<String, byte[]> yRows = storeY.getPosStateByServicePrefix(
                ReferenceVerdicts.OUTCOME_SERVICE, beaconHex + "|");
        Map<String, byte[]> xRows = storeX.getPosStateByServicePrefix(
                ReferenceVerdicts.OUTCOME_SERVICE, beaconHex + "|");
        assertEquals(yRows.keySet(), xRows.keySet(),
                "per-reference outcome rows must match an uninterrupted node");
    }

    @Test
    public void snapshotHookRunsAfterOutcomesWithPrunedAncestors() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block parent = reward(genesis, null, 5);
        Block ref1 = transfer(parent);
        Block parentBeacon = reward(parent, ref1, 6);
        Block ref2 = transfer(parentBeacon);
        Block childBeacon = reward(parentBeacon, ref2, 7);
        put(storeX, parent, true, 5);
        put(storeX, ref1, false, -1);
        put(storeX, parentBeacon, false, 6);
        put(storeX, ref2, false, -1);
        put(storeX, childBeacon, false, 7);

        AtomicInteger hookCalls = new AtomicInteger();
        AtomicInteger summaryVisible = new AtomicInteger();
        try {
            BridgeBeaconSnapshotHookRegistry.register((beacon, confirmed, store) -> {
                if (!confirmed || (!beacon.getHash().equals(parentBeacon.getHash())
                        && !beacon.getHash().equals(childBeacon.getHash()))) {
                    return;
                }
                try {
                    String summaryKey = "sum|" + Utils.HEX.encode(beacon.getHash().getBytes());
                    if (store.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey) == null) {
                        throw new AssertionError(
                                "snapshot hook ran before the branch summary was written");
                    }
                    summaryVisible.incrementAndGet();
                    long chainlength = beacon.getHash().equals(parentBeacon.getHash()) ? 6 : 7;
                    List<Sha256Hash> confirmedRefs = BridgeLightClientCommitments
                            .confirmedBlocksAt(store, beacon.getHash(), chainlength);
                    if (!confirmedRefs.contains(beacon.getHash())
                            || (beacon.getHash().equals(childBeacon.getHash())
                                    && !confirmedRefs.contains(ref1.getHash()))) {
                        throw new AssertionError(
                                "delta-derived confirmed set is incomplete at " + beacon.getHash());
                    }
                    hookCalls.incrementAndGet();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            confirmOn(storeX, parentBeacon, null);
            // Prune the old beacon body: the child's delta must not need it.
            try (java.sql.PreparedStatement ps = storeX.getConnection().prepareStatement(
                    "UPDATE blocks SET block = ''::bytea WHERE hash = ?")) {
                ps.setBytes(1, parentBeacon.getHash().getBytes());
                ps.executeUpdate();
            }
            confirmOn(storeX, childBeacon, null);
        } finally {
            BridgeBeaconSnapshotHookRegistry.clear();
        }
        assertEquals(2, hookCalls.get(),
                "the hook must run after outcomes for both real confirmations");
        assertEquals(2, summaryVisible.get());
    }

    private BlockStoreInterface failAfterRefoutWrite(PostgreSQLFullBlockStore real,
            AtomicInteger refoutWrites, int failOnWrite) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    Object result;
                    try {
                        result = method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if ("savePosState".equals(method.getName())
                            && ReferenceVerdicts.OUTCOME_SERVICE.equals(args[0])
                            && refoutWrites.incrementAndGet() == failOnWrite) {
                        throw new IllegalStateException("injected crash at outcome write " + failOnWrite);
                    }
                    return result;
                });
    }

    private void assertUnconfirmed(PostgreSQLFullBlockStore store, Block beacon, Block reference)
            throws Exception {
        assertFalse(store.getBlockEvaluationsByhashs(beacon.getHash()).isConfirmed(),
                "a crashed outcome write must roll back beacon confirmation");
        assertFalse(store.getBlockEvaluationsByhashs(reference.getHash()).isConfirmed(),
                "a crashed outcome write must roll back reference confirmation");
        String key = "sum|" + Utils.HEX.encode(beacon.getHash().getBytes());
        assertEquals(null, store.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, key),
                "no branch summary may survive the rolled-back confirmation");
        String beaconHex = Utils.HEX.encode(beacon.getHash().getBytes());
        assertTrue(store.getPosStateByServicePrefix(
                        ReferenceVerdicts.OUTCOME_SERVICE, beaconHex + "|").isEmpty(),
                "no per-reference outcome row may survive the rolled-back confirmation");
    }

    private void confirmOn(BlockStoreInterface store, Block beacon, PostgreSQLFullBlockStore real)
            throws Exception {
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.isTxValidated(any(Sha256Hash.class))).thenReturn(false);
        when(cache.isTxValidated(any(Block.class))).thenReturn(false);
        PostgreSQLFullBlockStore backing = real != null ? real : (PostgreSQLFullBlockStore) store;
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

    private void put(PostgreSQLFullBlockStore store, Block block, boolean confirmed, long rewardChainlength)
            throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), rewardChainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), confirmed);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
        if (rewardChainlength >= 0) {
            store.insertReward(block.getHash(), block.getPrevBlockHash(), rewardChainlength);
            store.updateRewardConfirmed(block.getHash(), confirmed);
        }
        if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON && confirmed) {
            store.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                    "sum|" + Utils.HEX.encode(block.getHash().getBytes()),
                    ReferenceVerdicts.frameSummary("B|1\n"));
        }
    }

    private Block reward(Block parent, Block referenced, long chainlength) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        HashSet<Sha256Hash> refs = new HashSet<>();
        if (referenced != null) {
            refs.add(referenced.getHash());
        }
        tx.setData(new RewardInfo(parent.getHash(), refs, chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block transfer(Block parent) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        block.setHeight(1);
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
