package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.VerifiedFloorFixture;

/**
 * R20/B23 and B16: pre-window {@code blocks}/{@code txreward}/{@code brfact}
 * cleanup against a real PostgreSQL store. Skipped when PostgreSQL is not
 * reachable (same convention as the other Db tests).
 */
public class HistoryWindowPruneDbTest {

    private static final String SCRATCH_DB = "bigtangle_history_window_prune_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long slots;
    private long window;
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
        params.setSlotsPerEpoch(SnapshotConstants.SLOTS_PER_EPOCH);
        slots = params.getSlotsPerEpoch();
        window = SnapshotConstants.wConfirmed(slots);
        store = new PostgreSQLFullBlockStore(params, conn);
        store.create();
        store.updateDatabse();
        // Drop any genesis seed rows written by store creation so each test
        // controls the exact pre-window/boundary header and reward set.
        try (Statement s = conn.createStatement()) {
            s.execute("DELETE FROM blocks");
            s.execute("DELETE FROM txreward");
            s.execute("DELETE FROM pos_state");
        }
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void anchorPresentDeletesBelowWindowAndKeepsBoundaryRecords() throws Exception {
        long checkpointCl = window + 100L;
        long cutoff = checkpointCl - window; // 100
        Sha256Hash checkpoint = hash(1);
        saveAnchor(checkpoint, checkpointCl);
        saveFloorRecords(checkpoint, checkpointCl, cutoff);

        for (long cl : new long[] { 0, 40, cutoff - 1, cutoff, cutoff + 50 }) {
            insertBlock(hash((int) (100 + cl)), cl);
            insertReward(hash((int) (200 + cl)), cl);
        }
        insertBlock(hash(999), -2L); // proposal conflict / side-branch marker

        HistoryWindowPruner.Result result = HistoryWindowPruner.pruneFinalizedWindow(
                store, checkpoint, checkpointCl, slots);
        assertFalse(result.deferred(), result.reason());
        assertEquals(3, result.headerRowsPruned(), "chainlength 0, 40 and 99 are pre-window");
        assertEquals(3, result.rewardRowsPruned());

        assertEquals(Set.of(cutoff, cutoff + 50, -2L), blockChainlengths());
        assertEquals(Set.of(cutoff, cutoff + 50), rewardChainlengths());
        assertFloorRecordsRetained(checkpoint, cutoff);

        HistoryWindowPruner.Result repeat = HistoryWindowPruner.pruneFinalizedWindow(
                store, checkpoint, checkpointCl, slots);
        assertFalse(repeat.deferred());
        assertEquals(0, repeat.totalRowsPruned(), "repeat pass is idempotent");
    }

    @Test
    public void missingOrMismatchedAnchorRefusesDeletionUntilMatchingRecordExists() throws Exception {
        long checkpointCl = window + 100L;
        long cutoff = checkpointCl - window;
        Sha256Hash checkpoint = hash(2);
        for (long cl : new long[] { 10, cutoff - 1, cutoff }) {
            insertBlock(hash((int) (300 + cl)), cl);
            insertReward(hash((int) (400 + cl)), cl);
        }

        HistoryWindowPruner.Result missing = HistoryWindowPruner.pruneFinalizedWindow(
                store, checkpoint, checkpointCl, slots);
        assertTrue(missing.deferred());
        assertTrue(missing.reason().contains("missing"), missing.reason());
        assertEquals(0, missing.headerRowsPruned());
        assertEquals(0, missing.rewardRowsPruned());
        assertEquals(Set.of(10L, cutoff - 1, cutoff), blockChainlengths());
        assertEquals(Set.of(10L, cutoff - 1, cutoff), rewardChainlengths());

        // An anchor for the right anchor chainlength but a different checkpoint
        // hash still refuses deletion.
        new SnapfloorState(store).saveHeaderChainAnchor(new HeaderChainAnchor(
                checkpointCl, rawHash(77), SnapshotConstants.expectedHeaderAnchorChainlength(
                        checkpointCl, slots), rawHash(78)));
        HistoryWindowPruner.Result mismatched = HistoryWindowPruner.pruneFinalizedWindow(
                store, checkpoint, checkpointCl, slots);
        assertTrue(mismatched.deferred());
        assertTrue(mismatched.reason().contains("mismatch"), mismatched.reason());
        assertEquals(Set.of(10L, cutoff - 1, cutoff), blockChainlengths());
        assertEquals(Set.of(10L, cutoff - 1, cutoff), rewardChainlengths());

        saveAnchor(checkpoint, checkpointCl);
        HistoryWindowPruner.Result ok = HistoryWindowPruner.pruneFinalizedWindow(
                store, checkpoint, checkpointCl, slots);
        assertFalse(ok.deferred(), ok.reason());
        assertEquals(2, ok.headerRowsPruned());
        assertEquals(2, ok.rewardRowsPruned());
        assertEquals(Set.of(cutoff), blockChainlengths());
        assertEquals(Set.of(cutoff), rewardChainlengths());
        assertNotNull(new SnapfloorState(store).loadHeaderChainAnchor(
                SnapshotConstants.expectedHeaderAnchorChainlength(checkpointCl, slots)));
    }

