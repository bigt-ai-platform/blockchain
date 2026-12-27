package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.CasperService;

/**
 * K7/F-07 against a real PostgreSQL store: apply a leak, top up, slash, then
 * revert. The revert must add back the exact leak delta, never overwrite the
 * aggregate with an absolute pre-value.
 *
 * <p>Skipped when no PostgreSQL is reachable.
 */
public class LeakTopUpSlashDbTest {

    private static final String DB = "bigtangle_leak_node";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private PostgreSQLFullBlockStore store;
    private CasperService casper;
    private NetworkParameters params;
    private final byte[] pubkey = new byte[] { 9, 9, 9 };
    private final BigInteger pre = net.bigtai.core.StakeWeights.MIN_STAKE;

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
        StakeRecord deposit = new StakeRecord(pubkey, pre, null);
        deposit.setActivatedEpoch(0);
        store.saveStakeDeposit(deposit);

        casper = new CasperService();
        set(casper, "networkParameters", params);
        @SuppressWarnings("unchecked")
        Map<Long, CasperService.Checkpoint> checkpoints =
                (Map<Long, CasperService.Checkpoint>) field(casper, "checkpoints");
        java.lang.reflect.Constructor<CasperService.Checkpoint> ctor =
                CasperService.Checkpoint.class.getDeclaredConstructor(Sha256Hash.class, long.class);
        ctor.setAccessible(true);
        CasperService.Checkpoint fin = ctor.newInstance(Sha256Hash.ZERO_HASH, 0L);
        Field finalized = CasperService.Checkpoint.class.getDeclaredField("finalized");
        finalized.setAccessible(true);
        finalized.setBoolean(fin, true);
        checkpoints.put(0L, fin);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void revertPreservesTopUpAndSlash() throws Exception {
        long epoch = 10;
        Block boundary = boundaryBeacon(epoch);
        casper.applyInactivityLeak(epoch, boundary, store);
        StakeRecord leaked = store.getStakeDeposit(pubkey);
        assertTrue(leaked.getAmount().compareTo(pre) < 0);

        BigInteger topUp = BigInteger.valueOf(5_000);
        BigInteger slash = BigInteger.valueOf(1_000);
        store.updateStakeDepositAmount(pubkey, leaked.getAmount().add(topUp).longValue(), null, null, 0);
        store.updateStakeDepositAmount(pubkey,
                store.getStakeDeposit(pubkey).getAmount().subtract(slash).longValue(), null, null, 0);

        casper.revertInactivityLeak(boundary, store);
        assertEquals(pre.add(topUp).subtract(slash), store.getStakeDeposit(pubkey).getAmount(),
                "revert restores exactly the leak delta");
    }

