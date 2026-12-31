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
import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotFloorVerifier;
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
    private static final Sha256Hash TEST_GENESIS = h(255);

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
        if (leaves == null) {
            return false;
        }
        for (StateTree.Leaf leaf : leaves) {
            if (Arrays.equals(leaf.keyMaterial(), expected.keyMaterial())
                    && Arrays.equals(leaf.valueBytes(), expected.valueBytes())) {
                return true;
            }
        }
        return false;
    }

    private static StateTree.Leaf posLeaf(String service, String key, byte[] value) {
        return StateRows.rowLeaf("pos_state:" + service,
                List.of(c("key", StateRows.Kind.TEXT)), List.of(key),
                List.of(c("value", StateRows.Kind.BYTES)), List.of((Object) value));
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
            when(store.getRewardConfirmedAtHeight(0L)).thenReturn(
                    new TXReward(TEST_GENESIS, true, false, null, null, 0L));
            when(store.getBlockSlot(any(Sha256Hash.class))).thenAnswer(inv -> {
                Sha256Hash h = (Sha256Hash) inv.getArgument(0);
                Long v = slot.get(h);
                return v == null ? -1L : v;
            });
            when(store.getPosState(any(String.class), any(String.class))).thenAnswer(inv -> {
                Map<String, byte[]> byKey = posState.get((String) inv.getArgument(0));
                return byKey == null ? null : byKey.get((String) inv.getArgument(1));
            });
            when(store.getPosStateByServicePrefix(any(String.class), any(String.class)))
                    .thenAnswer(inv -> {
                        String service = inv.getArgument(0);
                        String prefix = inv.getArgument(1);
                        Map<String, byte[]> byKey = posState.get(service);
                        Map<String, byte[]> out = new LinkedHashMap<>();
                        if (byKey != null) {
                            for (Map.Entry<String, byte[]> e : byKey.entrySet()) {
                                if (e.getKey().startsWith(prefix == null ? "" : prefix)) {
                                    out.put(e.getKey(), e.getValue().clone());
                                }
                            }
                        }
                        return out;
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

    private static final Map<String, StateRows.Kind> SPEND_INDEX_KINDS = kinds(
            "hash", StateRows.Kind.BYTES, "outputindex", StateRows.Kind.I64,
            "blockhash", StateRows.Kind.BYTES, "confirmingbeacon", StateRows.Kind.BYTES,
            "spenderblockhash", StateRows.Kind.BYTES,
            "confirmedchainlength", StateRows.Kind.I64);

    private static Row spendIndexRow(Sha256Hash tx, long index, Sha256Hash outputBlock,
            Sha256Hash confirmingBeacon, Sha256Hash spender, long confirmedCl) {
        return new Row(
                List.of(tx.getBytes(), index, outputBlock.getBytes(),
                        confirmingBeacon.getBytes()),
                vals(spender.getBytes(), confirmedCl));
    }

    private static StateTree.Leaf spendIndexLeaf(Sha256Hash tx, long index,
            Sha256Hash outputBlock, Sha256Hash confirmingBeacon, Sha256Hash spender,
            long confirmedCl) {
        return StateRows.rowLeaf("spend_index",
                columns(List.of("hash", "outputindex", "blockhash", "confirmingbeacon"),
                        SPEND_INDEX_KINDS),
                List.of(tx.getBytes(), index, outputBlock.getBytes(),
                        confirmingBeacon.getBytes()),
                columns(includeEntry("spend_index").includedColumns(), SPEND_INDEX_KINDS),
                vals(spender.getBytes(), confirmedCl));
    }

    private static final Map<String, StateRows.Kind> TXREWARD_KINDS = kinds(
            "blockhash", StateRows.Kind.BYTES, "spent", StateRows.Kind.BOOL,
            "spenderblockhash", StateRows.Kind.BYTES,
            "prevblockhash", StateRows.Kind.BYTES, "chainlength", StateRows.Kind.I64);

    private static Row txrewardRow(Sha256Hash block, boolean spent, Sha256Hash spender,
            Sha256Hash prev, long cl) {
        return new Row(List.of(block.getBytes()),
                vals(spent, spender == null ? null : spender.getBytes(), prev.getBytes(), cl));
    }

    private static StateTree.Leaf txrewardLeaf(Sha256Hash block, boolean spent,
            Sha256Hash spender, Sha256Hash prev, long cl) {
        return StateRows.rowLeaf("txreward",
                columns(List.of("blockhash"), TXREWARD_KINDS),
                List.of(block.getBytes()),
                columns(includeEntry("txreward").includedColumns(), TXREWARD_KINDS),
                vals(spent, spender == null ? null : spender.getBytes(),
                        prev.getBytes(), cl));
    }

    private static final Map<String, StateRows.Kind> STAKE_BONDS_KINDS = kinds(
            "blockhash", StateRows.Kind.BYTES, "txhash", StateRows.Kind.BYTES,
            "outputindex", StateRows.Kind.I64, "pubkey", StateRows.Kind.BYTES,
            "amount", StateRows.Kind.I64, "activated_epoch", StateRows.Kind.I64,
            "burned_at", StateRows.Kind.I64, "burned_by", StateRows.Kind.BYTES);

    private static Row stakeBondsRow(Sha256Hash bondBlock, Sha256Hash tx, long index,
            boolean burned, long burnedAt, Sha256Hash burnedBy) {
        return new Row(List.of(bondBlock.getBytes(), tx.getBytes(), index),
                vals(new byte[] {1}, 100L, 1L,
                        burned ? Long.valueOf(burnedAt) : null,
                        burned ? burnedBy.getBytes() : null));
    }

    private static StateTree.Leaf stakeBondsLeaf(Sha256Hash bondBlock, Sha256Hash tx,
            long index, boolean burned, long burnedAt, Sha256Hash burnedBy) {
        return StateRows.rowLeaf("stake_bonds",
                columns(List.of("blockhash", "txhash", "outputindex"), STAKE_BONDS_KINDS),
                List.of(bondBlock.getBytes(), tx.getBytes(), index),
                columns(includeEntry("stake_bonds").includedColumns(), STAKE_BONDS_KINDS),
                vals(new byte[] {1}, 100L, 1L,
                        burned ? Long.valueOf(burnedAt) : null,
                        burned ? burnedBy.getBytes() : null));
    }

    private static final Map<String, StateRows.Kind> STAKE_BOND_BURNS_KINDS = kinds(
            "blockhash", StateRows.Kind.BYTES, "txhash", StateRows.Kind.BYTES,
            "outputindex", StateRows.Kind.I64, "burned_by", StateRows.Kind.BYTES,
            "burned_at", StateRows.Kind.I64);

    private static Row stakeBondBurnRow(Sha256Hash bondBlock, Sha256Hash tx, long index,
            Sha256Hash burnedBy, long burnedAt) {
        return new Row(
                List.of(bondBlock.getBytes(), tx.getBytes(), index, burnedBy.getBytes()),
                vals(burnedAt));
    }

    private static StateTree.Leaf stakeBondBurnLeaf(Sha256Hash bondBlock, Sha256Hash tx,
            long index, Sha256Hash burnedBy, long burnedAt) {
        return StateRows.rowLeaf("stake_bond_burns",
                columns(List.of("blockhash", "txhash", "outputindex", "burned_by"),
                        STAKE_BOND_BURNS_KINDS),
                List.of(bondBlock.getBytes(), tx.getBytes(), index, burnedBy.getBytes()),
                columns(includeEntry("stake_bond_burns").includedColumns(),
                        STAKE_BOND_BURNS_KINDS),
                vals(burnedAt));
    }

    private static final Map<String, StateRows.Kind> SECURITY_SNAPSHOT_KINDS = kinds(
            "actionid", StateRows.Kind.TEXT, "tokenid", StateRows.Kind.TEXT,
            "recordchainlength", StateRows.Kind.I64, "blockhash", StateRows.Kind.BYTES,
            "holdercount", StateRows.Kind.I64, "totalamount", StateRows.Kind.BYTES,
            "merkleroot", StateRows.Kind.TEXT, "registrarsignature", StateRows.Kind.TEXT);

    private static Row securitySnapshotRow(String actionId, Sha256Hash owner) {
        return new Row(List.of(actionId), vals("tok", 100L, owner.getBytes(), 1L,
                new byte[] {5}, "root", null));
    }

    private static StateTree.Leaf securitySnapshotLeaf(String actionId, Sha256Hash owner) {
        return StateRows.rowLeaf("security_snapshot",
                columns(List.of("actionid"), SECURITY_SNAPSHOT_KINDS),
                List.of(actionId),
                columns(includeEntry("security_snapshot").includedColumns(),
                        SECURITY_SNAPSHOT_KINDS),
                vals("tok", 100L, owner.getBytes(), 1L, new byte[] {5}, "root", null));
    }

    private static final Map<String, StateRows.Kind> SECURITY_ENTITLEMENT_KINDS = kinds(
            "actionid", StateRows.Kind.TEXT, "addresshash", StateRows.Kind.TEXT,
            "address", StateRows.Kind.TEXT, "amount", StateRows.Kind.BYTES,
            "proof", StateRows.Kind.TEXT, "claimed", StateRows.Kind.BOOL,
            "claimblockhash", StateRows.Kind.BYTES, "claimtxhash", StateRows.Kind.BYTES);

    private static Row entitlementRow(String actionId, String addrHash, boolean claimed,
            Sha256Hash claimBlock) {
        return new Row(List.of(actionId, addrHash),
                vals(addrHash, new byte[] {1}, null, claimed,
                        claimBlock == null ? null : claimBlock.getBytes(),
                        claimed ? h(2).getBytes() : null));
    }

    private static StateTree.Leaf entitlementLeaf(String actionId, String addrHash,
            boolean claimed, Sha256Hash claimBlock) {
        return StateRows.rowLeaf("security_entitlement",
                columns(List.of("actionid", "addresshash"), SECURITY_ENTITLEMENT_KINDS),
                List.of(actionId, addrHash),
                columns(includeEntry("security_entitlement").includedColumns(),
                        SECURITY_ENTITLEMENT_KINDS),
                vals(addrHash, new byte[] {1}, null, claimed,
                        claimBlock == null ? null : claimBlock.getBytes(),
                        claimed ? h(2).getBytes() : null));
    }

    /**
     * Installs one verified local floor/membership/image set over the given
     * per-module leaves, so floor-baseline collector decisions can be tested
     * without a real store.
     */
    private static void installFloor(StoreFixture sf, long floorCl, Sha256Hash floorHash,
            Map<String, List<StateTree.Leaf>> leavesByModule) throws Exception {
        List<SnapshotFloor.ModuleEntry> floorModules = new ArrayList<>();
        List<FloorMembership.MembershipModule> membershipModules = new ArrayList<>();
        Map<String, SnapshotRecords.FloorMembershipImage> images = new LinkedHashMap<>();
        long epoch = floorCl / SLOTS;
        long anchorCl = net.bigtai.state.SnapshotConstants.expectedHeaderAnchorChainlength(
                floorCl, SLOTS);
        byte[] headerChainDigest = hb(253);
        Map<String, List<StateTree.Leaf>> withLookback = new LinkedHashMap<>();
        for (Map.Entry<String, List<StateTree.Leaf>> e : leavesByModule.entrySet()) {
            withLookback.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        withLookback.computeIfAbsent("lookback", k -> new ArrayList<>())
                .addAll(floorLookbackMetadata(floorCl, floorHash, epoch, SLOTS, anchorCl,
                        headerChainDigest));
        List<Map.Entry<String, List<StateTree.Leaf>>> ordered =
                new ArrayList<>(withLookback.entrySet());
        ordered.sort(Map.Entry.comparingByKey());
        for (Map.Entry<String, List<StateTree.Leaf>> e : ordered) {
            String module = e.getKey();
            String namespace = StateSnapshotBuilder.namespaceForModule(module);
            List<StateTree.Leaf> sorted = new ArrayList<>(e.getValue());
            sorted.sort((a, b) -> Arrays.compareUnsigned(
                    StateTree.keyHash(namespace, a.keyMaterial()),
                    StateTree.keyHash(namespace, b.keyMaterial())));
            byte[] root = StateTree.root(namespace, sorted);
            List<SnapshotRecords.FloorMembershipImage.ImageLeaf> imageLeaves =
                    new ArrayList<>();
            List<byte[]> keyHashes = new ArrayList<>();
            for (StateTree.Leaf leaf : sorted) {
                imageLeaves.add(new SnapshotRecords.FloorMembershipImage.ImageLeaf(
                        leaf.keyMaterial(), StateTree.valueHash(leaf.valueBytes())));
                keyHashes.add(StateTree.keyHash(namespace, leaf.keyMaterial()));
            }
            SnapshotRecords.FloorMembershipImage image =
                    new SnapshotRecords.FloorMembershipImage(root, imageLeaves);
            byte[] keySetDigest = SnapshotRecords.keySetDigest(module, imageLeaves.size(),
                    keyHashes);
            floorModules.add(new SnapshotFloor.ModuleEntry(module, 1L, root, new byte[32],
                    imageLeaves.size(), 0L));
            membershipModules.add(new FloorMembership.MembershipModule(module, root,
                    imageLeaves.size(),
                    SnapshotRecords.FloorMembershipImage.encodedSize(image.leaves),
                    keySetDigest));
            images.put(module, image);
        }
        byte[] stateRoot = SnapshotRecords.stateRoot(floorModules);
        byte[] coverageDigest = hb(250);
        NetworkParameters p = params();
        SnapshotFloor floor = new SnapshotFloor(
                CoverageManifest.SCHEMA_VERSION, p.getSnapshotRuleVersion(),
                p.consensusDigest(), 0L, p.getChainId(), TEST_GENESIS.getBytes(),
                floorHash.getBytes(), floorCl, C_SLOT, epoch, stateRoot, new byte[32],
                new byte[32], coverageDigest, floorModules, anchorCl, headerChainDigest,
                SnapshotFloor.FLOOR_SOURCE_LOCAL, SnapshotFloor.FLAG_VERIFIED);
        FloorMembership membership = new FloorMembership(stateRoot, coverageDigest, floorCl,
                membershipModules);
        SnapshotRecords.HeaderChainAnchor anchor = new SnapshotRecords.HeaderChainAnchor(
                floorCl, floorHash.getBytes(), anchorCl, headerChainDigest);
        SnapshotRecords.FloorTerminator terminator = new SnapshotRecords.FloorTerminator(
                new SnapshotRecords.FloorTerminator.Header(floorHash.getBytes(), floorCl, epoch,
                        C_SLOT, epoch > 0L ? epoch - 1L : -1L, true),
                List.of(), List.of(), List.of(),
                new SnapshotRecords.FloorTerminator.DigestRow(stateRoot, new byte[32],
                        new byte[32], coverageDigest));
        sf.posState("snapfloor", "floor", floor.encode());
        sf.posState("snapfloor", "membership", membership.encode());
        sf.posState("snapfloor", SnapshotRecords.HeaderChainAnchor.stateKey(anchorCl),
                anchor.encode());
        sf.posState("ancckpt",
                SnapshotRecords.FloorTerminator.floorKey(floorHash.getBytes()),
                terminator.toBytes());
        SnapshotFloorVerifier.LookbackEvidence evidence = floorLookbackEvidence(floorCl,
                floorHash, epoch, SLOTS, anchorCl, headerChainDigest);
        SnapshotImportCoordinator.Completion completion =
                new SnapshotImportCoordinator.Completion(floor, membership, images, anchor,
                        terminator, epoch > 0L ? epoch - 1L : -1L, true, null, evidence, null);
        try {
            sf.posState("snapfloor", SnapfloorState.FLOOR_EVIDENCE_KEY,
                    SnapshotCompletionRecord.encode(completion));
        } catch (Exception e) {
            throw new IllegalStateException("collector floor fixture evidence", e);
        }
        for (Map.Entry<String, SnapshotRecords.FloorMembershipImage> e : images.entrySet()) {
            sf.posState("snapfloor", "mtree_" + e.getKey(), e.getValue().encode());
        }
    }

    /**
     * Authenticated lookback leaves a verified floor baseline must carry. The
     * floor terminator installed by this helper is empty, so the floorterm
     * leaf carries empty rows.
     */
    private static SnapshotFloorVerifier.LookbackEvidence floorLookbackEvidence(long cl,
            Sha256Hash checkpointHash, long epoch, long slots, long anchorCl,
            byte[] headerChainDigest) {
        long highestFinalized = epoch > 0L ? epoch - 1L : -1L;
        byte[] finalizedHash = highestFinalized >= 0L ? hb(240) : new byte[32];
        LookbackCodec.FinalityEntry finality = new LookbackCodec.FinalityEntry(highestFinalized,
                finalizedHash, true);
        LookbackCodec.HdrchainEntry hdrchain = new LookbackCodec.HdrchainEntry(anchorCl,
                headerChainDigest);
        long boundaryCl = Math.min(cl, epoch * slots);
        byte[] boundaryHash = boundaryCl == cl ? checkpointHash.getBytes() : hb(241);
        boolean finalized = epoch == 0L
                || (highestFinalized >= 0L && epoch <= highestFinalized);
        LookbackCodec.CkptEntry ckpt = new LookbackCodec.CkptEntry(epoch, boundaryHash, boundaryCl,
                true, finalized);
        long sourceEpoch = highestFinalized >= 0L && highestFinalized < epoch
                ? highestFinalized : -1L;
        LookbackCodec.JustEntry just = new LookbackCodec.JustEntry(epoch, sourceEpoch,
                sourceEpoch >= 0L ? finalizedHash : new byte[32], epoch, boundaryHash, true);
        LookbackCodec.CkptEntry finalizedCkpt = null;
        LookbackCodec.JustEntry finalizedJust = null;
        if (highestFinalized >= 0L) {
            long finalizedBoundaryCl = Math.min(cl, highestFinalized * slots);
            finalizedCkpt = new LookbackCodec.CkptEntry(highestFinalized, finalizedHash,
                    finalizedBoundaryCl, true, true);
            long finalizedSource = highestFinalized > 0L ? highestFinalized - 1L : -1L;
            finalizedJust = new LookbackCodec.JustEntry(highestFinalized, finalizedSource,
                    finalizedSource >= 0L ? hb(242) : new byte[32], highestFinalized,
                    finalizedHash, true);
        }
        return new SnapshotFloorVerifier.LookbackEvidence(finality,
                new LookbackCodec.FloorTermEntry(List.of(), List.of(), List.of()), ckpt, just,
                finalizedCkpt, finalizedJust, hdrchain);
    }

    private static List<StateTree.Leaf> floorLookbackMetadata(long cl, Sha256Hash checkpointHash,
            long epoch, long slots, long anchorCl, byte[] headerChainDigest) {
        SnapshotFloorVerifier.LookbackEvidence evidence = floorLookbackEvidence(cl,
                checkpointHash, epoch, slots, anchorCl, headerChainDigest);
        List<StateTree.Leaf> out = new ArrayList<>();
        out.add(evidence.finality().toLeaf());
        out.add(evidence.hdrchain().toLeaf());
        out.add(evidence.checkpointEpoch().toLeaf());
        out.add(evidence.checkpointJustification().toLeaf());
        if (evidence.highestFinalizedCheckpoint() != null) {
            out.add(evidence.highestFinalizedCheckpoint().toLeaf());
            out.add(evidence.highestFinalizedJustification().toLeaf());
        }
        out.add(evidence.floorTerm().toLeaf());
        return out;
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
        installFloor(sf, floorCl, floorHash, Map.of("bridge", List.of(floorLeaf)));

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
        installFloor(sf, floorCl, floorHash,
                Map.of("bridge", List.of(matchingLeaf, floorMismatchLeaf)));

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
    void eraNVerifiedFloorProducesRandaoFinalitySingletonWithoutDeferral() throws Exception {
        Sha256Hash c = h(200);
        long floorCl = C_CL; // 625 * 8, an exact epoch boundary
        long epoch = floorCl / SLOTS;
        NetworkParameters p = params();
        VerifiedFloorFixture f = new VerifiedFloorFixture(p, floorCl, epoch, C_SLOT, 7L, c,
                SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_LOCAL).seed();
        // The checkpoint's own header position is retained; no pre-floor
        // blocks or branch facts are seeded, so the verified floor lookback
        // finality fact is the only finality anchor source.
        f.seedRewardChain(c, floorCl, null);
        BlockStoreInterface store = f.store();
        when(store.getBlockSlot(any(Sha256Hash.class))).thenReturn(C_SLOT);

        SnapshotStateCollector collector = new SnapshotStateCollector(store, new FakeRowSource(),
                p, SnapshotStateCollector.defaultSelectedModules(), 7L);
        SnapshotStateCollector.Result result = collector.collect(c);

        assertFalse(result.deferred().stream()
                        .anyMatch(d -> d.contains("pos_state:randao:fseed-fsep-finality-unavailable")),
                "era-7 floor must supply the randao finality anchor: " + result.deferred());
        byte[] finalizedHash = f.evidence.finality().highestFinalizedCheckpointHash;
        long finalizedEpoch = epoch - 1L;
        StateTree.Leaf fseed = posLeaf("randao", "fseed", finalizedHash);
        StateTree.Leaf fsep = posLeaf("randao", "fsep",
                Long.toString(finalizedEpoch).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(hasLeaf(result.moduleLeaves().get("stake"), fseed),
                "fseed must carry the verified floor finalized anchor");
        assertTrue(hasLeaf(result.moduleLeaves().get("stake"), fsep),
                "fsep must carry the finalized epoch");

        // An era-0 collector cannot verify the era-7 floor: fail closed before
        // producing an era-0 anchor from another era's floor.
        SnapshotStateCollector eraZero = new SnapshotStateCollector(store, new FakeRowSource(), p,
                SnapshotStateCollector.defaultSelectedModules(), 0L);
        assertThrows(TransientCheckException.class, () -> eraZero.collect(c));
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
        installFloor(sf, floorCl, floorHash, Map.of("core", List.of(floorTxLeaf)));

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
    void floorSpentRowsAndSpendIndexAtOrBelowFloorUseMembershipNotDefer()
            throws Exception {
        Sha256Hash c = h(160);
        Sha256Hash floorHash = h(161);
        Sha256Hash belowFloor = h(162);
        Sha256Hash unknownSpender = h(166);
        long floorCl = C_CL - 10;
        StoreFixture sf = new StoreFixture();
        sf.link(c, C_CL, floorHash).slot(c, C_SLOT);
        sf.link(floorHash, floorCl, null);

        Sha256Hash tx1 = h(163);
        Sha256Hash tx2 = h(164);
        Sha256Hash tx3 = h(165);

        StateTree.Leaf floorOut = expectedOutputLeaf(tx1, 0, floorHash, true, belowFloor);
        StateTree.Leaf postFloorOut = expectedOutputLeaf(tx3, 0, floorHash, true, c);
        StateTree.Leaf floorSpend = spendIndexLeaf(tx1, 0, floorHash, c, belowFloor, C_CL);
        StateTree.Leaf postFloorSpend = spendIndexLeaf(tx3, 0, floorHash, c, c, C_CL);
        installFloor(sf, floorCl, floorHash,
                Map.of("core", List.of(floorOut, floorSpend)));

        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT)))));
        src.set(table("outputs", OUTPUTS_KINDS, List.of(
                // owner and spender at/below the floor: validated by membership
                outputRow(tx1, 0, floorHash, true, belowFloor),
                // unretained below-floor spender absent from floor membership
                outputRow(tx2, 0, floorHash, true, unknownSpender),
                // owner at the floor but spent on ancestry above it
                outputRow(tx3, 0, floorHash, true, c))));
        src.set(table("spend_index", SPEND_INDEX_KINDS, List.of(
                spendIndexRow(tx1, 0, floorHash, c, belowFloor, C_CL),
                spendIndexRow(tx2, 0, floorHash, c, unknownSpender, C_CL),
                spendIndexRow(tx3, 0, floorHash, c, c, C_CL))));

        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);

        assertEquals(2L, result.rowCounts().get("outputs"),
                "counts=" + result.rowCounts() + " deferred=" + result.deferred());
        assertEquals(2L, result.rowCounts().get("spend_index"),
                "counts=" + result.rowCounts() + " deferred=" + result.deferred());
        assertTrue(result.deferred().stream()
                        .noneMatch(d -> d.contains("outputs") || d.contains("spend_index")),
                "floor-baseline spent rows must not defer: " + result.deferred());
        List<StateTree.Leaf> core = result.moduleLeaves().get("core");
        assertTrue(hasLeaf(core, floorOut), "floor membership spent output");
        assertTrue(hasLeaf(core, postFloorOut), "post-floor spent output");
        assertFalse(hasLeaf(core, expectedOutputLeaf(tx2, 0, floorHash, true,
                unknownSpender)), "absent floor owner must be excluded");
        assertTrue(hasLeaf(core, floorSpend), "floor membership spend_index");
        assertTrue(hasLeaf(core, postFloorSpend), "post-floor spend_index");
    }

    @Test
    void floorBurnedRowsAtOrBelowFloorUseMembershipNotDefer() throws Exception {
        Sha256Hash c = h(170);
        Sha256Hash floorHash = h(171);
        Sha256Hash belowFloor = h(172);
        Sha256Hash unknownBurner = h(173);
        long floorCl = C_CL - 10;
        StoreFixture sf = new StoreFixture();
        sf.link(c, C_CL, floorHash).slot(c, C_SLOT);
        sf.link(floorHash, floorCl, null);

        Sha256Hash tx1 = h(174);
        Sha256Hash tx2 = h(175);
        Sha256Hash tx3 = h(176);
        Sha256Hash tx4 = h(177);

        StateTree.Leaf floorBond = stakeBondsLeaf(floorHash, tx1, 0L, true, 40L, belowFloor);
        StateTree.Leaf floorBurn = stakeBondBurnLeaf(floorHash, tx1, 0L, belowFloor, 40L);
        StateTree.Leaf postFloorBond = stakeBondsLeaf(floorHash, tx2, 0L, true, 41L, c);
        StateTree.Leaf postFloorBurn = stakeBondBurnLeaf(floorHash, tx2, 0L, c, 42L);
        installFloor(sf, floorCl, floorHash, Map.of("stake", List.of(floorBond, floorBurn)));

        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT)))));
        src.set(table("stake_bonds", STAKE_BONDS_KINDS, List.of(
                stakeBondsRow(floorHash, tx1, 0L, true, 40L, belowFloor),
                stakeBondsRow(floorHash, tx2, 0L, true, 41L, c),
                stakeBondsRow(floorHash, tx3, 0L, true, 43L, unknownBurner))));
        src.set(table("stake_bond_burns", STAKE_BOND_BURNS_KINDS, List.of(
                stakeBondBurnRow(floorHash, tx1, 0L, belowFloor, 40L),
                stakeBondBurnRow(floorHash, tx2, 0L, c, 42L),
                stakeBondBurnRow(floorHash, tx4, 0L, unknownBurner, 44L))));

        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);

        assertEquals(2L, result.rowCounts().get("stake_bonds"),
                "counts=" + result.rowCounts() + " deferred=" + result.deferred());
        assertEquals(2L, result.rowCounts().get("stake_bond_burns"),
                "counts=" + result.rowCounts() + " deferred=" + result.deferred());
        assertTrue(result.deferred().stream()
                        .noneMatch(d -> d.contains("stake_bonds")
                                || d.contains("stake_bond_burns")),
                "floor-baseline burned rows must not defer: " + result.deferred());
        List<StateTree.Leaf> stake = result.moduleLeaves().get("stake");
        assertTrue(hasLeaf(stake, floorBond), "floor membership burned bond");
        assertTrue(hasLeaf(stake, postFloorBond), "post-floor burned bond");
        assertTrue(hasLeaf(stake, floorBurn), "floor membership burn row");
        assertTrue(hasLeaf(stake, postFloorBurn), "post-floor burn row");
        assertFalse(hasLeaf(stake, stakeBondsLeaf(floorHash, tx3, 0L, true, 43L,
                unknownBurner)), "absent floor owner burn must be excluded");
        assertFalse(hasLeaf(stake, stakeBondBurnLeaf(floorHash, tx4, 0L, unknownBurner,
                44L)), "absent floor burner row must be excluded");
    }

    @Test
    void floorClaimedEntitlementsAtOrBelowFloorUseMembershipNotDefer()
            throws Exception {
        Sha256Hash c = h(178);
        Sha256Hash floorHash = h(179);
        Sha256Hash belowFloor = h(180);
        Sha256Hash unknownClaim = h(181);
        long floorCl = C_CL - 10;
        StoreFixture sf = new StoreFixture();
        sf.link(c, C_CL, floorHash).slot(c, C_SLOT);
        sf.link(floorHash, floorCl, null);

        StateTree.Leaf floorSnapshot = securitySnapshotLeaf("act1", floorHash);
        StateTree.Leaf floorClaim = entitlementLeaf("act1", "addr1", true, belowFloor);
        StateTree.Leaf postFloorClaim = entitlementLeaf("act1", "addr2", true, c);
        installFloor(sf, floorCl, floorHash,
                Map.of("security", List.of(floorSnapshot, floorClaim)));

        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT)))));
        src.set(table("security_snapshot", SECURITY_SNAPSHOT_KINDS, List.of(
                securitySnapshotRow("act1", floorHash))));
        src.set(table("security_entitlement", SECURITY_ENTITLEMENT_KINDS, List.of(
                entitlementRow("act1", "addr1", true, belowFloor),
                entitlementRow("act1", "addr2", true, c),
                entitlementRow("act1", "addr3", true, unknownClaim))));

        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);

        assertEquals(1L, result.rowCounts().get("security_snapshot"),
                "counts=" + result.rowCounts() + " deferred=" + result.deferred());
        assertEquals(2L, result.rowCounts().get("security_entitlement"),
                "counts=" + result.rowCounts() + " deferred=" + result.deferred());
        assertTrue(result.deferred().stream()
                        .noneMatch(d -> d.contains("security_snapshot")
                                || d.contains("security_entitlement")),
                "floor-baseline claimed rows must not defer: " + result.deferred());
        List<StateTree.Leaf> security = result.moduleLeaves().get("security");
        assertTrue(hasLeaf(security, floorSnapshot), "floor membership security snapshot");
        assertTrue(hasLeaf(security, floorClaim), "floor membership claim");
        assertTrue(hasLeaf(security, postFloorClaim), "post-floor claim");
        assertFalse(hasLeaf(security, entitlementLeaf("act1", "addr3", true, unknownClaim)),
                "absent floor claim must be excluded");
    }

    @Test
    void txrewardKnownNonMatchingPrevExcludedAndUnknownPrevDeferred() throws Exception {
        Sha256Hash c = h(182);
        Sha256Hash a1 = h(183);
        Sha256Hash a2 = h(184);
        Sha256Hash floorHash = h(185);
        Sha256Hash unknownPrev = h(186);
        long floorCl = C_CL - 10;
        StoreFixture sf = new StoreFixture();
        // c(5000) -> a1(4999) -> a2(4998) -> floorHash(4990)
        sf.link(c, C_CL, a1).slot(c, C_SLOT);
        sf.link(a1, C_CL - 1, a2);
        sf.link(a2, C_CL - 2, floorHash);
        sf.link(floorHash, floorCl, null);
        installFloor(sf, floorCl, floorHash,
                Map.of("core", List.of(txrewardLeaf(h(187), false, null, h(188), 4900L))));

        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds("hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64, "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64, "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT)))));
        src.set(table("txreward", TXREWARD_KINDS, List.of(
                // valid previous member on retained ancestry
                txrewardRow(c, false, null, a1, C_CL),
                // known on ancestry, but not the previous member -> exclude
                txrewardRow(a1, false, null, floorHash, C_CL - 1),
                // unknown ancestry position -> defer
                txrewardRow(a2, false, null, unknownPrev, C_CL - 2))));

        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);

        assertEquals(1L, result.rowCounts().get("txreward"),
                "counts=" + result.rowCounts() + " deferred=" + result.deferred());
        assertTrue(hasLeaf(result.moduleLeaves().get("core"),
                txrewardLeaf(c, false, null, a1, C_CL)));
        assertFalse(hasLeaf(result.moduleLeaves().get("core"),
                txrewardLeaf(a1, false, null, floorHash, C_CL - 1)));
        assertFalse(hasLeaf(result.moduleLeaves().get("core"),
                txrewardLeaf(a2, false, null, unknownPrev, C_CL - 2)));
        assertTrue(result.deferred().stream().anyMatch(d -> d.contains("txreward")),
                "unknown prev position must defer: " + result.deferred());
        assertEquals(List.of("deferred:txreward:state-at-c-deferred=1"),
                result.deferred().stream().filter(d -> d.contains("txreward")).toList());
    }

    @Test
    void floorBaselinePosStateServicesUseFloorMembershipNotDefer() throws Exception {
        Sha256Hash c = h(200);
        Sha256Hash above = h(201);
        Sha256Hash floorHash = h(202);
        Sha256Hash unknown = h(203);
        Sha256Hash tx = h(204);
        long floorCl = C_CL - 10;
        StoreFixture sf = new StoreFixture();
        sf.link(c, C_CL, above).slot(c, C_SLOT);
        sf.link(above, C_CL - 5, floorHash).slot(above, C_SLOT - 2);
        sf.link(floorHash, floorCl, null);
        String fh = floorHash.toString();
        String ah = above.toString();
        String uh = unknown.toString();
        String th = tx.toString();
        long slotFloor = C_SLOT - 1;
        long slotAbove = C_SLOT - 2;
        long slotUnknown = C_SLOT - 3;
        byte[] empty = new byte[0];
        byte[] brFloorVal = new byte[] {1};
        byte[] postxFloorVal = new byte[] {3};
        byte[] bridgeFloorVal = new byte[] {6};

        Map<String, List<StateTree.Leaf>> floorLeaves = Map.of(
                "lookback", List.of(
                        posLeaf("brfact", "b_" + fh, brFloorVal),
                        posLeaf("slotmap", "beacon_" + slotFloor, floorHash.getBytes())),
                "stake", List.of(
                        posLeaf("postx", "x_" + fh, postxFloorVal),
                        posLeaf("leak", "leakb_620", floorHash.getBytes()),
                        posLeaf("leak", "owner_" + fh, "620".getBytes()),
                        posLeaf("withdraw", "relb_" + fh + "_620", empty),
                        posLeaf("withdraw", "rel_620", empty),
                        posLeaf("withdraw", "wep_" + fh + "_620", empty),
                        posLeaf("withdraw", "brel_aa:1:" + fh, empty),
                        posLeaf("withdraw", "wrel_" + fh + "_aa", empty),
                        posLeaf("withdraw", "bondrel_" + fh + "_" + th + "_0", empty)),
                "bridge", List.of(
                        posLeaf("bridge_confirm", "c|" + fh, bridgeFloorVal)));
        installFloor(sf, floorCl, floorHash, floorLeaves);

        FakeRowSource src = new FakeRowSource();
        src.set(table("blocks", kinds(
                "hash", StateRows.Kind.BYTES,
                "prevblockhash", StateRows.Kind.BYTES,
                "prevbranchblockhash", StateRows.Kind.BYTES,
                "chainlength", StateRows.Kind.I64,
                "slot", StateRows.Kind.I64,
                "height", StateRows.Kind.I64,
                "confirmingbeacon", StateRows.Kind.BYTES),
                blocksRows(List.of(
                        block(c, C_CL, "BLOCKTYPE_BEACON", C_SLOT),
                        block(above, C_CL - 5, "BLOCKTYPE_BEACON", slotAbove)))));
        Map<String, StateRows.Kind> posKinds = Map.of(
                "service", StateRows.Kind.TEXT,
                "key", StateRows.Kind.TEXT,
                "value", StateRows.Kind.BYTES);
        List<Row> posRows = List.of(
                // brfact: floor baseline, above-floor transition, absent floor leaf
                new Row(List.of("brfact", "b_" + fh), List.of(brFloorVal)),
                new Row(List.of("brfact", "b_" + ah), List.of(new byte[] {2})),
                new Row(List.of("brfact", "b_" + uh), List.of(new byte[] {9})),
                // postx: floor baseline, above-floor marker, mixed floor+above owner
                new Row(List.of("postx", "x_" + fh), List.of(postxFloorVal)),
                new Row(List.of("postx", "x_" + ah), List.of(new byte[] {4})),
                new Row(List.of("postx", "b_" + fh + "_" + ah), List.of(new byte[] {5})),
                // leak: floor baseline boundary-keyed alias and leakb row
                new Row(List.of("leak", "leakb_620"), List.of(floorHash.getBytes())),
                new Row(List.of("leak", "owner_" + fh), List.of("620".getBytes())),
                // slotmap: floor baseline, above-floor, absent floor leaf
                new Row(List.of("slotmap", "beacon_" + slotFloor),
                        List.of(floorHash.getBytes())),
                new Row(List.of("slotmap", "beacon_" + slotAbove),
                        List.of(above.getBytes())),
                new Row(List.of("slotmap", "beacon_" + slotUnknown),
                        List.of(unknown.getBytes())),
                // bridge_confirm: floor baseline, above-floor, absent floor leaf
                new Row(List.of("bridge_confirm", "c|" + fh),
                        List.of(bridgeFloorVal)),
                new Row(List.of("bridge_confirm", "cs|" + ah),
                        List.of(new byte[] {7})),
                new Row(List.of("bridge_confirm", "c|" + uh),
                        List.of(new byte[] {10})),
                // withdraw: floor-baseline release rows and above-floor transitions
                new Row(List.of("withdraw", "relb_" + fh + "_620"),
                        List.of((Object) empty)),
                new Row(List.of("withdraw", "rel_620"), List.of((Object) empty)),
                new Row(List.of("withdraw", "wep_" + fh + "_620"),
                        List.of((Object) empty)),
                new Row(List.of("withdraw", "brel_aa:1:" + fh),
                        List.of((Object) empty)),
                new Row(List.of("withdraw", "wrel_" + fh + "_aa"),
                        List.of((Object) empty)),
                new Row(List.of("withdraw", "bondrel_" + fh + "_" + th + "_0"),
                        List.of((Object) empty)),
                new Row(List.of("withdraw", "relb_" + ah + "_621"),
                        List.of((Object) empty)),
                new Row(List.of("withdraw", "rel_621"), List.of((Object) empty)),
                new Row(List.of("withdraw", "wep_" + ah + "_621"),
                        List.of((Object) empty)),
                new Row(List.of("withdraw", "brel_aa:1:" + ah),
                        List.of((Object) empty)),
                new Row(List.of("withdraw", "wrel_" + ah + "_aa"),
                        List.of((Object) empty)),
                new Row(List.of("withdraw", "bondrel_" + ah + "_" + th + "_0"),
                        List.of((Object) empty)),
                // absent floor leaves must be excluded, not deferred
                new Row(List.of("withdraw", "relb_" + uh + "_622"),
                        List.of((Object) empty)),
                new Row(List.of("withdraw", "rel_622"), List.of((Object) empty)));
        src.set(table("pos_state", posKinds, posRows));

        SnapshotStateCollector collector = new SnapshotStateCollector(sf.store, src, params());
        SnapshotStateCollector.Result result = collector.collect(c);

        assertTrue(result.deferred().stream().noneMatch(d ->
                        d.contains("pos_state:brfact")
                                || d.contains("pos_state:postx")
                                || d.contains("pos_state:slotmap")
                                || d.contains("pos_state:bridge_confirm")
                                || d.contains("pos_state:withdraw")
                                || d.contains("pos_state:leak")),
                "floor-baseline and above-floor services must not defer: "
                        + result.deferred());
        List<StateTree.Leaf> lookback = result.moduleLeaves().get("lookback");
        assertTrue(hasLeaf(lookback, posLeaf("brfact", "b_" + fh, brFloorVal)),
                "floor baseline brfact leaf");
        assertTrue(hasLeaf(lookback, posLeaf("brfact", "b_" + ah, new byte[] {2})),
                "above-floor brfact leaf");
        assertFalse(hasLeaf(lookback, posLeaf("brfact", "b_" + uh, new byte[] {9})),
                "absent floor brfact leaf must be excluded");
        assertTrue(hasLeaf(lookback, posLeaf("slotmap", "beacon_" + slotFloor,
                floorHash.getBytes())), "floor baseline slotmap leaf");
        assertTrue(hasLeaf(lookback, posLeaf("slotmap", "beacon_" + slotAbove,
                above.getBytes())), "above-floor slotmap leaf");
        assertFalse(hasLeaf(lookback, posLeaf("slotmap", "beacon_" + slotUnknown,
                unknown.getBytes())), "absent floor slotmap leaf must be excluded");

        List<StateTree.Leaf> stake = result.moduleLeaves().get("stake");
        assertTrue(hasLeaf(stake, posLeaf("postx", "x_" + fh, postxFloorVal)),
                "floor baseline postx leaf");
        assertTrue(hasLeaf(stake, posLeaf("postx", "x_" + ah, new byte[] {4})),
                "above-floor postx leaf");
        assertTrue(hasLeaf(stake, posLeaf("postx", "b_" + fh + "_" + ah,
                new byte[] {5})), "post-floor transition postx leaf");
        assertTrue(hasLeaf(stake, posLeaf("leak", "leakb_620",
                floorHash.getBytes())), "floor baseline leakb leaf");
        assertTrue(hasLeaf(stake, posLeaf("leak", "owner_" + fh,
                "620".getBytes())), "floor baseline leak owner leaf");
        for (String key : List.of("relb_" + fh + "_620", "rel_620",
                "wep_" + fh + "_620", "brel_aa:1:" + fh, "wrel_" + fh + "_aa",
                "bondrel_" + fh + "_" + th + "_0")) {
            assertTrue(hasLeaf(stake, posLeaf("withdraw", key, empty)),
                    "floor baseline withdraw leaf " + key);
        }
        for (String key : List.of("relb_" + ah + "_621", "rel_621",
                "wep_" + ah + "_621", "brel_aa:1:" + ah, "wrel_" + ah + "_aa",
                "bondrel_" + ah + "_" + th + "_0")) {
            assertTrue(hasLeaf(stake, posLeaf("withdraw", key, empty)),
                    "above-floor withdraw leaf " + key);
        }
        assertFalse(hasLeaf(stake, posLeaf("withdraw", "relb_" + uh + "_622", empty)),
                "absent floor relb leaf must be excluded");
        assertFalse(hasLeaf(stake, posLeaf("withdraw", "rel_622", empty)),
                "absent floor rel leaf must be excluded");

        List<StateTree.Leaf> bridge = result.moduleLeaves().get("bridge");
        assertTrue(hasLeaf(bridge, posLeaf("bridge_confirm", "c|" + fh,
                bridgeFloorVal)), "floor baseline bridge_confirm leaf");
        assertTrue(hasLeaf(bridge, posLeaf("bridge_confirm", "cs|" + ah,
                new byte[] {7})), "above-floor bridge_confirm leaf");
        assertFalse(hasLeaf(bridge, posLeaf("bridge_confirm", "c|" + uh,
                new byte[] {10})), "absent floor bridge_confirm leaf must be excluded");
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