    @Test
    public void brfactCleanupDeletesOnlyPreWindowUnderCoveringFoldAndKeepsMissingHeaders()
            throws Exception {
        long checkpointCl = window + 100L;
        long cutoff = checkpointCl - window;
        Sha256Hash checkpoint = hash(3);
        saveAnchor(checkpoint, checkpointCl);
        saveFold(checkpoint, checkpointCl);

        Sha256Hash below = hash(10);
        Sha256Hash maxBelow = hash(11);
        Sha256Hash boundary = hash(12);
        Sha256Hash above = hash(13);
        Sha256Hash missingHeader = hash(14);
        Sha256Hash negative = hash(15);
        insertBlock(below, 50L);
        insertBlock(maxBelow, cutoff - 1);
        insertBlock(boundary, cutoff);
        insertBlock(above, cutoff + 50);
        insertBlock(negative, -1L);

        String txKey = "tx_" + hash(50) + "_" + hex(below);
        String xiKey = "xi_" + hex(hash(51)) + ":7:" + hex(maxBelow);
        store.savePosState("brfact", "b_" + hex(below), new byte[] { 1 });
        store.savePosState("brfact", "a_" + hex(maxBelow), new byte[] { 1 });
        store.savePosState("brfact", "xn_" + hex(boundary), new byte[] { 1 });
        store.savePosState("brfact", "ti_" + hex(above), new byte[] { 1 });
        store.savePosState("brfact", txKey, new byte[] { 1 });
        store.savePosState("brfact", xiKey, new byte[] { 1 });
        store.savePosState("brfact", "b_" + hex(missingHeader), new byte[] { 1 });
        store.savePosState("brfact", "b_" + hex(negative), new byte[] { 1 });

        HistoryWindowPruner.Result result = HistoryWindowPruner.pruneFinalizedWindow(
                store, checkpoint, checkpointCl, slots);
        assertFalse(result.deferred(), result.reason());
        assertEquals(4, result.branchFactsPruned(), "b_, a_, tx_ and xi_ pre-window keys");
        assertEquals(null, store.getPosState("brfact", "b_" + hex(below)));
        assertEquals(null, store.getPosState("brfact", "a_" + hex(maxBelow)));
        assertEquals(null, store.getPosState("brfact", txKey));
        assertEquals(null, store.getPosState("brfact", xiKey));
        assertNotNull(store.getPosState("brfact", "xn_" + hex(boundary)), "boundary row kept");
        assertNotNull(store.getPosState("brfact", "ti_" + hex(above)), "above-boundary row kept");
        assertNotNull(store.getPosState("brfact", "b_" + hex(missingHeader)),
                "missing header keeps the brfact row");
        assertNotNull(store.getPosState("brfact", "b_" + hex(negative)),
                "non-header chainlength keeps the brfact row");
    }

    @Test
    public void brfactCleanupWithoutCoveringFoldOrFloorDefersAndKeepsHeaders() throws Exception {
        long checkpointCl = window + 100L;
        long cutoff = checkpointCl - window;
        Sha256Hash checkpoint = hash(4);
        saveAnchor(checkpoint, checkpointCl);

        Sha256Hash old = hash(20);
        insertBlock(old, cutoff - 1);
        insertReward(hash(21), cutoff - 1);
        store.savePosState("brfact", "b_" + hex(old), new byte[] { 1 });

        HistoryWindowPruner.Result noCoverage = HistoryWindowPruner.pruneFinalizedWindow(
                store, checkpoint, checkpointCl, slots);
        assertTrue(noCoverage.deferred());
        assertTrue(noCoverage.reason() != null && !noCoverage.reason().isEmpty(),
                noCoverage.reason());
        assertEquals(0, noCoverage.branchFactsPruned());
        assertEquals(0, noCoverage.headerRowsPruned());
        assertNotNull(store.getPosState("brfact", "b_" + hex(old)));
        assertEquals(Set.of(cutoff - 1), blockChainlengths());
        assertEquals(Set.of(cutoff - 1), rewardChainlengths());

        // A raw terminator is not a trusted coverage proof (U6); a verified
        // floor baseline bound to the terminator at C covers the range.
        saveFloorTerminator(checkpoint, checkpointCl, cutoff);
        HistoryWindowPruner.Result untrusted = HistoryWindowPruner.pruneFinalizedWindow(
                store, checkpoint, checkpointCl, slots);
        assertTrue(untrusted.deferred(), untrusted.reason());
        assertEquals(0, untrusted.branchFactsPruned());
        assertNotNull(store.getPosState("brfact", "b_" + hex(old)));

        saveVerifiedFloor(checkpoint, checkpointCl);
        HistoryWindowPruner.Result covered = HistoryWindowPruner.pruneFinalizedWindow(
                store, checkpoint, checkpointCl, slots);
        assertFalse(covered.deferred(), covered.reason());
        assertEquals(1, covered.branchFactsPruned());
        assertEquals(1, covered.headerRowsPruned());
        assertEquals(1, covered.rewardRowsPruned());
        assertEquals(null, store.getPosState("brfact", "b_" + hex(old)));
        assertTrue(blockChainlengths().isEmpty());
        assertTrue(rewardChainlengths().isEmpty());
    }

