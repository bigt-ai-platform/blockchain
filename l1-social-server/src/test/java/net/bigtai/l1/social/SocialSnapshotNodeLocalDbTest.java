package net.bigtai.l1.social;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.SnapshotServingSource;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.StateTree;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.store.PostgreSQLSnapshotImportStore;
import net.bigtai.store.PostgreSQLSnapshotStateRowSource;
import net.bigtai.store.SnapshotStateCollector;

/**
 * L1 SOCIAL group state on the reset-snapshot path.
 *
 * The social chain keeps its group/membership state in {@code social_groups} /
 * {@code social_group_members} ({@link SocialGroupStore}), which the A.8
 * manifest classifies as <b>Node-local, not-in-root</b>
 * ({@code CLASS_NODE_LOCAL} / {@code WINDOW_NOT_IN_ROOT}). That matches the
 * code: the state machine runs at submission time
 * ({@code DispatcherController.promoteSocialRecord -> SocialGroupStore.apply})
 * as an admission gate, so the tables are a node-local cache of the admitted
 * social action stream, not snapshot-carried consensus state.
 *
 * So a reset snapshot neither carries nor restores social group state, and
 * these tests pin that:
 *
 * <ul>
 *   <li>the manifest classification is Node-local/not-in-root and the manifest
 *       column lists still match the live {@link SocialGroupStore} DDL;</li>
 *   <li>the collector reads no social rows even when {@code module:social} is
 *       selected, so the module set and the state root do not depend on the
 *       local social cache;</li>
 *   <li>a snapshot import leaves the local social rows untouched (no wipe, no
 *       overlay from the snapshot).</li>
 * </ul>
 *
 * Note on the last point: plan §5.4 step 5 (A.10) requires an import to
 * <em>reset</em> Node-local caches to a clean state. The import implementation
 * today replaces only Include/Mixed domains (plus the Include/Mixed
 * {@code pos_state} services); Node-local tables such as {@code social_groups}
 * and Node-local services ({@code casper}, {@code duty}, …, and the
 * {@code floor_<C>} terminator seeding, R17/R24) are not touched yet. These
 * tests pin the current behaviour so that adding the reset is a deliberate,
 * visible change.
 *
 * PostgreSQL is required; the tests abort (skip) when no local server is
 * reachable, like the other {@code *DbTest} classes.
 */
class SocialSnapshotNodeLocalDbTest {

    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final String ALICE = "did:pq:alice-owner";
    private static final String BOB = "did:pq:bob-owner";
    private static final String CAROL = "did:pq:carol-member";
    private static final String DAVE = "did:pq:dave-invited";
    private static final String STALE = "did:pq:stale-owner";

    /**
     * The scratch databases only create the core schema, so the collector is
     * pointed at {@code module:social} explicitly. The built-in modules
     * (core/bridge/token/stake/lookback/validator) are always selected.
     */
    private static final Set<String> SELECTED = Set.of("social");

    private final List<Site> sites = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (Site site : sites) {
            try {
                site.store.close();
            } catch (RuntimeException ignored) {
                // best effort
            }
            try {
                site.conn.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        sites.clear();
    }

    /** One scratch database with the core schema and the social DDL. */
    private static final class Site {
        final String name;
        final Connection conn;
        final PostgreSQLFullBlockStore store;
        final TestParams params;

        Site(String name, Connection conn, PostgreSQLFullBlockStore store, TestParams params) {
            this.name = name;
            this.conn = conn;
            this.store = store;
            this.params = params;
        }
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
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params, conn);
        store.create();
        Site site = new Site(name, conn, store, params);
        sites.add(site);
        socialGroupStore(name).createTables();
        return site;
    }

