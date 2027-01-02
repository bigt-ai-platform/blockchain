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
import java.nio.charset.StandardCharsets;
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

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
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
 * <p>Group state is chain-derived: {@code social_group_ops} is an append-only
 * log of the accepted {@code social.group*} records of confirmed blocks
 * (keyed by {@code (blockhash, txindex)}, positioned by {@code chainlength}) and
 * is classified <b>Include, full-state</b> in the A.8 manifest, so the snapshot
 * root covers it and a reset snapshot carries it. The
 * {@code social_groups}/{@code social_group_members} tables are the
 * <b>Derived-recompute</b> projection of that log, and
 * {@code social_group_projection} is the Node-local rebuild marker.</p>
 *
 * <p>So every node derives the same group state from the same confirmed blocks,
 * a node that joins from a reset snapshot rebuilds the same projection from the
 * log the snapshot carried, and the mempool admission check never moves state.
 * These tests pin exactly that.</p>
 *
 * PostgreSQL is required; the tests abort (skip) when no local server is
 * reachable, like the other {@code *DbTest} classes.
 */
class SocialGroupSnapshotDbTest {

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
        final SocialGroupStore groups;

        Site(String name, Connection conn, PostgreSQLFullBlockStore store, TestParams params,
                SocialGroupStore groups) {
            this.name = name;
            this.conn = conn;
            this.store = store;
            this.params = params;
            this.groups = groups;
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
        SocialGroupStore groups = socialGroupStore(name);
        groups.createTables();
        Site site = new Site(name, conn, store, params, groups);
        sites.add(site);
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

    /** A block whose transactions carry the given social.group records, in order. */
    private static BlockWrap block(TestParams params, Sha256Hash prev, String... records) {
        Block b = new Block(params);
        b.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        b.setPrevBlockHash(prev);
        b.setPrevBranchBlockHash(Sha256Hash.ZERO_HASH);
        for (String record : records) {
            Transaction tx = new Transaction(params);
            tx.setDataClassName("SocialRecord");
            tx.setData(record.getBytes(StandardCharsets.UTF_8));
            b.addTransaction(tx);
        }
        return new BlockWrap(b, BlockEvaluation.buildInitial(b), params);
    }

    private static String record(String type, String from, String to, String groupId,
            String policy) {
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"type\":\"").append(type).append("\",");
        sb.append("\"from\":\"").append(from).append("\",");
        if (to != null) {
            sb.append("\"to\":\"").append(to).append("\",");
        }
        if (groupId != null) {
            sb.append("\"groupId\":\"").append(groupId).append("\",");
        }
        if (policy != null) {
            sb.append("\"policy\":\"").append(policy).append("\",");
        }
        sb.append("\"ts\":1}");
        return sb.toString();
    }