    @Test
    public void batchedPassesConvergeToTheSameStateAsOneLargePass() throws Exception {
        long checkpointCl = window + 100L;
        long cutoff = checkpointCl - window;
        Sha256Hash checkpoint = hash(5);
        saveAnchor(checkpoint, checkpointCl);
        saveFold(checkpoint, checkpointCl);
        List<Long> oldLengths = List.of(10L, 20L, 30L, 40L, 50L);
        for (long cl : oldLengths) {
            Sha256Hash b = hash((int) (500 + cl));
            insertBlock(b, cl);
            insertReward(hash((int) (600 + cl)), cl);
            store.savePosState("brfact", "b_" + hex(b), new byte[] { 1 });
        }
        insertBlock(hash(700), cutoff);
        insertReward(hash(701), cutoff);

        // Stage 1: tiny batches; brfact batch cap blocks header/reward deletion
        // until all pre-window brfact rows are gone.
        HistoryWindowPruner.Result first = HistoryWindowPruner.pruneFinalizedWindow(
                store, checkpoint, checkpointCl, slots, 2);
        assertTrue(first.deferred(), "batch cap must defer header deletion until brfacts finish");
        assertEquals(2, first.branchFactsPruned());
        assertEquals(0, first.headerRowsPruned());

        // A fresh pass with a different batch shape still computes the same
        // final retained set.
        for (int i = 0; i < 10; i++) {
            HistoryWindowPruner.Result r = HistoryWindowPruner.pruneFinalizedWindow(
                    store, checkpoint, checkpointCl, slots, 2);
            if (!r.deferred() && r.totalRowsPruned() == 0) {
                break;
            }
        }
        assertEquals(Set.of(cutoff), blockChainlengths());
        assertEquals(Set.of(cutoff), rewardChainlengths());
        for (long cl : oldLengths) {
            assertEquals(null, store.getPosState("brfact",
                    "b_" + hex(hash((int) (500 + cl)))));
        }
        HistoryWindowPruner.Result settled = HistoryWindowPruner.pruneFinalizedWindow(
                store, checkpoint, checkpointCl, slots);
        assertFalse(settled.deferred());
        assertEquals(0, settled.totalRowsPruned());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void saveAnchor(Sha256Hash checkpoint, long checkpointCl) throws Exception {
        long anchorCl = SnapshotConstants.expectedHeaderAnchorChainlength(checkpointCl, slots);
        new SnapfloorState(store).saveHeaderChainAnchor(new HeaderChainAnchor(
                checkpointCl, checkpoint.getBytes(), anchorCl, rawHash(99)));
    }

    private void saveFloorRecords(Sha256Hash checkpoint, long checkpointCl, long cutoff)
            throws Exception {
        // Node-local records that must survive cleanup unchanged.
        store.savePosState(SnapfloorState.SERVICE, SnapfloorState.FLOOR_KEY,
                ("floor:" + checkpointCl).getBytes(StandardCharsets.UTF_8));
        store.savePosState(SnapfloorState.SERVICE, SnapfloorState.MEMBERSHIP_KEY,
                ("membership:" + checkpointCl).getBytes(StandardCharsets.UTF_8));
        store.savePosState("ancckpt", "floor_" + hex(checkpoint), ("floor_" + checkpointCl)
                .getBytes(StandardCharsets.UTF_8));
        saveFold(checkpoint, checkpointCl);
    }

    private void assertFloorRecordsRetained(Sha256Hash checkpoint, long cutoff) throws Exception {
        assertNotNull(store.getPosState(SnapfloorState.SERVICE, SnapfloorState.FLOOR_KEY));
        assertNotNull(store.getPosState(SnapfloorState.SERVICE, SnapfloorState.MEMBERSHIP_KEY));
        assertNotNull(store.getPosState("ancckpt", "floor_" + hex(checkpoint)));
        assertNotNull(store.getPosState("ancckpt", "fold_" + hex(checkpoint)));
        assertNotNull(new SnapfloorState(store).loadHeaderChainAnchor(
                SnapshotConstants.expectedHeaderAnchorChainlength(cutoff + window, slots)));
    }

    private void saveFold(Sha256Hash checkpoint, long checkpointCl) throws Exception {
        String fold = "V|2\nH|" + checkpoint + "|" + checkpointCl + "|0|0|1\nG|1\n";
        store.savePosState("ancckpt", "fold_" + hex(checkpoint),
                fold.getBytes(StandardCharsets.UTF_8));
    }

    private VerifiedFloorFixture saveVerifiedFloor(Sha256Hash checkpoint, long checkpointCl)
            throws Exception {
        VerifiedFloorFixture fixture = VerifiedFloorFixture.local(params, checkpoint, checkpointCl,
                checkpointCl / slots, checkpointCl * slots).seed();
        for (Map.Entry<String, byte[]> e : fixture.pos.entrySet()) {
            int slash = e.getKey().indexOf('/');
            store.savePosState(e.getKey().substring(0, slash),
                    e.getKey().substring(slash + 1), e.getValue());
        }
        return fixture;
    }

    private void saveFloorTerminator(Sha256Hash checkpoint, long checkpointCl, long cutoff)
            throws Exception {
        SnapshotRecords.FloorTerminator terminator = new SnapshotRecords.FloorTerminator(
                new SnapshotRecords.FloorTerminator.Header(checkpoint.getBytes(), checkpointCl,
                        checkpointCl / slots, checkpointCl * slots, (checkpointCl / slots) - 1,
                        true),
                List.of(),
                List.of(),
                List.of(),
                new SnapshotRecords.FloorTerminator.DigestRow(rawHash(80), new byte[32],
                        new byte[32], rawHash(81)));
        store.savePosState("ancckpt", terminator.floorKey(), terminator.toBytes());
    }

    private void insertBlock(Sha256Hash hash, long chainlength) throws Exception {
        try (PreparedStatement s = conn.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash, blocktype, "
                        + "chainlength, chainlengthlastupdate, confirmed, solid, inserttime) "
                        + "VALUES (?, 0, ?, ?, ?, 'BEACON', ?, ?, ?, 2, 0)")) {
            s.setBytes(1, hash.getBytes());
            s.setBytes(2, new byte[] { 1, 2, 3, 4 });
            s.setBytes(3, Sha256Hash.ZERO_HASH.getBytes());
            s.setBytes(4, Sha256Hash.ZERO_HASH.getBytes());
            s.setLong(5, chainlength);
            s.setLong(6, chainlength);
            s.setBoolean(7, chainlength >= 0);
            s.executeUpdate();
        }
    }

