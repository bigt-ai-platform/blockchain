package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.TestParams;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;

/**
 * {@link SnapshotNodeLocalReset} against a real store: every Node-local
 * {@code pos_state} service, Node-local key prefix and Node-local table is
 * cleared; Include/Derived rows and the preserved node configuration stay.
 *
 * <p>The manifest drives the reset, so the test also pins that the Node-local
 * class set contains the L1 order caches ({@code bridge_light_client},
 * {@code bridge_certificate}) and the gossip caches, and that no Include prefix
 * of a Mixed service is ever deleted.</p>
 */
class SnapshotNodeLocalResetDbTest {

    private static final String SCRATCH_DB = "bigtangle_snapshot_nodelocal_reset_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private Connection conn;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = openOrSkip(base)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
                s.execute("CREATE DATABASE " + SCRATCH_DB);
            }
        }
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        store = new PostgreSQLFullBlockStore(params, conn);
        store.create();
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            try {
                store.close();
            } catch (RuntimeException ignored) {
                // best effort
            }
        }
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

    private long count(String table) throws SQLException {
        try (Statement s = conn.createStatement();
                ResultSet rs = s.executeQuery("SELECT count(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void insertSubtanglePermission() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO subtangle_permission (pubkey, userdataPubkey, status)"
                        + " VALUES (?, ?, ?)")) {
            ps.setString(1, "pk");
            ps.setString(2, "ud");
            ps.setString(3, "1");
            ps.executeUpdate();
        }
    }

    private void insertTransactionStatus() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO transactionstatus (txhash, status, blockhash, chainlength, address,"
                        + " createdtime, updatedtime) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, new byte[] {1, 2, 3});
            ps.setString(2, "OK");
            ps.setBytes(3, new byte[] {4, 5});
            ps.setLong(4, 7L);
            ps.setString(5, "addr");
            ps.setLong(6, 0L);
            ps.setLong(7, 0L);
            ps.executeUpdate();
        }
    }

    private Set<String> keys(String service, String prefix) throws BlockStoreException {
        return store.getPosStateKeysByServicePrefix(service, prefix);
    }

    @Test
    void clearsNodeLocalStateAndKeepsIncludeRowsAndConfiguration() throws Exception {
        // Node-local services (caches).
        store.savePosState("bridge_light_client", "current:L0", new byte[] {1});
        store.savePosState("bridge_light_client", "bootstrap:L0", new byte[] {2});
        store.savePosState("bridge_certificate", "cert:L0:9:x", new byte[] {3});
        store.savePosState("casper", "ckpt_7", new byte[] {4});
        store.savePosState("attestation", "att_01_pk", new byte[] {5});
        store.savePosState("duty", "proposed_slot", new byte[] {6});
        store.savePosState("consensusinvalid", "hash|prev|1", new byte[] {7});
        // Preserved: the import's own floor records.
        store.savePosState("snapfloor", "floor", new byte[] {8});
        store.savePosState("snapfloor", "membership", new byte[] {9});
        // Mixed services: the Node-local prefix goes, the Include prefix stays.
        store.savePosState("withdraw", "cursor", new byte[] {10});
        store.savePosState("withdraw", "rel_beacon", new byte[] {11});
        store.savePosState("pos", "slotsight_a", new byte[] {12});
        store.savePosState("pos", "issuedlock_b", new byte[] {13});
        store.savePosState("leak", "pending_5", new byte[] {14});
        store.savePosState("leak", "leakb_5", new byte[] {15});
        // Derived (rebuilt on demand): left alone.
        store.savePosState("valkey", "abc", new byte[] {16});

        insertSubtanglePermission();
        insertTransactionStatus();
        long settingsBefore = count("settings");
        long stagingBefore = count("snapshot_staging");
        long applyBefore = count("snapshot_apply_state");

        SnapshotNodeLocalReset.Report report = SnapshotNodeLocalReset.reset(store);

        // Node-local services are empty.
        assertTrue(keys("bridge_light_client", "").isEmpty(), "L1 order light-client mirror");
        assertTrue(keys("bridge_certificate", "").isEmpty());
        assertTrue(keys("casper", "").isEmpty());
        assertTrue(keys("attestation", "").isEmpty());
        assertTrue(keys("duty", "").isEmpty());
        assertTrue(keys("consensusinvalid", "").isEmpty());
        assertTrue(report.services().contains("bridge_light_client"));
        assertTrue(report.services().contains("casper"));

        // The floor the import wrote survives.
        assertEquals(Set.of("floor", "membership"), keys("snapfloor", ""),
                "snapfloor is Node-local but holds the import's own floor records");
        assertFalse(report.services().contains("snapfloor"));

        // Node-local prefixes of Mixed services are cleared, Include prefixes stay.
        assertTrue(keys("withdraw", "cursor").isEmpty());
        assertEquals(Set.of("rel_beacon"), keys("withdraw", ""));
        assertTrue(keys("pos", "slotsight_").isEmpty());
        assertEquals(Set.of("issuedlock_b"), keys("pos", ""));
        assertTrue(keys("leak", "pending_").isEmpty());
        assertEquals(Set.of("leakb_5"), keys("leak", ""));
        assertEquals(Set.of("leak/pending_", "pos/slotsight_", "pos/usedslot_",
                "withdraw/cursor"), new java.util.TreeSet<>(report.prefixes()));

        // Derived rows are untouched (rebuilt on demand, not caches).
        assertEquals(Set.of("abc"), keys("valkey", ""));
        assertFalse(report.services().contains("valkey"));

        // Node-local tables are emptied.
        assertEquals(0L, count("subtangle_permission"));
        assertEquals(0L, count("transactionstatus"));
        assertEquals(2L, report.tableRows(), "two Node-local table rows deleted");
        assertTrue(report.tables().contains("subtangle_permission"));
        assertTrue(report.tables().contains("transactionstatus"));

        // Configuration and import protocol state are untouched.
        assertEquals(settingsBefore, count("settings"));
        assertEquals(stagingBefore, count("snapshot_staging"));
        assertEquals(applyBefore, count("snapshot_apply_state"));
        for (String preserved : SnapshotNodeLocalReset.PRESERVED_TABLES) {
            assertFalse(report.tables().contains(preserved), preserved);
        }
        assertTrue(report.totalRows() >= 12, "deleted rows reported: " + report.totalRows());
    }

    /** A second reset is a no-op (idempotent), like the import protocol requires. */
    @Test
    void resetIsIdempotent() throws Exception {
        store.savePosState("attestation", "att_01_pk", new byte[] {1});
        insertSubtanglePermission();

        SnapshotNodeLocalReset.Report first = SnapshotNodeLocalReset.reset(store);
        SnapshotNodeLocalReset.Report second = SnapshotNodeLocalReset.reset(store);

        assertEquals(1L, first.serviceRows());
        assertEquals(1L, first.tableRows());
        assertEquals(0L, second.totalRows(), "nothing left to clear");
    }

    /**
     * Missing Node-local tables (a module this chain does not provision, e.g.
     * {@code notification_*}) are skipped, not an error.
     */
    @Test
    void missingNodeLocalTablesAreSkipped() throws Exception {
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE subtangle_permission");
        }
        SnapshotNodeLocalReset.Report report = SnapshotNodeLocalReset.reset(store);
        assertTrue(report.tables().contains("subtangle_permission"));
        assertEquals(0L, report.tableRows());
    }

    /** Fails closed on a store without SQL access to the Node-local tables. */
    @Test
    void nonJdbcStoreIsRefused() {
        assertThrows(BlockStoreException.class,
                () -> SnapshotNodeLocalReset.reset(mock(BlockStoreInterface.class)));
        assertThrows(IllegalArgumentException.class, () -> SnapshotNodeLocalReset.reset(null));
    }

    /** The manifest class set the reset is driven by. */
    @Test
    void manifestNodeLocalSetCoversTheOrderCaches() {
        Set<String> nodeLocalServices = new java.util.TreeSet<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_SERVICE
                    && e.classCode() == CoverageEntry.CLASS_NODE_LOCAL) {
                nodeLocalServices.add(e.name());
            }
        }
        assertTrue(nodeLocalServices.containsAll(Set.of("bridge_light_client",
                "bridge_certificate", "casper", "attestation", "duty", "slash",
                "consensusinvalid", "reject", "snapfloor")), nodeLocalServices.toString());
        assertEquals(Set.of("snapfloor"), SnapshotNodeLocalReset.PRESERVED_SERVICES);
    }
}
