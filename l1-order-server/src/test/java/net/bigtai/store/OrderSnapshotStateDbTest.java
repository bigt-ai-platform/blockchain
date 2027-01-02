package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.StateTree;

/**
 * The A.8 coverage manifest against the real L1 order schema.
 *
 * <p>An L1 order node runs one PostgreSQL database carrying the core, bridge,
 * token, stake, payment, order, contract/EVM and security tables; it never
 * installs the {@code module:social} table {@code social_group_ops}. Snapshot
 * state collection must therefore select exactly the modules this store
 * provisions: the absent social log must be an {@code absent:} diagnostic, not a
 * {@code required Include table social_group_ops is absent} failure, while a
 * genuinely missing order/contract/security table must still fail closed.</p>
 *
 * <p>These tests pin that against the live order DDL (manifest columns vs the
 * physical schema, module selection, a completing collection, and the
 * fail-closed path). PostgreSQL is required; the tests abort (skip) when no
 * local server is reachable, like the other {@code *DbTest} classes.</p>
 */
class OrderSnapshotStateDbTest {

    private static final String SCRATCH_DB = "bigtangle_order_snapshot_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private Connection conn;
    private OrderPostgreSQLFullBlockStore store;
    private PostgreSQLSnapshotStateRowSource source;
    private TestParams params;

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
        params = new TestParams();
        params.setSlotsPerEpoch(8L);
        store = new OrderPostgreSQLFullBlockStore(params, conn);
        store.create();
        source = new PostgreSQLSnapshotStateRowSource(conn);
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

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private static Sha256Hash hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 29 + i + 3);
        }
        return Sha256Hash.wrap(out);
    }

    private void insertBlock(Sha256Hash blockHash, long chainlength, String type, long slot,
            Sha256Hash prev) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash,"
                        + " blocktype, chainlength, chainlengthlastupdate, confirmed, solid,"
                        + " inserttime, confirmingbeacon, slot)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, blockHash.getBytes());
            ps.setLong(2, chainlength);
            ps.setBytes(3, new byte[0]);
            ps.setBytes(4, prev.getBytes());
            ps.setBytes(5, new byte[32]);
            ps.setString(6, type);
            ps.setLong(7, chainlength);
            ps.setLong(8, 0L);
            ps.setBoolean(9, true);
            ps.setLong(10, 0L);
            ps.setLong(11, 0L);
            ps.setBytes(12, new byte[32]);
            ps.setLong(13, slot);
            ps.executeUpdate();
        }
    }

    private void insertAnchor(Sha256Hash owner) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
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

    private void insertOutput(Sha256Hash tx, long index, Sha256Hash owner) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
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

    private void seedChain(Sha256Hash checkpoint, Sha256Hash genesis) throws SQLException {
        insertBlock(checkpoint, 100L, "BLOCKTYPE_BEACON", 0L, hash(102));
        insertBlock(hash(102), 11L, "BLOCKTYPE_BEACON", 0L, hash(101));
        insertBlock(hash(101), 10L, "BLOCKTYPE_BEACON", 0L, genesis);
        insertBlock(genesis, 0L, "BLOCKTYPE_BLOCK", -1L, Sha256Hash.ZERO_HASH);
        insertAnchor(checkpoint);
        insertOutput(hash(23), 0L, checkpoint);
    }

    private BlockStoreInterface mockStore(Sha256Hash checkpoint, Sha256Hash genesis)
            throws Exception {
        BlockStoreInterface mockStore = mock(BlockStoreInterface.class);
        Map<Sha256Hash, Long> cl = Map.of(checkpoint, 100L, hash(102), 11L, hash(101), 10L,
                genesis, 0L);
        Map<Sha256Hash, Sha256Hash> prev = Map.of(checkpoint, hash(102), hash(102), hash(101),
                hash(101), genesis);
        when(mockStore.getRewardChainLength(any())).thenAnswer(
                inv -> cl.getOrDefault((Sha256Hash) inv.getArgument(0), -1L));
        when(mockStore.getRewardPrevBlockHash(any())).thenAnswer(
                inv -> prev.get((Sha256Hash) inv.getArgument(0)));
        when(mockStore.getBlockSlot(any())).thenAnswer(
                inv -> ((Sha256Hash) inv.getArgument(0)).equals(checkpoint) ? 0L : -1L);
        when(mockStore.getPosState(any(String.class), any(String.class))).thenReturn(null);
        when(mockStore.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);
        return mockStore;
    }

    private SnapshotStateCollector.Result collect(Sha256Hash checkpoint, Sha256Hash genesis)
            throws Exception {
        SnapshotStateCollector collector = new SnapshotStateCollector(
                mockStore(checkpoint, genesis), source, params,
                SnapshotStateCollector.provisionedModules(source,
                        BlockStoreInterface.StoreDomain.ORDER));
        return collector.collect(checkpoint);
    }

    private Map<String, Set<String>> liveColumns() throws SQLException {
        Map<String, Set<String>> out = new TreeMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT lower(table_name), lower(column_name) FROM information_schema.columns"
                        + " WHERE table_schema = current_schema()");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.computeIfAbsent(rs.getString(1), k -> new TreeSet<>()).add(rs.getString(2));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Tests: manifest vs the live order schema
    // ------------------------------------------------------------------

    /**
     * The order store provisions every A.8 Include/Mixed table except the social
     * op log, and the collector selects exactly those modules.
     */
    @Test
    void orderSchemaSelectsEveryModuleExceptSocial() throws Exception {
        Map<String, Set<String>> live = liveColumns();
        Set<String> expected = new TreeSet<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_TABLE
                    && (e.classCode() == CoverageEntry.CLASS_INCLUDE
                            || e.classCode() == CoverageEntry.CLASS_MIXED)) {
                expected.add(e.name());
            }
        }
        assertEquals(Set.of("social_group_ops"), socialIncludeTables());
        expected.remove("social_group_ops");

        for (String table : expected) {
            assertTrue(live.containsKey(table),
                    "the order schema must provision Include table " + table);
            assertTrue(source.tablePresent(table), "presence probe for " + table);
        }
        assertFalse(live.containsKey("social_group_ops"),
                "an L1 order database carries no social op log");
        assertFalse(source.tablePresent("social_group_ops"));

        Set<String> selected = SnapshotStateCollector.provisionedModules(source,
                BlockStoreInterface.StoreDomain.ORDER);
        Set<String> want = new TreeSet<>(SnapshotStateCollector.BUILT_IN_MODULES);
        want.addAll(Set.of("orders", "contract", "payment", "security"));
        assertEquals(want, selected, "modules selected for the order schema");
        assertFalse(selected.contains("social"));
        // The same schema under the L0 core domain carries no order module at all.
        Set<String> core = SnapshotStateCollector.provisionedModules(source,
                BlockStoreInterface.StoreDomain.CORE);
        assertFalse(core.contains("orders"), "L0 no orders");
        assertFalse(core.contains("contract"));
        assertFalse(core.contains("security"));
        assertTrue(core.contains("payment"));
    }

    private static Set<String> socialIncludeTables() {
        Set<String> out = new TreeSet<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_TABLE && "social".equals(e.module())
                    && (e.classCode() == CoverageEntry.CLASS_INCLUDE
                            || e.classCode() == CoverageEntry.CLASS_MIXED)) {
                out.add(e.name());
            }
        }
        return out;
    }

    /** Every manifest key and included column exists in the live order schema. */
    @Test
    void manifestColumnsExistInTheOrderSchema() throws Exception {
        Map<String, Set<String>> live = liveColumns();
        int checked = 0;
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() != CoverageEntry.KIND_TABLE
                    || (e.classCode() != CoverageEntry.CLASS_INCLUDE
                            && e.classCode() != CoverageEntry.CLASS_MIXED)
                    || "social_group_ops".equals(e.name())) {
                continue;
            }
            Set<String> columns = live.get(e.name());
            assertNotNull(columns, "missing table " + e.name());
            for (String column : e.keyColumns()) {
                assertTrue(columns.contains(column.toLowerCase(Locale.ROOT)),
                        e.name() + " is missing manifest key column " + column);
            }
            for (String column : e.includedColumns()) {
                assertTrue(columns.contains(column.toLowerCase(Locale.ROOT)),
                        e.name() + " is missing manifest included column " + column);
            }
            checked++;
        }
        assertEquals(27, checked, "27 Include/Mixed tables provisioned on L1 order");
    }

    // ------------------------------------------------------------------
    // Tests: collection
    // ------------------------------------------------------------------

    /**
     * Collection completes on the order schema: the absent social log is a
     * diagnostic, and the order/contract/security modules are in the snapshot.
     */
    @Test
    void collectorCompletesWithoutTheSocialModule() throws Exception {
        Sha256Hash checkpoint = hash(20);
        Sha256Hash genesis = hash(21);
        seedChain(checkpoint, genesis);

        SnapshotStateCollector.Result result = collect(checkpoint, genesis);

        // The minimal fixture defers on ancestry-dependent pos_state services
        // (`fee`, `randao`); module selection must never be the reason.
        assertTrue(result.deferred().stream().noneMatch(d -> d.contains("not selected")),
                "no deferral from module selection: " + result.deferred());
        assertTrue(result.moduleLeaves().containsKey("core"));
        assertEquals(1L, result.rowCounts().get("anchor"));
        assertEquals(1L, result.rowCounts().get("outputs"));
        assertFalse(result.moduleLeaves().containsKey("social"),
                "the social module is not part of an order snapshot");
        assertTrue(result.missing().stream()
                        .anyMatch(m -> m.startsWith("absent:social_group_ops")),
                "the absent social log is recorded as a diagnostic: " + result.missing());
        assertFalse(result.missing().stream().anyMatch(m -> m.startsWith("dropped:")),
                "no provisioned module may be dropped: " + result.missing());

        Map<String, Integer> sizes = new LinkedHashMap<>();
        for (Map.Entry<String, List<StateTree.Leaf>> e : result.moduleLeaves().entrySet()) {
            sizes.put(e.getKey(), e.getValue().size());
        }
        SnapshotStateCollector.Result again = collect(checkpoint, genesis);
        assertEquals(sizes, moduleSizes(again), "module leaf counts must be stable");
    }

    private static Map<String, Integer> moduleSizes(SnapshotStateCollector.Result result) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<StateTree.Leaf>> e : result.moduleLeaves().entrySet()) {
            out.put(e.getKey(), e.getValue().size());
        }
        return out;
    }

    /**
     * Fail closed: dropping one order Include table while its module stays
     * provisioned must refuse the snapshot instead of silently dropping leaves.
     */
    @Test
    void collectorFailsClosedWhenAnOrderIncludeTableIsMissing() throws Exception {
        Sha256Hash checkpoint = hash(20);
        Sha256Hash genesis = hash(21);
        seedChain(checkpoint, genesis);
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE orderresult");
        }
        assertFalse(source.tablePresent("orderresult"));

        SnapshotStateCollector.FailClosedException e = assertThrows(
                SnapshotStateCollector.FailClosedException.class,
                () -> collect(checkpoint, genesis));
        assertTrue(e.getMessage().contains("orderresult"), e.getMessage());
        assertTrue(e.getMessage().contains("absent"), e.getMessage());
    }
}