    private void insertReward(Sha256Hash hash, long chainlength) throws Exception {
        try (PreparedStatement s = conn.prepareStatement(
                "INSERT INTO txreward (blockhash, confirmed, spent, spenderblockhash, "
                        + "prevblockhash, chainlength) VALUES (?, ?, false, ?, ?, ?)")) {
            s.setBytes(1, hash.getBytes());
            s.setBoolean(2, chainlength >= 0);
            s.setBytes(3, null);
            s.setBytes(4, Sha256Hash.ZERO_HASH.getBytes());
            s.setLong(5, chainlength);
            s.executeUpdate();
        }
    }

    private Set<Long> blockChainlengths() throws Exception {
        return chainlengths("SELECT chainlength FROM blocks");
    }

    private Set<Long> rewardChainlengths() throws Exception {
        return chainlengths("SELECT chainlength FROM txreward");
    }

    private Set<Long> chainlengths(String query) throws Exception {
        Set<Long> out = new HashSet<>();
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(query)) {
            while (rs.next()) {
                out.add(rs.getLong(1));
            }
        }
        return out;
    }

    private static Sha256Hash hash(int seed) {
        return Sha256Hash.wrap(rawHash(seed));
    }

    private static byte[] rawHash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed + i * 7);
        }
        return out;
    }

    private static String hex(Sha256Hash hash) {
        return hash.toString();
    }

    private static String hex(byte[] bytes) {
        return net.bigtai.core.Utils.HEX.encode(bytes);
    }

    private static Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            return null;
        }
    }
}
