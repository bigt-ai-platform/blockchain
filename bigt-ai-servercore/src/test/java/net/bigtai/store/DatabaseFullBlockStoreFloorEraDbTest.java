package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.AncestryCheckpointIndex;
import net.bigtai.server.service.BranchFacts;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/**
 * C6 era threading on the real {@link PostgreSQLFullBlockStore} live
 * validation-mode active-set path: an era-7 verified local floor with no
 * pre-floor block bodies is accepted when the store carries the configured
 * era, an explicit era mismatch fails closed, and an era-0 floor/no-era store
 * keeps its previous behavior.
 */
public class DatabaseFullBlockStoreFloorEraDbTest {

    private static final String SCRATCH_DB = "bigtangle_dbfbs_floor_era_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final long SLOTS = 8L;
    private static final long FOLD_CL = 9 * AncestryCheckpointIndex.CHECKPOINT_STRIDE;
    private static final long CL = 10_000L;
    private static final long TIP = 10 * AncestryCheckpointIndex.CHECKPOINT_STRIDE;

    private NetworkParameters params;
    private Connection conn;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException e) {
                // best effort
            }
        }
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        store = new PostgreSQLFullBlockStore(params, conn);
        store.create();
        store.updateDatabse();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    private static Sha256Hash beacon(long cl) {
        return Sha256Hash.of(ByteBuffer.allocate(8).putLong(cl).array());
    }

    private static String fact(long cl) {
        return "C|1\nR|" + cl + "|" + (cl % SLOTS == 0 ? '1' : '0') + "|" + beacon(cl - 1) + "\n";
    }

    private void seedFloorAndFacts(long floorEra, Long configuredEra) throws Exception {
        VerifiedFloorFixture f = new VerifiedFloorFixture(params, CL, CL / SLOTS, CL * SLOTS,
                floorEra, beacon(CL), SnapshotFloor.FLOOR_SOURCE_LOCAL,
                List.of(new FloorTerminator.BeaconRow(beacon(CL).getBytes(), CL, CL / SLOTS, true)),
                List.of(), List.of()).seed();
        for (Map.Entry<String, byte[]> e : f.pos.entrySet()) {
            int slash = e.getKey().indexOf('/');
            store.savePosState(e.getKey().substring(0, slash),
                    e.getKey().substring(slash + 1), e.getValue());
        }
        store.setSnapshotExpectedEraId(configuredEra);
        for (long cl = FOLD_CL + 1; cl <= TIP; cl++) {
            store.savePosState(BranchFacts.SERVICE, "b_" + beacon(cl),
                    fact(cl).getBytes(StandardCharsets.UTF_8));
        }
        String fold = "V|2\nH|" + beacon(FOLD_CL) + "|" + FOLD_CL + "|-1|-1|0\nG|1\n";
        store.savePosState("ancckpt", "fold_" + beacon(FOLD_CL),
                fold.getBytes(StandardCharsets.UTF_8));
    }

    private List<net.bigtai.core.StakeRecord> readValidationActiveSet() throws Exception {
        return store.getActiveStakeDepositsOnAncestryForValidation(0L, beacon(TIP), null);
    }

    @Test
    public void eraNVerifiedFloorIsAcceptedByConfiguredEraStore() throws Exception {
        seedFloorAndFacts(7L, 7L);
        assertTrue(readValidationActiveSet().isEmpty(),
                "an era-7 store must read through its verified floor without pre-floor bodies");
    }

    @Test
    public void eraMismatchFailsClosed() throws Exception {
        seedFloorAndFacts(7L, 0L);
        assertThrows(TransientCheckException.class, this::readValidationActiveSet,
                "an explicit/configured era mismatch must defer, never decide differently");
    }

    @Test
    public void eraZeroFloorKeepsNoEraBehavior() throws Exception {
        seedFloorAndFacts(0L, null);
        assertEquals(0, readValidationActiveSet().size(),
                "era-0/no-era behavior must be unchanged");
    }

    private static Connection openOrSkip(String base) {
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