    @Test
    public void aClampedLeakRevertsOnlyTheAmountActuallyDeductedAndRestoresTheBond() throws Exception {
        long epoch = 10;
        Block boundary = boundaryBeacon(epoch);
        String hex = net.bigtai.core.Utils.HEX.encode(pubkey);
        Block canonical = canonicalLeakBoundary(epoch, boundary);
        assertNotNull(canonical);
        // A basis captured at deferral time (before an intervening slash), as if
        // this epoch had been deferred and retried later.
        store.savePosState(CasperService.LEAK_SERVICE,
                "base_" + epoch + "_" + canonical.getHashAsString(),
                (hex + "=" + pre + ";").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        BigInteger preLeak = BigInteger.valueOf(100_000);
        store.updateStakeDepositAmount(pubkey, preLeak.longValue(), null, null, 0);

        Sha256Hash bondBlock = Sha256Hash.of(new byte[] { 11 });
        Sha256Hash bondTx = Sha256Hash.of(new byte[] { 12 });
        insertConfirmedBlockRow(bondBlock, 7);
        store.saveStakeBond(new net.bigtai.core.StakeBond(bondBlock, bondTx, 0, pubkey, pre, 0));
        BigInteger bondsBefore = sumBonds();

        casper.applyInactivityLeak(epoch, boundary, store);
        assertEquals(BigInteger.ZERO, store.getStakeDeposit(pubkey).getAmount(),
                "the leak clamps the row at zero because the basis is far above it");
        // H3: the applied reduction is clamped to the bonded value, and the bond
        // itself is reduced by the same amount (burn the full output, re-bond the
        // remainder to the same credentials).
        assertEquals(bondsBefore.subtract(preLeak), sumBonds(),
                "the value-real leak reduces the bonded value by exactly the applied delta");

        BigInteger topUp = BigInteger.valueOf(5_000);
        store.updateStakeDepositAmount(pubkey, topUp.longValue(), null, null, 0);
        casper.revertInactivityLeak(boundary, store);
        assertEquals(preLeak.add(topUp), store.getStakeDeposit(pubkey).getAmount(),
                "revert restores exactly the pre-leak row plus the later top-up, not the nominal delta");
        assertEquals(bondsBefore, sumBonds(),
                "revert restores the original bonded value (no value created or destroyed)");
    }

    @Test
    public void aCrashAfterTheRevertDeletesTheReplacementBondRetriesOnTheRealStore() throws Exception {
        long epoch = 10;
        Block boundary = boundaryBeacon(epoch);
        String hex = net.bigtai.core.Utils.HEX.encode(pubkey);
        Sha256Hash bondBlock = Sha256Hash.of(new byte[] { 21 });
        Sha256Hash bondTx = Sha256Hash.of(new byte[] { 22 });
        insertConfirmedBlockRow(bondBlock, 7);
        store.saveStakeBond(new net.bigtai.core.StakeBond(bondBlock, bondTx, 0, pubkey, pre, 0));

        casper.applyInactivityLeak(epoch, boundary, store);
        BigInteger leaked = store.getStakeDeposit(pubkey).getAmount();
        assertTrue(leaked.compareTo(pre) < 0, "precondition: the leak reduced the stake");

        AtomicBoolean injected = new AtomicBoolean(false);
        net.bigtai.store.BlockStoreInterface crashing =
                (net.bigtai.store.BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                        getClass().getClassLoader(),
                        new Class<?>[] { net.bigtai.store.BlockStoreInterface.class },
                        (proxy, method, args) -> {
                            Object result;
                            try {
                                result = method.invoke(store, args);
                            } catch (java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                            if ("deleteStakeBond".equals(method.getName())
                                    && injected.compareAndSet(false, true)) {
                                throw new IllegalStateException("injected crash after deleting replacement bond");
                            }
                            return result;
                        });

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> casper.revertInactivityLeak(boundary, crashing));
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "brevert_" + epoch + "_" + hex),
                "the revert intent marker must survive the partial revert");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "delta_" + epoch + "_" + hex),
                "the delta row must still be present before the retry");

        casper.revertInactivityLeak(boundary, store);

        assertEquals(pre, store.getStakeDeposit(pubkey).getAmount(),
                "the retried revert completes instead of treating its own removed mint as a newer leak");
        assertEquals(pre, sumBonds(), "the original bonded value is restored");
    }

    private BigInteger sumBonds() throws Exception {
        BigInteger sum = BigInteger.ZERO;
        for (net.bigtai.core.StakeBond bond : store.getStakeBonds(pubkey)) {
            sum = sum.add(bond.getAmount());
        }
        return sum;
    }

    /** The boundary the leak normalizes to (package-private in CasperService). */
    private Block canonicalLeakBoundary(long epoch, Block boundary) throws Exception {
        java.lang.reflect.Method m = CasperService.class.getDeclaredMethod("canonicalLeakBoundary",
                long.class, Block.class, net.bigtai.store.BlockStoreInterface.class);
        m.setAccessible(true);
        return (Block) m.invoke(casper, epoch, boundary, store);
    }

    /** A minimal confirmed block row so {@code getStakeBonds} includes the bond. */
    private void insertConfirmedBlockRow(Sha256Hash hash, long height) throws SQLException {
        try (java.sql.PreparedStatement s = store.getConnection().prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash, blocktype, "
                        + "chainlength, chainlengthlastupdate, confirmed, solid, inserttime) "
                        + "VALUES (?, ?, ?, ?, ?, 'BLOCKTYPE_STAKE', 0, 0, TRUE, 2, 0)")) {
            s.setBytes(1, hash.getBytes());
            s.setLong(2, height);
            s.setBytes(3, new byte[] { 0 });
            s.setBytes(4, Sha256Hash.ZERO_HASH.getBytes());
            s.setBytes(5, Sha256Hash.ZERO_HASH.getBytes());
            s.executeUpdate();
        }
    }

    /** A true epoch-boundary beacon whose reward ancestry anchors the leak. */
    private Block boundaryBeacon(long epoch) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength((epoch + 1) * params.getSlotsPerEpoch());
        ri.setPrevRewardHash(genesis.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        store.put(b);
        // The replacement bond minted by the leak lives in this block, and
        // getStakeBonds only joins CONFIRMED blocks (the leak boundary of a
        // confirmed epoch is confirmed in production).
        store.updateBlockEvaluationConfirmed(b.getHash(), true);
        return b;
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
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
