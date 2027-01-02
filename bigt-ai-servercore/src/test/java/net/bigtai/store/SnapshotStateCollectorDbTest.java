package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.state.StateRows;
import net.bigtai.state.StateTree;
import net.bigtai.store.SnapshotStateRowSource.RowFilter;
import net.bigtai.store.SnapshotStateRowSource.RowSourceException;
import net.bigtai.store.SnapshotStateRowSource.TableSnapshot;

/**
 * DB-optional coverage of {@link PostgreSQLSnapshotStateRowSource} and the
 * collector's JDBC path. Skipped cleanly when no local PostgreSQL is reachable.
 */
class SnapshotStateCollectorDbTest {

    private static final String SCRATCH_DB = "bigtangle_snapshot_collector_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private Connection conn;
    private PostgreSQLFullBlockStore store;
    private PostgreSQLSnapshotStateRowSource source;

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
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        store = new PostgreSQLFullBlockStore(params, conn);
        store.create();
        source = new PostgreSQLSnapshotStateRowSource(conn);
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

    private static Sha256Hash hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 29 + i + 3);
        }
        return Sha256Hash.wrap(out);
    }

    private void insertBlock(Sha256Hash hash, long cl, String type, long slot, Sha256Hash prev)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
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

    private void insertMatching(Sha256Hash owner) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO matching (txhash, tokenid, basetokenid, price, executedQuantity,"
                        + " inserttime, blockhash, chainlength) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, "tx1");
            ps.setString(2, "tok");
            ps.setString(3, "base");
            ps.setLong(4, 100L);
            ps.setLong(5, 2L);
            ps.setLong(6, 7L);
            ps.setBytes(7, owner.getBytes());
            ps.setLong(8, 100L);
            ps.executeUpdate();
        }
    }

    @Test
    void rowSourceReadsManifestColumnsWithKindsAndPushdownFilter() throws Exception {
        Sha256Hash owner = hash(1);
        insertAnchor(owner);
        insertOutput(hash(2), 5L, owner);
        insertMatching(owner);

        TableSnapshot anchor = source.readTable("anchor", RowFilter.none());
        assertTrue(anchor.present);
        assertEquals(List.of("blockHash"), anchor.keyColumns.stream().map(c -> c.name()).toList());
        assertEquals(StateRows.Kind.TEXT, anchor.keyColumns.get(0).kind());
        // Mutable local `confirmed` is never requested.
        assertFalse(anchor.includedColumns.stream().anyMatch(c -> c.name().equals("confirmed")));
        assertEquals(1, anchor.rows.size());
        assertEquals(owner.toString(), anchor.rows.get(0).keyValues.get(0));

        TableSnapshot outputs = source.readTable("outputs", RowFilter.none());
        Map<String, StateRows.Kind> kinds = new HashMap<>();
        for (StateRows.Column c : outputs.includedColumns) {
            kinds.put(c.name(), c.kind());
        }
        assertEquals(StateRows.Kind.BYTES, kinds.get("coinvalue"));
        assertEquals(StateRows.Kind.BOOL, kinds.get("spent"));
        assertEquals(StateRows.Kind.I64, kinds.get("minimumsign"));
        assertEquals(StateRows.Kind.I64,
                outputs.keyColumns.stream().filter(c -> c.name().equals("outputindex"))
                        .findFirst().orElseThrow().kind());
        assertFalse(kinds.containsKey("confirmed"));
        assertFalse(kinds.containsKey("spendpending"));
        assertTrue(outputs.rows.size() >= 1);

        // __MONEY__ columns map to BIGINT/BigInteger canonical values.
        TableSnapshot matching = source.readTable("matching", RowFilter.none());
        StateRows.Column price = matching.includedColumns.stream()
                .filter(c -> c.name().equals("price")).findFirst().orElseThrow();
        assertEquals(StateRows.Kind.BIGINT, price.kind());
        int priceIdx = 0;
        for (StateRows.Column c : matching.includedColumns) {
            if (c.name().equals("price")) {
                break;
            }
            priceIdx++;
        }
        assertEquals(BigInteger.valueOf(100L), matching.rows.get(0).includedValues.get(priceIdx));

        // Owner pushdown over a TEXT hex owner column.
        TableSnapshot filtered = source.readTable("anchor",
                RowFilter.ownerIn("blockHash", Set.of(owner, hash(99))));
        assertEquals(1, filtered.rows.size());
        TableSnapshot none = source.readTable("anchor",
                RowFilter.ownerIn("blockHash", Set.of(hash(99))));
        assertEquals(0, none.rows.size());
        TableSnapshot byBytes = source.readTable("outputs",
                RowFilter.ownerIn("blockhash", Set.of(owner)));
        assertEquals(1, byBytes.rows.size());

        // Unknown table / column fails closed.
        assertThrows(RowSourceException.class, () -> source.readTable("not_a_table", RowFilter.none()));
        assertThrows(RowSourceException.class, () -> source.readTable("anchor",
                RowFilter.ownerIn("confirmed", Set.of(owner))));
    }

    @Test
    void presenceProbeReadsTheCatalogueWithoutRows() throws Exception {
        assertTrue(source.tablePresent("blocks"), "core table must probe present");
        assertTrue(source.tablePresent("pos_state"));
        // The core store provisioned in this fixture installs no social or
        // contract module table, so those modules must not be selected and must
        // not be reported as absent Include tables.
        assertFalse(source.tablePresent("social_group_ops"));
        assertFalse(source.tablePresent("contractevent"));
        Set<String> selected = SnapshotStateCollector.provisionedModules(source);
        assertTrue(selected.containsAll(SnapshotStateCollector.BUILT_IN_MODULES));
        assertTrue(selected.contains("orders"), "orders tables are part of the core DDL");
        assertTrue(selected.contains("payment"));
        assertFalse(selected.contains("social"));
        assertFalse(selected.contains("contract"));
        assertFalse(selected.contains("security"));
        // A table outside the A.8 Include/Mixed manifest is refused, not guessed.
        assertThrows(RowSourceException.class, () -> source.tablePresent("settings"));
    }

    /**
     * L0 ({@code CORE}) provisions no order module: its collection completes with
     * the order-book tables recorded as dropped and {@code orderresult} absent,
     * instead of failing closed on the partial {@code orders} module.
     */
    @Test
    void coreDomainCollectorCompletesWithoutTheOrderModule() throws Exception {
        Sha256Hash c = hash(10);
        Sha256Hash genesis = hash(11);
        insertBlock(c, 100L, "BLOCKTYPE_BEACON", 0L, genesis);
        insertBlock(genesis, 0L, "BLOCKTYPE_BLOCK", -1L, Sha256Hash.ZERO_HASH);
        insertAnchor(c);
        insertOutput(hash(12), 0L, c);

        BlockStoreInterface storeMock = mock(BlockStoreInterface.class);
        Map<Sha256Hash, Long> cl = Map.of(c, 100L, genesis, 0L);
        Map<Sha256Hash, Sha256Hash> prev = Map.of(c, genesis);
        when(storeMock.getRewardChainLength(any(Sha256Hash.class)))
                .thenAnswer(inv -> cl.getOrDefault((Sha256Hash) inv.getArgument(0), -1L));
        when(storeMock.getRewardPrevBlockHash(any(Sha256Hash.class)))
                .thenAnswer(inv -> prev.get((Sha256Hash) inv.getArgument(0)));
        when(storeMock.getBlockSlot(any(Sha256Hash.class)))
                .thenAnswer(inv -> ((Sha256Hash) inv.getArgument(0)).equals(c) ? 0L : -1L);
        when(storeMock.getPosState(any(String.class), any(String.class))).thenReturn(null);
        when(storeMock.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);

        Set<String> selected = SnapshotStateCollector.provisionedModules(source,
                BlockStoreInterface.StoreDomain.CORE);
        assertTrue(selected.contains("payment"));
        assertFalse(selected.contains("orders"), "L0 has no order module");

        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        SnapshotStateCollector collector = new SnapshotStateCollector(storeMock, source, params,
                selected);
        SnapshotStateCollector.Result result = collector.collect(c);

        assertEquals(1L, result.rowCounts().get("anchor"));
        assertEquals(1L, result.rowCounts().get("outputs"));
        assertFalse(result.moduleLeaves().containsKey("orders"));
        assertTrue(result.missing().stream().anyMatch(m -> m.startsWith("dropped:orders ")),
                "the order-book tables are dropped on L0: " + result.missing());
        assertTrue(result.missing().stream().anyMatch(m -> m.startsWith("dropped:matching ")),
                "the order-book tables are dropped on L0: " + result.missing());
        assertTrue(result.missing().stream()
                        .anyMatch(m -> m.startsWith("absent:orderresult ")),
                "orderresult stays absent on L0: " + result.missing());
    }

    @Test
    void collectorReadsInsertedRowsThroughPostgresSource() throws Exception {
        Sha256Hash c = hash(10);
        Sha256Hash genesis = hash(11);
        insertBlock(c, 100L, "BLOCKTYPE_BEACON", 0L, genesis);
        insertBlock(genesis, 0L, "BLOCKTYPE_BLOCK", -1L, Sha256Hash.ZERO_HASH);
        insertAnchor(c);
        insertOutput(hash(12), 0L, c);
        insertMatching(c);

        BlockStoreInterface storeMock = mock(BlockStoreInterface.class);
        Map<Sha256Hash, Long> cl = Map.of(c, 100L, genesis, 0L);
        Map<Sha256Hash, Sha256Hash> prev = Map.of(c, genesis);
        when(storeMock.getRewardChainLength(any(Sha256Hash.class)))
                .thenAnswer(inv -> cl.getOrDefault((Sha256Hash) inv.getArgument(0), -1L));
        when(storeMock.getRewardPrevBlockHash(any(Sha256Hash.class)))
                .thenAnswer(inv -> prev.get((Sha256Hash) inv.getArgument(0)));
        when(storeMock.getBlockSlot(any(Sha256Hash.class)))
                .thenAnswer(inv -> ((Sha256Hash) inv.getArgument(0)).equals(c) ? 0L : -1L);
        when(storeMock.getPosState(any(String.class), any(String.class))).thenReturn(null);
        when(storeMock.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);

        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        Set<String> selected = new java.util.TreeSet<>(SnapshotStateCollector.BUILT_IN_MODULES);
        SnapshotStateCollector collector = new SnapshotStateCollector(storeMock, source, params,
                selected);
        SnapshotStateCollector.Result result = collector.collect(c);

        assertEquals(1L, result.rowCounts().get("anchor"));
        assertEquals(1L, result.rowCounts().get("outputs"));
        assertTrue(result.rowCounts().get("blocks") >= 2L);
        List<StateTree.Leaf> core = result.moduleLeaves().get("core");
        assertNotNull(core);
        assertFalse(core.isEmpty());
        assertTrue(result.deferred().stream().noneMatch(d -> d.contains("state-at-c-deferred")),
                "inserted on-ancestry rows should not defer: " + result.deferred());
    }
}