    /** Logs two groups, one join and one invite through the confirmed-op path. */
    private static void seedConfirmedOps(Site site) throws Exception {
        byte[] b1 = hash(101).getBytes();
        byte[] b2 = hash(102).getBytes();
        assertNull(site.groups.applyConfirmed(b1, 0, 10L, "social.group-create", ALICE,
                "group-alpha", "group-alpha", "open"), "group-alpha must be confirmed");
        assertNull(site.groups.applyConfirmed(b1, 1, 10L, "social.group-join", CAROL, null,
                "group-alpha", null), "carol must join group-alpha");
        assertNull(site.groups.applyConfirmed(b2, 0, 11L, "social.group-create", BOB,
                "group-beta", "group-beta", "approval"), "group-beta must be confirmed");
        assertNull(site.groups.applyConfirmed(b2, 1, 11L, "social.group-invite", ALICE, DAVE,
                "group-alpha", null), "dave must be invited to group-alpha");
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

    private static List<String> opRows(Connection conn) throws SQLException {
        return rows(conn, "SELECT encode(blockhash,'hex'), txindex, chainlength, op_type, from_did,"
                + " to_ref, group_id, policy FROM social_group_ops"
                + " ORDER BY chainlength, txindex, blockhash");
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

    /**
     * Minimal chain at the checkpoint: the collector only needs the checkpoint's
     * ancestry. The two confirmed op blocks (chainlength 10 and 11) are
     * ancestors of the checkpoint, so their ops are in the root at C.
     */
    private static void seedChain(Connection conn, Sha256Hash checkpoint, Sha256Hash genesis)
            throws SQLException {
        insertBlock(conn, checkpoint, 100L, "BLOCKTYPE_BEACON", 0L, hash(102));
        insertBlock(conn, hash(102), 11L, "BLOCKTYPE_BEACON", 0L, hash(101));
        insertBlock(conn, hash(101), 10L, "BLOCKTYPE_BEACON", 0L, genesis);
        insertBlock(conn, genesis, 0L, "BLOCKTYPE_BLOCK", -1L, Sha256Hash.ZERO_HASH);
        insertAnchor(conn, checkpoint);
        insertOutput(conn, hash(23), 0L, checkpoint);
    }

    private static BlockStoreInterface mockStore(Sha256Hash checkpoint, Sha256Hash genesis)
            throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Map<Sha256Hash, Long> cl = Map.of(checkpoint, 100L, hash(102), 11L, hash(101), 10L,
                genesis, 0L);
        Map<Sha256Hash, Sha256Hash> prev = Map.of(checkpoint, hash(102), hash(102), hash(101),
                hash(101), genesis);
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
    // Tests: coverage manifest
    // ------------------------------------------------------------------

    /**
     * The op log must be Include/full-state (it is the snapshot-carried social
     * state) and the projection must stay out of the root (it is recomputed from
     * the log, so two nodes with different local projections still agree).
     */
    @Test
    void manifestClassifiesOpsAsIncludeAndProjectionAsDerived() {
        Map<String, CoverageEntry> entries = new LinkedHashMap<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if ("social".equals(e.module())) {
                entries.put(e.name(), e);
            }
        }
        assertEquals(List.of("social_group_members", "social_group_ops", "social_group_projection",
                "social_groups"), new ArrayList<>(entries.keySet()),
                "the manifest must carry exactly the four social tables");

        CoverageEntry ops = entries.get("social_group_ops");
        assertEquals(CoverageEntry.KIND_TABLE, ops.kind());
        assertEquals(CoverageEntry.CLASS_INCLUDE, ops.classCode(), "the op log is snapshot state");
        assertEquals(CoverageEntry.WINDOW_FULL_STATE, ops.windowPolicy(),
                "every op at or below C is carried, so a snapshot node can rebuild the projection");
        assertEquals("module:social", ops.namespace());
        assertEquals(List.of("blockhash", "txindex"), ops.keyColumns());
        assertEquals(List.of("chainlength", "op_type", "from_did", "to_ref", "group_id", "policy"),
                ops.includedColumns());

        for (String derived : List.of("social_groups", "social_group_members")) {
            CoverageEntry e = entries.get(derived);
            assertEquals(CoverageEntry.CLASS_DERIVED, e.classCode(),
                    derived + " must stay Derived-recompute (rebuilt from the op log)");
            assertEquals(CoverageEntry.WINDOW_NOT_IN_ROOT, e.windowPolicy(), derived);
        }
        CoverageEntry marker = entries.get("social_group_projection");
        assertEquals(CoverageEntry.CLASS_NODE_LOCAL, marker.classCode(), "marker is Node-local");
        assertEquals(CoverageEntry.WINDOW_NOT_IN_ROOT, marker.windowPolicy());

        assertTrue(SnapshotStateCollector.defaultSelectedModules().contains("social"),
                "module:social is selected by default");
    }

    /** The manifest column lists must match the live social DDL. */
    @Test
    void manifestColumnsMatchTheSocialSchema() throws Exception {
        Site site = site("bigtangle_social_snapshot_columns_it");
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
        assertEquals(4, manifest.size());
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
            assertFalse(live.isEmpty(), "social DDL must exist for " + e.getKey());
            assertEquals(live, e.getValue(), "manifest vs live columns for " + e.getKey());
        }
    }

    // ------------------------------------------------------------------
    // Tests: snapshot content
    // ------------------------------------------------------------------

