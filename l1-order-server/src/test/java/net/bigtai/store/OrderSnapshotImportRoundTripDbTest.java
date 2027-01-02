package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.ConsensusHistoryPreflight;
import net.bigtai.server.service.SnapshotServingSource;
import net.bigtai.state.SnapshotBody;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * End-to-end evidence for the L1 order reset snapshot: collect the state at a
 * checkpoint on one order store, build the canonical body, import it into a
 * second order store, re-collect there and require the same leaves, module roots
 * and state root.
 *
 * <p>The order domain tables that define the module boundaries are seeded
 * explicitly: {@code orders} (partial-window, unspent and spent-in-window),
 * {@code matching} (ROW_HASH), {@code orderresult} (the table that only the
 * order store provisions) and {@code contractevent} (contract module).</p>
 *
 * <p>PostgreSQL is required; the test aborts (skips) when no local server is
 * reachable, like the other {@code *DbTest} classes.</p>
 */
class OrderSnapshotImportRoundTripDbTest {

    private static final String SRC_DB = "bigtangle_order_roundtrip_src_it";
    private static final String DST_DB = "bigtangle_order_roundtrip_dst_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private TestParams params;
    private final List<Site> sites = new ArrayList<>();

    private static final class Site {
        final String name;
        final Connection conn;
        final OrderPostgreSQLFullBlockStore store;
        final PostgreSQLSnapshotStateRowSource source;

        Site(String name, Connection conn, OrderPostgreSQLFullBlockStore store) {
            this.name = name;
            this.conn = conn;
            this.store = store;
            this.source = new PostgreSQLSnapshotStateRowSource(conn);
        }
    }

    @BeforeEach
    void setUp() {
        params = new TestParams();
        params.setSlotsPerEpoch(8L);
    }

    @AfterEach
    void tearDown() {
        for (Site site : sites) {
            try {
                site.store.close();
            } catch (RuntimeException ignored) {
                // best effort
            }
        }
        sites.clear();
    }

