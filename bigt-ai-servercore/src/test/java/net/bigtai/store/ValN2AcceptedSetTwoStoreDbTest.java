package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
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
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.utils.Json;

/**
 * VAL-N2 (2026-12-11 review): the accepted-reference set must be a function of
 * CHAIN facts. The old code skipped a reference whose {@code BlockEvaluation.solid}
 * was negative — a per-node parked flag set on conflict detection and reset by
 * rehabilitation. After a reorg one node dropped the reference while a peer
 * kept it, and the fee total checked against the accepted set parted ways.
 *
 * <p>Two independent PostgreSQL stores hold the same chain; only the local
 * {@code solid} flag differs. Both must accept the reference. A reference this
 * node has not stored is a retryable missing dependency, not a silent drop.
 *
 * <p>Runs against scratch PostgreSQL databases; skipped when none is reachable.
 */
public class ValN2AcceptedSetTwoStoreDbTest {

    private static final String DB_X = "bigtangle_valn2_x";
    private static final String DB_Y = "bigtangle_valn2_y";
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
    public void aParkedSolidFlagDoesNotDropTheReferenceOnEitherStore() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block parent = reward(genesis, null, 5);
        Block reference = transfer(parent);
        Block beacon = reward(parent, reference, 6);
        putOnBoth(parent, true, 5);
        putOnBoth(reference, false, -1);
        putOnBoth(beacon, true, 6);

        // Only X's local parked flag disagrees; the chain content is identical.
        storeX.updateBlockEvaluationSolid(reference.getHash(), -1);
        storeY.updateBlockEvaluationSolid(reference.getHash(), 0);

        Set<Sha256Hash> confirmedX = confirmOn(storeX, beacon);
        Set<Sha256Hash> confirmedY = confirmOn(storeY, beacon);

        assertTrue(confirmedX.contains(reference.getHash()),
                "a node-local parked flag must not drop a chain reference (X)");
        assertTrue(confirmedY.contains(reference.getHash()),
                "a node-local parked flag must not drop a chain reference (Y)");
        assertEquals(confirmedX, confirmedY,
                "two stores with the same chain must accept the same reference set");
    }

    @Test
    public void aReferenceThisStoreHasNotSeenDefersInsteadOfDroppingIt() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block parent = reward(genesis, null, 5);
        Block reference = transfer(parent);
        Block beacon = reward(parent, reference, 6);
        putOnBoth(parent, true, 5);
        putOnBoth(beacon, true, 6);
        // Y never received the referenced block.
        put(storeX, reference, false, -1);

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> confirmOn(storeY, beacon),
                "an unstored reference is a retryable dependency, not an implicit drop");
    }

    /**
     * R-2 (2026-12-15 review): a beacon must not confirm a referenced EXIT
     * whose embedded signature does not verify. The EXIT has no inputs, so the
     * signature sweep cannot catch it; the type-specific check must run before
     * the block joins the confirmed set.
     */
    @Test
    public void aForgedExitReferenceIsRejectedOnEitherStore() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block parent = reward(genesis, null, 5);
        Block forgedExit = forgedExit(parent);
        Block beacon = reward(parent, forgedExit, 6);
        putOnBoth(parent, true, 5);
        putOnBoth(forgedExit, false, -1);
        putOnBoth(beacon, true, 6);

        // VX-1/VX-2 (2026-12-17 review): a beacon that names a reference which
        // fails validation is itself Invalid. It must not confirm the rest of
        // the set (and the forged EXIT must never reach the confirmed state).
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.class, () -> confirmOn(storeX, beacon),
                "a beacon naming a forged EXIT is Invalid (X)");
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.class, () -> confirmOn(storeY, beacon),
                "a beacon naming a forged EXIT is Invalid (Y)");
        assertFalse(storeX.getBlockEvaluationsByhashs(forgedExit.getHash()).isConfirmed(),
                "a forged EXIT is never confirmed (X)");
        assertFalse(storeY.getBlockEvaluationsByhashs(forgedExit.getHash()).isConfirmed(),
                "a forged EXIT is never confirmed (Y)");
    }

    private Block forgedExit(Block parent) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(1);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of(
                "pubkey", Utils.HEX.encode(new byte[] { 1, 2, 3 }),
                "signature", Utils.HEX.encode(new byte[] { 9, 9, 9 }),
                "nonce", parent.getHeight())));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private void putOnBoth(Block block, boolean confirmed, long rewardChainlength) throws Exception {
        put(storeX, block, confirmed, rewardChainlength);
        put(storeY, block, confirmed, rewardChainlength);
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
        if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            // Explicit empty branch summary at this fixture beacon.
            store.savePosState("refout",
                    "sum|" + Utils.HEX.encode(block.getHash().getBytes()),
                    net.bigtai.server.service.base.ReferenceVerdicts.frameSummary("B|1\n"));
        }
    }

    private Set<Sha256Hash> confirmOn(PostgreSQLFullBlockStore store, Block beacon) throws Exception {
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.isTxValidated(any(Sha256Hash.class))).thenReturn(false);
        when(cache.isTxValidated(any(net.bigtai.core.Block.class))).thenReturn(false);
        when(cache.getMaxConfirmedReward(any())).thenReturn(store.getMaxConfirmedReward());

        Set<Sha256Hash> confirmed = new HashSet<>();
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
                BlockEvaluation eval = s.getBlockEvaluationsByhashs(hash);
                return new BlockWrap(b, eval, params);
            }

            @Override
            protected SolidityState checkReferencedSolidity(Block b, BlockStoreInterface s,
                    Sha256Hash branchAnchor) {
                // These tests isolate accepted-set membership (VAL-N2). VX-1
                // content validation has its own coverage; the synthetic
                // transfers here have no fee-paying transaction.
                return SolidityState.getSuccessState();
            }

            @Override
            public boolean hasSpentInputs(Set<BlockWrap> blocks, boolean checkChainlength,
                    BlockStoreInterface s) {
                return false;
            }

            @Override
            public void confirmBlocksSorted(BlockStoreInterface s, long chainlength, boolean checksum,
                    Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversed) {
                for (BlockWrap w : blocks) {
                    confirmed.add(w.getBlockHash());
                }
            }
        };
        verifier.verifyRewardChainConfirmReferenced(beacon, store);
        return confirmed;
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
