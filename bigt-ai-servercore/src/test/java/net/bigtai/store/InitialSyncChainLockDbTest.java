package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.LockObject;
import net.bigtai.server.service.CasperService;

/**
 * H-2 against a REAL PostgreSQL store: initial sync takes the same persisted
 * chain lock as the chain driver (it no longer calls {@code deleteAllLockobject}
 * and pull-connects unguarded), and the reconcile path releases it after an
 * adoption that invalidates abandoned checkpoint rows.
 *
 * <p>Also pins the reentrancy contract: initial sync holds the lock for its
 * whole body and calls {@code updateChain()} inside, which must not silently
 * skip (the persisted row is not reentrant by itself).
 */
public class InitialSyncChainLockDbTest {

    private static final String DB = "bigtangle_init_sync_lock";
    private static final String LOCK = BlockStoreService.CHAIN_LOCK_ID;
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        params = TestParams.get();
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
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
        store = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() {
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    /**
     * The old initial sync started with {@code deleteAllLockobject()}, which
     * could steal a live driver's chain row. The new boundary must respect a
     * live owner and leave its row alone.
     */
    @Test
    public void initialSyncDoesNotStealALiveChainLock() throws Exception {
        store.insertLockobject(new LockObject(LOCK, System.currentTimeMillis()));
        AtomicBoolean ran = new AtomicBoolean(false);

        BlockStoreService.runWithChainLock(store, LOCK, BlockStoreService.CHAIN_LOCK_TIME_MS,
                () -> ran.set(true));

        assertFalse(ran.get(), "a live chain driver owns the pass");
        assertNotNull(store.selectLockobject(LOCK), "the owner's lock row must survive");
    }

    /** A stale row is still replaced so a crashed driver cannot wedge startup. */
    @Test
    public void initialSyncReplacesAStaleChainLockAndReleasesIt() throws Exception {
        store.insertLockobject(new LockObject(LOCK, System.currentTimeMillis() - 2_000_000L));
        AtomicBoolean ran = new AtomicBoolean(false);

        BlockStoreService.runWithChainLock(store, LOCK, BlockStoreService.CHAIN_LOCK_TIME_MS,
                () -> ran.set(true));

        assertTrue(ran.get());
        assertNull(store.selectLockobject(LOCK), "the initial-sync pass releases its own row");
    }

    /**
     * The initial-sync body holds the lock and calls {@code updateChain()},
     * which takes it again on the same thread. The nested acquisition must run
     * the nested action and must NOT delete the row while the outer holder is
     * still working.
     */
    @Test
    public void theChainLockIsReentrantForTheInitialSyncBody() throws Exception {
        AtomicBoolean nestedRan = new AtomicBoolean(false);
        AtomicBoolean rowStillHeld = new AtomicBoolean(false);

        BlockStoreService.runWithChainLock(store, LOCK, BlockStoreService.CHAIN_LOCK_TIME_MS, () -> {
            BlockStoreService.runWithChainLock(store, LOCK, BlockStoreService.CHAIN_LOCK_TIME_MS,
                    () -> nestedRan.set(true));
            rowStillHeld.set(store.selectLockobject(LOCK) != null);
        });

        assertTrue(nestedRan.get(), "the nested updateChain() pass must not be skipped");
        assertTrue(rowStillHeld.get(), "the inner release must not drop the outer holder's row");
        assertNull(store.selectLockobject(LOCK), "the outer holder releases after the body");
    }

    /**
     * Acceptance: after a reconcile that adopts a branch and invalidates the
     * abandoned branch's checkpoints, the lock row is gone and the invalidated
     * checkpoint rows are gone (while the finalized genesis row survives).
     */
    @Test
    public void reconcileReleasesTheLockAndDropsInvalidatedCheckpoints() throws Exception {
        Sha256Hash genesis = UtilGeneseBlock.createGenesis(params).getHash();
        store.put(UtilGeneseBlock.createGenesis(params));
        store.savePosState("casper", "ckpt_0",
                (genesis.toString() + ",true,true").getBytes(StandardCharsets.UTF_8));
        Sha256Hash abandoned = Sha256Hash.of("abandoned-branch".getBytes());
        store.savePosState("casper", "ckpt_9",
                (abandoned.toString() + ",true,false").getBytes(StandardCharsets.UTF_8));

        CasperService casper = new CasperService();
        setField(casper, "networkParameters", params);
        // The in-memory map only knows the finalized genesis checkpoint, which
        // must survive the sweep.
        @SuppressWarnings("unchecked")
        Map<Long, CasperService.Checkpoint> checkpoints =
                (Map<Long, CasperService.Checkpoint>) field(casper, "checkpoints");
        checkpoints.put(0L, checkpoint(genesis, 0, true));

        // Exactly what the adopt path does while it holds the chain lock.
        BlockStoreService.runWithChainLock(store, LOCK, BlockStoreService.CHAIN_LOCK_TIME_MS, () -> {
            casper.invalidateCheckpointsFrom(1L, store);
        });

        assertNull(store.selectLockobject(LOCK), "the reconcile lock is released after the adoption");
        assertNull(store.getPosState("casper", "ckpt_9"),
                "the abandoned branch's checkpoint row is gone");
        assertEquals(genesis.toString() + ",true,true",
                new String(store.getPosState("casper", "ckpt_0"), StandardCharsets.UTF_8),
                "the finalized checkpoint survives");
    }

    private static CasperService.Checkpoint checkpoint(Sha256Hash hash, long epoch, boolean finalized)
            throws Exception {
        java.lang.reflect.Constructor<CasperService.Checkpoint> ctor =
                CasperService.Checkpoint.class.getDeclaredConstructor(Sha256Hash.class, long.class);
        ctor.setAccessible(true);
        CasperService.Checkpoint cp = ctor.newInstance(hash, epoch);
        Field justified = CasperService.Checkpoint.class.getDeclaredField("justified");
        justified.setAccessible(true);
        justified.setBoolean(cp, true);
        Field fin = CasperService.Checkpoint.class.getDeclaredField("finalized");
        fin.setAccessible(true);
        fin.setBoolean(cp, finalized);
        return cp;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }
}