    /** The snapshot carries the op log and nothing from the derived projection. */
    @Test
    void collectorCarriesTheOpLogAndNotTheProjection() throws Exception {
        Sha256Hash checkpoint = hash(20);
        Sha256Hash genesis = hash(21);
        Site src = site("bigtangle_social_snapshot_collect_it");
        seedChain(src.conn, checkpoint, genesis);
        seedConfirmedOps(src);
        assertEquals(2, socialRows(src.conn).get("social_groups").size(),
                "the projection must show both groups before collecting");
        assertEquals(4, opRows(src.conn).size());

        SnapshotStateCollector.Result result = collect(src, checkpoint, genesis);

        List<StateTree.Leaf> social = result.moduleLeaves().get("social");
        assertNotNull(social, "module:social must be in the snapshot, modules="
                + result.moduleLeaves().keySet());
        assertEquals(4, social.size(), "one leaf per confirmed social group op");
        assertEquals(4L, result.rowCounts().get("social_group_ops"));
        assertNull(result.rowCounts().get("social_groups"), "the projection is not snapshot state");
        assertNull(result.rowCounts().get("social_group_members"));
        assertNull(result.rowCounts().get("social_group_projection"));

        SnapshotStateCollector.Result again = collect(src, checkpoint, genesis);
        assertSameLeaves(result.moduleLeaves(), again.moduleLeaves(), "social op leaves");
    }

    /**
     * An op from a block that is not on the ancestry at C (a side branch, here
     * chainlength 12 with no path to the checkpoint) is not part of the snapshot:
     * the state root is a function of the confirmed chain at C, not of the local
     * log contents.
     */
    @Test
    void collectorExcludesOpsFromBlocksOffTheAncestry() throws Exception {
        Sha256Hash checkpoint = hash(20);
        Sha256Hash genesis = hash(21);
        Site src = site("bigtangle_social_snapshot_branch_it");
        seedChain(src.conn, checkpoint, genesis);
        seedConfirmedOps(src);
        // A confirmed-but-not-ancestor block (side branch) with its own op.
        assertNull(src.groups.applyConfirmed(hash(103).getBytes(), 0, 12L, "social.group-create",
                STALE, "group-stale", "group-stale", "open"));

        SnapshotStateCollector.Result result = collect(src, checkpoint, genesis);
        assertEquals(4L, result.rowCounts().get("social_group_ops"),
                "an op from a side-branch block must not enter the snapshot at C");
        assertEquals(4, result.moduleLeaves().get("social").size());
    }

    // ------------------------------------------------------------------
    // Tests: import + rebuild
    // ------------------------------------------------------------------

    /**
     * A reset snapshot restores the op log and a fresh node rebuilds exactly the
     * same group state from it, dropping any projection it had locally.
     */
    @Test
    void snapshotImportRestoresSocialGroupState() throws Exception {
        Sha256Hash checkpoint = hash(40);
        Sha256Hash genesis = hash(41);

        Site src = site("bigtangle_social_snapshot_src_it");
        seedChain(src.conn, checkpoint, genesis);
        seedConfirmedOps(src);
        Map<String, List<String>> expected = socialRows(src.conn);
        List<String> expectedOps = opRows(src.conn);
        assertEquals(4, expectedOps.size());
        SnapshotStateCollector.Result result = collect(src, checkpoint, genesis);
        List<StagedRow> rows = stagedRows(result.moduleLeaves());
        assertTrue(rows.stream().anyMatch(r -> "social_group_ops".equals(r.domain)),
                "the op log must be a staged domain");

        Site dst = site("bigtangle_social_snapshot_dst_it");
        // A joined node: own chain, own (stale) local projection, empty log.
        insertBlock(dst.conn, hash(90), 5L, "BLOCKTYPE_BLOCK", 1L, Sha256Hash.ZERO_HASH);
        assertNull(dst.groups.apply("social.group-create", STALE, "group-stale", "group-stale",
                "open"), "stale local group");
        assertEquals(1, socialRows(dst.conn).get("social_groups").size());
        assertEquals(0, opRows(dst.conn).size());

        PostgreSQLSnapshotImportStore importer = new PostgreSQLSnapshotImportStore(dst.store);
        byte[] snapshotId = hash(77).getBytes();
        importer.stage(snapshotId, rows);
        importer.swapStaged(snapshotId, checkpoint.getBytes(), 100L);

        assertEquals(expectedOps, opRows(dst.conn), "the snapshot must carry the op log");
        assertEquals(1, count(dst.conn, "blocks WHERE chainlength = 100"),
                "the checkpoint block must come from the snapshot");
        assertEquals(0, count(dst.conn, "blocks WHERE chainlength = 5"),
                "the destination's own block must be replaced by the snapshot state");

        // The projection is derived: rebuilding from the imported log must
        // reproduce the source node's group state exactly (stale group gone).
        dst.groups.ensureProjection();
        assertEquals(expected, socialRows(dst.conn),
                "a snapshot node must derive the same group state as the source node");
    }

