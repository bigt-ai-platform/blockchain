package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * R15/R18 two-store parity: two independent PostgreSQL stores with identical
 * on-ancestry state but different local cleanup/side-branch residue compute
 * the same state-at-C leaves and root.
 */
class SnapshotStateRootParityDbTest {

    private static final String DB1 = "bigtangle_snapshot_parity_a";
    private static final String DB2 = "bigtangle_snapshot_parity_b";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private Connection conn1;
    private Connection conn2;
    private PostgreSQLFullBlockStore store1;
    private PostgreSQLFullBlockStore store2;
    private TestParams params;

    @BeforeEach
    void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            for (String db : List.of(DB1, DB2)) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            maintenance.close();
        }
        try {
            conn1 = DriverManager.getConnection(base + DB1, USER, PASSWORD);
            conn2 = DriverManager.getConnection(base + DB2, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open parity scratch databases: " + e.getMessage());
        }
        params = new TestParams();
        params.setSlotsPerEpoch(8L);
        store1 = new PostgreSQLFullBlockStore(params, conn1);
        store1.create();
        store2 = new PostgreSQLFullBlockStore(params, conn2);
        store2.create();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (store1 != null) {
            store1.close();
        }
        if (store2 != null) {
            store2.close();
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

    private static Sha256Hash hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 29 + i + 3);
        }
        return Sha256Hash.wrap(out);
    }

    private void insertBlock(Connection c, Sha256Hash hash, long cl, String type, long slot,
            Sha256Hash prev) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash,"
                        + " blocktype, chainlength, chainlengthlastupdate, confirmed, solid,"
                        + " inserttime, confirmingbeacon, slot)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, hash.getBytes());
            ps.setLong(2, cl);
            ps.setBytes(3, new byte[0]);
            ps.setBytes(4, prev.getBytes());
            ps.setBytes(5, new byte[32]);
            ps.setString(6, type);
            ps.setLong(7, cl);
            ps.setLong(8, 0L);
            ps.setBoolean(9, true);
            ps.setLong(10, 0L);
            ps.setLong(11, 0L);
            ps.setBytes(12, new byte[32]);
            ps.setLong(13, slot);
            ps.executeUpdate();
        }
    }

    private void insertAnchor(Connection c, Sha256Hash owner) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO anchor (chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot,"
                        + " signatureHex, signatureHexList, spvProofHex, burnJson, blockHash,"
                        + " confirmed) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, "chain");
            ps.setString(2, "ev");
            ps.setString(3, "head");
            ps.setLong(4, 1L);
            ps.setString(5, "root");
            ps.setString(6, "sig");
            ps.setString(7, "siglist");
            ps.setString(8, "spv");
            ps.setString(9, "{}");
            ps.setString(10, owner.toString());
            ps.setBoolean(11, true);
            ps.executeUpdate();
        }
    }

    private void insertOutput(Connection c, Sha256Hash tx, long index, Sha256Hash owner)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO outputs (blockhash, hash, outputindex, coinvalue, scriptbytes,"
                        + " toaddress, addresstargetable, coinbase, tokenid, fromaddress, memo,"
                        + " minimumsign, time, spent, spenderblockhash, confirmed, spendpending)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, owner.getBytes());
            ps.setBytes(2, tx.getBytes());
            ps.setLong(3, index);
            ps.setBytes(4, new byte[] {1, 2, 3});
            ps.setBytes(5, new byte[4]);
            ps.setString(6, "addr");
            ps.setLong(7, 0L);
            ps.setBoolean(8, false);
            ps.setString(9, "tok");
            ps.setString(10, "from");
            ps.setString(11, null);
            ps.setLong(12, 1L);
            ps.setLong(13, 0L);
            ps.setBoolean(14, false);
            ps.setBytes(15, null);
            ps.setBoolean(16, true);
            ps.setBoolean(17, false);
            ps.executeUpdate();
        }
    }

    private BlockStoreInterface mockStore(Sha256Hash c, Sha256Hash genesis,
            Map<Sha256Hash, Sha256Hash> prev) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Map<Sha256Hash, Long> cl = Map.of(c, 100L, genesis, 0L);
        when(store.getRewardChainLength(any())).thenAnswer(
                inv -> cl.getOrDefault((Sha256Hash) inv.getArgument(0), -1L));
        when(store.getRewardPrevBlockHash(any())).thenAnswer(
                inv -> prev.get((Sha256Hash) inv.getArgument(0)));
        when(store.getBlockSlot(any())).thenAnswer(
                inv -> ((Sha256Hash) inv.getArgument(0)).equals(c) ? 0L : -1L);
        when(store.getPosState(any(String.class), any(String.class))).thenReturn(null);
        when(store.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);
        return store;
    }

    @Test
    void twoStoresWithDifferentCleanupAndSideBranchResidueComputeSameRoot() throws Exception {
        Sha256Hash c = hash(20);
        Sha256Hash genesis = hash(21);
        Sha256Hash side = hash(22);
        for (Connection conn : List.of(conn1, conn2)) {
            insertBlock(conn, c, 100L, "BLOCKTYPE_BEACON", 0L, genesis);
            insertBlock(conn, genesis, 0L, "BLOCKTYPE_BLOCK", -1L, Sha256Hash.ZERO_HASH);
            insertAnchor(conn, c);
            insertOutput(conn, hash(23), 0L, c);
        }
        // Store 1 retains extra local residue: an off-ancestry side-branch
        // anchor/output row. Store 2 has already cleaned it up.
        insertBlock(conn1, side, 99L, "BLOCKTYPE_BEACON", 8L, genesis);
        insertAnchor(conn1, side);
        insertOutput(conn1, hash(24), 0L, side);
        insertAnchor(conn1, hash(99));

        Map<Sha256Hash, Sha256Hash> prev = Map.of(c, genesis);
        Set<String> selected = new TreeSet<>(SnapshotStateCollector.BUILT_IN_MODULES);
        SnapshotStateCollector col1 = new SnapshotStateCollector(
                mockStore(c, genesis, prev), new PostgreSQLSnapshotStateRowSource(conn1),
                params, selected);
        SnapshotStateCollector col2 = new SnapshotStateCollector(
                mockStore(c, genesis, prev), new PostgreSQLSnapshotStateRowSource(conn2),
                params, selected);
        SnapshotStateCollector.Result r1 = col1.collect(c);
        SnapshotStateCollector.Result r2 = col2.collect(c);

        assertEquals(r1.rowCounts(), r2.rowCounts(), "cleanup residue must not change included rows");
        assertEquals(r1.moduleLeaves().keySet(), r2.moduleLeaves().keySet());
        for (String module : r1.moduleLeaves().keySet()) {
            assertLeavesEqual(r1.moduleLeaves().get(module), r2.moduleLeaves().get(module), module);
        }
        // Independent builders over the two leaf sets yield the same state root.
        StateSnapshotBuilder b1 = builder();
        StateSnapshotBuilder b2 = builder();
        for (Map.Entry<String, List<StateTree.Leaf>> e : r1.moduleLeaves().entrySet()) {
            b1.addModule(e.getKey(), 1, e.getValue());
            b2.addModule(e.getKey(), 1, r2.moduleLeaves().get(e.getKey()));
        }
        StateSnapshotBuilder.Result body1 = b1.build();
        StateSnapshotBuilder.Result body2 = b2.build();
        assertEquals(java.util.Arrays.toString(body1.body().stateRoot()),
                java.util.Arrays.toString(body2.body().stateRoot()));
        assertNotNull(body1.body().stateRoot());
    }

    private StateSnapshotBuilder builder() {
        byte[] genesis = hash(21).getBytes();
        byte[] checkpoint = hash(20).getBytes();
        byte[] digest = new byte[32];
        return new StateSnapshotBuilder("ordermatch", 0L, genesis, checkpoint, 100L, 0L, 12L,
                digest, 2, CoverageManifest.baseline(Map.of("core", 1, "bridge", 1, "token", 1,
                        "stake", 1, "lookback", 1, "validator", 1, "orders", 1)));
    }

    private static void assertLeavesEqual(List<StateTree.Leaf> a, List<StateTree.Leaf> b,
            String module) {
        assertEquals(a.size(), b.size(), "leaf count for " + module);
        List<String> aKeys = a.stream().map(l -> java.util.Arrays.toString(l.keyMaterial())).sorted()
                .toList();
        List<String> bKeys = b.stream().map(l -> java.util.Arrays.toString(l.keyMaterial())).sorted()
                .toList();
        assertEquals(aKeys, bKeys, "leaf key materials for " + module);
        List<String> aValues = a.stream()
                .map(l -> java.util.Arrays.toString(l.keyMaterial()) + "="
                        + java.util.Arrays.toString(l.valueBytes()))
                .sorted().toList();
        List<String> bValues = b.stream()
                .map(l -> java.util.Arrays.toString(l.keyMaterial()) + "="
                        + java.util.Arrays.toString(l.valueBytes()))
                .sorted().toList();
        assertEquals(aValues, bValues, "leaf values for " + module);
    }
}
