package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.StateCodec;

/**
 * DB-optional coverage of the PostgreSQL {@code snapshot_staging} /
 * {@code snapshot_apply_state} implementation (A.10). Skipped when no local
 * PostgreSQL is reachable, following the existing scratch-DB convention.
 */
class SnapshotImportStoreDbTest {

    private static final String SCRATCH_DB = "bigtangle_snapshot_import_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final String DOMAIN = "pos_state:demo";

    private Connection conn;
    private PostgreSQLFullBlockStore store;
    private PostgreSQLSnapshotImportStore importStore;

    @BeforeEach
    void setUp() throws Exception {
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
            } catch (SQLException ignored) {
                // best effort
            }
        }
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        store = new PostgreSQLFullBlockStore(TestParams.get(), conn);
        store.create();
        importStore = new PostgreSQLSnapshotImportStore(store);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (store != null) {
            store.close();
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

    private static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 17 + i + 1);
        }
        return out;
    }

    private static byte[] posKey(String key) {
        return new StateCodec.Writer().str(key).toBytes();
    }

    private static StagedRow row(String key, byte[] value) {
        StateCodec.Writer valueWriter = new StateCodec.Writer();
        if (value == null) {
            valueWriter.u8(0);
        } else {
            valueWriter.u8(1).bytes(value);
        }
        return new StagedRow(DOMAIN, posKey(key), valueWriter.toBytes());
    }

    @Test
    void stagingSwapMarkersAndOrphanDiscardRoundTrip() throws Exception {
        byte[] sid1 = hash(1);
        byte[] sid2 = hash(2);
        byte[] checkpointHash = hash(3);
        List<StagedRow> rows = List.of(row("b-key", new byte[] { 2 }), row("a-key", new byte[] { 1 }));

        importStore.stage(sid1, rows);
        importStore.stage(sid1, rows); // idempotent: same identity, no duplicate rows

        List<byte[]> ids = importStore.listStagedSnapshotIds();
        assertEquals(1, ids.size());
        assertArrayEquals(sid1, ids.get(0));

        List<StagedRow> read = importStore.readStaged(sid1);
        assertEquals(2, read.size());
        assertArrayEquals(posKey("a-key"), read.get(0).leafKey,
                "readStaged is ordered by leaf_key unsigned");
        assertArrayEquals(posKey("b-key"), read.get(1).leafKey);
        assertArrayEquals(SnapshotRecords.stagedHash(rows),
                SnapshotRecords.stagedHash(read));

        // row_ordinal is deterministic 0-based per domain sorted by leaf_key.
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT leaf_key, row_ordinal FROM snapshot_staging"
                        + " WHERE snapshot_id = ? AND store_name = ? ORDER BY leaf_key ASC")) {
            ps.setBytes(1, sid1);
            ps.setString(2, SnapshotImportStore.CORE_STORE_NAME);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertArrayEquals(posKey("a-key"), rs.getBytes(1));
                assertEquals(0L, rs.getLong(2));
                assertTrue(rs.next());
                assertArrayEquals(posKey("b-key"), rs.getBytes(1));
                assertEquals(1L, rs.getLong(2));
            }
        }

        // swap in one transaction: replaces the live pos_state service and
        // writes the local applied marker.
        importStore.swapStaged(sid1, checkpointHash, 5000L);
        assertArrayEquals(new byte[] { 1 }, store.getPosState("demo", "a-key"));
        assertArrayEquals(new byte[] { 2 }, store.getPosState("demo", "b-key"));
        SnapshotImportStore.AppliedMarker marker = importStore.readAppliedMarker();
        assertNotNull(marker);
        assertTrue(marker.matches(sid1, checkpointHash, 5000L));
        importStore.swapStaged(sid1, checkpointHash, 5000L); // idempotent
        assertArrayEquals(new byte[] { 1 }, store.getPosState("demo", "a-key"));

        // orphan discard: keep S while a COMMITTED journal names it; delete all otherwise.
        importStore.stage(sid2, List.of(row("c-key", new byte[] { 3 })));
        assertEquals(2, importStore.listStagedSnapshotIds().size());
        importStore.discardOrphanStaging(sid1);
        assertEquals(1, importStore.listStagedSnapshotIds().size());
        assertArrayEquals(sid1, importStore.listStagedSnapshotIds().get(0));
        importStore.discardOrphanStaging(null);
        assertTrue(importStore.listStagedSnapshotIds().isEmpty());

        importStore.stage(sid1, rows);
        importStore.discardStaging(sid1);
        assertTrue(importStore.listStagedSnapshotIds().isEmpty());

        importStore.writeAppliedMarker(SnapshotRecords.ZERO_HASH, checkpointHash, 5000L);
        marker = importStore.readAppliedMarker();
        assertNotNull(marker);
        assertTrue(marker.matches(SnapshotRecords.ZERO_HASH, checkpointHash, 5000L));
        importStore.clearAppliedMarker();
        assertNull(importStore.readAppliedMarker());
    }

    @Test
    void stagingReplacesPriorRowsAndIsolatesOtherSnapshots() throws Exception {
        byte[] sid1 = hash(31);
        byte[] sid2 = hash(32);
        List<StagedRow> superset = List.of(
                row("a-key", new byte[] { 1 }),
                row("b-key", new byte[] { 2 }),
                row("c-key", new byte[] { 3 }));
        importStore.stage(sid1, superset);
        importStore.stage(sid2, List.of(row("x-key", new byte[] { 9 })));

        List<StagedRow> smaller = List.of(row("b-key", new byte[] { 4 }));
        importStore.stage(sid1, smaller);

        List<StagedRow> staged = importStore.readStaged(sid1);
        assertEquals(1, staged.size(),
                "re-stage must not retain keys absent from the new input: " + staged.size());
        assertArrayEquals(posKey("b-key"), staged.get(0).leafKey);
        assertArrayEquals(row("b-key", new byte[] { 4 }).leafValue,
                staged.get(0).leafValue);
        assertArrayEquals(SnapshotRecords.stagedHash(smaller),
                SnapshotRecords.stagedHash(staged));

        List<StagedRow> other = importStore.readStaged(sid2);
        assertEquals(1, other.size(), "another snapshot id must remain isolated");
        assertArrayEquals(posKey("x-key"), other.get(0).leafKey);
        assertArrayEquals(row("x-key", new byte[] { 9 }).leafValue,
                other.get(0).leafValue);
    }
}
