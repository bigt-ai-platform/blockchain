package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.StakeRecord;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.L0ConsensusFixGate;

/**
 * K2/F-02: the central convergence proof for per-epoch withdrawals. Two
 * independent PostgreSQL schemas receive the SAME stake table; one node confirms
 * once (one bulk call), the other confirms N times at the same chain epoch. The
 * stores must end identical, release exactly {@code churnLimit(n)} rows, and a
 * second call at the same epoch must release nothing.
 *
 * <p>Skipped when no PostgreSQL is reachable (same convention as
 * {@link TwoNodeConvergenceDbTest}).
 */
public class WithdrawalChurnConvergenceDbTest {

    private static final String DB_X = "bigtangle_churn_node_x";
    private static final String DB_Y = "bigtangle_churn_node_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final int DEPOSITS = 10;
    private static final long EPOCH = 10;

    private NetworkParameters params;
    private Connection connX;
    private Connection connY;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private StakeService stakeService;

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
        connX = DriverManager.getConnection(base + DB_X, USER, PASSWORD);
        connY = DriverManager.getConnection(base + DB_Y, USER, PASSWORD);
        params = TestParams.get();
        storeX = new PostgreSQLFullBlockStore(params, connX);
        storeY = new PostgreSQLFullBlockStore(params, connY);
        storeX.create();
        storeY.create();
        stakeService = newStakeService();

        for (int i = 1; i <= DEPOSITS; i++) {
            storeX.saveStakeDeposit(record(i));
            storeY.saveStakeDeposit(record(i));
        }
    }

    @AfterEach
    public void tearDown() throws Exception {
        System.clearProperty(L0ConsensusFixGate.WITHDRAWAL_EPOCH_PROPERTY);
        System.clearProperty(L0ConsensusFixGate.STATE_TRANSITION_EPOCH_PROPERTY);
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    public void oneBulkConfirmAndNConfirmationsProduceTheSameStore() throws Exception {
        System.setProperty(L0ConsensusFixGate.WITHDRAWAL_EPOCH_PROPERTY, String.valueOf(EPOCH));
        System.setProperty(L0ConsensusFixGate.STATE_TRANSITION_EPOCH_PROPERTY, "0");
        long slotsPerEpoch = params.getSlotsPerEpoch();

        // Drive the LIVE confirm vehicle (PosTransitionService.applyConfirmed),
        // not StakeService.processWithdrawals directly (sixth-review finding 6).
        // Node X: one bulk confirmation at epoch 10.
        net.bigtai.server.service.PosTransitionService.applyConfirmed(stakeService,
                java.util.List.of(), EPOCH, slotsPerEpoch, EPOCH, null, storeX);
        // Node Y: ten separate confirmations at the SAME epoch.
        for (int i = 0; i < DEPOSITS; i++) {
            net.bigtai.server.service.PosTransitionService.applyConfirmed(stakeService,
                    java.util.List.of(), EPOCH, slotsPerEpoch, EPOCH, null, storeY);
        }

        long churn = StakeService.churnLimit(DEPOSITS);
        assertEquals(DEPOSITS - churn, storeX.getAllStakeDeposits().size());
        assertEquals(digest(storeX), digest(storeY),
                "batch shape must not change the released set");
        assertEquals(0L, releasedAfterAnotherConfirm(storeX, slotsPerEpoch),
                "a second call at the same epoch releases nothing");
        assertEquals(0L, releasedAfterAnotherConfirm(storeY, slotsPerEpoch),
                "a second call at the same epoch releases nothing");
        assertNotNull(storeX.getPosState(StakeService.WITHDRAW_SERVICE, "rel_" + EPOCH));
    }

    @Test
    public void aFinalityJumpProcessesEveryIntermediateEpoch() throws Exception {
        System.setProperty(L0ConsensusFixGate.WITHDRAWAL_EPOCH_PROPERTY, "10");
        System.setProperty(L0ConsensusFixGate.STATE_TRANSITION_EPOCH_PROPERTY, "0");

        // Node X advances its local finality one epoch at a time; node Y jumps
        // straight to 12. The release epoch is derived from the confirming
        // beacon (12) but each node catches up every epoch from the cursor, so
        // neither skips rel_11.
        net.bigtai.server.service.PosTransitionService.applyConfirmed(stakeService,
                java.util.List.of(), 10L, params.getSlotsPerEpoch(), 10L, null, storeX);
        net.bigtai.server.service.PosTransitionService.applyConfirmed(stakeService,
                java.util.List.of(), 12L, params.getSlotsPerEpoch(), 12L, null, storeX);
        net.bigtai.server.service.PosTransitionService.applyConfirmed(stakeService,
                java.util.List.of(), 12L, params.getSlotsPerEpoch(), 12L, null, storeY);

        assertEquals(digest(storeX), digest(storeY),
                "a finality jump must not change which epoch tranches are released");
        assertNotNull(storeX.getPosState(StakeService.WITHDRAW_SERVICE, "rel_11"),
                "the intermediate epoch a jumping node skipped is still processed");
        assertNotNull(storeY.getPosState(StakeService.WITHDRAW_SERVICE, "rel_11"));
        assertNotNull(storeX.getPosState(StakeService.WITHDRAW_SERVICE, "rel_12"));
    }

    private long releasedAfterAnotherConfirm(PostgreSQLFullBlockStore store, long slotsPerEpoch) throws Exception {
        int before = store.getAllStakeDeposits().size();
        net.bigtai.server.service.PosTransitionService.applyConfirmed(stakeService,
                java.util.List.of(), EPOCH, slotsPerEpoch, EPOCH, null, store);
        return before - (long) store.getAllStakeDeposits().size();
    }

    private String digest(PostgreSQLFullBlockStore store) throws Exception {
        List<StakeRecord> rows = new ArrayList<>(store.getAllStakeDeposits());
        rows.sort(Comparator.comparing(r -> Utils.HEX.encode(r.getPubkey())));
        StringBuilder sb = new StringBuilder();
        for (StakeRecord r : rows) {
            sb.append(Utils.HEX.encode(r.getPubkey())).append(':').append(r.getAmount())
                    .append(':').append(r.getWithdrawableEpoch()).append(';');
        }
        sb.append("rel=").append(new String(store.getPosState(StakeService.WITHDRAW_SERVICE,
                "rel_" + EPOCH), java.nio.charset.StandardCharsets.UTF_8));
        return sb.toString();
    }

    private StakeRecord record(int i) {
        StakeRecord r = new StakeRecord(new byte[] { (byte) i }, BigInteger.valueOf(100), null);
        r.setActivatedEpoch(-1); // this test exercises release, not deposit activation
        r.setWithdrawableEpoch(1);
        return r;
    }

    private StakeService newStakeService() throws Exception {
        StakeService service = new StakeService();
        set(service, "networkParameters", params);
        set(service, "serverConfiguration", null);
        return service;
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