    private Site site(String name) throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = openOrSkip(base)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + name + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + name);
                s.execute("CREATE DATABASE " + name);
            }
        }
        Connection conn;
        try {
            conn = DriverManager.getConnection(base + name, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + name + ": " + e.getMessage());
            throw new IllegalStateException("unreachable");
        }
        OrderPostgreSQLFullBlockStore store = new OrderPostgreSQLFullBlockStore(params, conn);
        store.create();
        Site site = new Site(name, conn, store);
        sites.add(site);
        return site;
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

    private static void insertBlock(Connection conn, Sha256Hash blockHash, long chainlength,
            String type, long slot, Sha256Hash prev, int bodyByte) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash,"
                        + " blocktype, chainlength, chainlengthlastupdate, confirmed, solid,"
                        + " inserttime, confirmingbeacon, slot)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, blockHash.getBytes());
            ps.setLong(2, chainlength);
            ps.setBytes(3, new byte[] {(byte) bodyByte});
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

    private static void insertAnchor(Connection conn, Sha256Hash owner) throws SQLException {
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

    private static void insertOutput(Connection conn, Sha256Hash tx, long index,
            Sha256Hash owner) throws SQLException {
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

    private static void seedChain(Connection conn, Sha256Hash checkpoint, Sha256Hash genesis)
            throws SQLException {
        insertBlock(conn, checkpoint, 100L, "BLOCKTYPE_BEACON", 0L, hash(102), 9);
        insertBlock(conn, hash(102), 11L, "BLOCKTYPE_BEACON", 0L, hash(101), 8);
        insertBlock(conn, hash(101), 10L, "BLOCKTYPE_BEACON", 0L, genesis, 7);
        insertBlock(conn, genesis, 0L, "BLOCKTYPE_BLOCK", -1L, Sha256Hash.ZERO_HASH, 6);
        insertAnchor(conn, checkpoint);
        insertOutput(conn, hash(23), 0L, checkpoint);
    }

    /** Order-domain rows owned by the checkpoint block (on the ancestry at C). */
    private static void seedOrderRows(Connection conn, Sha256Hash owner) throws SQLException {
        // orders: one unspent (always in the root) and one spent inside the window.
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO orders (blockhash, collectinghash, offercoinvalue, offertokenid,"
                        + " confirmed, spent, spenderblockhash) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, owner.getBytes());
            ps.setBytes(2, hash(31).getBytes());
            ps.setLong(3, 5_000L);
            ps.setString(4, "tok");
            ps.setBoolean(5, true);
            ps.setBoolean(6, false);
            ps.setBytes(7, null);
            ps.executeUpdate();
            ps.setBytes(1, owner.getBytes());
            ps.setBytes(2, hash(32).getBytes());
            ps.setLong(3, 7_000L);
            ps.setString(4, "tok");
            ps.setBoolean(5, true);
            ps.setBoolean(6, true);
            ps.setBytes(7, hash(101).getBytes());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO matching (txhash, tokenid, basetokenid, price, executedQuantity,"
                        + " inserttime, blockhash, chainlength)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, "txmatch");
            ps.setString(2, "tok");
            ps.setString(3, "base");
            ps.setLong(4, 100L);
            ps.setLong(5, 250L);
            ps.setLong(6, 0L);
            ps.setBytes(7, owner.getBytes());
            ps.setLong(8, 100L);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO orderresult (blockhash, orderresult, prevblockhash, confirmed,"
                        + " spent, spenderblockhash, rewardchainlength, chainlength, inserttime)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            // The row is owned by an on-ancestry block (chainlength 10).
            ps.setBytes(1, hash(101).getBytes());
            ps.setBytes(2, new byte[] {42});
            ps.setBytes(3, hash(102).getBytes());
            ps.setBoolean(4, true);
            ps.setBoolean(5, false);
            ps.setBytes(6, null);
            ps.setLong(7, 10L);
            ps.setLong(8, 10L);
            ps.setLong(9, 0L);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO contractevent (blockhash, collectinghash, contracttokenid,"
                        + " beneficiaryaddress, confirmed, spent)"
                        + " VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, owner.getBytes());
            ps.setBytes(2, hash(34).getBytes());
            ps.setString(3, "ctok");
            ps.setString(4, "addr");
            ps.setBoolean(5, true);
            ps.setBoolean(6, false);
            ps.executeUpdate();
        }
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
        when(mockStore.isBlockPruned(any(Sha256Hash.class))).thenReturn(true);
        when(mockStore.getStoreDomain()).thenReturn(BlockStoreInterface.StoreDomain.ORDER);
        return mockStore;
    }

    private SnapshotStateCollector collector(Site site, Sha256Hash checkpoint,
            Sha256Hash genesis) throws Exception {
        return new SnapshotStateCollector(mockStore(checkpoint, genesis), site.source, params,
                SnapshotStateCollector.provisionedModules(site.source,
                        BlockStoreInterface.StoreDomain.ORDER));
    }

    private static List<StagedRow> stagedRows(Map<String, List<StateTree.Leaf>> moduleLeaves) {
        List<StagedRow> rows = new ArrayList<>();
        for (List<StateTree.Leaf> leaves : moduleLeaves.values()) {
            for (StateTree.Leaf leaf : leaves) {
                SnapshotServingSource.KeyMaterialParts parts =
                        SnapshotServingSource.splitKeyMaterial(leaf.keyMaterial());
                rows.add(new StagedRow(parts.domainTag(), parts.keyBytes(), leaf.valueBytes()));
            }
        }
        return rows;
    }

    private static void assertSameLeaves(Map<String, List<StateTree.Leaf>> expected,
            Map<String, List<StateTree.Leaf>> actual, String what) {
        assertEquals(new TreeSet<>(expected.keySet()), new TreeSet<>(actual.keySet()),
                what + ": module set");
        for (Map.Entry<String, List<StateTree.Leaf>> e : expected.entrySet()) {
            List<StateTree.Leaf> want = e.getValue();
            List<StateTree.Leaf> got = actual.get(e.getKey());
            assertNotNull(got, what + ": module " + e.getKey());
            assertEquals(want.size(), got.size(), what + ": leaf count of " + e.getKey());
            for (int i = 0; i < want.size(); i++) {
                assertArrayEquals(want.get(i).keyMaterial(), got.get(i).keyMaterial(),
                        what + ": key of " + e.getKey() + " leaf " + i);
                assertArrayEquals(want.get(i).valueBytes(), got.get(i).valueBytes(),
                        what + ": value of " + e.getKey() + " leaf " + i);
            }
        }
    }

    private static long count(Connection conn, String table) throws SQLException {
        try (Statement s = conn.createStatement();
                ResultSet rs = s.executeQuery("SELECT count(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private StateSnapshotBuilder.Result body(Site site, SnapshotStateCollector.Result result,
            Sha256Hash genesis) throws Exception {
        SnapshotStateCollector collector = new SnapshotStateCollector(
                mockStore(result.checkpoint().checkpoint(), genesis), site.source, params,
                Set.copyOf(result.moduleLeaves().keySet()));
        return collector.buildBody(result, SnapshotComputation.defaultCoverage(), 0L,
                genesis.getBytes(), params.consensusDigest(), params.getSnapshotRuleVersion());
    }

    // ------------------------------------------------------------------
    // Test
    // ------------------------------------------------------------------

    /**
     * The snapshot carries the order-domain state: importing it into a second
     * order store reproduces the same leaves, module roots and state root as an
     * independent collection on the source store.
     */
    @Test
    void importPreservesTheOrderStateRoot() throws Exception {
        Sha256Hash checkpoint = hash(20);
        Sha256Hash genesis = hash(21);

        Site src = site(SRC_DB);
        seedChain(src.conn, checkpoint, genesis);
        seedOrderRows(src.conn, checkpoint);

        SnapshotStateCollector.Result srcResult = collector(src, checkpoint, genesis)
                .collect(checkpoint);
        Map<String, List<StateTree.Leaf>> srcLeaves = srcResult.moduleLeaves();
        assertTrue(srcLeaves.containsKey("orders"), "orders module must be collected: "
                + srcLeaves.keySet());
        assertTrue(srcLeaves.containsKey("contract"), "contract module must be collected");
        assertEquals(2L, srcResult.rowCounts().get("orders"),
                "one unspent and one spent-in-window order row");
        assertEquals(1L, srcResult.rowCounts().get("matching"));
        assertEquals(1L, srcResult.rowCounts().get("orderresult"));
        assertEquals(1L, srcResult.rowCounts().get("contractevent"));

        StateSnapshotBuilder.Result srcBody = body(src, srcResult, genesis);
        byte[] srcRoot = srcBody.body().stateRoot();

        // The destination is its own chain with stale order state.
        Site dst = site(DST_DB);
        insertBlock(dst.conn, hash(90), 5L, "BLOCKTYPE_BLOCK", 1L, Sha256Hash.ZERO_HASH, 3);
        try (PreparedStatement ps = dst.conn.prepareStatement(
                "INSERT INTO orders (blockhash, collectinghash, offercoinvalue, spent, confirmed)"
                        + " VALUES (?, ?, ?, ?, ?)")) {
            ps.setBytes(1, hash(91).getBytes());
            ps.setBytes(2, hash(92).getBytes());
            ps.setLong(3, 1L);
            ps.setBoolean(4, false);
            ps.setBoolean(5, true);
            ps.executeUpdate();
        }
        assertEquals(1L, count(dst.conn, "orders"));

        PostgreSQLSnapshotImportStore importer = new PostgreSQLSnapshotImportStore(dst.store);
        byte[] snapshotId = hash(77).getBytes();
        importer.stage(snapshotId, stagedRows(srcLeaves));
        importer.swapStaged(snapshotId, checkpoint.getBytes(), 100L);

        assertEquals(2L, count(dst.conn, "orders"), "the snapshot replaces the live order rows");
        assertEquals(1L, count(dst.conn, "matching"));
        assertEquals(1L, count(dst.conn, "orderresult"));
        assertEquals(1L, count(dst.conn, "contractevent"));
        assertEquals(0L, count(dst.conn, "orders WHERE collectinghash = '\\x"
                + bytesToHex(hash(92).getBytes()) + "'"), "the stale order row is gone");
        assertEquals(1L, count(dst.conn, "blocks WHERE chainlength = 100"),
                "the checkpoint block comes from the snapshot");
        assertEquals(0L, count(dst.conn, "blocks WHERE chainlength = 5"),
                "the destination's own block is replaced");

        // Re-collect on the imported store: same leaves, same roots.
        SnapshotStateCollector.Result dstResult = collector(dst, checkpoint, genesis)
                .collect(checkpoint);
        assertSameLeaves(srcLeaves, dstResult.moduleLeaves(), "imported order state");
        StateSnapshotBuilder.Result dstBody = body(dst, dstResult, genesis);
        assertArrayEquals(srcRoot, dstBody.body().stateRoot(),
                "the imported order store must compute the same state root");
        assertSameModuleRoots(srcBody, dstBody);

        // The import left the node's own light-client mirror in place; the
        // post-import Node-local reset clears it and keeps the imported state.
        dst.store.savePosState("bridge_light_client", "current:L0", new byte[] {1});
        dst.store.savePosState("bridge_light_client", "bootstrap:L0", new byte[] {2});
        dst.store.savePosState("bridge_certificate", "cert:L0:9:x", new byte[] {3});
        dst.store.savePosState("snapfloor", "floor", new byte[] {4});
        SnapshotNodeLocalReset.Report report = SnapshotNodeLocalReset.reset(dst.store);
        assertTrue(dst.store.getPosStateKeysByServicePrefix("bridge_light_client", "")
                .isEmpty(), "the light client is re-synced from L0 after an import");
        assertTrue(dst.store.getPosStateKeysByServicePrefix("bridge_certificate", "")
                .isEmpty());
        assertEquals(Set.of("floor"),
                dst.store.getPosStateKeysByServicePrefix("snapfloor", ""),
                "the floor the import wrote is preserved");
        assertTrue(report.services().contains("bridge_light_client"));
        assertEquals(2L, count(dst.conn, "orders"), "the imported order rows stay");
        assertEquals(1L, count(dst.conn, "orderresult"));
    }

    /**
     * Finding 9 of §16.37: the imported history is pruned by construction, so the
     * order startup preflight refuses to start until the operator supplies an
     * archive report or the explicit downgrade.
     */
    @Test
    void importedStoreRefusesRestartWithoutThePreflightArtifact() throws Exception {
        Sha256Hash checkpoint = hash(20);
        Sha256Hash genesis = hash(21);

        Site src = site(SRC_DB);
        seedChain(src.conn, checkpoint, genesis);
        seedOrderRows(src.conn, checkpoint);
        SnapshotStateCollector.Result srcResult = collector(src, checkpoint, genesis)
                .collect(checkpoint);

        Site dst = site(DST_DB);
        PostgreSQLSnapshotImportStore importer = new PostgreSQLSnapshotImportStore(dst.store);
        byte[] snapshotId = hash(77).getBytes();
        importer.stage(snapshotId, stagedRows(srcResult.moduleLeaves()));
        importer.swapStaged(snapshotId, checkpoint.getBytes(), 100L);

        // Every imported block has a blanked body, which is exactly what the
        // replay preflight refuses without an operator artifact.
        BlockStoreException refused = assertThrows(BlockStoreException.class,
                () -> ConsensusHistoryPreflight.assertReplayCompatible(dst.store, params));
        assertTrue(refused.getMessage().contains("pruned/blanked")
                        || refused.getMessage().contains("INCOMPLETE"),
                refused.getMessage());

        String previous = System.getProperty(ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY);
        try {
            System.setProperty(ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY, "true");
            ConsensusHistoryPreflight.assertReplayCompatible(dst.store, params);
        } finally {
            if (previous == null) {
                System.clearProperty(ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY);
            } else {
                System.setProperty(ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY, previous);
            }
        }
    }

    private static void assertSameModuleRoots(StateSnapshotBuilder.Result expected,
            StateSnapshotBuilder.Result actual) {
        assertEquals(new TreeSet<>(expected.body().modules().keySet()),
                new TreeSet<>(actual.body().modules().keySet()), "module set");
        for (Map.Entry<String, SnapshotBody.Module> e : expected.body().modules().entrySet()) {
            SnapshotBody.Module got = actual.body().modules().get(e.getKey());
            assertNotNull(got, "module " + e.getKey());
            assertArrayEquals(e.getValue().root(), got.root(), "module root " + e.getKey());
        }
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