    // ------------------------------------------------------------------
    // Tests: confirmation path
    // ------------------------------------------------------------------

    /**
     * Confirmed blocks move the state, the same block re-confirmed is a no-op,
     * an unconfirmed block unwinds, and two nodes given the same blocks in
     * chainlength order end up with identical state and identical op logs.
     */
    @Test
    void confirmationAppliesIdempotentlyUnwindsAndIsDeterministic() throws Exception {
        TestParams params = new TestParams();
        Site one = site("bigtangle_social_confirm_one_it");
        Site two = site("bigtangle_social_confirm_two_it");
        SocialGroupConfirmation extOne = new SocialGroupConfirmation(one.groups);
        SocialGroupConfirmation extTwo = new SocialGroupConfirmation(two.groups);

        BlockWrap b1 = block(params, hash(200),
                record("social.group-create", ALICE, "group-alpha", "group-alpha", "open"),
                record("social.group-join", CAROL, null, "group-alpha", null));
        BlockWrap b2 = block(params, hash(201),
                record("social.group-invite", ALICE, DAVE, "group-alpha", null));

        assertTrue(extOne.checkPreConfirm(null, b1, 10L, null), "b1 ops are valid");
        // Confirmation order is chainlength order on every node.
        extOne.confirmBlock(null, b1, true, 10L, null);
        extTwo.confirmBlock(null, b1, true, 10L, null);
        extOne.confirmBlock(null, b1, true, 10L, null); // re-confirm: must be a no-op
        assertEquals(2, opRows(one.conn).size(), "re-confirming a block must not re-log its ops");
        extOne.confirmBlock(null, b2, true, 11L, null);
        extTwo.confirmBlock(null, b2, true, 11L, null);

        Map<String, List<String>> stateOne = socialRows(one.conn);
        assertEquals(stateOne, socialRows(two.conn),
                "both nodes must derive the same group state from the same blocks");
        assertEquals(opRows(one.conn), opRows(two.conn), "identical op logs");

        // Unconfirming unwinds highest-first (children before parents), which is
        // the order the log replay depends on.
        extOne.confirmBlock(null, b2, false, 11L, null);
        extOne.confirmBlock(null, b1, false, 10L, null);
        assertEquals(List.of(), opRows(one.conn), "the unwound blocks' ops are dropped");
        assertEquals(List.of(), socialRows(one.conn).get("social_groups"),
                "the projection is rebuilt from the remaining log");

        // And the invalid op is refused before it can move anything.
        extOne.confirmBlock(null, b1, true, 10L, null);
        BlockWrap bad = block(params, hash(202),
                record("social.group-kick", CAROL, ALICE, "group-alpha", null));
        assertFalse(extOne.checkPreConfirm(null, bad, 12L, null),
                "a non-admin kick must veto the block");
        assertEquals(2, opRows(one.conn).size(), "a vetoed block logs nothing");
    }

    /** The mempool admission check reads state and never moves it. */
    @Test
    void admissionValidationDoesNotMoveState() throws Exception {
        Site site = site("bigtangle_social_admission_it");
        assertNull(site.groups.validate("social.group-create", ALICE, "group-alpha", "group-alpha",
                "open"), "a fresh group-create is acceptable");
        assertEquals(0, opRows(site.conn).size(), "admission must not log an op");
        assertEquals(List.of(), socialRows(site.conn).get("social_groups"),
                "admission must not move the projection");

        // A real confirmed op, then the same admission check must reject a repeat.
        assertNull(site.groups.applyConfirmed(hash(301).getBytes(), 0, 10L, "social.group-create",
                ALICE, "group-alpha", "group-alpha", "open"));
        assertEquals("group already exists",
                site.groups.validate("social.group-create", ALICE, "group-alpha", "group-alpha",
                        "open"));
        assertEquals("group already exists",
                site.groups.validateBlock(List.of(
                        new SocialGroupStore.Op(0, "social.group-create", ALICE, "group-2",
                                "group-2", "open"),
                        new SocialGroupStore.Op(1, "social.group-create", ALICE, "group-2",
                                "group-2", "open"))),
                "later ops in a block see the effect of earlier ones");
        assertEquals(1, opRows(site.conn).size());
    }
}
