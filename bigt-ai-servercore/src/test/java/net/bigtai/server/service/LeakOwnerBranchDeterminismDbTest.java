package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.PosTransitionService;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * F-4 (2026-12-23 review): inactivity-leak revert ownership must be derived
 * from the canonical confirmed chain, not from node-local owner_ rows. A
 * missing alias and an orphaned/sibling local alias on two stores must yield
 * the identical revert/no-op verdict and leave identical durable state.
 */
public class LeakOwnerBranchDeterminismDbTest {

    private static final String DB_A = "bigtangle_leak_owner_det_a";
    private static final String DB_B = "bigtangle_leak_owner_det_b";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeA;
    private PostgreSQLFullBlockStore storeB;
    private CasperService casper;
    private Block genesis;
    private Block boundary;
    private Block sibling;
    private PQKey key;
    private String pubHex;
    private final long epoch = 0L;
    private final BigInteger pre = BigInteger.valueOf(100);
    private final BigInteger leaked = BigInteger.valueOf(99);

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_A, DB_B }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = new TestParams();
        storeA = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_A, USER, PASSWORD));
        storeB = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_B, USER, PASSWORD));
        storeA.create();
        storeB.create();
        casper = new CasperService();
        set(casper, "networkParameters", params);
        key = PQKey.createNew();
        pubHex = Utils.HEX.encode(key.getPubKey());
        genesis = UtilGeneseBlock.createGenesis(params);
        boundary = beam(genesis, 1);
        sibling = beam(genesis, 2);
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeA, storeB }) {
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
    public void missingOwnerAliasRevertsIdenticallyDespiteOrphanSiblingOwnerRow() throws Exception {
        seedLeakState(storeA, boundary, true, true, false);
        seedLeakState(storeB, boundary, false, true, false);
        // The orphaned sibling owner row (unconfirmed) must not suppress the
        // revert on either store.
        seedOwner(storeA, sibling, epoch);
        seedOwner(storeB, sibling, epoch);

        casper.revertInactivityLeak(boundary, storeA);
        casper.revertInactivityLeak(boundary, storeB);

        assertReverted(storeA);
        assertReverted(storeB);
    }

    @Test
    public void canonicallyConfirmedSiblingKeepsLeakOnBothStoresWithoutOwnerAlias() throws Exception {
        seedLeakState(storeA, boundary, true, true, true);
        seedLeakState(storeB, boundary, false, true, true);
        seedOwner(storeA, sibling, epoch);
        seedOwner(storeB, sibling, epoch);
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeA, storeB }) {
            store.put(sibling);
            store.updateBlockEvaluationChainlength(sibling.getHash(), 32L);
            store.insertReward(sibling.getHash(), genesis.getHash(), 32L);
            store.updateRewardConfirmed(sibling.getHash(), true);
            store.updateBlockEvaluationConfirmed(sibling.getHash(), true);
        }

        casper.revertInactivityLeak(boundary, storeA);
        casper.revertInactivityLeak(boundary, storeB);

        assertKept(storeA);
        assertKept(storeB);
    }

    @Test
    public void realUnwindEntryRevertsIdenticallyAndDefersLeavingLeakStateByteForByteIntact()
            throws Exception {
        seedLeakState(storeA, boundary, true, true, false);
        seedLeakState(storeB, boundary, false, true, false);
        seedOwner(storeA, sibling, epoch);
        seedOwner(storeB, sibling, epoch);
        StakeService stakeService = new StakeService();
        set(stakeService, "networkParameters", params);

        // Unreadable stake state during the real unwind entry must defer and
        // leave every leak byte untouched, so a retry can complete the revert.
        PostgreSQLFullBlockStore defer = storeB;
        byte[] beforeApplied = defer.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_" + epoch);
        byte[] beforeDelta = defer.getPosState(CasperService.LEAK_SERVICE,
                "delta_" + epoch + "_" + pubHex);
        byte[] beforeDone = defer.getPosState(CasperService.LEAK_SERVICE,
                "done_" + epoch + "_" + pubHex);
        byte[] beforeLeakb = defer.getPosState(CasperService.LEAK_SERVICE, "leakb_" + epoch);
        BigInteger beforeAmount = defer.getStakeDeposit(key.getPubKey()).getAmount();
        java.util.concurrent.atomic.AtomicBoolean faulted =
                new java.util.concurrent.atomic.AtomicBoolean();
        net.bigtai.store.BlockStoreInterface failing =
                (net.bigtai.store.BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                        getClass().getClassLoader(),
                        new Class<?>[] { net.bigtai.store.BlockStoreInterface.class },
                        (proxy, method, args) -> {
                            if ("getStakeDeposit".equals(method.getName()) && faulted
                                    .compareAndSet(false, true)) {
                                throw new TransientCheckException("injected unreadable stake row");
                            }
                            try {
                                return method.invoke(defer, args);
                            } catch (java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
        Map<net.bigtai.core.Block, Long> positions = new HashMap<>();
        positions.put(boundary, 32L);
        org.junit.jupiter.api.Assertions.assertThrows(TransientCheckException.class,
                () -> PosTransitionService.applyUnconfirmed(stakeService, casper,
                        List.of(wrap(defer, boundary)), params.getSlotsPerEpoch(), positions, failing),
                "an unreadable stake row during the unwind must defer");
        org.junit.jupiter.api.Assertions.assertArrayEquals(beforeApplied,
                defer.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_" + epoch),
                "the applied marker must be intact after the deferred unwind");
        org.junit.jupiter.api.Assertions.assertArrayEquals(beforeDelta,
                defer.getPosState(CasperService.LEAK_SERVICE, "delta_" + epoch + "_" + pubHex),
                "the delta row must be intact after the deferred unwind");
        org.junit.jupiter.api.Assertions.assertArrayEquals(beforeDone,
                defer.getPosState(CasperService.LEAK_SERVICE, "done_" + epoch + "_" + pubHex),
                "the done marker must be intact after the deferred unwind");
        org.junit.jupiter.api.Assertions.assertArrayEquals(beforeLeakb,
                defer.getPosState(CasperService.LEAK_SERVICE, "leakb_" + epoch),
                "the leak boundary row must be intact after the deferred unwind");
        assertEquals(beforeAmount, defer.getStakeDeposit(key.getPubKey()).getAmount(),
                "the stake amount must be intact after the deferred unwind");

        // The same entry retries cleanly and completes the revert.
        PosTransitionService.applyUnconfirmed(stakeService, casper,
                List.of(wrap(defer, boundary)), params.getSlotsPerEpoch(), positions, defer);
        assertReverted(defer);

        // A store that started with the owner alias reaches the same outcome
        // through the same real unwind entry.
        Map<net.bigtai.core.Block, Long> positionsA = new HashMap<>();
        positionsA.put(boundary, 32L);
        PosTransitionService.applyUnconfirmed(stakeService, casper,
                List.of(wrap(storeA, boundary)), params.getSlotsPerEpoch(), positionsA, storeA);
        assertReverted(storeA);
    }

    private BlockWrap wrap(PostgreSQLFullBlockStore store, Block block) throws Exception {
        return new BlockWrap(block, store.getBlockEvaluationsByhashs(block.getHash()), params);
    }

    private void seedLeakState(PostgreSQLFullBlockStore store, Block boundaryBeacon,
            boolean ownerAlias, boolean applied, boolean withRewardRow) throws Exception {
        store.put(genesis);
        store.put(boundaryBeacon);
        store.updateBlockEvaluationChainlength(boundaryBeacon.getHash(), 32L);
        store.insertReward(boundaryBeacon.getHash(), genesis.getHash(), 32L);
        if (ownerAlias) {
            seedOwner(store, boundaryBeacon, epoch);
        }
        if (applied) {
            store.savePosState(CasperService.LEAK_SERVICE, "applied_epoch_" + epoch,
                    new byte[] { 1 });
            store.savePosState(CasperService.LEAK_SERVICE, "delta_" + epoch + "_" + pubHex,
                    "1".getBytes(StandardCharsets.UTF_8));
            store.savePosState(CasperService.LEAK_SERVICE, "done_" + epoch + "_" + pubHex,
                    new byte[] { 1 });
            store.savePosState(CasperService.LEAK_SERVICE, "leakb_" + epoch,
                    boundaryBeacon.getHash().getBytes());
        }
        StakeRecord deposit = new StakeRecord(key.getPubKey(), leaked, null);
        deposit.setActivatedEpoch(0L);
        store.saveStakeDeposit(deposit);
    }

    private void seedOwner(PostgreSQLFullBlockStore store, Block beacon, long leakEpoch)
            throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, "owner_" + beacon.getHashAsString(),
                String.valueOf(leakEpoch).getBytes(StandardCharsets.UTF_8));
    }

    private void assertReverted(PostgreSQLFullBlockStore store) throws Exception {
        assertEquals(pre, store.getStakeDeposit(key.getPubKey()).getAmount(),
                "the recorded leak delta must be credited back on every store");
        assertNull(store.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_" + epoch),
                "the applied marker must be cleared on revert");
        assertNull(store.getPosState(CasperService.LEAK_SERVICE, "delta_" + epoch + "_" + pubHex),
                "the delta row must be cleared on revert");
        assertNull(store.getPosState(CasperService.LEAK_SERVICE,
                "owner_" + boundary.getHashAsString()),
                "the unconfirmed boundary alias must be dropped");
    }

    private void assertKept(PostgreSQLFullBlockStore store) throws Exception {
        assertEquals(leaked, store.getStakeDeposit(key.getPubKey()).getAmount(),
                "a canonically confirmed sibling still owns the epoch: keep the leak");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_" + epoch),
                "the applied marker must survive a kept leak");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "delta_" + epoch + "_" + pubHex),
                "the delta row must survive a kept leak");
        assertNull(store.getPosState(CasperService.LEAK_SERVICE,
                "owner_" + boundary.getHashAsString()),
                "only the unconfirmed boundary alias is dropped");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE,
                "owner_" + sibling.getHashAsString()),
                "the sibling alias is untouched");
    }

    private Block beam(Block parent, int salt) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(32);
        b.setTime(1_700_000_000L + salt * 1_000L);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(32L);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        Transaction tx = new Transaction(params);
        tx.setData(ri.toByteArray());
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
