package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateRows;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.store.SnapshotStateRowSource.Row;
import net.bigtai.store.SnapshotStateRowSource.RowFilter;
import net.bigtai.store.SnapshotStateRowSource.TableSnapshot;

/**
 * Deterministic state-at-C predicate/window/canonicalization tests for
 * {@link SnapshotStateCollector} using a Mockito BlockStoreInterface and fake
 * row source (no PostgreSQL required).
 */
class SnapshotStateCollectorTest {

    private static final long SLOTS = 8L;
    private static final long C_CL = 5000L;
    private static final long C_SLOT = 40_000L;
    private static final long WINDOW_START = C_CL - SnapshotConstantsW.wConfirmed(SLOTS);

    private static Sha256Hash h(int seed) {
        byte[] b = new byte[32];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) (seed * 37 + i + 1);
        }
        return Sha256Hash.wrap(b);
    }

    private static byte[] hb(int seed) {
        return h(seed).getBytes();
    }

    private static StateRows.Column c(String name, StateRows.Kind kind) {
        return new StateRows.Column(name, kind, true);
    }

    private static List<Object> vals(Object... values) {
        return new ArrayList<>(Arrays.asList(values));
    }

    private static boolean hasLeaf(List<StateTree.Leaf> leaves, StateTree.Leaf expected) {
        for (StateTree.Leaf leaf : leaves) {
            if (Arrays.equals(leaf.keyMaterial(), expected.keyMaterial())
                    && Arrays.equals(leaf.valueBytes(), expected.valueBytes())) {
                return true;
            }
        }
        return false;
    }

    private static final class ConstantsHolder {
    }

    /** Local mirror to avoid exposing protocol constants indirectly in test math. */
    private static final class SnapshotConstantsW {
        static long wConfirmed(long slots) {
            return net.bigtai.state.SnapshotConstants.wConfirmed(slots);
        }
    }

    private static NetworkParameters params() {
        TestParams p = new TestParams();
        p.setSlotsPerEpoch(SLOTS);
        return p;
    }

    // ---------------------------------------------------------------
    // Fake row source
    // ---------------------------------------------------------------

    private static final class FakeRowSource implements SnapshotStateRowSource {
        final Map<String, TableSnapshot> configured = new HashMap<>();
        final Set<String> absent = new java.util.HashSet<>();
        final Set<String> requested = new java.util.LinkedHashSet<>();

        FakeRowSource set(TableSnapshot snap) {
            configured.put(snap.table, snap);
            return this;
        }

        FakeRowSource absent(String table) {
            absent.add(table);
            return this;
        }

        @Override
        public TableSnapshot readTable(String tableName, RowFilter filter) {
            requested.add(tableName);
            if (absent.contains(tableName)) {
                return TableSnapshot.absent(tableName);
            }
            TableSnapshot configuredSnap = configured.get(tableName);
            if (configuredSnap != null) {
                return configuredSnap;
            }
            return emptyTable(tableName);
        }
    }

    private static TableSnapshot emptyTable(String table) {
        CoverageEntry e = includeEntry(table);
        List<StateRows.Column> keys = new ArrayList<>();
        for (String name : e.keyColumns()) {
            keys.add(c(name, StateRows.Kind.TEXT));
        }
        List<StateRows.Column> incs = new ArrayList<>();
        for (String name : e.includedColumns()) {
            incs.add(c(name, table.equals("pos_state") && name.equals("value")
                    ? StateRows.Kind.BYTES : StateRows.Kind.TEXT));
        }
        return new TableSnapshot(table, true, keys, incs, List.of());
    }

    private static CoverageEntry includeEntry(String table) {
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_TABLE && e.name().equals(table)) {
                return e;
            }
        }
        throw new IllegalArgumentException("no entry " + table);
    }

    private static TableSnapshot table(String table, Map<String, StateRows.Kind> kinds,
            List<Row> rows) {
        CoverageEntry e = includeEntry(table);
        List<StateRows.Column> keys = columns(e.keyColumns(), kinds);
        List<StateRows.Column> incs = columns(e.includedColumns(), kinds);
        return new TableSnapshot(table, true, keys, incs, rows);
    }

    private static List<StateRows.Column> columns(List<String> names,
            Map<String, StateRows.Kind> kinds) {
        List<StateRows.Column> out = new ArrayList<>();
        for (String n : names) {
            out.add(c(n, kinds.getOrDefault(n, StateRows.Kind.TEXT)));
        }
        return out;
    }

    // ---------------------------------------------------------------
    // Fake store fixture
    // ---------------------------------------------------------------

    private static final class StoreFixture {
        final BlockStoreInterface store = mock(BlockStoreInterface.class);
        final Map<Sha256Hash, Long> chainlength = new HashMap<>();
        final Map<Sha256Hash, Sha256Hash> prev = new HashMap<>();
        final Map<Sha256Hash, Long> slot = new HashMap<>();
        final Map<String, Map<String, byte[]>> posState = new HashMap<>();

        StoreFixture() throws Exception {
            when(store.getRewardChainLength(any(Sha256Hash.class))).thenAnswer(inv -> {
                Sha256Hash h = (Sha256Hash) inv.getArgument(0);
                Long v = chainlength.get(h);
                return v == null ? -1L : v;
            });
            when(store.getRewardPrevBlockHash(any(Sha256Hash.class))).thenAnswer(inv -> {
                Sha256Hash h = (Sha256Hash) inv.getArgument(0);
                return prev.get(h);
            });
            when(store.getBlockSlot(any(Sha256Hash.class))).thenAnswer(inv -> {
                Sha256Hash h = (Sha256Hash) inv.getArgument(0);
                Long v = slot.get(h);
                return v == null ? -1L : v;
            });
            when(store.getPosState(any(String.class), any(String.class))).thenAnswer(inv -> {
                Map<String, byte[]> byKey = posState.get((String) inv.getArgument(0));
                return byKey == null ? null : byKey.get((String) inv.getArgument(1));
            });
            when(store.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);
        }

        StoreFixture link(Sha256Hash hash, long cl, Sha256Hash prevHash) {
            chainlength.put(hash, cl);
            if (prevHash != null) {
                prev.put(hash, prevHash);
            }
            return this;
        }

        StoreFixture slot(Sha256Hash hash, long slotValue) {
            slot.put(hash, slotValue);
            return this;
        }

        StoreFixture posState(String service, String key, byte[] value) {
            posState.computeIfAbsent(service, k -> new HashMap<>()).put(key, value);
            return this;
        }
    }

    private static List<Row> blocksRows(List<BlockRow> rows) {
        List<Row> out = new ArrayList<>();
        for (BlockRow r : rows) {
            out.add(new Row(List.of(r.hash), List.of(
                    (long) r.chainlength, hb(90), hb(91), r.type, r.chainlength,
                    hb(92), r.slot)));
        }
        return out;
    }

    private record BlockRow(byte[] hash, long chainlength, String type, long slot) {
    }

    private static BlockRow block(Sha256Hash hash, long cl, String type, long slot) {
        return new BlockRow(hash.getBytes(), cl, type, slot);
    }

    private static Map<String, StateRows.Kind> kinds(Object... pairs) {
        Map<String, StateRows.Kind> out = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], (StateRows.Kind) pairs[i + 1]);
        }
        return out;
    }

    // ---------------------------------------------------------------
    // Table schema helpers (exact manifest order)
    // ---------------------------------------------------------------

    private static final Map<String, StateRows.Kind> OUTPUTS_KINDS = kinds(
            "hash", StateRows.Kind.BYTES, "outputindex", StateRows.Kind.I64,
            "blockhash", StateRows.Kind.BYTES, "coinvalue", StateRows.Kind.BYTES,
            "scriptbytes", StateRows.Kind.BYTES, "addresstargetable", StateRows.Kind.I64,
            "coinbase", StateRows.Kind.BOOL, "minimumsign", StateRows.Kind.I64,
            "time", StateRows.Kind.I64, "spent", StateRows.Kind.BOOL,
            "spenderblockhash", StateRows.Kind.BYTES);

    private static Row outputRow(Sha256Hash txHash, long index, Sha256Hash ownerBlock,
            boolean spent, Sha256Hash spender) {
        return new Row(
                List.of(txHash.getBytes(), index, ownerBlock.getBytes()),
                vals(new byte[] {1}, new byte[] {2}, null, null, null, null, null, null,
                        0L, null, spent, spender == null ? null : spender.getBytes()));
    }

    private static StateTree.Leaf expectedOutputLeaf(Sha256Hash txHash, long index,
            Sha256Hash ownerBlock, boolean spent, Sha256Hash spender) {
        Map<String, StateRows.Kind> k = OUTPUTS_KINDS;
        List<StateRows.Column> keys = columns(List.of("hash", "outputindex", "blockhash"), k);
        List<StateRows.Column> incs = columns(includeEntry("outputs").includedColumns(), k);
        return StateRows.rowLeaf("outputs", keys,
                List.of(txHash.getBytes(), index, ownerBlock.getBytes()),
                incs, vals(new byte[] {1}, new byte[] {2}, null, null, null, null, null,
                        null, 0L, null, spent, spender == null ? null : spender.getBytes()));
    }

    private static final Map<String, StateRows.Kind> ANCHOR_KINDS = kinds(
            "blockHash", StateRows.Kind.TEXT, "chainId", StateRows.Kind.TEXT,
            "l1RewardHeadHash", StateRows.Kind.TEXT, "l1Height", StateRows.Kind.I64,
            "signatureHex", StateRows.Kind.TEXT);

    private static Row anchorRow(Sha256Hash owner) {
        return new Row(List.of(owner.toString()),
                vals("chain", "ev", "head", 1L, null, null, null, null, null));
    }

    private static StateTree.Leaf expectedAnchorLeaf(Sha256Hash owner) {
        List<StateRows.Column> keys = columns(List.of("blockHash"), ANCHOR_KINDS);
        List<StateRows.Column> incs = columns(includeEntry("anchor").includedColumns(),
                ANCHOR_KINDS);
        return StateRows.rowLeaf("anchor", keys, List.of(owner.toString()), incs,
                vals("chain", "ev", "head", 1L, null, null, null, null, null));
    }

    private static final Map<String, StateRows.Kind> MATCHING_KINDS = kinds(
            "txhash", StateRows.Kind.TEXT, "tokenid", StateRows.Kind.TEXT,
            "basetokenid", StateRows.Kind.TEXT, "price", StateRows.Kind.BIGINT,
            "executedQuantity", StateRows.Kind.BIGINT, "inserttime", StateRows.Kind.I64,
            "blockhash", StateRows.Kind.BYTES, "chainlength", StateRows.Kind.I64);

    private static Row matchingRow(Sha256Hash owner) {
        return new Row(
                List.of("tx", "tok", "base", java.math.BigInteger.TEN,
                        java.math.BigInteger.ONE, 7L, owner.getBytes(), 5000L),
                List.of("tx", "tok", "base", java.math.BigInteger.TEN,
                        java.math.BigInteger.ONE, 7L, owner.getBytes(), 5000L));
    }

    private static StateTree.Leaf expectedMatchingLeaf(Sha256Hash owner) {
        List<StateRows.Column> incs = columns(includeEntry("matching").includedColumns(),
                MATCHING_KINDS);
        return StateRows.rowHashLeaf("matching", incs,
                List.of("tx", "tok", "base", java.math.BigInteger.TEN,
                        java.math.BigInteger.ONE, 7L, owner.getBytes(), 5000L));
    }

    // ---------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------

    @Test
    void tableRowsAreFilteredByStateAtCWindowsAndCanonicalSpent() throws Exception {
        Sha256Hash c = h(1);
        Sha256Hash side = h(2);
        Sha256Hash recentSpender = h(3);
        Sha256Hash oldSpender = h(4);
        Sha256Hash above = h(5);
        Sha256Hash genesis = h(6);

        StoreFixture sf = new StoreFixture();
        // C(5000) -> recentSpender(4000) -> oldSpender(100) -> genesis(0)
        sf.link(c, C_CL, recentSpender).slot(c, C_SLOT);
        sf.link(recentSpender, 4000, oldSpender);
        sf.link(oldSpender, 100, genesis);
        sf.link(genesis, 0, null);
        // above C, side-branch header (not in ancestry)
        sf.link(above, C_CL + 1, null);

        FakeRowSource src = new FakeRowSource();
        List<BlockRow> blockRows = List.of(
                block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT),
                block(recentSpender, 4000, "BLOCKTYPE_BLOCK", -1),
                block(oldSpender, 100, "BLOCKTYPE_BLOCK", -1),
                block(side, 4500, "BLOCKTYPE_BLOCK", -1),
                block(above, C_CL + 1, "BLOCKTYPE_BLOCK", -1));
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(blockRows)));

        Sha256Hash tx1 = h(10);
        Sha256Hash tx2 = h(11);
        Sha256Hash tx3 = h(12);
        Sha256Hash tx4 = h(13);
        Sha256Hash tx5 = h(14);
        src.set(table("outputs", OUTPUTS_KINDS, List.of(
                // unspent, owner on ancestry
                outputRow(tx1, 0, c, false, null),
                // spent with recent on-ancestry spender in window
                outputRow(tx2, 0, c, true, recentSpender),
                // spent with on-ancestry spender older than W_confirmed -> excluded
                outputRow(tx3, 0, c, true, oldSpender),
                // spent with off-ancestry spender -> canonical unspent
                outputRow(tx4, 0, c, true, side),
                // owner on a side branch -> excluded
                outputRow(tx5, 0, side, false, null),
                // owner above C.cl -> excluded
                outputRow(h(15), 0, above, false, null))));

        src.set(table("anchor", ANCHOR_KINDS, List.of(
                anchorRow(c), anchorRow(side))));
        src.set(table("matching", MATCHING_KINDS, List.of(
                matchingRow(c),
                matchingRow(side),
                new Row(
                        vals("tx0", "tok", "base", java.math.BigInteger.ONE,
                                java.math.BigInteger.ONE, 7L, null, null),
                        vals("tx0", "tok", "base", java.math.BigInteger.ONE,
                                java.math.BigInteger.ONE, 7L, null, null)))));

        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);

        // outputs: tx1, tx2, and normalized tx4 are included; tx3, tx5, above excluded.
        assertEquals(3L, result.rowCounts().get("outputs"));
        List<StateTree.Leaf> core = result.moduleLeaves().get("core");
        assertNotNull(core);
        assertTrue(hasLeaf(core, expectedOutputLeaf(tx1, 0, c, false, null)));
        assertTrue(hasLeaf(core, expectedOutputLeaf(tx2, 0, c, true, recentSpender)));
        assertTrue(hasLeaf(core, expectedOutputLeaf(tx4, 0, c, false, null)));
        assertFalse(hasLeaf(core, expectedOutputLeaf(tx3, 0, c, true, oldSpender)));
        assertFalse(hasLeaf(core, expectedOutputLeaf(tx5, 0, side, false, null)));

        // anchor owner filter.
        assertEquals(1L, result.rowCounts().get("anchor"),
                "counts=" + result.rowCounts() + " deferred=" + result.deferred());
        List<StateTree.Leaf> bridge = result.moduleLeaves().get("bridge");
        assertTrue(hasLeaf(bridge, expectedAnchorLeaf(c)));
        assertFalse(hasLeaf(bridge, expectedAnchorLeaf(side)));

        // ROW_HASH matching uses canonical included column encoding; null owner excluded.
        assertEquals(1L, result.rowCounts().get("matching"));
        List<StateTree.Leaf> orders = result.moduleLeaves().get("orders");
        assertTrue(hasLeaf(orders, expectedMatchingLeaf(c)));

        // Mutable local columns are never requested/supplied in leaf bytes.
        assertFalse(includeEntry("outputs").includedColumns().contains("confirmed"));
        assertFalse(includeEntry("outputs").includedColumns().contains("spendpending"));
        assertTrue(src.requested.contains("outputs"));
    }

    @Test
    void txrewardWindowAndPrevMemberAndSecurityClaimAndBurnNormalization() throws Exception {
        Sha256Hash c = h(20);
        Sha256Hash prev = h(21);
        Sha256Hash old = h(22);
        Sha256Hash side = h(23);
        StoreFixture sf = new StoreFixture();
        // consecutive chain: C(5000) -> prev(4999) -> old(0)
        sf.link(c, C_CL, prev).slot(c, C_SLOT);
        sf.link(prev, C_CL - 1, old);
        sf.link(old, 0, null);
        sf.link(side, 4500, null);

        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(
                        block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT),
                        block(prev, C_CL - 1, "BLOCKTYPE_BLOCK", -1),
                        block(side, 4500, "BLOCKTYPE_BLOCK", -1)))));

        // txreward rows: C (valid, spent with off-ancestry spender normalized),
        // side (owner not on ancestry), and a pre-window row (excluded).
        src.set(table("txreward", kinds("blockhash", StateRows.Kind.BYTES,
                "spent", StateRows.Kind.BOOL, "spenderblockhash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES, "chainlength", StateRows.Kind.I64),
                List.of(
                        new Row(List.of(c.getBytes()), List.of(true, side.getBytes(),
                                prev.getBytes(), C_CL)),
                        new Row(List.of(side.getBytes()), vals(false, null,
                                c.getBytes(), 4500L)),
                        new Row(List.of(h(24).getBytes()), vals(false, null,
                                prev.getBytes(), 100L)))));

        // security_snapshot: authorized snapshot at C, plus a side-branch one.
        src.set(table("security_snapshot", kinds("actionid", StateRows.Kind.TEXT,
                "recordchainlength", StateRows.Kind.I64, "blockhash", StateRows.Kind.BYTES,
                "holdercount", StateRows.Kind.I64, "totalamount", StateRows.Kind.BYTES),
                List.of(
                        new Row(List.of("act1"), vals("tok", 100L, c.getBytes(), 1L,
                                new byte[] {5}, "root", null)),
                        new Row(List.of("act2"), vals("tok", 100L, side.getBytes(), 1L,
                                new byte[] {5}, "root", null)))));
        src.set(table("security_entitlement", kinds("actionid", StateRows.Kind.TEXT,
                "addresshash", StateRows.Kind.TEXT, "amount", StateRows.Kind.BYTES,
                "claimed", StateRows.Kind.BOOL, "claimblockhash", StateRows.Kind.BYTES,
                "claimtxhash", StateRows.Kind.BYTES),
                List.of(
                        // claim block off ancestry -> canonical unclaimed
                        new Row(List.of("act1", "addr1"), vals("a", new byte[] {1}, null,
                                true, side.getBytes(), side.getBytes())),
                        // claim block on ancestry -> kept claimed
                        new Row(List.of("act1", "addr2"), vals("a", new byte[] {1}, null,
                                true, c.getBytes(), side.getBytes())),
                        // joined snapshot excluded -> entitlement excluded
                        new Row(List.of("act2", "addr3"), vals("a", new byte[] {1}, null,
                                false, null, null)))));

        // stake_bonds: burned_by off ancestry -> unburned; burned_by C -> burned kept.
        src.set(table("stake_bonds", kinds("blockhash", StateRows.Kind.BYTES,
                "txhash", StateRows.Kind.BYTES, "outputindex", StateRows.Kind.I64,
                "pubkey", StateRows.Kind.BYTES, "amount", StateRows.Kind.I64,
                "activated_epoch", StateRows.Kind.I64, "burned_at", StateRows.Kind.I64,
                "burned_by", StateRows.Kind.BYTES),
                List.of(
                        new Row(List.of(c.getBytes(), h(30).getBytes(), 0L),
                                List.of(new byte[] {1}, 100L, 1L, 50L, side.getBytes())),
                        new Row(List.of(c.getBytes(), h(31).getBytes(), 0L),
                                List.of(new byte[] {1}, 100L, 1L, 50L, c.getBytes())))));

        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);

        assertEquals(1L, result.rowCounts().get("txreward"));
        assertEquals(1L, result.rowCounts().get("security_snapshot"));
        assertEquals(2L, result.rowCounts().get("security_entitlement"));
        assertEquals(2L, result.rowCounts().get("stake_bonds"));

        StateTree.Leaf txLeaf = StateRows.rowLeaf("txreward",
                columns(List.of("blockhash"), kinds("blockhash", StateRows.Kind.BYTES)),
                List.of(c.getBytes()),
                columns(includeEntry("txreward").includedColumns(), kinds(
                        "spent", StateRows.Kind.BOOL,
                        "spenderblockhash", StateRows.Kind.BYTES,
                        "prevblockhash", StateRows.Kind.BYTES,
                        "chainlength", StateRows.Kind.I64)),
                vals(false, null, prev.getBytes(), C_CL));
        assertTrue(hasLeaf(result.moduleLeaves().get("core"), txLeaf));

        // Security entitlement: canonical unclaimed row for addr1, kept claim for addr2.
        Map<String, StateRows.Kind> entitlementKinds = kinds(
                "actionid", StateRows.Kind.TEXT, "addresshash", StateRows.Kind.TEXT,
                "amount", StateRows.Kind.BYTES, "claimed", StateRows.Kind.BOOL,
                "claimblockhash", StateRows.Kind.BYTES, "claimtxhash", StateRows.Kind.BYTES);
        List<StateRows.Column> incs = columns(includeEntry("security_entitlement")
                .includedColumns(), entitlementKinds);
        List<StateRows.Column> keys = columns(List.of("actionid", "addresshash"),
                entitlementKinds);
        StateTree.Leaf normalizedClaim = StateRows.rowLeaf("security_entitlement", keys,
                List.of("act1", "addr1"), incs,
                vals("a", new byte[] {1}, null, false, null, null));
        StateTree.Leaf keptClaim = StateRows.rowLeaf("security_entitlement", keys,
                List.of("act1", "addr2"), incs,
                vals("a", new byte[] {1}, null, true, c.getBytes(), side.getBytes()));
        List<StateTree.Leaf> security = result.moduleLeaves().get("security");
        assertTrue(hasLeaf(security, normalizedClaim));
        assertTrue(hasLeaf(security, keptClaim));

        Map<String, StateRows.Kind> bondKinds = kinds(
                "blockhash", StateRows.Kind.BYTES, "txhash", StateRows.Kind.BYTES,
                "outputindex", StateRows.Kind.I64, "pubkey", StateRows.Kind.BYTES,
                "amount", StateRows.Kind.I64, "activated_epoch", StateRows.Kind.I64,
                "burned_at", StateRows.Kind.I64, "burned_by", StateRows.Kind.BYTES);
        List<StateRows.Column> bondKeys = columns(
                List.of("blockhash", "txhash", "outputindex"), bondKinds);
        List<StateRows.Column> bondIncs = columns(
                includeEntry("stake_bonds").includedColumns(), bondKinds);
        StateTree.Leaf unburned = StateRows.rowLeaf("stake_bonds", bondKeys,
                List.of(c.getBytes(), h(30).getBytes(), 0L), bondIncs,
                vals(new byte[] {1}, 100L, 1L, null, null));
        StateTree.Leaf burned = StateRows.rowLeaf("stake_bonds", bondKeys,
                List.of(c.getBytes(), h(31).getBytes(), 0L), bondIncs,
                List.of(new byte[] {1}, 100L, 1L, 50L, c.getBytes()));
        List<StateTree.Leaf> stake = result.moduleLeaves().get("stake");
        assertTrue(hasLeaf(stake, unburned));
        assertTrue(hasLeaf(stake, burned));
    }

    @Test
    void posStateCanonicalServicesWindowsAndFailClosedDefers() throws Exception {
        Sha256Hash c = h(40);
        Sha256Hash boundary = h(41);
        Sha256Hash old = h(42);
        StoreFixture sf = new StoreFixture();
        // C(5000) -> boundary(4990) -> old(100) -> genesis(0)
        sf.link(c, C_CL, boundary).slot(c, C_SLOT);
        sf.link(boundary, 4990, old).slot(boundary, 39_990L);
        sf.link(old, 100, h(43));
        sf.link(h(43), 0, null);

        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(
                        block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT),
                        block(boundary, 4990, "BLOCKTYPE_BEACON", 39_990L),
                        block(old, 100, "BLOCKTYPE_BLOCK", -1)))));

        // E_slot(C) = 40000/8 = 5000; epoch window [4985,5000].
        // E_chain(C) = 5000/8 = 625; epoch window [610,625].
        Map<String, StateRows.Kind> posKinds = Map.of(
                "service", StateRows.Kind.TEXT, "key", StateRows.Kind.TEXT,
                "value", StateRows.Kind.BYTES);
        List<Row> posRows = List.of(
                // posvalidators: canonical _chain in-window epoch; shared/legacy/old excluded
                new Row(List.of("posvalidators", "validators_4999_" + boundary + "_chain"),
                        List.of(new byte[] {1})),
                new Row(List.of("posvalidators", "validators_4999"), List.of(new byte[] {2})),
                new Row(List.of("posvalidators", "validators_4999_" + boundary),
                        List.of(new byte[] {3})),
                new Row(List.of("posvalidators", "validators_4000_" + boundary + "_chain"),
                        List.of(new byte[] {4})),
                // slotmap: in-window included, out-of-window excluded
                new Row(List.of("slotmap", "beacon_" + C_SLOT), List.of(c.getBytes())),
                new Row(List.of("slotmap", "beacon_" + (C_SLOT - 1000)),
                        List.of(c.getBytes())),
                // brfact: C in window included, old below window excluded
                new Row(List.of("brfact", "b_" + c), List.of(new byte[] {5})),
                new Row(List.of("brfact", "b_" + old), List.of(new byte[] {6})),
                // postx applied marker on ancestry included
                new Row(List.of("postx", "x_" + c), List.of(new byte[] {7})),
                // bridge_confirm beacon on ancestry included
                new Row(List.of("bridge_confirm", "c|" + c), List.of(new byte[] {8})),
                // withdraw: relb + rel (release marker exists) included
                new Row(List.of("withdraw", "relb_" + c + "_620"), List.of((Object) new byte[0])),
                new Row(List.of("withdraw", "rel_620"), List.of((Object) new byte[0])),
                new Row(List.of("withdraw", "rel_611"), List.of((Object) new byte[0])),
                new Row(List.of("withdraw", "cursor"), List.of((Object) new byte[0])),
                // leak: window passes but canonical leak rule defers; pending skipped
                new Row(List.of("leak", "owner_" + c), List.of(new byte[] {9})),
                new Row(List.of("leak", "pending_620"), List.of(new byte[] {10})),
                // complex services defer rather than include wrong bytes
                new Row(List.of("posslash", "abcd:" + c), List.of("1:1".getBytes())),
                new Row(List.of("exitnonce", h(44) + ":1"), List.of(c.getBytes())),
                // pos bridge prefix value hash on ancestry included
                new Row(List.of("pos", "issuedlock_c:l:0"), List.of(c.getBytes())),
                new Row(List.of("pos", "slotsight_1"), List.of("local".getBytes())),
                // randao local row ignored, fee singleton deferred
                new Row(List.of("randao", "fseed"), List.of(new byte[32])),
                new Row(List.of("fee", "chain"), List.of(new byte[] {1})));

        src.set(table("pos_state", posKinds, posRows));

        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);

        // Included pos_state services leaves are under their A.8 modules.
        StateRows.Column keyCol = c("key", StateRows.Kind.TEXT);
        StateRows.Column valueCol = c("value", StateRows.Kind.BYTES);
        StateTree.Leaf pv = StateRows.rowLeaf("pos_state:posvalidators",
                List.of(keyCol), List.of("validators_4999_" + boundary + "_chain"),
                List.of(valueCol), List.of((Object) new byte[] {1}));
        assertTrue(hasLeaf(result.moduleLeaves().get("lookback"), pv),
                "canonical posvalidators _chain leaf");
        StateTree.Leaf slotLeaf = StateRows.rowLeaf("pos_state:slotmap",
                List.of(keyCol), List.of("beacon_" + C_SLOT),
                List.of(valueCol), List.of((Object) c.getBytes()));
        assertTrue(hasLeaf(result.moduleLeaves().get("lookback"), slotLeaf));
        StateTree.Leaf br = StateRows.rowLeaf("pos_state:brfact",
                List.of(keyCol), List.of("b_" + c),
                List.of(valueCol), List.of((Object) new byte[] {5}));
        assertTrue(hasLeaf(result.moduleLeaves().get("lookback"), br));

        StateTree.Leaf postx = StateRows.rowLeaf("pos_state:postx",
                List.of(keyCol), List.of("x_" + c),
                List.of(valueCol), List.of((Object) new byte[] {7}));
        assertTrue(hasLeaf(result.moduleLeaves().get("stake"), postx));
        StateTree.Leaf relb = StateRows.rowLeaf("pos_state:withdraw",
                List.of(keyCol), List.of("relb_" + c + "_620"),
                List.of(valueCol), List.of((Object) new byte[0]));
        assertTrue(hasLeaf(result.moduleLeaves().get("stake"), relb));
        StateTree.Leaf rel = StateRows.rowLeaf("pos_state:withdraw",
                List.of(keyCol), List.of("rel_620"),
                List.of(valueCol), List.of((Object) new byte[0]));
        assertTrue(hasLeaf(result.moduleLeaves().get("stake"), rel));

        StateTree.Leaf bridge = StateRows.rowLeaf("pos_state:bridge_confirm",
                List.of(keyCol), List.of("c|" + c),
                List.of(valueCol), List.of((Object) new byte[] {8}));
        assertTrue(hasLeaf(result.moduleLeaves().get("bridge"), bridge));
        StateTree.Leaf issued = StateRows.rowLeaf("pos_state:pos",
                List.of(keyCol), List.of("issuedlock_c:l:0"),
                List.of(valueCol), List.of((Object) c.getBytes()));
        assertTrue(hasLeaf(result.moduleLeaves().get("bridge"), issued));

        String deferred = String.join("\n", result.deferred());
        assertTrue(deferred.contains("pos_state:leak"), "leak canonical rule defers");
        assertTrue(deferred.contains("pos_state:posslash"), "posslash canonical rule defers");
        assertTrue(deferred.contains("pos_state:exitnonce"), "exitnonce canonical rule defers");
        assertTrue(deferred.contains("pos_state:fee"), "fee singleton defers");
        // leak owner_ and posslash/exitnonce did not produce leaves.
        List<StateTree.Leaf> stake = result.moduleLeaves().get("stake");
        StateTree.Leaf leakOwner = StateRows.rowLeaf("pos_state:leak",
                List.of(keyCol), List.of("owner_" + c),
                List.of(valueCol), List.of((Object) new byte[] {9}));
        assertFalse(hasLeaf(stake, leakOwner));
        StateTree.Leaf slashLeaf = StateRows.rowLeaf("pos_state:posslash",
                List.of(keyCol), List.of("abcd:" + c),
                List.of(valueCol), List.of((Object) "1:1".getBytes()));
        assertFalse(hasLeaf(stake, slashLeaf));
        // excluded posvalidators forms not present
        StateTree.Leaf shared = StateRows.rowLeaf("pos_state:posvalidators",
                List.of(keyCol), List.of("validators_4999"),
                List.of(valueCol), List.of((Object) new byte[] {2}));
        assertFalse(hasLeaf(result.moduleLeaves().get("lookback"), shared));
        // node-local pos sighting not present
        StateTree.Leaf sight = StateRows.rowLeaf("pos_state:pos",
                List.of(keyCol), List.of("slotsight_1"),
                List.of(valueCol), List.of((Object) "local".getBytes()));
        assertFalse(hasLeaf(result.moduleLeaves().get("bridge"), sight));
        // local randao row not copied
        StateTree.Leaf randaoLocal = StateRows.rowLeaf("pos_state:randao",
                List.of(keyCol), List.of("fseed"),
                List.of(valueCol), List.of((Object) new byte[32]));
        assertFalse(hasLeaf(stake, randaoLocal));
    }

    @Test
    void unknownPosServiceFailsClosed() throws Exception {
        Sha256Hash c = h(50);
        StoreFixture sf = new StoreFixture();
        sf.link(c, C_CL, h(51)).slot(c, C_SLOT);
        sf.link(h(51), 0, null);
        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT)))));
        src.set(table("pos_state", Map.of(
                "service", StateRows.Kind.TEXT, "key", StateRows.Kind.TEXT,
                "value", StateRows.Kind.BYTES),
                List.of(new Row(List.of("not_a_service", "k"), List.of(new byte[] {1})))));
        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        assertThrows(SnapshotStateCollector.FailClosedException.class,
                () -> collector.collect(c));
    }

    @Test
    void missingCheckpointContextDefers() throws Exception {
        Sha256Hash c = h(60);
        StoreFixture sf = new StoreFixture();
        // chainlength missing -> -1
        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store,
                new FakeRowSource(), params());
        assertThrows(TransientCheckException.class, () -> collector.collect(c));

        // chainlength present but slot missing -> defer
        sf.link(c, C_CL, null);
        SnapshotStateCollector collector2 = new SnapshotStateCollector(sf.store,
                new FakeRowSource(), params());
        assertThrows(TransientCheckException.class, () -> collector2.collect(c));
    }

    @Test
    void missingCoreTableFailsClosedAndUnselectedModuleTableIsDropped() throws Exception {
        Sha256Hash c = h(70);
        StoreFixture sf = new StoreFixture();
        sf.link(c, C_CL, h(71)).slot(c, C_SLOT);
        sf.link(h(71), 0, null);

        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT)))));
        // orders absent, module orders not selected.
        src.absent("orders");
        Set<String> selected = new java.util.TreeSet<>(SnapshotStateCollector.BUILT_IN_MODULES);
        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params(),
                selected);
        SnapshotStateCollector.Result result = collector.collect(c);
        assertTrue(result.missing().stream().anyMatch(m -> m.contains("orders")));
        assertFalse(result.moduleLeaves().containsKey("orders"));
        assertFalse(result.rowCounts().containsKey("orders"));

        // Core table absent -> fail closed.
        FakeRowSource src2 = new FakeRowSource();
        src2.absent("blocks");
        SnapshotStateCollector collector2 = new SnapshotStateCollector(sf.store, src2, params());
        assertThrows(SnapshotStateCollector.FailClosedException.class,
                () -> collector2.collect(c));
    }

    @Test
    void floorBaselineMembershipIsUsedForOwnersAtOrBelowFloor() throws Exception {
        Sha256Hash c = h(90);
        Sha256Hash floorHash = h(91);
        Sha256Hash owner = h(92);
        Sha256Hash otherOwner = h(93);
        long floorCl = C_CL - 10;
        StoreFixture sf = new StoreFixture();
        sf.link(c, C_CL, floorHash).slot(c, C_SLOT);
        sf.link(floorHash, floorCl, h(94));

        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(
                        block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT),
                        block(owner, floorCl - 100, "BLOCKTYPE_BLOCK", -1),
                        block(otherOwner, floorCl - 90, "BLOCKTYPE_BLOCK", -1)))));

        StateTree.Leaf floorLeaf = expectedAnchorLeaf(owner);
        byte[] moduleRoot = StateTree.root("bridge", List.of(floorLeaf));
        var imageLeaf = new SnapshotRecords.FloorMembershipImage.ImageLeaf(
                floorLeaf.keyMaterial(), StateTree.valueHash(floorLeaf.valueBytes()));
        var image = new SnapshotRecords.FloorMembershipImage(moduleRoot, List.of(imageLeaf));
        byte[] keySetDigest = SnapshotRecords.keySetDigest("bridge", 1L,
                List.of(StateTree.keyHash("bridge", floorLeaf.keyMaterial())));
        var membershipModule = new FloorMembership.MembershipModule("bridge", moduleRoot, 1L,
                SnapshotRecords.FloorMembershipImage.encodedSize(image.leaves), keySetDigest);
        var floorModule = new SnapshotFloor.ModuleEntry("bridge", 1L, moduleRoot, new byte[32],
                1L, 0L);
        byte[] stateRoot = SnapshotRecords.stateRoot(List.of(floorModule));
        byte[] coverageDigest = hb(95);
        var floor = new SnapshotFloor(net.bigtai.state.SnapshotConstants.SCHEMA_VERSION_BASELINE,
                1L, hb(96), 0L, "test", hb(97), floorHash.getBytes(), floorCl, 39_900L,
                floorCl / SLOTS, stateRoot, new byte[32], new byte[32], coverageDigest,
                List.of(floorModule),
                net.bigtai.state.SnapshotConstants.expectedHeaderAnchorChainlength(floorCl,
                        SLOTS),
                hb(98), SnapshotFloor.FLOOR_SOURCE_LOCAL, SnapshotFloor.FLAG_VERIFIED);
        var membership = new FloorMembership(stateRoot, coverageDigest, floorCl,
                List.of(membershipModule));
        sf.posState("snapfloor", "floor", floor.encode());
        sf.posState("snapfloor", "membership", membership.encode());
        sf.posState("snapfloor", "mtree_bridge", image.encode());

        // Same owner key with different included value -> floor value mismatch defers;
        // other owner absent from floor baseline -> excluded.
        Row mismatch = new Row(List.of(owner.toString()),
                vals("chain", "ev2", "head", 1L, null, null, null, null, null));
        src.set(table("anchor", ANCHOR_KINDS, List.of(
                anchorRow(owner), mismatch, anchorRow(otherOwner))));

        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);

        assertEquals(1L, result.rowCounts().get("anchor"),
                "counts=" + result.rowCounts() + " deferred=" + result.deferred());
        assertTrue(hasLeaf(result.moduleLeaves().get("bridge"), floorLeaf));
        assertTrue(result.deferred().stream().anyMatch(d -> d.contains("floor-value-mismatch"))
                || result.deferred().stream().anyMatch(d ->
                        d.contains("anchor:owner-below-floor-value-mismatch")),
                "floor value mismatch must defer: " + result.deferred());
    }

    @Test
    void completeAncestryWithFloorNeverClassifiesAnUnretainedOwnerAsOffAncestry()
            throws Exception {
        Sha256Hash c = h(110);
        Sha256Hash floorHash = h(111);
        Sha256Hash matchingOwner = h(112);
        Sha256Hash mismatchingOwner = h(113);
        Sha256Hash absentOwner = h(114);
        long floorCl = C_CL - 10;
        long epoch = C_CL / SLOTS;
        StoreFixture sf = new StoreFixture();
        sf.link(c, C_CL, floorHash).slot(c, C_SLOT);
        sf.link(floorHash, floorCl, h(115));
        // Seed a verified floor terminator at C so AncestryIndex sees a
        // complete fold without retaining per-owner headers.
        SnapshotRecords.FloorTerminator terminator = new SnapshotRecords.FloorTerminator(
                new SnapshotRecords.FloorTerminator.Header(c.getBytes(), C_CL, epoch, C_SLOT,
                        epoch - 1, true),
                List.of(new SnapshotRecords.FloorTerminator.BeaconRow(c.getBytes(), C_CL, epoch,
                        true)),
                List.of(), List.of(),
                new SnapshotRecords.FloorTerminator.DigestRow(h(120).getBytes(), h(121).getBytes(),
                        h(122).getBytes(), h(123).getBytes()));
        sf.posState("ancckpt", SnapshotRecords.FloorTerminator.floorKey(c.getBytes()),
                terminator.toBytes());

        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT)))));

        StateTree.Leaf matchingLeaf = expectedAnchorLeaf(matchingOwner);
        StateTree.Leaf floorMismatchLeaf = expectedAnchorLeaf(mismatchingOwner);
        Row mismatchingRow = new Row(List.of(mismatchingOwner.toString()),
                vals("chain", "ev2", "head", 1L, null, null, null, null, null));
        StateTree.Leaf mismatchingLeaf = StateRows.rowLeaf("anchor",
                columns(List.of("blockHash"), ANCHOR_KINDS), List.of(mismatchingOwner.toString()),
                columns(includeEntry("anchor").includedColumns(), ANCHOR_KINDS),
                mismatchingRow.includedValues);
        byte[] moduleRoot = StateTree.root("bridge", List.of(matchingLeaf, floorMismatchLeaf));
        var image = new SnapshotRecords.FloorMembershipImage(moduleRoot, List.of(
                new SnapshotRecords.FloorMembershipImage.ImageLeaf(matchingLeaf.keyMaterial(),
                        StateTree.valueHash(matchingLeaf.valueBytes())),
                new SnapshotRecords.FloorMembershipImage.ImageLeaf(
                        floorMismatchLeaf.keyMaterial(),
                        StateTree.valueHash(floorMismatchLeaf.valueBytes()))));
        List<byte[]> keyHashes = new ArrayList<>(List.of(
                StateTree.keyHash("bridge", matchingLeaf.keyMaterial()),
                StateTree.keyHash("bridge", mismatchingLeaf.keyMaterial())));
        keyHashes.sort(net.bigtai.state.StateCodec::compareUnsigned);
        byte[] keySetDigest = SnapshotRecords.keySetDigest("bridge", 2L, keyHashes);
        var membershipModule = new FloorMembership.MembershipModule("bridge", moduleRoot, 2L,
                SnapshotRecords.FloorMembershipImage.encodedSize(image.leaves), keySetDigest);
        var floorModule = new SnapshotFloor.ModuleEntry("bridge", 1L, moduleRoot, new byte[32],
                2L, 0L);
        byte[] stateRoot = SnapshotRecords.stateRoot(List.of(floorModule));
        byte[] coverageDigest = hb(125);
        var floor = new SnapshotFloor(net.bigtai.state.SnapshotConstants.SCHEMA_VERSION_BASELINE,
                1L, hb(126), 0L, "test", hb(127), floorHash.getBytes(), floorCl, 39_900L,
                floorCl / SLOTS, stateRoot, new byte[32], new byte[32], coverageDigest,
                List.of(floorModule),
                net.bigtai.state.SnapshotConstants.expectedHeaderAnchorChainlength(floorCl,
                        SLOTS),
                hb(128), SnapshotFloor.FLOOR_SOURCE_LOCAL, SnapshotFloor.FLAG_VERIFIED);
        var membership = new FloorMembership(stateRoot, coverageDigest, floorCl,
                List.of(membershipModule));
        sf.posState("snapfloor", "floor", floor.encode());
        sf.posState("snapfloor", "membership", membership.encode());
        sf.posState("snapfloor", "mtree_bridge", image.encode());

        src.set(table("anchor", ANCHOR_KINDS, List.of(
                anchorRow(matchingOwner), mismatchingRow, anchorRow(absentOwner))));

        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);

        assertEquals(1L, result.rowCounts().get("anchor"),
                "counts=" + result.rowCounts() + " deferred=" + result.deferred());
        assertTrue(hasLeaf(result.moduleLeaves().get("bridge"), matchingLeaf),
                "a complete ancestry plus floor must include a matching unretained owner");
        assertFalse(hasLeaf(result.moduleLeaves().get("bridge"), mismatchingLeaf));
        assertTrue(result.deferred().stream().anyMatch(d -> d.contains("floor-value-mismatch")),
                "mismatching floor owner must defer: " + result.deferred());
        assertFalse(result.deferred().stream().anyMatch(d -> d.contains(absentOwner.toString())),
                "absent floor owner must be excluded, not deferred: " + result.deferred());
    }

    @Test
    void floorTxrewardPrevAtOrBelowFloorIsAcceptedWhenPositionKnown() throws Exception {
        Sha256Hash c = h(140);
        Sha256Hash floorHash = h(141);
        Sha256Hash prevBelow = h(142);
        Sha256Hash ownerAtFloorPlusOne = h(143);
        long floorCl = C_CL - 10;
        StoreFixture sf = new StoreFixture();
        // c(5000) -> ownerAtFloorPlusOne(4991) -> floorHash(4990)
        sf.link(c, C_CL, ownerAtFloorPlusOne).slot(c, C_SLOT);
        sf.link(ownerAtFloorPlusOne, floorCl + 1, floorHash);
        sf.link(floorHash, floorCl, prevBelow);
        sf.link(prevBelow, floorCl - 1, null);

        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(
                        block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT),
                        // Retained header below the floor proves the prev position
                        // even though the block is not in onAncestry.
                        block(prevBelow, floorCl - 1, "BLOCKTYPE_BLOCK", -1)))));

        Map<String, StateRows.Kind> txKinds = kinds(
                "blockhash", StateRows.Kind.BYTES, "spent", StateRows.Kind.BOOL,
                "spenderblockhash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES, "chainlength", StateRows.Kind.I64);
        StateTree.Leaf floorTxLeaf = StateRows.rowLeaf("txreward",
                columns(List.of("blockhash"), txKinds), List.of(floorHash.getBytes()),
                columns(includeEntry("txreward").includedColumns(), txKinds),
                vals(false, null, prevBelow.getBytes(), floorCl));
        byte[] moduleRoot = StateTree.root("core", List.of(floorTxLeaf));
        var image = new SnapshotRecords.FloorMembershipImage(moduleRoot, List.of(
                new SnapshotRecords.FloorMembershipImage.ImageLeaf(floorTxLeaf.keyMaterial(),
                        StateTree.valueHash(floorTxLeaf.valueBytes()))));
        var membershipModule = new FloorMembership.MembershipModule("core", moduleRoot, 1L,
                SnapshotRecords.FloorMembershipImage.encodedSize(image.leaves),
                SnapshotRecords.keySetDigest("core", 1L,
                        List.of(StateTree.keyHash("core", floorTxLeaf.keyMaterial()))));
        var floorModule = new SnapshotFloor.ModuleEntry("core", 1L, moduleRoot, new byte[32],
                1L, 0L);
        byte[] stateRoot = SnapshotRecords.stateRoot(List.of(floorModule));
        byte[] coverageDigest = hb(144);
        var floor = new SnapshotFloor(net.bigtai.state.SnapshotConstants.SCHEMA_VERSION_BASELINE,
                1L, hb(145), 0L, "test", hb(146), floorHash.getBytes(), floorCl, 39_900L,
                floorCl / SLOTS, stateRoot, new byte[32], new byte[32], coverageDigest,
                List.of(floorModule),
                net.bigtai.state.SnapshotConstants.expectedHeaderAnchorChainlength(floorCl,
                        SLOTS),
                hb(147), SnapshotFloor.FLOOR_SOURCE_LOCAL, SnapshotFloor.FLAG_VERIFIED);
        var membership = new FloorMembership(stateRoot, coverageDigest, floorCl,
                List.of(membershipModule));
        sf.posState("snapfloor", "floor", floor.encode());
        sf.posState("snapfloor", "membership", membership.encode());
        sf.posState("snapfloor", "mtree_core", image.encode());

        src.set(table("txreward", txKinds, List.of(
                // prev is the floor checkpoint itself (at the floor).
                new Row(List.of(ownerAtFloorPlusOne.getBytes()),
                        vals(false, null, floorHash.getBytes(), floorCl + 1)),
                // prev is one below the floor, proven by a retained header.
                new Row(List.of(floorHash.getBytes()),
                        vals(false, null, prevBelow.getBytes(), floorCl)))));

        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);

        assertEquals(2L, result.rowCounts().get("txreward"),
                "counts=" + result.rowCounts() + " deferred=" + result.deferred());
        StateTree.Leaf rowLeaf = StateRows.rowLeaf("txreward",
                columns(List.of("blockhash"), txKinds),
                List.of(ownerAtFloorPlusOne.getBytes()),
                columns(includeEntry("txreward").includedColumns(), txKinds),
                vals(false, null, floorHash.getBytes(), floorCl + 1));
        assertTrue(hasLeaf(result.moduleLeaves().get("core"), rowLeaf),
                "prev at floor must not defer the in-window txreward row");
        assertTrue(hasLeaf(result.moduleLeaves().get("core"), floorTxLeaf),
                "prev below floor with a retained header must not defer");
        assertTrue(result.deferred().stream().noneMatch(d -> d.contains("txreward")),
                "no txreward row should defer when the prev position is known: "
                        + result.deferred());
    }

    @Test
    void buildBodyWiresCollectorModulesIntoSnapshotBuilder() throws Exception {
        Sha256Hash c = h(80);
        Sha256Hash genesis = h(81);
        StoreFixture sf = new StoreFixture();
        sf.link(c, C_CL, genesis).slot(c, C_SLOT);
        sf.link(genesis, 0, null);
        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT)))));
        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);
        Map<String, Integer> versions = new LinkedHashMap<>();
        for (String module : SnapshotStateCollector.defaultSelectedModules()) {
            versions.put(module, 1);
        }
        CoverageManifest coverage = CoverageManifest.baseline(versions);
        StateSnapshotBuilder.Result built = collector.buildBody(result, coverage, 0L,
                hb(82), hb(83), 2);
        assertNotNull(built.body().stateRoot());
        assertEquals(32, built.body().stateRoot().length);
        assertEquals(result.moduleLeaves().keySet(), built.body().modules().keySet());
    }
}
