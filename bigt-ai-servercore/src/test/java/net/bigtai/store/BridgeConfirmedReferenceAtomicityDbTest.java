package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.base.ServiceVerifyReward;

/**
 * F6 (2026-12-26 review): the per-beacon confirmed-reference delta is part of
 * the confirmation transaction. A write failure must roll the beacon and its
 * references back, never confirm a beacon without its delta.
 */
public class BridgeConfirmedReferenceAtomicityDbTest {

    private static final String DB = "bigtangle_bridge_delta_atomic";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final String DELTA_SERVICE = "bridge_confirm";
    private static final String DELTA_PREFIX = "c|";

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void deltaWriteFailureRollsBackBeaconConfirmationThenRetryWritesDelta()
            throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block parent = reward(genesis, null, 5);
        Block reference = transfer(parent);
        Block beacon = reward(parent, reference, 6);
        put(store, parent, true, 5);
        put(store, reference, false, -1);
        put(store, beacon, false, 6);

        BlockStoreInterface crash = failOnBridgeConfirmWrite(store);
        assertThrows(RuntimeException.class, () -> confirmOn(crash, beacon, store));

        assertFalse(store.getBlockEvaluationsByhashs(beacon.getHash()).isConfirmed(),
                "a failed delta write must roll back beacon confirmation");
        assertFalse(store.getBlockEvaluationsByhashs(reference.getHash()).isConfirmed(),
                "a failed delta write must roll back reference confirmation");
        assertNull(store.getPosState(DELTA_SERVICE,
                        DELTA_PREFIX + Utils.HEX.encode(beacon.getHash().getBytes())),
                "no confirmed-reference delta row may survive the rolled-back confirmation");

        confirmOn(store, beacon, null);
        assertTrue(store.getBlockEvaluationsByhashs(beacon.getHash()).isConfirmed());
        assertNotNull(store.getPosState(DELTA_SERVICE,
                        DELTA_PREFIX + Utils.HEX.encode(beacon.getHash().getBytes())),
                "a clean retry must record the confirmed-reference delta");
    }

    private BlockStoreInterface failOnBridgeConfirmWrite(PostgreSQLFullBlockStore real) {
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
                            && DELTA_SERVICE.equals(args[0])) {
                        throw new IllegalStateException(
                                "injected crash at confirmed-reference delta write");
                    }
                    return result;
                });
    }

    private void confirmOn(BlockStoreInterface target, Block beacon,
            PostgreSQLFullBlockStore real) throws Exception {
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.isTxValidated(any(Sha256Hash.class))).thenReturn(false);
        when(cache.isTxValidated(any(Block.class))).thenReturn(false);
        PostgreSQLFullBlockStore backing = real != null ? real : (PostgreSQLFullBlockStore) target;
        when(cache.getMaxConfirmedReward(any())).thenReturn(backing.getMaxConfirmedReward());

        ServiceVerifyReward verifier = new ServiceVerifyReward(mock(ServerConfiguration.class),
                params, cache, null) {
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
            public void solidifyBlock(Block block, SolidityState state,
                    boolean setChainlengthSuccess, BlockStoreInterface s) {
            }

            @Override
            public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface s)
                    throws BlockStoreException {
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
            public void confirmBlocksSorted(BlockStoreInterface s, long chainlength,
                    boolean checksum, Collection<BlockWrap> blocks,
                    HashSet<Sha256Hash> traversed) throws BlockStoreException {
                for (BlockWrap w : blocks) {
                    s.updateBlockEvaluationConfirmed(w.getBlockHash(), true);
                }
            }
        };
        verifier.verifyRewardChainConfirmReferenced(beacon, target);
    }

    private void put(PostgreSQLFullBlockStore target, Block block, boolean confirmed,
            long rewardChainlength) throws Exception {
        target.put(block);
        target.updateBlockEvaluationChainlength(block.getHash(), rewardChainlength);
        target.updateBlockEvaluationConfirmed(block.getHash(), confirmed);
        target.updateBlockEvaluationSolid(block.getHash(), 0);
        if (rewardChainlength >= 0) {
            target.insertReward(block.getHash(), block.getPrevBlockHash(), rewardChainlength);
            target.updateRewardConfirmed(block.getHash(), confirmed);
        }
        if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON && confirmed) {
            target.savePosState(net.bigtai.server.service.base.ReferenceVerdicts.OUTCOME_SERVICE,
                    "sum|" + Utils.HEX.encode(block.getHash().getBytes()),
                    net.bigtai.server.service.base.ReferenceVerdicts.frameSummary("B|1\n"));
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