    /** A {@link SocialGroupStore} bound to the scratch database, as Spring would wire it. */
    private static SocialGroupStore socialGroupStore(String dbName) throws Exception {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl("jdbc:postgresql://" + HOST + ":" + PORT + "/" + dbName);
        ds.setUser(USER);
        ds.setPassword(PASSWORD);
        SocialGroupStore groups = new SocialGroupStore();
        Field f = SocialGroupStore.class.getDeclaredField("dataSource");
        f.setAccessible(true);
        f.set(groups, ds);
        return groups;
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

    /** Two groups and four member rows in the local social cache. */
    private static void seedSocialCache(SocialGroupStore groups) throws Exception {
        assertNull(groups.apply("social.group-create", ALICE, "group-alpha", "group-alpha", "open"),
                "group-alpha must be created");
        assertNull(groups.apply("social.group-create", BOB, "group-beta", "group-beta", "approval"),
                "group-beta must be created");
        assertNull(groups.apply("social.group-join", CAROL, null, "group-alpha", null),
                "carol must join the open group");
        assertNull(groups.apply("social.group-invite", ALICE, DAVE, "group-alpha", null),
                "dave must be invited to group-alpha");
    }

    /** A deliberately different local cache, to prove it does not move the root. */
    private static void seedOtherSocialCache(SocialGroupStore groups) throws Exception {
        assertNull(groups.apply("social.group-create", STALE, "group-stale", "group-stale", "open"),
                "group-stale must be created");
    }

    private static Map<String, List<String>> socialRows(Connection conn) throws SQLException {
        Map<String, List<String>> out = new LinkedHashMap<>();
        out.put("social_groups", rows(conn,
                "SELECT group_id, owner_did, policy FROM social_groups ORDER BY group_id"));
        out.put("social_group_members", rows(conn,
                "SELECT group_id, member_hash, member_did, role, status"
                        + " FROM social_group_members ORDER BY group_id, member_hash"));
        return out;
    }

    private static List<String> rows(Connection conn, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= columns; i++) {
                    if (i > 1) {
                        sb.append('|');
                    }
                    sb.append(rs.getString(i));
                }
                out.add(sb.toString());
            }
        }
        return out;
    }

    private static long count(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT count(*) FROM " + table);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void insertBlock(Connection c, Sha256Hash blockHash, long chainlength,
            String type, long slot, Sha256Hash prev) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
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

    private static void insertAnchor(Connection c, Sha256Hash owner) throws SQLException {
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

    private static void insertOutput(Connection c, Sha256Hash tx, long index, Sha256Hash owner)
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

    /** Minimal chain at the checkpoint: the collector only needs the checkpoint's ancestry. */
    private static void seedChain(Connection conn, Sha256Hash checkpoint, Sha256Hash genesis)
            throws SQLException {
        insertBlock(conn, checkpoint, 100L, "BLOCKTYPE_BEACON", 0L, genesis);
        insertBlock(conn, genesis, 0L, "BLOCKTYPE_BLOCK", -1L, Sha256Hash.ZERO_HASH);
        insertAnchor(conn, checkpoint);
        insertOutput(conn, hash(23), 0L, checkpoint);
    }

    private static BlockStoreInterface mockStore(Sha256Hash checkpoint, Sha256Hash genesis)
            throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Map<Sha256Hash, Long> cl = Map.of(checkpoint, 100L, genesis, 0L);
        Map<Sha256Hash, Sha256Hash> prev = Map.of(checkpoint, genesis);
        when(store.getRewardChainLength(any())).thenAnswer(
                inv -> cl.getOrDefault((Sha256Hash) inv.getArgument(0), -1L));
        when(store.getRewardPrevBlockHash(any())).thenAnswer(
                inv -> prev.get((Sha256Hash) inv.getArgument(0)));
        when(store.getBlockSlot(any())).thenAnswer(
                inv -> ((Sha256Hash) inv.getArgument(0)).equals(checkpoint) ? 0L : -1L);
        when(store.getPosState(any(String.class), any(String.class))).thenReturn(null);
        when(store.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);
        return store;
    }

    private static SnapshotStateCollector.Result collect(Site src, Sha256Hash checkpoint,
            Sha256Hash genesis) throws Exception {
        SnapshotStateCollector collector = new SnapshotStateCollector(
                mockStore(checkpoint, genesis),
                new PostgreSQLSnapshotStateRowSource(src.conn),
                src.params,
                SELECTED);
        return collector.collect(checkpoint);
    }

    /** Collector leaves -> staged rows, exactly as the import pipeline splits them. */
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

    /** {@code StateTree.Leaf} holds byte arrays, so record equality is not enough. */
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

    // ------------------------------------------------------------------
    // Tests
    // ------------------------------------------------------------------

    /**
     * The manifest must classify the social tables Node-local / not-in-root.
     * An Include or Mixed classification would pull the node-local social
     * cache into the immutable root, so every social node would have to agree
     * on a cache built from the actions it happened to admit.
     */
    @Test
    void socialTablesAreNodeLocalAndNotInTheRoot() {
        Map<String, CoverageEntry> entries = new LinkedHashMap<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if ("social".equals(e.module())) {
                entries.put(e.name(), e);
            }
        }
        assertEquals(List.of("social_group_members", "social_groups"),
                new ArrayList<>(entries.keySet()),
                "the manifest must carry exactly the two social tables");
        for (CoverageEntry e : entries.values()) {
            assertEquals(CoverageEntry.KIND_TABLE, e.kind(), e.name());
            assertEquals(CoverageEntry.CLASS_NODE_LOCAL, e.classCode(),
                    e.name() + " must stay Node-local (not snapshot-carried state)");
            assertEquals(CoverageEntry.WINDOW_NOT_IN_ROOT, e.windowPolicy(), e.name());
            assertEquals("module:social", e.namespace(), e.name());
        }
        // The exclusion comes from the classification, not from a missing
        // module selection: a default collector selects module:social.
        assertTrue(SnapshotStateCollector.defaultSelectedModules().contains("social"),
                "module:social is selected by default");
    }

    /**
     * The manifest column lists for the social tables must still match the live
     * {@link SocialGroupStore} DDL. The manifest is the coverage contract: a
     * social column that is neither listed nor deliberately excluded is an
     * uncovered column, and the fix is a manifest update, not a silent drift.
     */
    @Test
    void manifestSocialColumnsMatchTheSocialSchema() throws Exception {
        Site site = site("bigtangle_social_node_local_manifest_it");
        Map<String, TreeSet<String>> manifest = new LinkedHashMap<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (!"social".equals(e.module()) || e.kind() != CoverageEntry.KIND_TABLE) {
                continue;
            }
            TreeSet<String> columns = new TreeSet<>();
            for (String c : e.keyColumns()) {
                columns.add(c.toLowerCase(Locale.ROOT));
            }
            for (String c : e.includedColumns()) {
                columns.add(c.toLowerCase(Locale.ROOT));
            }
            for (String c : e.excludedColumns()) {
                columns.add(c.toLowerCase(Locale.ROOT));
            }
            manifest.put(e.name(), columns);
        }
        assertEquals(List.of("social_group_members", "social_groups"),
                new ArrayList<>(manifest.keySet()));

        for (Map.Entry<String, TreeSet<String>> e : manifest.entrySet()) {
            TreeSet<String> live = new TreeSet<>();
            try (PreparedStatement ps = site.conn.prepareStatement(
                    "SELECT lower(column_name) FROM information_schema.columns"
                            + " WHERE table_schema = current_schema() AND lower(table_name) = ?")) {
                ps.setString(1, e.getKey());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        live.add(rs.getString(1));
                    }
                }
            }
            assertFalse(live.isEmpty(), "social DDL must be present in the scratch database");
            assertEquals(live, e.getValue(), "manifest vs live columns for " + e.getKey());
        }
    }

    /**
     * Even with module:social selected, the collector emits no social leaves
     * and no social row counts: the local social cache is not snapshot state.
     */
    @Test
    void collectorReadsNoSocialRows() throws Exception {
        Sha256Hash checkpoint = hash(20);
        Sha256Hash genesis = hash(21);
        Site src = site("bigtangle_social_node_local_src_it");
        seedChain(src.conn, checkpoint, genesis);
        seedSocialCache(socialGroupStore(src.name));
        assertEquals(2, socialRows(src.conn).get("social_groups").size(),
                "the local social cache must be non-empty for this test to mean anything");

        SnapshotStateCollector.Result result = collect(src, checkpoint, genesis);

        List<StateTree.Leaf> social = result.moduleLeaves().get("social");
        assertTrue(social == null || social.isEmpty(),
                "module:social must contribute no leaves, got " + (social == null ? 0 : social.size()));
        assertNull(result.rowCounts().get("social_groups"), "social_groups must not be read");
        assertNull(result.rowCounts().get("social_group_members"),
                "social_group_members must not be read");
        // The collect itself still worked: the built-in modules are populated.
        assertFalse(result.moduleLeaves().isEmpty(), "core modules must still be collected");
        assertTrue(result.rowCounts().getOrDefault("blocks", 0L) > 0L, "blocks are collected");
    }

    /**
     * Two social nodes with different local social caches collect byte-identical
     * leaves and row counts. That is what makes the state root a consensus
     * value: it does not depend on which social actions a node admitted.
     */
    @Test
    void socialCacheDoesNotChangeTheCollectedState() throws Exception {
        Sha256Hash checkpoint = hash(30);
        Sha256Hash genesis = hash(31);

        Site one = site("bigtangle_social_node_local_one_it");
        seedChain(one.conn, checkpoint, genesis);
        seedSocialCache(socialGroupStore(one.name));

        Site two = site("bigtangle_social_node_local_two_it");
        seedChain(two.conn, checkpoint, genesis);
        seedOtherSocialCache(socialGroupStore(two.name));

        assertFalse(socialRows(one.conn).equals(socialRows(two.conn)),
                "the two local caches must differ for this test to mean anything");

        SnapshotStateCollector.Result r1 = collect(one, checkpoint, genesis);
        SnapshotStateCollector.Result r2 = collect(two, checkpoint, genesis);
        assertSameLeaves(r1.moduleLeaves(), r2.moduleLeaves(), "social cache independence");
        assertEquals(r1.rowCounts(), r2.rowCounts(), "row counts must not depend on the cache");
    }

    /**
     * A snapshot import replaces every Include/Mixed domain it carries and, in
     * the current implementation, leaves the node-local social cache alone: the
     * local rows are neither wiped by the empty-domain pass nor overwritten by
     * the snapshot. The plan (A.10 step 5) wants Node-local caches reset on
     * import; when that lands this test flips to "the cache is cleared".
     */
    @Test
    void snapshotImportLeavesTheSocialCacheUntouched() throws Exception {
        Sha256Hash checkpoint = hash(40);
        Sha256Hash genesis = hash(41);

        Site src = site("bigtangle_social_node_local_import_src_it");
        seedChain(src.conn, checkpoint, genesis);
        seedSocialCache(socialGroupStore(src.name));
        SnapshotStateCollector.Result result = collect(src, checkpoint, genesis);
        List<StagedRow> rows = stagedRows(result.moduleLeaves());
        assertFalse(rows.isEmpty(), "the snapshot must carry state");
        assertTrue(rows.stream().noneMatch(r -> r.domain.startsWith("social")),
                "no staged domain may be a social table: "
                        + rows.stream().map(r -> r.domain).distinct().toList());

        Site dst = site("bigtangle_social_node_local_import_dst_it");
        // A different chain (its own row that the snapshot does not have) and a
        // different local social cache.
        insertBlock(dst.conn, hash(90), 5L, "BLOCKTYPE_BLOCK", 1L, Sha256Hash.ZERO_HASH);
        seedOtherSocialCache(socialGroupStore(dst.name));
        Map<String, List<String>> cacheBefore = socialRows(dst.conn);
        assertEquals(1, count(dst.conn, "blocks WHERE chainlength = 5"),
                "the destination chain must have its own block for this test to mean anything");
        assertEquals(0, count(dst.conn, "blocks WHERE chainlength = 100"));

        PostgreSQLSnapshotImportStore importer = new PostgreSQLSnapshotImportStore(dst.store);
        byte[] snapshotId = hash(77).getBytes();
        importer.stage(snapshotId, rows);
        importer.swapStaged(snapshotId, checkpoint.getBytes(), 100L);

        // The import really ran: the Include domains came from the snapshot...
        assertEquals(1, count(dst.conn, "blocks WHERE chainlength = 100"),
                "the checkpoint block must come from the snapshot");
        assertEquals(0, count(dst.conn, "blocks WHERE chainlength = 5"),
                "the destination's own block must be replaced by the snapshot state");
        assertEquals(1L, count(dst.conn, "snapshot_apply_state"),
                "the applied marker must be written");
        // ...and the node-local social cache is exactly as it was. (Plan A.10
        // step 5 wants it reset; today the import does not touch Node-local
        // tables, so this assertion pins that gap.)
        assertEquals(cacheBefore, socialRows(dst.conn),
                "the node-local social cache must survive a snapshot import unchanged");
    }
}
