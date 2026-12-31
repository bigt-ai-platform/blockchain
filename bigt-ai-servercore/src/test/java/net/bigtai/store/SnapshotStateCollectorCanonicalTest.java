package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.StakeBond;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.AncestryFold;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.InactivityLeakMath;
import net.bigtai.server.service.PenaltySink;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateRows;
import net.bigtai.state.StateTree;
import net.bigtai.store.SnapshotStateRowSource.Row;
import net.bigtai.store.SnapshotStateRowSource.RowFilter;
import net.bigtai.store.SnapshotStateRowSource.TableSnapshot;
import net.bigtai.utils.Json;

/**
 * Canonical A.7/A.6 rule tests for {@link SnapshotStateCollector} with a
 * Mockito store and fake row source (no PostgreSQL required).
 */
class SnapshotStateCollectorCanonicalTest {

    private static final long SLOTS = 8L;

    // ---------------------------------------------------------------
    // small helpers
    // ---------------------------------------------------------------

    private static NetworkParameters params() {
        return params(SLOTS);
    }

    private static NetworkParameters params(long slotsPerEpoch) {
        TestParams p = new TestParams();
        p.setSlotsPerEpoch(slotsPerEpoch);
        return p;
    }

    private static Sha256Hash h(int seed) {
        byte[] b = new byte[32];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) (seed * 41 + i + 7);
        }
        return Sha256Hash.wrap(b);
    }

    private static String hex(byte[] b) {
        return Utils.HEX.encode(b);
    }

    private static StateRows.Column c(String name, StateRows.Kind kind) {
        return new StateRows.Column(name, kind, true);
    }

    private static List<StateRows.Column> columns(List<String> names,
            Map<String, StateRows.Kind> kinds) {
        List<StateRows.Column> out = new ArrayList<>();
        for (String n : names) {
            out.add(c(n, kinds.getOrDefault(n, StateRows.Kind.TEXT)));
        }
        return out;
    }

    private static Map<String, StateRows.Kind> kinds(Object... pairs) {
        Map<String, StateRows.Kind> out = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], (StateRows.Kind) pairs[i + 1]);
        }
        return out;
    }

    private static CoverageEntry entry(String table) {
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_TABLE && e.name().equals(table)) {
                return e;
            }
        }
        throw new IllegalArgumentException("no entry " + table);
    }

    private static TableSnapshot emptyTable(String table) {
        CoverageEntry e = entry(table);
        Map<String, StateRows.Kind> kinds = table.equals("pos_state")
                ? kinds("service", StateRows.Kind.TEXT, "key", StateRows.Kind.TEXT,
                        "value", StateRows.Kind.BYTES)
                : Map.of();
        return new TableSnapshot(table, true, columns(e.keyColumns(), kinds),
                columns(e.includedColumns(), kinds), List.of());
    }

    private static TableSnapshot table(String table, Map<String, StateRows.Kind> kinds,
            List<Row> rows) {
        CoverageEntry e = entry(table);
        return new TableSnapshot(table, true, columns(e.keyColumns(), kinds),
                columns(e.includedColumns(), kinds), rows);
    }

    private static final class FakeRowSource implements SnapshotStateRowSource {
        final Map<String, TableSnapshot> configured = new HashMap<>();

        FakeRowSource set(TableSnapshot snap) {
            configured.put(snap.table, snap);
            return this;
        }

        @Override
        public TableSnapshot readTable(String tableName, RowFilter filter) {
            TableSnapshot snap = configured.get(tableName);
            return snap != null ? snap : emptyTable(tableName);
        }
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

    private static Row posRow(String service, String key, byte[] value) {
        return new Row(List.of(service, key), List.of(value));
    }

    // ---------------------------------------------------------------
    // in-memory store fixture (Mockito-backed)
    // ---------------------------------------------------------------

    private static final class Fixture {
        final NetworkParameters params;
        final BlockStoreInterface store = mock(BlockStoreInterface.class);
        final Map<Sha256Hash, Block> blocks = new LinkedHashMap<>();
        final Map<Sha256Hash, Long> chainlength = new HashMap<>();
        final Map<Sha256Hash, Long> slots = new HashMap<>();
        final Map<Sha256Hash, Sha256Hash> prevReward = new HashMap<>();
        final Map<String, byte[]> pos = new LinkedHashMap<>();
        final Map<Long, TXReward> confirmedAtHeight = new HashMap<>();
        final Set<Sha256Hash> unreadable = new HashSet<>();
        final List<StakeRecord> activeStakes = new ArrayList<>();
        final Map<String, List<StakeBond>> bonds = new LinkedHashMap<>();
        final Block genesis;

        Fixture() throws Exception {
            this(params());
        }

        Fixture(NetworkParameters fixtureParams) throws Exception {
            this.params = fixtureParams;
            when(store.getParams()).thenReturn(params);
            when(store.get(any(Sha256Hash.class))).thenAnswer(inv -> {
                Sha256Hash h = (Sha256Hash) inv.getArgument(0);
                return unreadable.contains(h) ? null : blocks.get(h);
            });
            when(store.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);
            when(store.getRewardChainLength(any(Sha256Hash.class))).thenAnswer(inv -> {
                Long v = chainlength.get((Sha256Hash) inv.getArgument(0));
                return v == null ? -1L : v;
            });
            when(store.getBlockSlot(any(Sha256Hash.class))).thenAnswer(inv -> {
                Long v = slots.get((Sha256Hash) inv.getArgument(0));
                return v == null ? -1L : v;
            });
            when(store.getRewardPrevBlockHash(any(Sha256Hash.class))).thenAnswer(inv ->
                    prevReward.get((Sha256Hash) inv.getArgument(0)));
            when(store.getRewardConfirmedAtHeight(any(Long.class))).thenAnswer(inv ->
                    confirmedAtHeight.get((Long) inv.getArgument(0)));
            when(store.getMaxConfirmedReward()).thenAnswer(inv -> {
                TXReward best = null;
                for (TXReward r : confirmedAtHeight.values()) {
                    if (best == null || r.getChainLength() > best.getChainLength()) {
                        best = r;
                    }
                }
                return best;
            });
            when(store.getPosState(any(String.class), any(String.class))).thenAnswer(inv ->
                    pos.get(inv.getArgument(0) + "/" + inv.getArgument(1)));
            doAnswer(inv -> {
                pos.put(inv.getArgument(0) + "/" + inv.getArgument(1), inv.getArgument(2));
                return null;
            }).when(store).savePosState(any(String.class), any(String.class), any(byte[].class));
            doAnswer(inv -> {
                pos.remove(inv.getArgument(0) + "/" + inv.getArgument(1));
                return null;
            }).when(store).deletePosState(any(String.class), any(String.class));
            when(store.getPosStateByServicePrefix(any(String.class), any(String.class)))
                    .thenAnswer(inv -> byPrefix((String) inv.getArgument(0),
                            (String) inv.getArgument(1)));
            when(store.getPosStateKeysByServicePrefix(any(String.class), any(String.class)))
                    .thenAnswer(inv -> keysByPrefix((String) inv.getArgument(0),
                            (String) inv.getArgument(1)));
            when(store.getActiveStakeDepositsOnAncestry(anyLong(), any(Sha256Hash.class)))
                    .thenAnswer(inv -> new ArrayList<>(activeStakes));
            when(store.getStakeBonds(any(byte[].class))).thenAnswer(inv ->
                    new ArrayList<>(bonds.getOrDefault(hex((byte[]) inv.getArgument(0)),
                            List.of())));
            when(store.getStakeBondsIncludingBurned(any(byte[].class))).thenAnswer(inv ->
                    new ArrayList<>(bonds.getOrDefault(hex((byte[]) inv.getArgument(0)),
                            List.of())));

            this.genesis = UtilGeneseBlock.createGenesis(params);
            putBlock(genesis, 0L, -1L, true);
        }

        Map<String, byte[]> byPrefix(String service, String prefix) {
            Map<String, byte[]> out = new LinkedHashMap<>();
            String p = service + "/";
            for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                if (e.getKey().startsWith(p)) {
                    String k = e.getKey().substring(p.length());
                    if (k.startsWith(prefix == null ? "" : prefix)) {
                        out.put(k, e.getValue());
                    }
                }
            }
            return out;
        }

        Set<String> keysByPrefix(String service, String prefix) {
            return byPrefix(service, prefix).keySet();
        }

        void putBlock(Block b, long cl, long slotValue, boolean confirmed) {
            blocks.put(b.getHash(), b);
            chainlength.put(b.getHash(), cl);
            slots.put(b.getHash(), slotValue);
            try {
                if (b.getBlockType() == BlockType.BLOCKTYPE_BEACON
                        && b.getTransactions() != null && !b.getTransactions().isEmpty()
                        && b.getTransactions().get(0).getData() != null) {
                    RewardInfo ri = new RewardInfo().parseChecked(
                            b.getTransactions().get(0).getData());
                    if (ri != null && ri.getPrevRewardHash() != null) {
                        prevReward.put(b.getHash(), ri.getPrevRewardHash());
                    }
                }
            } catch (Exception ignore) {
                // non-beacon
            }
            if (confirmed) {
                confirmedAtHeight.put(cl,
                        new TXReward(b.getHash(), true, false, b.getPrevBlockHash(), null, cl));
            }
        }

        Block beacon(Block parent, Block prevRewardBlock, long cl, long slotValue,
                List<Sha256Hash> refs) throws Exception {
            Block b = BranchFactTestSupport.beacon(params, parent,
                    prevRewardBlock.getHash(), cl, refs);
            b.setHeight(cl);
            putBlock(b, cl, slotValue, true);
            return b;
        }

        void recordConfirmed(Block beacon, List<Block> accepted) {
            BranchFactTestSupport.recordConfirmed(beacon, accepted, store);
            // Mirror production confirmation: a STAKE referenced by the
            // beacon writes a branch-keyed <stakeHash>:<beaconHash>
            // confirmation at the beacon's reward chainlength.
            if (beacon != null && accepted != null) {
                Long position = chainlength.get(beacon.getHash());
                if (position != null && position >= 0) {
                    for (Block b : accepted) {
                        if (b != null && b.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                            pos.put("stakeconf/" + b.getHash() + ":" + beacon.getHash(),
                                    Long.toString(position)
                                            .getBytes(StandardCharsets.UTF_8));
                        }
                    }
                }
            }
        }

        TableSnapshot blocksTable() {
            return blocksTableExcluding(Set.of());
        }

        TableSnapshot blocksTableExcluding(Set<Sha256Hash> excluded) {
            List<Row> rows = new ArrayList<>();
            for (Block b : blocks.values()) {
                if (excluded.contains(b.getHash())) {
                    continue;
                }
                long cl = chainlength.getOrDefault(b.getHash(), 0L);
                long sl = slots.getOrDefault(b.getHash(), -1L);
                byte[] prev = b.getPrevBlockHash() == null ? new byte[32]
                        : b.getPrevBlockHash().getBytes();
                byte[] prevBranch = b.getPrevBranchBlockHash() == null ? new byte[32]
                        : b.getPrevBranchBlockHash().getBytes();
                byte[] confirming = new byte[32];
                rows.add(new Row(List.of(b.getHash().getBytes()), List.of(
                        cl, prev, prevBranch, b.getBlockType().name(), cl, confirming, sl)));
            }
            return table("blocks", kinds(
                    "hash", StateRows.Kind.BYTES,
                    "prevblockhash", StateRows.Kind.BYTES,
                    "prevbranchblockhash", StateRows.Kind.BYTES,
                    "chainlength", StateRows.Kind.I64,
                    "slot", StateRows.Kind.I64,
                    "height", StateRows.Kind.I64,
                    "confirmingbeacon", StateRows.Kind.BYTES), rows);
        }

        TableSnapshot posTable(List<Row> rows) {
            return table("pos_state", kinds(
                    "service", StateRows.Kind.TEXT, "key", StateRows.Kind.TEXT,
                    "value", StateRows.Kind.BYTES), rows);
        }

        BlockStoreInterface store() {
            return store;
        }
    }

    private static SnapshotStateCollector collector(Fixture f, List<Row> posRows,
            TableSnapshot... extra) {
        return collector(f, f.blocksTable(), posRows, extra);
    }

    private static SnapshotStateCollector collector(Fixture f, TableSnapshot blocks,
            List<Row> posRows, TableSnapshot... extra) {
        FakeRowSource src = new FakeRowSource();
        src.set(blocks);
        src.set(f.posTable(posRows == null ? List.of() : posRows));
        for (TableSnapshot snap : extra) {
            src.set(snap);
        }
        return new SnapshotStateCollector(f.store, src, f.params);
    }

    /**
     * Installs the R17 windowed floor terminator at {@code floorBeacon} derived
     * from the full fold at that beacon, so later folds stop at the floor and
     * only carry the floor window plus post-floor facts (pre-floor history is
     * no longer readable through the fold).
     */
    private static void installFloorTerminator(Fixture f, Block floorBeacon, long floorCl,
            long slot) throws Exception {
        installFloorTerminator(f, floorBeacon, floorCl, slot,
                floorCl / f.params.getSlotsPerEpoch() - 1, true);
    }

    private static void installFloorTerminator(Fixture f, Block floorBeacon, long floorCl,
            long slot, long highestFinalizedEpoch, boolean finalityComplete) throws Exception {
        long slots = f.params.getSlotsPerEpoch();
        SnapshotFloor floor = SnapshotFloor.decode(f.pos.get("snapfloor/floor"));
        AncestryFold fold = AncestryFold.walk(floorBeacon.getHash(), floorCl, f.store, f.params);
        long windowStart = Math.max(0L, floorCl - SnapshotConstants.wConfirmed(slots));
        List<FloorTerminator.BeaconRow> beacons = new ArrayList<>();
        for (AncestryFold.Beacon b : fold.beacons()) {
            beacons.add(new FloorTerminator.BeaconRow(b.hash().getBytes(), b.chainlength(),
                    b.epoch(), b.epochStart()));
        }
        beacons = SnapshotComputation.windowFloorBeacons(beacons, windowStart, floorCl);
        List<FloorTerminator.ConfirmedRow> confirmed = new ArrayList<>();
        Map<Sha256Hash, Sha256Hash> confirming = fold.confirmingBeacons();
        for (Map.Entry<Sha256Hash, Long> e : fold.confirmedBlocks().entrySet()) {
            Sha256Hash cb = confirming.get(e.getKey());
            if (cb == null) {
                continue;
            }
            confirmed.add(new FloorTerminator.ConfirmedRow(e.getKey().getBytes(), e.getValue(),
                    cb.getBytes()));
        }
        confirmed = SnapshotComputation.windowFloorConfirmed(confirmed, windowStart, floorCl);
        List<FloorTerminator.EventRow> events = new ArrayList<>();
        for (net.bigtai.server.service.BranchFacts.LifecycleFact fe : fold.factEventsOrEmpty()) {
            events.add(new FloorTerminator.EventRow(fe.position(), fe.blockHash().getBytes(),
                    fe.kind(), fe.pubkey(), fe.amount(), fe.withdrawalCredentials(),
                    fe.txHash() == null ? null : fe.txHash().getBytes(), fe.activation(),
                    fe.evaluationEpoch(),
                    fe.confirmingBeacon() == null ? null : fe.confirmingBeacon().getBytes(),
                    fe.bondOutputIndex(), fe.applied()));
        }
        events = SnapshotComputation.windowFloorEvents(events, windowStart, floorCl);
        Map<String, FloorMembershipImage> images = new LinkedHashMap<>();
        for (SnapshotFloor.ModuleEntry module : floor.modules) {
            images.put(module.name,
                    FloorMembershipImage.decode(f.pos.get("snapfloor/mtree_" + module.name)));
        }
        long epoch = floorCl / slots;
        SnapshotFloorVerifier.LookbackEvidence evidence = floorLookbackEvidence(floorCl,
                Sha256Hash.wrap(floor.checkpointHash), epoch, slots,
                floor.headerAnchorChainlength, floor.headerChainDigest, highestFinalizedEpoch,
                finalityComplete, beacons, confirmed, events);
        images.put("lookback", imageFromLeaves("lookback", lookbackLeaves(evidence)));
        writeFloorBundle(f, floorCl, slot, epoch,
                floor.headerAnchorChainlength, floor.headerChainDigest,
                floor.stateCoverageDigest, floorBeacon.getHash(), highestFinalizedEpoch,
                finalityComplete, images, beacons, confirmed, events);
    }

    /**
     * Writes a real frozen boundary snapshot through the production writer so
     * the regression exercises {@code encodeValidatorSnapshot}/
     * {@code decodeSnapshot} rather than injecting a prebuilt record list.
     */
    private static void installValidatorSnapshot(Fixture f, long snapshotEpoch, Block boundary,
            long boundaryChainEpoch, StakeRecord... active) throws Exception {
        List<StakeRecord> saved = new ArrayList<>(f.activeStakes);
        f.activeStakes.clear();
        f.activeStakes.addAll(Arrays.asList(active));
        try {
            SlotService.snapshotValidatorsForEpoch(snapshotEpoch, boundary.getHash(), f.store,
                    f.params.getSlotsPerEpoch(), boundaryChainEpoch);
        } finally {
            f.activeStakes.clear();
            f.activeStakes.addAll(saved);
        }
    }

    private static void assertSameLeaves(String what, List<StateTree.Leaf> a,
            List<StateTree.Leaf> b) {
        if (a == null || b == null) {
            assertTrue(a == null && b == null, what + ": leaf lists differ in nullness");
            return;
        }
        assertEquals(a.size(), b.size(), what + ": leaf count");
        for (int i = 0; i < a.size(); i++) {
            assertTrue(Arrays.equals(a.get(i).keyMaterial(), b.get(i).keyMaterial()),
                    what + ": key material at " + i + " a=" + hex(a.get(i).keyMaterial())
                            + " b=" + hex(b.get(i).keyMaterial()));
            assertTrue(Arrays.equals(a.get(i).valueBytes(), b.get(i).valueBytes()),
                    what + ": value bytes at " + i + " key=" + hex(a.get(i).keyMaterial())
                            + " a=" + hex(a.get(i).valueBytes())
                            + " b=" + hex(b.get(i).valueBytes()));
        }
    }

    /**
     * Fixture stores do not carry the vote history a full node needs for
     * {@code pos_state:randao}/{@code pos_state:fee} finality singletons, while
     * an installed floor terminator supplies a floor finality anchor. Exclude
     * those two synthetic service leaves when comparing row-level parity.
     */
    private static List<StateTree.Leaf> rowLeavesOnly(List<StateTree.Leaf> leaves) {
        if (leaves == null) {
            return null;
        }
        List<StateTree.Leaf> out = new ArrayList<>();
        for (StateTree.Leaf leaf : leaves) {
            String key = new String(leaf.keyMaterial(), StandardCharsets.ISO_8859_1);
            if (key.contains("pos_state:randao") || key.contains("pos_state:fee")) {
                continue;
            }
            out.add(leaf);
        }
        return out;
    }

    /** Installs a verified local floor + membership/image for one module's leaves. */
    private static void installFloor(Fixture f, String module, long cl, long slot,
            Block checkpointBeacon, List<StateTree.Leaf> leaves) {
        long slots = f.params.getSlotsPerEpoch();
        long epoch = cl / slots;
        long anchorCl = SnapshotConstants.expectedHeaderAnchorChainlength(cl, slots);
        byte[] headerChainDigest = h(203).getBytes();
        Map<String, FloorMembershipImage> images = new LinkedHashMap<>();
        images.put(module, imageFromLeaves(module, leaves));
        images.put("lookback", imageFromLeaves("lookback", lookbackLeaves(
                floorLookbackEvidence(cl, checkpointBeacon.getHash(), epoch, slots, anchorCl,
                        headerChainDigest, epoch > 0L ? epoch - 1L : -1L, true,
                        List.of(), List.of(), List.of()))));
        writeFloorBundle(f, cl, slot, epoch, anchorCl, headerChainDigest, h(200).getBytes(),
                checkpointBeacon.getHash(), epoch > 0L ? epoch - 1L : -1L, true, images,
                List.of(), List.of(), List.of());
    }

    private static SnapshotFloorVerifier.LookbackEvidence floorLookbackEvidence(long cl,
            Sha256Hash checkpointHash, long epoch, long slots, long anchorCl,
            byte[] headerChainDigest, long highestFinalized, boolean finalityComplete,
            List<FloorTerminator.BeaconRow> beacons,
            List<FloorTerminator.ConfirmedRow> confirmed,
            List<FloorTerminator.EventRow> events) {
        byte[] finalizedHash = highestFinalized >= 0L ? h(240).getBytes() : new byte[32];
        LookbackCodec.FinalityEntry finality = new LookbackCodec.FinalityEntry(highestFinalized,
                finalizedHash, finalityComplete);
        LookbackCodec.HdrchainEntry hdrchain = new LookbackCodec.HdrchainEntry(anchorCl,
                headerChainDigest);
        long boundaryCl = Math.min(cl, epoch * slots);
        byte[] boundaryHash = boundaryCl == cl ? checkpointHash.getBytes() : h(241).getBytes();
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
                    finalizedSource >= 0L ? h(242).getBytes() : new byte[32],
                    highestFinalized, finalizedHash, true);
        }
        return new SnapshotFloorVerifier.LookbackEvidence(finality,
                new LookbackCodec.FloorTermEntry(beacons, confirmed, events), ckpt, just,
                finalizedCkpt, finalizedJust, hdrchain);
    }

    private static List<StateTree.Leaf> lookbackLeaves(
            SnapshotFloorVerifier.LookbackEvidence evidence) {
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

    private static FloorMembershipImage imageFromLeaves(String module, List<StateTree.Leaf> leaves) {
        String namespace = StateSnapshotBuilder.namespaceForModule(module);
        List<StateTree.Leaf> sorted = new ArrayList<>(leaves);
        sorted.sort((a, b) -> Arrays.compareUnsigned(
                StateTree.keyHash(namespace, a.keyMaterial()),
                StateTree.keyHash(namespace, b.keyMaterial())));
        byte[] root = StateTree.root(namespace, sorted);
        List<FloorMembershipImage.ImageLeaf> imageLeaves = new ArrayList<>();
        for (StateTree.Leaf leaf : sorted) {
            imageLeaves.add(new FloorMembershipImage.ImageLeaf(leaf.keyMaterial(),
                    StateTree.valueHash(leaf.valueBytes())));
        }
        return new FloorMembershipImage(root, imageLeaves);
    }

    private static void updateLookbackFloorterm(Map<String, FloorMembershipImage> images,
            byte[] floorTermValueHash) {
        FloorMembershipImage lookback = images.get("lookback");
        if (lookback == null) {
            throw new IllegalStateException("floor fixture lacks a lookback module");
        }
        byte[] floortermKey = StateTree.keyMaterial(LookbackCodec.DOMAIN_FLOORTERM,
                new byte[0]);
        List<FloorMembershipImage.ImageLeaf> leaves = new ArrayList<>();
        boolean replaced = false;
        for (FloorMembershipImage.ImageLeaf leaf : lookback.leaves) {
            if (Arrays.equals(leaf.keyMaterial, floortermKey)) {
                leaves.add(new FloorMembershipImage.ImageLeaf(leaf.keyMaterial,
                        floorTermValueHash));
                replaced = true;
            } else {
                leaves.add(new FloorMembershipImage.ImageLeaf(leaf.keyMaterial, leaf.valueHash));
            }
        }
        if (!replaced) {
            leaves.add(new FloorMembershipImage.ImageLeaf(floortermKey, floorTermValueHash));
        }
        images.put("lookback", new FloorMembershipImage(lookback.moduleRoot, leaves));
    }

    private static void writeFloorBundle(Fixture f, long cl, long slot, long epoch, long anchorCl,
            byte[] headerChainDigest, byte[] coverageDigest, Sha256Hash checkpointHash,
            long highestFinalized, boolean finalityComplete,
            Map<String, FloorMembershipImage> images,
            List<FloorTerminator.BeaconRow> beacons,
            List<FloorTerminator.ConfirmedRow> confirmed,
            List<FloorTerminator.EventRow> events) {
        List<String> moduleNames = new ArrayList<>(images.keySet());
        moduleNames.sort(String::compareTo);
        List<SnapshotFloor.ModuleEntry> floorModules = new ArrayList<>();
        List<FloorMembership.MembershipModule> membershipModules = new ArrayList<>();
        Map<String, FloorMembershipImage> canonicalImages = new LinkedHashMap<>();
        for (String name : moduleNames) {
            String namespace = StateSnapshotBuilder.namespaceForModule(name);
            List<FloorMembershipImage.ImageLeaf> sorted =
                    new ArrayList<>(images.get(name).leaves);
            sorted.sort((a, b) -> Arrays.compareUnsigned(
                    StateTree.keyHash(namespace, a.keyMaterial),
                    StateTree.keyHash(namespace, b.keyMaterial)));
            List<byte[]> keyMaterials = new ArrayList<>();
            List<byte[]> valueHashes = new ArrayList<>();
            List<byte[]> keyHashes = new ArrayList<>();
            List<FloorMembershipImage.ImageLeaf> imageLeaves = new ArrayList<>();
            for (FloorMembershipImage.ImageLeaf leaf : sorted) {
                validateFloorImageLeaf(leaf);
                keyMaterials.add(leaf.keyMaterial);
                valueHashes.add(leaf.valueHash);
                keyHashes.add(StateTree.keyHash(namespace, leaf.keyMaterial));
                imageLeaves.add(new FloorMembershipImage.ImageLeaf(leaf.keyMaterial,
                        leaf.valueHash));
            }
            byte[] moduleRoot = StateTree.rootFromKeyMaterialsAndValueHashes(namespace,
                    keyMaterials, valueHashes);
            byte[] keySetDigest = SnapshotRecords.keySetDigest(name, imageLeaves.size(),
                    keyHashes);
            FloorMembershipImage canonical = new FloorMembershipImage(moduleRoot, imageLeaves);
            canonicalImages.put(name, canonical);
            floorModules.add(new SnapshotFloor.ModuleEntry(name, 1L, moduleRoot, new byte[32],
                    imageLeaves.size(), 0L));
            membershipModules.add(new FloorMembership.MembershipModule(name, moduleRoot,
                    imageLeaves.size(), FloorMembershipImage.encodedSize(imageLeaves),
                    keySetDigest));
        }
        byte[] stateRoot = SnapshotRecords.stateRoot(floorModules);
        SnapshotFloor floor = new SnapshotFloor(CoverageManifest.SCHEMA_VERSION,
                f.params.getSnapshotRuleVersion(), f.params.consensusDigest(), 0L,
                f.params.getChainId(), f.genesis.getHash().getBytes(),
                checkpointHash.getBytes(), cl, slot, epoch, stateRoot, new byte[32],
                new byte[32], coverageDigest, floorModules, anchorCl, headerChainDigest,
                SnapshotFloor.FLOOR_SOURCE_LOCAL, SnapshotFloor.FLAG_VERIFIED);
        FloorMembership membership = new FloorMembership(stateRoot, coverageDigest, cl,
                membershipModules);
        HeaderChainAnchor anchor = new HeaderChainAnchor(cl, checkpointHash.getBytes(), anchorCl,
                headerChainDigest);
        FloorTerminator terminator = new FloorTerminator(
                new FloorTerminator.Header(checkpointHash.getBytes(), cl, epoch, slot,
                        highestFinalized, finalityComplete),
                beacons, confirmed, events,
                new FloorTerminator.DigestRow(stateRoot, new byte[32], new byte[32],
                        coverageDigest));
        f.pos.put("snapfloor/floor", floor.encode());
        f.pos.put("snapfloor/membership", membership.encode());
        for (Map.Entry<String, FloorMembershipImage> e : canonicalImages.entrySet()) {
            f.pos.put("snapfloor/mtree_" + e.getKey(), e.getValue().encode());
        }
        f.pos.put("snapfloor/" + HeaderChainAnchor.stateKey(anchorCl), anchor.encode());
        f.pos.put("ancckpt/" + FloorTerminator.floorKey(checkpointHash.getBytes()),
                terminator.toBytes());
        SnapshotFloorVerifier.LookbackEvidence evidence = floorLookbackEvidence(cl,
                checkpointHash, epoch, f.params.getSlotsPerEpoch(), anchorCl, headerChainDigest,
                highestFinalized, finalityComplete, beacons, confirmed, events);
        SnapshotImportCoordinator.Completion completion = new SnapshotImportCoordinator.Completion(
                floor, membership, canonicalImages, anchor, terminator, highestFinalized,
                finalityComplete, null, evidence, null);
        try {
            f.pos.put("snapfloor/" + SnapfloorState.FLOOR_EVIDENCE_KEY,
                    SnapshotCompletionRecord.encode(completion));
        } catch (Exception e) {
            throw new IllegalStateException("canonical floor fixture evidence", e);
        }
    }

    private static void validateFloorImageLeaf(FloorMembershipImage.ImageLeaf leaf) {
        if (leaf == null || leaf.keyMaterial == null || leaf.valueHash == null) {
            throw new IllegalStateException("malformed floor fixture leaf");
        }
    }

    // ---------------------------------------------------------------
    // fee
    // ---------------------------------------------------------------

    private static Transaction feeTx(NetworkParameters p, long in, long out) throws Exception {
        Transaction source = new Transaction(p);
        source.addOutput(new TransactionOutput(p, source,
                new Coin(BigInteger.valueOf(in), NetworkParameters.BIGT_AI_TOKENID),
                new byte[] {0x51}));
        Transaction spend = new Transaction(p);
        spend.addInput(Sha256Hash.of(("fee-source-" + in + "-" + out).getBytes()), source.getOutput(0));
        spend.addOutput(new TransactionOutput(p, spend,
                new Coin(BigInteger.valueOf(out), NetworkParameters.BIGT_AI_TOKENID),
                new byte[] {0x51}));
        return spend;
    }

    private static void addFeeTransaction(Block block, NetworkParameters p, long in, long out)
            throws Exception {
        block.addTransaction(feeTx(p, in, out));
        block.invalidateTransactionHashes();
    }

    @Test
    void canonicalFeeSumsAncestryBlocksAndEncodesZeroAndDefersOnMissingBody() throws Exception {
        Fixture f = new Fixture();
        Block b1 = BranchFactTestSupport.beacon(f.params, f.genesis, f.genesis.getHash(),
                10L, List.of());
        addFeeTransaction(b1, f.params, 1000L, 900L); // 100 fee
        f.putBlock(b1, 10L, 80L, true);
        f.recordConfirmed(b1, List.of());

        Block c = BranchFactTestSupport.beacon(f.params, b1, b1.getHash(), 20L, List.of());
        addFeeTransaction(c, f.params, 500L, 450L); // 50 fee
        f.putBlock(c, 20L, 160L, true);
        f.recordConfirmed(c, List.of());

        SnapshotStateCollector.CheckpointContext cp =
                new SnapshotStateCollector.CheckpointContext(c.getHash(), 20L, 160L, 2L, SLOTS);
        SnapshotFeeAccounting.Result result = SnapshotFeeAccounting.canonicalFeeAtC(
                f.store, f.params, c.getHash(), cp);
        assertFalse(result.deferred(), "expected exact fee sum: " + result.deferReason());
        assertEquals(BigInteger.valueOf(150), result.value());
        assertEquals("[0, -106]", Arrays.toString(SnapshotFeeAccounting.encode(result.value())));

        // Zero encodes as {0x00}.
        Fixture z = new Fixture();
        Block zc = z.beacon(z.genesis, z.genesis, 10L, 80L, List.of());
        z.recordConfirmed(zc, List.of());
        SnapshotStateCollector.CheckpointContext zcp =
                new SnapshotStateCollector.CheckpointContext(zc.getHash(), 10L, 80L, 1L, SLOTS);
        SnapshotFeeAccounting.Result zero = SnapshotFeeAccounting.canonicalFeeAtC(
                z.store, z.params, zc.getHash(), zcp);
        assertFalse(zero.deferred(), zero.deferReason());
        assertEquals(BigInteger.ZERO, zero.value());
        assertEquals("[0]", Arrays.toString(SnapshotFeeAccounting.encode(zero.value())));

        // Missing block body defers deterministically instead of fabricating.
        Fixture d = new Fixture();
        Block d1 = d.beacon(d.genesis, d.genesis, 10L, 80L, List.of());
        d.recordConfirmed(d1, List.of());
        Block dc = d.beacon(d1, d1, 20L, 160L, List.of());
        d.recordConfirmed(dc, List.of());
        d.blocks.remove(d1.getHash());
        SnapshotStateCollector.CheckpointContext dcp =
                new SnapshotStateCollector.CheckpointContext(dc.getHash(), 20L, 160L, 2L, SLOTS);
        SnapshotFeeAccounting.Result deferred = SnapshotFeeAccounting.canonicalFeeAtC(
                d.store, d.params, dc.getHash(), dcp);
        assertTrue(deferred.deferred());
        assertTrue(deferred.deferReason().contains("fee-block-body-missing"),
                deferred.deferReason());
    }

    @Test
    void feeSingletonIsCanonicalLeafNotLocalRow() throws Exception {
        Fixture f = new Fixture();
        Block c = BranchFactTestSupport.beacon(f.params, f.genesis, f.genesis.getHash(),
                10L, List.of());
        addFeeTransaction(c, f.params, 1000L, 800L); // 200 fee
        f.putBlock(c, 10L, 80L, true);
        f.recordConfirmed(c, List.of());
        String chainId = f.params.getChainId();
        // stale local row with bogus bytes must never be copied
        List<Row> posRows = List.of(posRow("fee", chainId, new byte[] {99, 99}));
        SnapshotStateCollector.Result result = collector(f, posRows).collect(c.getHash());
        StateTree.Leaf expected = posLeaf("fee", chainId,
                BigInteger.valueOf(200).toByteArray());
        assertTrue(hasLeaf(result.moduleLeaves().get("core"), expected),
                "canonical fee singleton leaf expected; deferred=" + result.deferred());
        StateTree.Leaf local = posLeaf("fee", chainId, new byte[] {99, 99});
        assertFalse(hasLeaf(result.moduleLeaves().get("core"), local));
        assertTrue(result.deferred().stream().noneMatch(d -> d.startsWith("pos_state:fee")),
                result.deferred().toString());
    }

    @Test
    void verifiedFloorFeeBaselineDefersInsteadOfFabricating() throws Exception {
        Fixture f = new Fixture();
        Block c = BranchFactTestSupport.beacon(f.params, f.genesis, f.genesis.getHash(),
                10L, List.of());
        addFeeTransaction(c, f.params, 1000L, 900L);
        f.putBlock(c, 10L, 80L, true);
        f.recordConfirmed(c, List.of());
        Block floorBeacon = f.beacon(f.genesis, f.genesis, 5L, 40L, List.of());
        f.putBlock(floorBeacon, 5L, 40L, true);
        f.recordConfirmed(floorBeacon, List.of());
        Block c2 = BranchFactTestSupport.beacon(f.params, floorBeacon,
                floorBeacon.getHash(), 10L, List.of());
        addFeeTransaction(c2, f.params, 500L, 450L);
        f.putBlock(c2, 10L, 80L, true);
        f.recordConfirmed(c2, List.of());
        // A verified floor with no fee leaf authenticates the baseline but
        // cannot prove any candidate fee value, so the rule defers.
        installFloor(f, "core", 5L, 40L, floorBeacon, List.of());
        SnapshotStateCollector.CheckpointContext cp =
                new SnapshotStateCollector.CheckpointContext(c2.getHash(), 10L, 80L, 1L, SLOTS);
        SnapshotFeeAccounting.Result result = SnapshotFeeAccounting.canonicalFeeAtC(
                f.store, f.params, c2.getHash(), cp);
        assertTrue(result.deferred());
        assertEquals("verified-floor-fee-baseline-unavailable", result.deferReason());
        assertEquals(null, result.value());

        // A floor whose identity/image state is not verified fails closed
        // instead of being trusted as the R21 baseline.
        f.pos.put("snapfloor/mtree_core", h(250).getBytes());
        assertThrows(TransientCheckException.class,
                () -> SnapshotFeeAccounting.canonicalFeeAtC(f.store, f.params, c2.getHash(),
                        cp));
    }

    @Test
    void feeAcrossVerifiedFloorIsProvenByFloorLeafValueHashAndDefersWhenUnproven()
            throws Exception {
        Fixture f = new Fixture();
        Block b1 = BranchFactTestSupport.beacon(f.params, f.genesis, f.genesis.getHash(),
                5L, List.of());
        addFeeTransaction(b1, f.params, 1000L, 900L); // 100 fee at/below floor
        f.putBlock(b1, 5L, 40L, true);
        f.recordConfirmed(b1, List.of());
        Block c = BranchFactTestSupport.beacon(f.params, b1, b1.getHash(), 10L, List.of());
        addFeeTransaction(c, f.params, 500L, 450L); // 50 fee after floor
        f.putBlock(c, 10L, 80L, true);
        f.recordConfirmed(c, List.of());

        String chainId = f.params.getChainId();
        StateTree.Leaf feeLeaf = StateRows.rowLeaf("pos_state:fee",
                List.of(new StateRows.Column("key", StateRows.Kind.TEXT, false)),
                List.of(chainId),
                List.of(new StateRows.Column("value", StateRows.Kind.BYTES, true)),
                List.of((Object) BigInteger.valueOf(100).toByteArray()));
        installFloor(f, "core", 5L, 40L, b1, List.of(feeLeaf));

        SnapshotStateCollector.CheckpointContext cp =
                new SnapshotStateCollector.CheckpointContext(c.getHash(), 10L, 80L, 1L, SLOTS);
        // The local cumulative reference (150 = baseline 100 + post-floor 50)
        // is accepted only because its canonical fee leaf hashes to the floor leaf.
        f.pos.put("fee/" + chainId, BigInteger.valueOf(150).toByteArray());
        SnapshotFeeAccounting.Result proven = SnapshotFeeAccounting.canonicalFeeAtC(
                f.store, f.params, c.getHash(), cp);
        assertFalse(proven.deferred(), "expected floor baseline proof: " + proven.deferReason());
        assertEquals(BigInteger.valueOf(150), proven.value());

        // A conflicting local counter cannot prove any baseline -> explicit defer.
        f.pos.put("fee/" + chainId, BigInteger.valueOf(999).toByteArray());
        SnapshotFeeAccounting.Result unproven = SnapshotFeeAccounting.canonicalFeeAtC(
                f.store, f.params, c.getHash(), cp);
        assertTrue(unproven.deferred());
        assertEquals("verified-floor-fee-baseline-unavailable", unproven.deferReason());
        assertEquals(null, unproven.value());
    }


    // ---------------------------------------------------------------
    // test block builders
    // ---------------------------------------------------------------

    private static Block exitBlock(NetworkParameters p, Block parent, byte[] pubkey,
            long nonce, long height) throws Exception {
        Block b = Block.createBlock(p, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_EXIT);
        b.setHeight(height);
        Transaction tx = new Transaction(p);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + hex(pubkey) + "\",\"nonce\":" + nonce + "}")
                .getBytes(StandardCharsets.UTF_8));
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private static AttestationData attestation(long slot, byte[] pubkey, byte tag) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(slot / SLOTS);
        a.setSourceEpoch(0);
        a.setTargetEpoch(slot / SLOTS);
        a.setBeaconBlockHash(Sha256Hash.of(("beacon-" + slot).getBytes(StandardCharsets.UTF_8)));
        a.setSourceCheckpoint(Sha256Hash.ZERO_HASH);
        a.setTargetCheckpoint(Sha256Hash.ZERO_HASH);
        a.setValidatorPubkey(pubkey);
        a.setSignature(new byte[] {tag, (byte) (tag + 1), (byte) (tag + 2)});
        return a;
    }

    @SuppressWarnings("unchecked")
    private static Block slashingBlock(NetworkParameters p, Block parent, byte[] pubkey,
            long height, byte[] reporter) throws Exception {
        AttestationData a1 = attestation(10L, pubkey, (byte) 1);
        AttestationData a2 = attestation(11L, pubkey, (byte) 2);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("attestation1", Json.jsonmapper().convertValue(a1, Map.class));
        data.put("attestation2", Json.jsonmapper().convertValue(a2, Map.class));
        data.put("reporter", hex(reporter));
        Transaction tx = new Transaction(p);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        Block b = Block.createBlock(p, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        b.setHeight(height);
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private static String actionFact(char kind, byte[] pubkey) {
        return kind + "|" + hex(pubkey) + "|0|-|-|0|0|0|-";
    }

    private static void setActionFact(Fixture f, Block block, String fact) {
        f.pos.put("brfact/a_" + hex(block.getHash().getBytes()),
                fact.getBytes(StandardCharsets.UTF_8));
    }

    private static String stakeHash(Block b) {
        return b.getHash().toString();
    }

    // ---------------------------------------------------------------
    // pos slash / exit canonical membership
    // ---------------------------------------------------------------

    private record PunishFixture(Fixture f, PQKey validator, String pubHex, Block stake,
            Block offence, Block confirm, Block sibling) {
    }

    private static PunishFixture punishFixture(boolean exit) throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        String pubHex = hex(validator.getPubKey());
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 10L);
        f.putBlock(stake, 50L, -1L, true);
        Block bs = f.beacon(f.genesis, f.genesis, 50L, 400L, List.of(stake.getHash()));
        f.recordConfirmed(bs, List.of(stake));

        Block offence;
        if (exit) {
            offence = exitBlock(f.params, bs, validator.getPubKey(), 7L, 11L);
            setActionFact(f, offence, actionFact('X', validator.getPubKey()));
        } else {
            byte[] reporter = h(123).getBytes();
            offence = slashingBlock(f.params, bs, validator.getPubKey(), 12L, reporter);
            setActionFact(f, offence, actionFact('L', validator.getPubKey()));
        }
        f.putBlock(offence, 60L, -1L, true);
        Block confirm = f.beacon(bs, bs, 100L, 800L, List.of(offence.getHash()));
        f.recordConfirmed(confirm, List.of(offence));
        Block sibling = f.beacon(f.genesis, f.genesis, 100L, 799L, List.of());
        return new PunishFixture(f, validator, pubHex, stake, offence, confirm, sibling);
    }

    @Test
    void slashAndExitBranchAndLegacyRulesCanonicalizeAncestryAndGeneration() throws Exception {
        for (boolean exit : new boolean[] {false, true}) {
            String service = exit ? "posexit" : "posslash";
            PunishFixture pf = punishFixture(exit);
            Fixture f = pf.f;
            long effective = 99L; // confirming beacon chainlength 100 - 1
            String generation = pf.stake.getHash().toString();
            String goodValue = effective + ":" + generation;
            String branchKey = pf.pubHex + ":" + pf.confirm.getHash();
            String siblingKey = pf.pubHex + ":" + pf.sibling.getHash();

            // Accepted branch row + accepted legacy row.
            List<Row> rows = List.of(
                    posRow(service, branchKey, goodValue.getBytes(StandardCharsets.UTF_8)),
                    posRow(service, pf.pubHex, goodValue.getBytes(StandardCharsets.UTF_8)),
                    posRow(service, pf.pubHex + ":" + pf.confirm.getHash(),
                            (effective + ":" + h(91)).getBytes(StandardCharsets.UTF_8)),
                    posRow(service, pf.pubHex + ":" + pf.confirm.getHash(),
                            (98 + ":" + generation).getBytes(StandardCharsets.UTF_8)));
            SnapshotStateCollector.Result r = collector(f, rows).collect(pf.confirm.getHash());
            List<StateTree.Leaf> stakeLeaves = r.moduleLeaves().get("stake");
            assertTrue(hasLeaf(stakeLeaves, posLeaf(service, branchKey,
                    goodValue.getBytes(StandardCharsets.UTF_8))),
                    service + " canonical branch row must be included; deferred=" + r.deferred());
            assertFalse(hasLeaf(stakeLeaves, posLeaf(service, pf.pubHex,
                    goodValue.getBytes(StandardCharsets.UTF_8))),
                    service + " legacy row suppressed by an on-ancestry branch row");
            assertFalse(hasLeaf(stakeLeaves, posLeaf(service, branchKey,
                    (effective + ":" + h(91)).getBytes(StandardCharsets.UTF_8))),
                    "wrong generation must be excluded");
            assertFalse(hasLeaf(stakeLeaves, posLeaf(service, branchKey,
                    (98 + ":" + generation).getBytes(StandardCharsets.UTF_8))),
                    "wrong position must be excluded");

            // Off-ancestry/sibling branch row is excluded and does NOT suppress the legacy row.
            List<Row> siblingRows = List.of(
                    posRow(service, siblingKey, goodValue.getBytes(StandardCharsets.UTF_8)),
                    posRow(service, pf.pubHex, goodValue.getBytes(StandardCharsets.UTF_8)),
                    posRow(service, pf.pubHex, (98 + ":" + generation).getBytes(StandardCharsets.UTF_8)));
            SnapshotStateCollector.Result r2 = collector(f, siblingRows).collect(pf.confirm.getHash());
            List<StateTree.Leaf> l2 = r2.moduleLeaves().get("stake");
            assertFalse(hasLeaf(l2, posLeaf(service, siblingKey,
                    goodValue.getBytes(StandardCharsets.UTF_8))),
                    "sibling branch row is off ancestry");
            assertTrue(hasLeaf(l2, posLeaf(service, pf.pubHex,
                    goodValue.getBytes(StandardCharsets.UTF_8))),
                    service + " legacy row survives an off-ancestry sibling branch row");
            assertFalse(hasLeaf(l2, posLeaf(service, pf.pubHex,
                    (98 + ":" + generation).getBytes(StandardCharsets.UTF_8))),
                    "legacy earliest-position rule excludes wrong position");

            // Missing branch facts + bodies defers rather than including/excluding.
            f.pos.keySet().removeIf(k -> k.startsWith("brfact/"));
            f.unreadable.addAll(f.blocks.keySet());
            Row deferRow = posRow(service, pf.pubHex + ":" + pf.confirm.getHash(),
                    goodValue.getBytes(StandardCharsets.UTF_8));
            SnapshotStateCollector.Result deferred = collector(f, List.of(deferRow))
                    .collect(pf.confirm.getHash());
            assertTrue(deferred.deferred().stream()
                    .anyMatch(d -> d.contains("pos_state:" + service)),
                    "missing ancestry must defer " + service + ": " + deferred.deferred());
        }
    }

    // ---------------------------------------------------------------
    // exitnonce
    // ---------------------------------------------------------------

    @Test
    void exitNonceUsesOnAncestryExitBlockPubkeyAndNonce() throws Exception {
        Fixture f = new Fixture();
        byte[] pub = h(55).getBytes();
        String pubHex = hex(pub);
        byte[] otherPub = h(56).getBytes();
        Block x = exitBlock(f.params, f.genesis, pub, 7L, 11L);
        setActionFact(f, x, actionFact('X', pub));
        f.putBlock(x, 60L, -1L, true);
        Block c = f.beacon(f.genesis, f.genesis, 100L, 800L, List.of(x.getHash()));
        f.recordConfirmed(c, List.of(x));
        List<Row> rows = List.of(
                posRow("exitnonce", pubHex + ":7", x.getHash().getBytes()),
                posRow("exitnonce", pubHex + ":8", x.getHash().getBytes()),
                posRow("exitnonce", hex(otherPub) + ":7", x.getHash().getBytes()),
                posRow("exitnonce", pubHex + ":7", c.getHash().getBytes()));
        SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
        List<StateTree.Leaf> stake = r.moduleLeaves().get("stake");
        assertTrue(hasLeaf(stake, posLeaf("exitnonce", pubHex + ":7", x.getHash().getBytes())),
                "matching EXIT nonce binding included; deferred=" + r.deferred());
        assertFalse(hasLeaf(stake, posLeaf("exitnonce", pubHex + ":8", x.getHash().getBytes())));
        assertFalse(hasLeaf(stake, posLeaf("exitnonce", hex(otherPub) + ":7", x.getHash().getBytes())));
        assertFalse(hasLeaf(stake, posLeaf("exitnonce", pubHex + ":7", c.getHash().getBytes())));

        // Missing exit nonce fact and body with a retained EXIT header defers.
        f.pos.keySet().removeIf(k -> k.startsWith("brfact/xn_"));
        f.unreadable.add(x.getHash());
        List<Row> deferRows = List.of(posRow("exitnonce", pubHex + ":7", x.getHash().getBytes()));
        SnapshotStateCollector.Result deferred = collector(f, deferRows).collect(c.getHash());
        assertTrue(deferred.deferred().stream()
                .anyMatch(d -> d.contains("pos_state:exitnonce")),
                deferred.deferred().toString());
        assertFalse(hasLeaf(deferred.moduleLeaves().get("stake"),
                posLeaf("exitnonce", pubHex + ":7", x.getHash().getBytes())));
    }

    // ---------------------------------------------------------------
    // genseed
    // ---------------------------------------------------------------

    @Test
    void genseedCanonicalSeedReplacementRejectsLaterAndDefersUnverified() throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        BigInteger seedAmount = BigInteger.valueOf(1000L);
        String prevProp = System.getProperty(GenesisValidatorSeeds.PROPERTY);
        System.setProperty(GenesisValidatorSeeds.PROPERTY, pubHex + ":" + seedAmount);
        try {
            Block stake1 = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                    StakeService.MIN_STAKE, 10L);
            f.putBlock(stake1, 50L, -1L, true);
            Block bs = f.beacon(f.genesis, f.genesis, 50L, 400L, List.of(stake1.getHash()));
            f.recordConfirmed(bs, List.of(stake1));
            Block stake2 = BranchFactTestSupport.stakeBlock(f.params, bs, validator,
                    StakeService.MIN_STAKE, 20L);
            f.putBlock(stake2, 80L, -1L, true);
            Block c = f.beacon(bs, bs, 100L, 800L, List.of(stake2.getHash()));
            f.recordConfirmed(c, List.of(stake2));

            String accept = seedAmount + "|" + stake1.getHash();
            String later = seedAmount + "|" + stake2.getHash();
            List<Row> rows = List.of(
                    posRow("genseed", "p_" + pubHex, accept.getBytes(StandardCharsets.UTF_8)),
                    posRow("genseed", "p_" + pubHex, later.getBytes(StandardCharsets.UTF_8)),
                    posRow("genseed", "p_" + pubHex,
                            ("1|" + stake1.getHash()).getBytes(StandardCharsets.UTF_8)),
                    posRow("genseed", stake1.getHash().toString(),
                            seedAmount.toString().getBytes(StandardCharsets.UTF_8)),
                    posRow("genseed", "p_" + hex(h(57).getBytes()),
                            ("1|" + stake1.getHash()).getBytes(StandardCharsets.UTF_8)));
            SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
            List<StateTree.Leaf> stake = r.moduleLeaves().get("stake");
            assertTrue(hasLeaf(stake, posLeaf("genseed", "p_" + pubHex,
                    accept.getBytes(StandardCharsets.UTF_8))),
                    "canonical replacement leaf accepted; deferred=" + r.deferred());
            assertFalse(hasLeaf(stake, posLeaf("genseed", "p_" + pubHex,
                    later.getBytes(StandardCharsets.UTF_8))),
                    "a later/superseded replacement is excluded");
            assertFalse(hasLeaf(stake, posLeaf("genseed", "p_" + pubHex,
                    ("1|" + stake1.getHash()).getBytes(StandardCharsets.UTF_8))));
            assertTrue(hasLeaf(stake, posLeaf("genseed", stake1.getHash().toString(),
                    seedAmount.toString().getBytes(StandardCharsets.UTF_8))));
            assertTrue(r.deferred().stream().anyMatch(d -> d.contains("pos_state:genseed")),
                    "unverified seed identity must defer: " + r.deferred());
        } finally {
            if (prevProp == null) {
                System.clearProperty(GenesisValidatorSeeds.PROPERTY);
            } else {
                System.setProperty(GenesisValidatorSeeds.PROPERTY, prevProp);
            }
        }
    }

    // ---------------------------------------------------------------
    // posslash_ev
    // ---------------------------------------------------------------

    @Test
    void posSlashEvCanonicalContainerOrderingAndDeferral() throws Exception {
        Fixture f = new Fixture();
        byte[] pub = h(60).getBytes();
        String pubHex = hex(pub);
        Block l1 = slashingBlock(f.params, f.genesis, pub, 15L, h(61).getBytes());
        Block l2 = slashingBlock(f.params, f.genesis, pub, 16L, h(62).getBytes());
        // Same evidence identity on both containers.
        Sha256Hash evidence = StakeService.evidenceHashOfBlock(l1, f.store);
        assertNotNull(evidence);
        setActionFact(f, l1, actionFact('L', pub));
        setActionFact(f, l2, actionFact('L', pub));
        // Header chainlength orders l1 (20) before l2 (30), so l1 is canonical.
        f.putBlock(l1, 20L, -1L, true);
        f.putBlock(l2, 30L, -1L, true);
        Block c = f.beacon(f.genesis, f.genesis, 100L, 800L,
                List.of(l1.getHash(), l2.getHash()));
        f.recordConfirmed(c, List.of(l1, l2));
        String evHex = evidence.toString();
        String off = h(63).toString();
        List<Row> rows = List.of(
                posRow("posslash_ev", "a_" + evHex, l1.getHash().getBytes()),
                posRow("posslash_ev", "a_" + evHex, l2.getHash().getBytes()),
                posRow("posslash_ev", "a_b_" + c.getHash() + "_" + evHex, l1.getHash().getBytes()),
                posRow("posslash_ev", "a_b_" + off + "_" + evHex, l1.getHash().getBytes()),
                posRow("posslash_ev", "c_" + evHex + "_" + l1.getHash(), l1.getHash().getBytes()),
                posRow("posslash_ev", "c_" + evHex + "_" + l2.getHash(), l2.getHash().getBytes()),
                posRow("posslash_ev", "v_" + pubHex + "_" + l1.getHash(), l1.getHash().getBytes()),
                posRow("posslash_ev", "v_" + pubHex + "_" + l2.getHash(), l2.getHash().getBytes()),
                posRow("posslash_ev", "a_" + evHex, h(64).getBytes()));
        SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
        List<StateTree.Leaf> stake = r.moduleLeaves().get("stake");
        assertTrue(hasLeaf(stake, posLeaf("posslash_ev", "a_" + evHex,
                l1.getHash().getBytes())), "canonical evidence container accepted; deferred="
                + r.deferred());
        assertFalse(hasLeaf(stake, posLeaf("posslash_ev", "a_" + evHex,
                l2.getHash().getBytes())), "superseded evidence container excluded");
        assertTrue(hasLeaf(stake, posLeaf("posslash_ev",
                "a_b_" + c.getHash() + "_" + evHex, l1.getHash().getBytes())));
        assertFalse(hasLeaf(stake, posLeaf("posslash_ev",
                "a_b_" + off + "_" + evHex, l1.getHash().getBytes())));
        assertTrue(hasLeaf(stake, posLeaf("posslash_ev",
                "c_" + evHex + "_" + l1.getHash(), l1.getHash().getBytes())));
        assertFalse(hasLeaf(stake, posLeaf("posslash_ev",
                "c_" + evHex + "_" + l2.getHash(), l2.getHash().getBytes())));
        assertTrue(hasLeaf(stake, posLeaf("posslash_ev",
                "v_" + pubHex + "_" + l1.getHash(), l1.getHash().getBytes())));
        assertFalse(hasLeaf(stake, posLeaf("posslash_ev",
                "v_" + pubHex + "_" + l2.getHash(), l2.getHash().getBytes())));
        assertFalse(hasLeaf(stake, posLeaf("posslash_ev", "a_" + evHex,
                h(64).getBytes())));

        // Missing slashing body -> incomplete canonical evidence scan defers.
        Fixture g = new Fixture();
        Block gl = slashingBlock(g.params, g.genesis, pub, 15L, h(61).getBytes());
        setActionFact(g, gl, actionFact('L', pub));
        g.putBlock(gl, 20L, -1L, true);
        Block gc = g.beacon(g.genesis, g.genesis, 100L, 800L, List.of(gl.getHash()));
        g.recordConfirmed(gc, List.of(gl));
        Sha256Hash gev = StakeService.evidenceHashOfBlock(gl, g.store);
        g.unreadable.add(gl.getHash());
        List<Row> deferRows = List.of(posRow("posslash_ev",
                "a_" + gev, gl.getHash().getBytes()));
        SnapshotStateCollector.Result dr = collector(g, deferRows).collect(gc.getHash());
        assertTrue(dr.deferred().stream().anyMatch(d -> d.contains("pos_state:posslash_ev")),
                dr.deferred().toString());
    }

    // ---------------------------------------------------------------
    // leak
    // ---------------------------------------------------------------

    @Test
    void leakCanonicalValuesRemainExplicitlyDeferredAndWindowStillApplies() throws Exception {
        Fixture f = new Fixture();
        Block c = f.beacon(f.genesis, f.genesis, 100L, 800L, List.of());
        Sha256Hash off = h(70);
        long inWindowEpoch = 12L; // E_chain=100/8=12
        long outWindowEpoch = inWindowEpoch - SnapshotConstants.W_EPOCH - 1L;
        String tx = h(71).toString();
        List<Row> rows = List.of(
                posRow("leak", "pending_" + inWindowEpoch, new byte[] {1}),
                posRow("leak", "owner_" + c.getHash(), Long.toString(inWindowEpoch).getBytes()),
                posRow("leak", "owner_" + off, Long.toString(inWindowEpoch).getBytes()),
                posRow("leak", "leakburn_" + c.getHash() + "_" + tx + "_0", new byte[] {1}),
                posRow("leak", "leakb_" + inWindowEpoch, c.getHash().getBytes()),
                posRow("leak", "leakb_" + outWindowEpoch, c.getHash().getBytes()),
                posRow("leak", "leakb_" + inWindowEpoch, off.getBytes()),
                posRow("leak", "applied_epoch_" + inWindowEpoch, new byte[] {1}));
        SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
        List<StateTree.Leaf> stake = r.moduleLeaves().get("stake");
        assertFalse(hasLeaf(stake, posLeaf("leak", "pending_" + inWindowEpoch, new byte[] {1})));
        assertFalse(hasLeaf(stake, posLeaf("leak", "owner_" + c.getHash(),
                Long.toString(inWindowEpoch).getBytes())));
        assertFalse(hasLeaf(stake, posLeaf("leak", "leakburn_" + c.getHash() + "_" + tx + "_0",
                new byte[] {1})));
        String def = String.join("\n", r.deferred());
        assertTrue(def.contains("pos_state:leak:canonical-leak-processing-result-unavailable"),
                def);
        // off-ancestry boundary / out-of-window rows are excluded, no extra row-specific defer
        assertFalse(hasLeaf(stake, posLeaf("leak", "leakb_" + inWindowEpoch, off.getBytes())));
        assertFalse(hasLeaf(stake, posLeaf("leak", "leakb_" + outWindowEpoch,
                c.getHash().getBytes())));
    }

    @Test
    void leakBlockKeyedBoundaryChecksExcludeWrongOrFutureBoundaryAndDeferProcessingResult()
            throws Exception {
        Fixture f = new Fixture();
        Block b0 = f.beacon(f.genesis, f.genesis, 10L, 80L, List.of());
        f.recordConfirmed(b0, List.of());
        Block b1 = f.beacon(b0, b0, 20L, 160L, List.of());
        f.recordConfirmed(b1, List.of());
        Block b2 = f.beacon(b1, b1, 30L, 240L, List.of());
        f.recordConfirmed(b2, List.of());
        Block c = f.beacon(b2, b2, 100L, 800L, List.of());
        f.recordConfirmed(c, List.of());
        String tx = h(125).toString();

        // Canonical boundary beacon and owner alias are exact at C; pending is
        // excluded and the malformed leakburn row still defers replay.
        List<Row> canonicalRows = List.of(
                posRow("leak", "pending_1", new byte[] {1}),
                posRow("leak", "leakb_1", b0.getHash().getBytes()),
                posRow("leak", "owner_" + b0.getHash(), "1".getBytes(StandardCharsets.UTF_8)),
                posRow("leak", "leakburn_" + b0.getHash() + "_" + tx + "_0", new byte[] {1}));
        SnapshotStateCollector.Result canonical = collector(f, canonicalRows).collect(c.getHash());
        List<StateTree.Leaf> stake = canonical.moduleLeaves().get("stake");
        assertFalse(hasLeaf(stake, posLeaf("leak", "pending_1", new byte[] {1})));
        assertFalse(hasLeaf(stake, posLeaf("leak", "leakb_1", b0.getHash().getBytes())),
                "a healthy epoch has no leakb_ processing row at C");
        assertTrue(hasLeaf(stake, posLeaf("leak", "owner_" + b0.getHash(),
                        "1".getBytes(StandardCharsets.UTF_8))),
                "canonical owner alias is exact at C; deferred="
                        + canonical.deferred());
        assertTrue(String.join("\n", canonical.deferred())
                        .contains("canonical-leak-processing-result-unavailable"),
                canonical.deferred().toString());

        // Wrong boundary for the epoch is excluded deterministically.
        SnapshotStateCollector.Result wrongOwner = collector(f,
                List.of(posRow("leak", "owner_" + b1.getHash(),
                        "1".getBytes(StandardCharsets.UTF_8)))).collect(c.getHash());
        assertFalse(hasLeaf(wrongOwner.moduleLeaves().get("stake"),
                posLeaf("leak", "owner_" + b1.getHash(),
                        "1".getBytes(StandardCharsets.UTF_8))));
        assertTrue(wrongOwner.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:leak")),
                wrongOwner.deferred().toString());

        SnapshotStateCollector.Result wrongLeakb = collector(f,
                List.of(posRow("leak", "leakb_1", b1.getHash().getBytes())))
                .collect(c.getHash());
        assertFalse(hasLeaf(wrongLeakb.moduleLeaves().get("stake"),
                posLeaf("leak", "leakb_1", b1.getHash().getBytes())));
        assertTrue(wrongLeakb.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:leak")),
                wrongLeakb.deferred().toString());

        // Epoch 2's canonical boundary is b1; the matched boundary beacon is
        // included deterministically without any leak-processing defer.
        SnapshotStateCollector.Result matched = collector(f,
                List.of(posRow("leak", "leakb_2", b1.getHash().getBytes())))
                .collect(c.getHash());
        assertFalse(hasLeaf(matched.moduleLeaves().get("stake"),
                posLeaf("leak", "leakb_2", b1.getHash().getBytes())));
        assertTrue(matched.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:leak")),
                matched.deferred().toString());

        // Epoch 12 has not crossed its (12+1)*8=104 boundary at C.cl=100, so no
        // canonical processing result can exist at C.
        SnapshotStateCollector.Result future = collector(f, List.of(
                        posRow("leak", "leakb_12", b2.getHash().getBytes()),
                        posRow("leak", "owner_" + b2.getHash(),
                                "12".getBytes(StandardCharsets.UTF_8))))
                .collect(c.getHash());
        assertFalse(hasLeaf(future.moduleLeaves().get("stake"),
                posLeaf("leak", "leakb_12", b2.getHash().getBytes())));
        assertFalse(hasLeaf(future.moduleLeaves().get("stake"),
                posLeaf("leak", "owner_" + b2.getHash(),
                        "12".getBytes(StandardCharsets.UTF_8))));
        assertTrue(future.deferred().stream().noneMatch(d -> d.contains("pos_state:leak")),
                future.deferred().toString());
    }

    @Test
    void leakExactValueShapesAndBurnPositionsAreDeterministic() throws Exception {
        Fixture f = new Fixture();
        Block b0 = f.beacon(f.genesis, f.genesis, 10L, 80L, List.of());
        f.recordConfirmed(b0, List.of());
        Block c = f.beacon(b0, b0, 100L, 800L, List.of());
        f.recordConfirmed(c, List.of());
        String pub = hex(h(160).getBytes());
        String blockHash = b0.getHash().toString();

        // Epoch 12's boundary (104) is not crossed at C.cl=100: epoch-keyed
        // rows are deterministically absent, not deferred.
        SnapshotStateCollector.Result future = collector(f, List.of(
                posRow("leak", "applied_epoch_12", new byte[] {1}),
                posRow("leak", "cover_12", new byte[] {1}),
                posRow("leak", "delta_12_" + pub,
                        "v2:100:50:50".getBytes(StandardCharsets.UTF_8))))
                .collect(c.getHash());
        assertTrue(future.deferred().stream().noneMatch(d -> d.contains("pos_state:leak")),
                future.deferred().toString());
        assertFalse(hasLeaf(future.moduleLeaves().get("stake"),
                posLeaf("leak", "applied_epoch_12", new byte[] {1})));

        // Malformed marker / delta values fail closed on a crossed epoch.
        assertThrows(SnapshotStateCollector.FailClosedException.class, () ->
                collector(f, List.of(posRow("leak", "cover_1", new byte[] {2})))
                        .collect(c.getHash()));
        assertThrows(SnapshotStateCollector.FailClosedException.class, () ->
                collector(f, List.of(posRow("leak", "delta_1_" + pub,
                        "not-a-record".getBytes(StandardCharsets.UTF_8))))
                        .collect(c.getHash()));
        assertThrows(SnapshotStateCollector.FailClosedException.class, () ->
                collector(f, List.of(posRow("leak", "base_1_" + blockHash,
                        "zz=100;".getBytes(StandardCharsets.UTF_8))))
                        .collect(c.getHash()));

        // leakburn_ value position above C is a future burn (excluded).
        String burnKey = "leakburn_" + blockHash + "_" + h(161) + "_0";
        byte[] futureBurn = (pub + "|100|120").getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result burnFuture = collector(f,
                List.of(posRow("leak", burnKey, futureBurn))).collect(c.getHash());
        assertFalse(hasLeaf(burnFuture.moduleLeaves().get("stake"),
                posLeaf("leak", burnKey, futureBurn)));
        assertTrue(burnFuture.deferred().stream().noneMatch(d -> d.contains("pos_state:leak")),
                burnFuture.deferred().toString());

        // A burn position below the canonical boundary chainlength is excluded
        // (b0 is the canonical boundary at chainlength 10).
        byte[] pastBurn = (pub + "|100|5").getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result burnPast = collector(f,
                List.of(posRow("leak", burnKey, pastBurn))).collect(c.getHash());
        assertFalse(hasLeaf(burnPast.moduleLeaves().get("stake"),
                posLeaf("leak", burnKey, pastBurn)));
        assertTrue(burnPast.deferred().stream().noneMatch(d -> d.contains("pos_state:leak")),
                burnPast.deferred().toString());
    }

    @Test
    void leakCanonicalKeyShapesAreValidatedAndValueReplayRemainsDeferred() throws Exception {
        Fixture f = new Fixture();
        Block b0 = f.beacon(f.genesis, f.genesis, 10L, 80L, List.of());
        f.recordConfirmed(b0, List.of());
        Block b1 = f.beacon(b0, b0, 20L, 160L, List.of());
        f.recordConfirmed(b1, List.of());
        Block b2 = f.beacon(b1, b1, 30L, 240L, List.of());
        f.recordConfirmed(b2, List.of());
        Block c = f.beacon(b2, b2, 100L, 800L, List.of());
        f.recordConfirmed(c, List.of());
        String pub = hex(h(162).getBytes());
        String blockHash = b0.getHash().toString();
        List<Row> rows = List.of(
                posRow("leak", "owner_" + blockHash,
                        "1".getBytes(StandardCharsets.UTF_8)),
                posRow("leak", "leakb_1", b0.getHash().getBytes()),
                posRow("leak", "applied_epoch_1", new byte[] {1}),
                posRow("leak", "cover_1", new byte[] {1}),
                posRow("leak", "delta_1_" + pub,
                        "v2:100:50:50".getBytes(StandardCharsets.UTF_8)),
                posRow("leak", "done_1_" + pub, new byte[] {1}),
                posRow("leak", "revert_1_" + pub,
                        "50".getBytes(StandardCharsets.UTF_8)),
                posRow("leak", "brevert_1_" + pub, new byte[] {1}),
                posRow("leak", "base_1_" + blockHash,
                        (pub + "=100;").getBytes(StandardCharsets.UTF_8)),
                posRow("leak", "baseupto_1_" + blockHash,
                        "-1".getBytes(StandardCharsets.UTF_8)),
                posRow("leak", "fstate_1_-",
                        (blockHash + ":false:false:0").getBytes(StandardCharsets.UTF_8)));
        SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
        List<StateTree.Leaf> stake = r.moduleLeaves().get("stake");
        // Epoch 1 is scheduled on the chain and its finality is healthy: the
        // applied/cover markers and owner alias are exact and included, while
        // leak-only rows are deterministically absent.
        assertFalse(hasLeaf(stake, posLeaf("leak", "leakb_1", b0.getHash().getBytes())));
        assertTrue(hasLeaf(stake, posLeaf("leak", "owner_" + blockHash,
                "1".getBytes(StandardCharsets.UTF_8))));
        assertTrue(hasLeaf(stake, posLeaf("leak", "applied_epoch_1", new byte[] {1})));
        assertTrue(hasLeaf(stake, posLeaf("leak", "cover_1", new byte[] {1})));
        // Fstate with a non-canonical freeze alias is excluded.
        assertFalse(hasLeaf(stake, posLeaf("leak", "fstate_1_-",
                (blockHash + ":false:false:0").getBytes(StandardCharsets.UTF_8))));
        for (Row row : rows) {
            String key = (String) row.keyValues.get(1);
            if (key.equals("leakb_1") || key.equals("applied_epoch_1")
                    || key.equals("cover_1") || key.startsWith("owner_")
                    || key.startsWith("fstate_")) {
                continue;
            }
            byte[] value = (byte[]) row.includedValues.get(0);
            assertFalse(hasLeaf(stake, posLeaf("leak", key, value)),
                    "non-canonical leak epoch value excluded for " + key);
        }
        assertTrue(r.deferred().stream().noneMatch(d -> d.contains("pos_state:leak")),
                r.deferred().toString());
    }

    @Test
    void leakFstateFreezeAndTargetBindingEnforcedAndReplayDeferred() throws Exception {
        Fixture f = new Fixture();
        Block b0 = f.beacon(f.genesis, f.genesis, 10L, 80L, List.of());
        f.recordConfirmed(b0, List.of());
        Block b1 = f.beacon(b0, b0, 20L, 160L, List.of());
        f.recordConfirmed(b1, List.of());
        Block b2 = f.beacon(b1, b1, 30L, 240L, List.of());
        f.recordConfirmed(b2, List.of());
        Block c = f.beacon(b2, b2, 100L, 800L, List.of());
        f.recordConfirmed(c, List.of());

        // Epoch 2 freeze is canonical boundary(2)=b1; value hash is the epoch
        // target boundary(1)=b0.
        String validKey = "fstate_2_" + b1.getHash();
        byte[] validValue = (b0.getHash() + ":false:false:0")
                .getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result valid = collector(f,
                List.of(posRow("leak", validKey, validValue))).collect(c.getHash());
        assertTrue(hasLeaf(valid.moduleLeaves().get("stake"),
                posLeaf("leak", validKey, validValue)),
                "exact canonical fstate value included; deferred=" + valid.deferred());

        // Wrong freeze key (b0 instead of b1) is excluded.
        String wrongFreezeKey = "fstate_2_" + b0.getHash();
        SnapshotStateCollector.Result wrongFreeze = collector(f,
                List.of(posRow("leak", wrongFreezeKey, validValue))).collect(c.getHash());
        assertFalse(hasLeaf(wrongFreeze.moduleLeaves().get("stake"),
                posLeaf("leak", wrongFreezeKey, validValue)));
        assertTrue(wrongFreeze.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:leak")),
                wrongFreeze.deferred().toString());

        // Wrong target boundary hash in the value is excluded.
        byte[] wrongHashValue = (b2.getHash() + ":false:false:1")
                .getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result wrongHash = collector(f,
                List.of(posRow("leak", validKey, wrongHashValue))).collect(c.getHash());
        assertFalse(hasLeaf(wrongHash.moduleLeaves().get("stake"),
                posLeaf("leak", validKey, wrongHashValue)));
        assertTrue(wrongHash.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:leak")),
                wrongHash.deferred().toString());

        // Wrong FFG flag invariant (finalized without justified) is excluded.
        byte[] badFlags = (b0.getHash() + ":false:true:2")
                .getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result badFlagsR = collector(f,
                List.of(posRow("leak", validKey, badFlags))).collect(c.getHash());
        assertFalse(hasLeaf(badFlagsR.moduleLeaves().get("stake"),
                posLeaf("leak", validKey, badFlags)));
        assertTrue(badFlagsR.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:leak")),
                badFlagsR.deferred().toString());

        // Valid finalized flags still defer the full justification replay.
        byte[] finalizedValue = (b0.getHash() + ":true:true:2")
                .getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result finalized = collector(f,
                List.of(posRow("leak", validKey, finalizedValue))).collect(c.getHash());
        assertFalse(hasLeaf(finalized.moduleLeaves().get("stake"),
                posLeaf("leak", validKey, finalizedValue)));
        assertTrue(finalized.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:leak")),
                finalized.deferred().toString());
    }

    @Test
    void leakBurnValueBindsOriginalStakeOutputAndCanonicalBoundaryPosition() throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 10L);
        f.putBlock(stake, 5L, -1L, true);
        Block b0 = f.beacon(f.genesis, f.genesis, 10L, 80L, List.of(stake.getHash()));
        f.recordConfirmed(b0, List.of(stake));
        Block c = f.beacon(b0, b0, 100L, 800L, List.of());
        f.recordConfirmed(c, List.of());
        String txHash = stake.getTransactions().get(0).getHash().toString();
        String key = "leakburn_" + stake.getHash() + "_" + txHash + "_0";
        long boundary = 10L; // canonical boundary of epoch 1 is b0 at chainlength 10

        byte[] good = (pubHex + "|" + StakeService.MIN_STAKE + "|" + boundary)
                .getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result goodR = collector(f,
                List.of(posRow("leak", key, good))).collect(c.getHash());
        assertFalse(hasLeaf(goodR.moduleLeaves().get("stake"),
                posLeaf("leak", key, good)));
        assertTrue(goodR.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:leak")),
                "epoch 1 was never scheduled on this sparse chain, so the burn "
                        + "is deterministically absent: " + goodR.deferred());

        // Wrong pubkey / amount / position are provably non-canonical.
        String wrongPub = hex(h(166).getBytes());
        List<byte[]> badValues = List.of(
                (wrongPub + "|" + StakeService.MIN_STAKE + "|" + boundary)
                        .getBytes(StandardCharsets.UTF_8),
                (pubHex + "|111|" + boundary).getBytes(StandardCharsets.UTF_8),
                (pubHex + "|" + StakeService.MIN_STAKE + "|9")
                        .getBytes(StandardCharsets.UTF_8));
        for (byte[] bad : badValues) {
            SnapshotStateCollector.Result badR = collector(f,
                    List.of(posRow("leak", key, bad))).collect(c.getHash());
            assertFalse(hasLeaf(badR.moduleLeaves().get("stake"),
                    posLeaf("leak", key, bad)));
            assertTrue(badR.deferred().stream()
                            .noneMatch(d -> d.contains("pos_state:leak")),
                    badR.deferred().toString());
        }

        // Missing bond fact and body defers rather than fabricating.
        Fixture missing = new Fixture();
        PQKey v2 = PQKey.createNew();
        Block stake2 = BranchFactTestSupport.stakeBlock(missing.params, missing.genesis, v2,
                StakeService.MIN_STAKE, 10L);
        missing.putBlock(stake2, 5L, -1L, true);
        Block mb0 = missing.beacon(missing.genesis, missing.genesis, 10L, 80L,
                List.of(stake2.getHash()));
        missing.recordConfirmed(mb0, List.of(stake2));
        Block mc = missing.beacon(mb0, mb0, 100L, 800L, List.of());
        missing.recordConfirmed(mc, List.of());
        missing.pos.keySet().removeIf(k -> k.startsWith("brfact/a_"));
        missing.unreadable.add(stake2.getHash());
        String tx2 = stake2.getTransactions().get(0).getHash().toString();
        String key2 = "leakburn_" + stake2.getHash() + "_" + tx2 + "_0";
        byte[] val2 = (hex(v2.getPubKey()) + "|" + StakeService.MIN_STAKE + "|10")
                .getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result missingR = collector(missing,
                List.of(posRow("leak", key2, val2))).collect(mc.getHash());
        assertFalse(hasLeaf(missingR.moduleLeaves().get("stake"),
                posLeaf("leak", key2, val2)));
        assertTrue(missingR.deferred().stream()
                        .anyMatch(d -> d.contains("pos_state:leak")),
                missingR.deferred().toString());
    }

    // ---------------------------------------------------------------
    // slashout / slashprogress
    // ---------------------------------------------------------------

    @Test
    void leakExactOutcomeReplaysDeltaMarkersAndLeakBurn() throws Exception {
        long slots = 32L;
        Fixture f = new Fixture(params(slots));
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        BigInteger stakeAmount = StakeService.MIN_STAKE;
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                stakeAmount, 50L);
        f.putBlock(stake, 50L, -1L, true);
        Block b0 = f.beacon(f.genesis, f.genesis, 192L, 192L * slots,
                List.of(stake.getHash()));
        f.recordConfirmed(b0, List.of(stake));
        Block c = f.beacon(b0, b0, 224L, 224L * slots, List.of());
        f.recordConfirmed(c, List.of());
        Sha256Hash stakeTxHash = stake.getTransactions().get(0).getHash();
        StakeRecord active = new StakeRecord(pub, stakeAmount, null);
        active.setBlockHash(stake.getHash());
        active.setTxHash(stakeTxHash);
        active.setActivatedEpoch(0);
        f.activeStakes.add(active);
        f.bonds.put(pubHex, List.of(new StakeBond(stake.getHash(), stakeTxHash, 0, pub,
                stakeAmount, 0L)));

        // Epoch 5 is scheduled by b0 (chain epoch 6), its canonical boundary is
        // b0 at chainlength 192, and delay 5 (threshold 4 at 32 slots) makes
        // the quadratic leak active.
        BigInteger nominal = InactivityLeakMath.delta(stakeAmount, 5L, slots);
        assertTrue(nominal.signum() > 0, "expected a positive nominal delta");
        CasperService.CanonicalLeakOutcome canonicalOutcome =
                CasperService.canonicalLeakOutcome(5L, b0, f.store, f.params);
        assertTrue(canonicalOutcome.available(), canonicalOutcome.deferReason());
        CasperService.CanonicalLeakDelta canonicalDelta =
                canonicalOutcome.deltas().get(pubHex);
        assertNotNull(canonicalDelta, "canonical leak delta must derive");
        assertTrue(canonicalDelta.valueReal(), "bond-backed leak is value-real");
        assertTrue(canonicalDelta.applied().compareTo(nominal) <= 0);
        byte[] deltaValue = canonicalDelta.recordValue().getBytes(StandardCharsets.UTF_8);
        String deltaKey = "delta_5_" + pubHex;
        String doneKey = "done_5_" + pubHex;
        String fstateKey = "fstate_5_" + b0.getHash();
        byte[] fstateValue = (f.genesis.getHash() + ":false:false:0")
                .getBytes(StandardCharsets.UTF_8);
        String burnKey = "leakburn_" + stake.getHash() + "_"
                + stakeTxHash + "_0";
        byte[] burnValue = (pubHex + "|" + stakeAmount + "|192")
                .getBytes(StandardCharsets.UTF_8);

        List<Row> rows = List.of(
                posRow("leak", "applied_epoch_5", new byte[] {1}),
                posRow("leak", "cover_5", new byte[] {1}),
                posRow("leak", "leakb_5", b0.getHash().getBytes()),
                posRow("leak", deltaKey, deltaValue),
                posRow("leak", doneKey, new byte[] {1}),
                posRow("leak", fstateKey, fstateValue),
                posRow("leak", burnKey, burnValue),
                // Canonical completed processing deletes basis and revert rows.
                posRow("leak", "base_5_" + b0.getHash(),
                        (pubHex + "=" + stakeAmount + ";").getBytes(StandardCharsets.UTF_8)),
                posRow("leak", "baseupto_5_" + b0.getHash(),
                        "-1".getBytes(StandardCharsets.UTF_8)),
                posRow("leak", "revert_5_" + pubHex,
                        nominal.toString().getBytes(StandardCharsets.UTF_8)),
                posRow("leak", "brevert_5_" + pubHex, new byte[] {1}));
        SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
        List<StateTree.Leaf> stakeLeaves = r.moduleLeaves().get("stake");
        for (String key : List.of("applied_epoch_5", "cover_5", "leakb_5", deltaKey,
                doneKey, fstateKey, burnKey)) {
            byte[] value = rows.stream().filter(row -> key.equals(row.keyValues.get(1)))
                    .map(row -> (byte[]) row.includedValues.get(0)).findFirst().orElseThrow();
            assertTrue(hasLeaf(stakeLeaves, posLeaf("leak", key, value)),
                    "canonical leak row accepted: " + key + "; deferred=" + r.deferred());
        }
        for (String key : List.of("base_5_" + b0.getHash(),
                "baseupto_5_" + b0.getHash(), "revert_5_" + pubHex,
                "brevert_5_" + pubHex)) {
            byte[] value = rows.stream().filter(row -> key.equals(row.keyValues.get(1)))
                    .map(row -> (byte[]) row.includedValues.get(0)).findFirst().orElseThrow();
            assertFalse(hasLeaf(stakeLeaves, posLeaf("leak", key, value)),
                    "settled canonical leak state must exclude " + key);
        }
        assertTrue(r.deferred().stream().noneMatch(d -> d.contains("pos_state:leak")),
                r.deferred().toString());

        // Exact delta replay: wrong basis, wrong applied/reduced, over-mint and
        // a modified burned-bond amount are all excluded.
        String[] recParts = canonicalDelta.recordValue().split(":", -1);
        List<String> badRecords = new ArrayList<>();
        for (int field : new int[] {1, 2, 3, 6}) {
            String[] copy = recParts.clone();
            copy[field] = new BigInteger(copy[field]).add(BigInteger.ONE).toString();
            badRecords.add(String.join(":", copy));
        }
        String[] burnParts = recParts[13].split("\\|", -1);
        burnParts[3] = new BigInteger(burnParts[3]).subtract(BigInteger.ONE).toString();
        String[] burnCopy = recParts.clone();
        burnCopy[13] = String.join("|", burnParts);
        badRecords.add(String.join(":", burnCopy));
        List<byte[]> badDeltas = new ArrayList<>();
        for (String bad : badRecords) {
            badDeltas.add(bad.getBytes(StandardCharsets.UTF_8));
        }
        badDeltas.add(("v2:" + stakeAmount + ":" + canonicalDelta.reduced() + ":" + nominal)
                .getBytes(StandardCharsets.UTF_8));
        for (byte[] bad : badDeltas) {
            SnapshotStateCollector.Result br = collector(f,
                    List.of(posRow("leak", deltaKey, bad))).collect(c.getHash());
            assertFalse(hasLeaf(br.moduleLeaves().get("stake"),
                    posLeaf("leak", deltaKey, bad)),
                    "non-canonical delta excluded: " + new String(bad, StandardCharsets.UTF_8));
            assertTrue(br.deferred().stream().noneMatch(d -> d.contains("pos_state:leak")),
                    br.deferred().toString());
        }

        // A later-epoch fabricated burn is not part of this epoch's canonical
        // burn set, even if the outpoint exists.
        String extraBurnKey = "leakburn_" + stake.getHash() + "_" + stakeTxHash + "_1";
        byte[] extraBurnVal = (pubHex + "|" + stakeAmount + "|192")
                .getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result extraBurn = collector(f,
                List.of(posRow("leak", extraBurnKey, extraBurnVal))).collect(c.getHash());
        assertFalse(hasLeaf(extraBurn.moduleLeaves().get("stake"),
                posLeaf("leak", extraBurnKey, extraBurnVal)));

        // A leakburn not at the canonical leak boundary is excluded.
        byte[] wrongPosBurn = (pubHex + "|" + stakeAmount + "|160")
                .getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result badBurn = collector(f,
                List.of(posRow("leak", burnKey, wrongPosBurn))).collect(c.getHash());
        assertFalse(hasLeaf(badBurn.moduleLeaves().get("stake"),
                posLeaf("leak", burnKey, wrongPosBurn)));
        // A bond that is not the canonical pubkey is excluded before outcome.
        byte[] wrongPubBurn = (hex(PQKey.createNew().getPubKey()) + "|" + stakeAmount + "|192")
                .getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result wrongPub = collector(f,
                List.of(posRow("leak", burnKey, wrongPubBurn))).collect(c.getHash());
        assertFalse(hasLeaf(wrongPub.moduleLeaves().get("stake"),
                posLeaf("leak", burnKey, wrongPubBurn)));

        // With the boundary block body unavailable the exact outcome defers.
        f.unreadable.add(b0.getHash());
        SnapshotStateCollector.Result deferredBurn = collector(f,
                List.of(posRow("leak", burnKey, burnValue))).collect(c.getHash());
        assertFalse(hasLeaf(deferredBurn.moduleLeaves().get("stake"),
                posLeaf("leak", burnKey, burnValue)));
        assertTrue(deferredBurn.deferred().stream()
                        .anyMatch(d -> d.contains("pos_state:leak")),
                deferredBurn.deferred().toString());
    }

    private static String slashOutcomeValue(String status, String pubkeyHex,
            String generationHex, long amount, String credsHex, long activated,
            long stakeWithdrawable, boolean exiting, boolean slashed, String stakeTxHex,
            long seized, long penalty, boolean minted, long position, long withdrawable,
            String mintTxHex, String slashHex) {
        BigInteger s = BigInteger.valueOf(seized);
        BigInteger p = BigInteger.valueOf(penalty);
        String refund = s.subtract(p).max(BigInteger.ZERO).toString();
        String reporter = p.divide(BigInteger.valueOf(
                StakeService.WHISTLEBLOWER_REWARD_DIVISOR)).toString();
        return String.join("|", status, pubkeyHex, generationHex, Long.toString(amount),
                credsHex, Long.toString(activated), Long.toString(stakeWithdrawable),
                Boolean.toString(exiting), Boolean.toString(slashed), stakeTxHex,
                Long.toString(seized), Long.toString(penalty), Boolean.toString(minted),
                Long.toString(position), Long.toString(position), Long.toString(withdrawable),
                refund, reporter, mintTxHex, slashHex);
    }

    private static String slashOutcomeValue(byte[] pubkey, Sha256Hash mint, Sha256Hash slashing) {
        return slashOutcomeValue("applied", hex(pubkey), "-", 100L, "-", 0L, -1L,
                false, true, "-", 100L, 10L, true, 99L,
                99L / SLOTS + StakeService.withdrawalDelayEpochs(SLOTS),
                mint.toString(), slashing.toString());
    }

    private static String legacySlashOutcomeValue(byte[] pubkey, Sha256Hash mint,
            Sha256Hash slashing) {
        return slashOutcomeValue("applied", hex(pubkey), "-", 100L, "-", 0L, -1L,
                false, true, "-", 100L, 10L, true, -1L, -1L,
                mint.toString(), slashing.toString());
    }

    @Test
    void slashOutcomeValueMustBindKeySlashBlockAndProgressShapeIsChecked() throws Exception {
        Fixture f = new Fixture();
        byte[] pub = h(130).getBytes();
        Block slash = slashingBlock(f.params, f.genesis, pub, 15L, h(131).getBytes());
        setActionFact(f, slash, actionFact('L', pub));
        f.putBlock(slash, 20L, -1L, true);
        Block c = f.beacon(f.genesis, f.genesis, 100L, 800L, List.of(slash.getHash()));
        f.recordConfirmed(c, List.of(slash));
        Sha256Hash mint = h(132);
        String goodKey = c.getHash() + "|" + slash.getHash();
        String legacyKey = slash.getHash().toString();
        String goodValue = slashOutcomeValue(pub, mint, slash.getHash());
        String legacyValue = legacySlashOutcomeValue(pub, mint, slash.getHash());
        String wrongValue = slashOutcomeValue(pub, mint, h(133));
        List<Row> rows = List.of(
                posRow("slashout", goodKey, goodValue.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", legacyKey, legacyValue.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", goodKey, wrongValue.getBytes(StandardCharsets.UTF_8)),
                posRow("slashprogress", goodKey, "100|10|true".getBytes(
                        StandardCharsets.UTF_8)));
        SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
        List<StateTree.Leaf> stake = r.moduleLeaves().get("stake");
        assertFalse(hasLeaf(stake, posLeaf("slashout", goodKey,
                goodValue.getBytes(StandardCharsets.UTF_8))));
        assertTrue(String.join("\n", r.deferred())
                        .contains("pos_state:slashout:slashout-outcome:"),
                "missing canonical stake input defers exact seized/penalty: "
                        + r.deferred());
        assertFalse(hasLeaf(stake, posLeaf("slashout", legacyKey,
                legacyValue.getBytes(StandardCharsets.UTF_8))));
        assertFalse(hasLeaf(stake, posLeaf("slashout", goodKey,
                        wrongValue.getBytes(StandardCharsets.UTF_8))),
                "value naming another slashing block is excluded");
        assertFalse(hasLeaf(stake, posLeaf("slashprogress", goodKey,
                "100|10|true".getBytes(StandardCharsets.UTF_8))));
        assertTrue(String.join("\n", r.deferred())
                        .contains("pos_state:slashprogress:slashprogress-outcome:"),
                "missing canonical stake input also defers slashprogress: "
                        + r.deferred());
    }

    @Test
    void slashoutCanonicalChecksExcludeWrongAnchorAndSupersededAppliedOutcome()
            throws Exception {
        Fixture f = new Fixture();
        byte[] pub = h(170).getBytes();
        Block l1 = slashingBlock(f.params, f.genesis, pub, 15L, h(171).getBytes());
        Block l2 = slashingBlock(f.params, f.genesis, pub, 16L, h(171).getBytes());
        setActionFact(f, l1, actionFact('L', pub));
        setActionFact(f, l2, actionFact('L', pub));
        f.putBlock(l1, 15L, -1L, true);
        f.putBlock(l2, 18L, -1L, true);
        Block other = f.beacon(f.genesis, f.genesis, 50L, 400L, List.of());
        Block c = f.beacon(other, other, 100L, 800L,
                List.of(l1.getHash(), l2.getHash()));
        f.recordConfirmed(c, List.of(l1, l2));
        Sha256Hash mint = h(172);
        String goodL1Key = c.getHash() + "|" + l1.getHash();
        String goodL2Key = c.getHash() + "|" + l2.getHash();
        String wrongAnchorKey = other.getHash() + "|" + l1.getHash();
        String legacyKey = l1.getHash().toString();
        String val1 = slashOutcomeValue(pub, mint, l1.getHash());
        String val2 = slashOutcomeValue(pub, mint, l2.getHash());
        String legacyVal = legacySlashOutcomeValue(pub, mint, l1.getHash());
        List<Row> rows = List.of(
                posRow("slashout", goodL1Key, val1.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", goodL2Key, val2.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", wrongAnchorKey, val1.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", legacyKey, legacyVal.getBytes(StandardCharsets.UTF_8)),
                posRow("slashprogress", goodL1Key,
                        "100|10|true".getBytes(StandardCharsets.UTF_8)),
                posRow("slashprogress", wrongAnchorKey,
                        "100|10|true".getBytes(StandardCharsets.UTF_8)));
        SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
        List<StateTree.Leaf> stake = r.moduleLeaves().get("stake");
        assertFalse(hasLeaf(stake, posLeaf("slashout", goodL1Key,
                val1.getBytes(StandardCharsets.UTF_8))));
        assertTrue(String.join("\n", r.deferred())
                        .contains("pos_state:slashout:slashout-outcome:"),
                "winning container defers when canonical stake is unavailable: "
                        + r.deferred());
        assertFalse(hasLeaf(stake, posLeaf("slashout", legacyKey,
                legacyVal.getBytes(StandardCharsets.UTF_8))));
        assertFalse(hasLeaf(stake, posLeaf("slashout", goodL2Key,
                        val2.getBytes(StandardCharsets.UTF_8))),
                "a superseded applied slashout container is a deterministic noop");
        assertFalse(hasLeaf(stake, posLeaf("slashout", wrongAnchorKey,
                        val1.getBytes(StandardCharsets.UTF_8))),
                "anchor not the fold's confirming beacon is excluded");
        assertFalse(hasLeaf(stake, posLeaf("slashprogress", goodL1Key,
                "100|10|true".getBytes(StandardCharsets.UTF_8))));
        assertTrue(String.join("\n", r.deferred())
                        .contains("pos_state:slashprogress:slashprogress-outcome:"),
                "winning slashprogress defers without canonical stake: "
                        + r.deferred());
        assertFalse(hasLeaf(stake, posLeaf("slashprogress", wrongAnchorKey,
                        "100|10|true".getBytes(StandardCharsets.UTF_8))),
                "slashprogress uses the same confirming-anchor binding");
    }

    @Test
    void slashoutFloorBaselineRowIsVerifiedAgainstFloorImage() throws Exception {
        Fixture f = new Fixture();
        byte[] pub = h(180).getBytes();
        Block slash = slashingBlock(f.params, f.genesis, pub, 15L, h(181).getBytes());
        setActionFact(f, slash, actionFact('L', pub));
        f.putBlock(slash, 4890L, -1L, true);
        Block floorBeacon = f.beacon(f.genesis, f.genesis, 4990L, 39_990L,
                List.of(slash.getHash()));
        f.recordConfirmed(floorBeacon, List.of(slash));
        Block c = f.beacon(floorBeacon, floorBeacon, 5000L, 40_000L, List.of());
        f.recordConfirmed(c, List.of());

        String key = slash.getHash().toString();
        long burn = 4890L;
        long withdrawable = burn / SLOTS + StakeService.withdrawalDelayEpochs(SLOTS);
        String val = slashOutcomeValue("applied", hex(pub), "-", 100L, "-", 0L, -1L,
                false, true, "-", 100L, 10L, true, burn, withdrawable,
                h(182).toString(), slash.getHash().toString());
        StateTree.Leaf slashLeaf = posLeaf("slashout", key,
                val.getBytes(StandardCharsets.UTF_8));
        installFloor(f, "stake", 4990L, 39_990L, floorBeacon, List.of(slashLeaf));

        SnapshotStateCollector.Result r = collector(f, List.of(posRow("slashout", key,
                        val.getBytes(StandardCharsets.UTF_8))))
                .collect(c.getHash());
        assertTrue(hasLeaf(r.moduleLeaves().get("stake"), slashLeaf),
                "floor baseline slashout leaf authenticated by the image; deferred="
                        + r.deferred());

        // Same floor key with a non-matching value cannot be proven: defer.
        String bad = slashOutcomeValue("applied", hex(pub), "-", 100L, "-", 0L, -1L,
                false, true, "-", 100L, 10L, true, burn, withdrawable,
                h(183).toString(), slash.getHash().toString());
        SnapshotStateCollector.Result badR = collector(f, List.of(posRow("slashout", key,
                        bad.getBytes(StandardCharsets.UTF_8))))
                .collect(c.getHash());
        assertFalse(hasLeaf(badR.moduleLeaves().get("stake"),
                posLeaf("slashout", key, bad.getBytes(StandardCharsets.UTF_8))));
        assertTrue(String.join("\n", badR.deferred())
                        .contains("owner-below-floor-value-mismatch"),
                badR.deferred().toString());
    }

    @Test
    void slashoutRichArithmeticAndPositionInvariantsExcludeNonCanonicalValues()
            throws Exception {
        Fixture f = new Fixture();
        byte[] pub = h(210).getBytes();
        Block slash = slashingBlock(f.params, f.genesis, pub, 15L, h(211).getBytes());
        setActionFact(f, slash, actionFact('L', pub));
        f.putBlock(slash, 20L, -1L, true);
        Block c = f.beacon(f.genesis, f.genesis, 100L, 800L, List.of(slash.getHash()));
        f.recordConfirmed(c, List.of(slash));
        Sha256Hash mint = h(212);
        String goodKey = c.getHash() + "|" + slash.getHash();
        String legacyKey = slash.getHash().toString();
        String good = slashOutcomeValue(pub, mint, slash.getHash());
        long w = 99L / SLOTS + StakeService.withdrawalDelayEpochs(SLOTS);

        String badRefund = good.replace("|90|0|", "|89|0|");
        String badReporter = good.replace("|90|0|", "|90|1|");
        String penaltyOverSeized = slashOutcomeValue("applied", hex(pub), "-", 100L, "-",
                0L, -1L, false, true, "-", 100L, 101L, true, 99L, w,
                mint.toString(), slash.getHash().toString());
        String badWithdrawable = slashOutcomeValue("applied", hex(pub), "-", 100L, "-",
                0L, -1L, false, true, "-", 100L, 10L, true, 99L, w - 1L,
                mint.toString(), slash.getHash().toString());
        String wrongAnchorPosition = slashOutcomeValue("applied", hex(pub), "-", 100L, "-",
                0L, -1L, false, true, "-", 100L, 10L, true, 98L,
                98L / SLOTS + StakeService.withdrawalDelayEpochs(SLOTS),
                mint.toString(), slash.getHash().toString());
        String mismatchedPositions = good.replace("|99|99|" + w + "|", "|99|98|" + w + "|");
        long legacyBadPosW = 50L / SLOTS + StakeService.withdrawalDelayEpochs(SLOTS);
        String legacyBadPosition = slashOutcomeValue("applied", hex(pub), "-", 100L, "-",
                0L, -1L, false, true, "-", 100L, 10L, true, 50L, legacyBadPosW,
                mint.toString(), slash.getHash().toString());

        List<Row> rows = List.of(
                posRow("slashout", goodKey, good.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", goodKey, badRefund.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", goodKey, badReporter.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", goodKey,
                        penaltyOverSeized.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", goodKey,
                        badWithdrawable.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", goodKey,
                        wrongAnchorPosition.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", goodKey,
                        mismatchedPositions.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", legacyKey,
                        legacyBadPosition.getBytes(StandardCharsets.UTF_8)));
        SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
        List<StateTree.Leaf> stake = r.moduleLeaves().get("stake");
        assertFalse(hasLeaf(stake, posLeaf("slashout", goodKey,
                good.getBytes(StandardCharsets.UTF_8))));
        for (String bad : List.of(badRefund, badReporter, penaltyOverSeized, badWithdrawable,
                wrongAnchorPosition, mismatchedPositions)) {
            assertFalse(hasLeaf(stake, posLeaf("slashout", goodKey,
                    bad.getBytes(StandardCharsets.UTF_8))), "must exclude " + bad);
        }
        assertFalse(hasLeaf(stake, posLeaf("slashout", legacyKey,
                legacyBadPosition.getBytes(StandardCharsets.UTF_8))));
        assertTrue(String.join("\n", r.deferred())
                        .contains("pos_state:slashout:slashout-outcome:"),
                "exact seized/penalty defers without canonical stake: " + r.deferred());

        // Slash progress arithmetic is fail-closed too.
        assertThrows(SnapshotStateCollector.FailClosedException.class, () ->
                collector(f, List.of(posRow("slashprogress", goodKey,
                        "5|10|true".getBytes(StandardCharsets.UTF_8))))
                        .collect(c.getHash()));
    }

    @Test
    void slashoutGenerationBindingUsesOnAncestryStakeFactAndDefersWhenUnavailable()
            throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        PQKey other = PQKey.createNew();
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 10L);
        Block otherStake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, other,
                StakeService.MIN_STAKE, 11L);
        f.putBlock(stake, 20L, -1L, true);
        f.putBlock(otherStake, 21L, -1L, true);
        Block b0 = f.beacon(f.genesis, f.genesis, 50L, 400L,
                List.of(stake.getHash(), otherStake.getHash()));
        f.recordConfirmed(b0, List.of(stake, otherStake));
        Block slash = slashingBlock(f.params, b0, pub, 15L, h(216).getBytes());
        setActionFact(f, slash, actionFact('L', pub));
        f.putBlock(slash, 60L, -1L, true);
        Block c = f.beacon(b0, b0, 100L, 800L, List.of(slash.getHash()));
        f.recordConfirmed(c, List.of(slash));
        Sha256Hash mint = h(217);
        String key = c.getHash() + "|" + slash.getHash();
        long w = 99L / SLOTS + StakeService.withdrawalDelayEpochs(SLOTS);

        StakeService.CanonicalSlashOutcome canonicalOutcome =
                StakeService.canonicalSlashOutcome(slash, pub, stake.getHash(),
                        c.getHash(), 99L, f.store, f.params);
        assertTrue(canonicalOutcome.available(),
                "canonical slash outcome must derive: " + canonicalOutcome.deferReason());
        long canonicalSeized = canonicalOutcome.seized().longValueExact();
        long canonicalPenalty = canonicalOutcome.penalty().longValueExact();
        String good = slashOutcomeValue("applied", hex(pub), stake.getHash().toString(),
                100L, "-", 0L, -1L, false, true, "-", canonicalSeized, canonicalPenalty,
                true, 99L, w,
                mint.toString(), slash.getHash().toString());
        String wrongPubkeyGen = slashOutcomeValue("applied", hex(pub),
                otherStake.getHash().toString(), 100L, "-", 0L, -1L, false, true, "-",
                100L, 10L, true, 99L, w, mint.toString(), slash.getHash().toString());
        String offAncestryGen = slashOutcomeValue("applied", hex(pub), h(218).toString(),
                100L, "-", 0L, -1L, false, true, "-", 100L, 10L, true, 99L, w,
                mint.toString(), slash.getHash().toString());
        String beaconGen = slashOutcomeValue("applied", hex(pub), b0.getHash().toString(),
                100L, "-", 0L, -1L, false, true, "-", 100L, 10L, true, 99L, w,
                mint.toString(), slash.getHash().toString());
        String badCreds = slashOutcomeValue("applied", hex(pub), stake.getHash().toString(),
                100L, "00", 0L, -1L, false, true, "-", 100L, 10L, true, 99L, w,
                mint.toString(), slash.getHash().toString());

        List<Row> rows = List.of(
                posRow("slashout", key, good.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", key, wrongPubkeyGen.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", key, offAncestryGen.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", key, beaconGen.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", key, badCreds.getBytes(StandardCharsets.UTF_8)));
        SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
        List<StateTree.Leaf> stakeLeaves = r.moduleLeaves().get("stake");
        assertTrue(hasLeaf(stakeLeaves, posLeaf("slashout", key,
                        good.getBytes(StandardCharsets.UTF_8))),
                "on-ancestry generation accepted; deferred=" + r.deferred());
        for (String bad : List.of(wrongPubkeyGen, offAncestryGen, beaconGen, badCreds)) {
            assertFalse(hasLeaf(stakeLeaves, posLeaf("slashout", key,
                    bad.getBytes(StandardCharsets.UTF_8))), "must exclude " + bad);
        }
        assertTrue(r.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:slashout")),
                r.deferred().toString());

        // Missing generation action fact and body defers.
        f.pos.keySet().removeIf(k -> k.startsWith("brfact/a_"
                + hex(stake.getHash().getBytes())));
        f.unreadable.add(stake.getHash());
        SnapshotStateCollector.Result deferred = collector(f,
                List.of(posRow("slashout", key, good.getBytes(StandardCharsets.UTF_8))))
                .collect(c.getHash());
        assertFalse(hasLeaf(deferred.moduleLeaves().get("stake"),
                posLeaf("slashout", key, good.getBytes(StandardCharsets.UTF_8))));
        assertTrue(deferred.deferred().stream()
                        .anyMatch(d -> d.contains("pos_state:slashout")),
                deferred.deferred().toString());
    }

    // ---------------------------------------------------------------
    // vault
    // ---------------------------------------------------------------

    @Test
    void slashoutExactSeizedAndPenaltyMustMatchCanonicalReplay() throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 10L);
        f.putBlock(stake, 20L, -1L, true);
        Block b0 = f.beacon(f.genesis, f.genesis, 50L, 400L, List.of(stake.getHash()));
        f.recordConfirmed(b0, List.of(stake));
        Block slash = slashingBlock(f.params, b0, pub, 15L, h(226).getBytes());
        setActionFact(f, slash, actionFact('L', pub));
        f.putBlock(slash, 60L, -1L, true);
        Block c = f.beacon(b0, b0, 100L, 800L, List.of(slash.getHash()));
        f.recordConfirmed(c, List.of(slash));
        Sha256Hash mint = h(227);
        String key = c.getHash() + "|" + slash.getHash();
        long w = 99L / SLOTS + StakeService.withdrawalDelayEpochs(SLOTS);
        StakeService.CanonicalSlashOutcome outcome =
                StakeService.canonicalSlashOutcome(slash, pub, stake.getHash(),
                        c.getHash(), 99L, f.store, f.params);
        assertTrue(outcome.available(), outcome.deferReason());
        long seized = outcome.seized().longValueExact();
        long penalty = outcome.penalty().longValueExact();
        String good = slashOutcomeValue("applied", hex(pub), stake.getHash().toString(),
                100L, "-", 0L, -1L, false, true, "-", seized, penalty,
                true, 99L, w, mint.toString(), slash.getHash().toString());
        String wrongSeized = slashOutcomeValue("applied", hex(pub),
                stake.getHash().toString(), 100L, "-", 0L, -1L, false, true, "-",
                seized + 1, penalty, true, 99L, w, mint.toString(),
                slash.getHash().toString());
        String wrongPenalty = slashOutcomeValue("applied", hex(pub),
                stake.getHash().toString(), 100L, "-", 0L, -1L, false, true, "-",
                seized, penalty + 1, true, 99L, w, mint.toString(),
                slash.getHash().toString());
        String appliedWithZero = slashOutcomeValue("applied", hex(pub),
                stake.getHash().toString(), 100L, "-", 0L, -1L, false, true, "-",
                0L, 0L, true, 99L, w, mint.toString(), slash.getHash().toString());
        String goodProgress = seized + "|" + penalty + "|true";
        String wrongProgressSeized = (seized + 1) + "|" + penalty + "|true";
        long otherPenalty = penalty > 0 ? penalty - 1 : Math.min(seized, 1);
        String wrongProgressPenalty = seized + "|" + otherPenalty + "|true";
        String wrongProgressMinted = seized + "|" + penalty + "|false";
        List<Row> rows = List.of(
                posRow("slashout", key, good.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", key, wrongSeized.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", key, wrongPenalty.getBytes(StandardCharsets.UTF_8)),
                posRow("slashout", key, appliedWithZero.getBytes(StandardCharsets.UTF_8)),
                posRow("slashprogress", key, goodProgress.getBytes(StandardCharsets.UTF_8)),
                posRow("slashprogress", key,
                        wrongProgressSeized.getBytes(StandardCharsets.UTF_8)),
                posRow("slashprogress", key,
                        wrongProgressPenalty.getBytes(StandardCharsets.UTF_8)),
                posRow("slashprogress", key,
                        wrongProgressMinted.getBytes(StandardCharsets.UTF_8)));
        SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
        List<StateTree.Leaf> leaves = r.moduleLeaves().get("stake");
        assertTrue(hasLeaf(leaves, posLeaf("slashout", key,
                        good.getBytes(StandardCharsets.UTF_8))),
                "canonical seized/penalty accepted; deferred=" + r.deferred());
        for (String bad : List.of(wrongSeized, wrongPenalty, appliedWithZero)) {
            assertFalse(hasLeaf(leaves, posLeaf("slashout", key,
                    bad.getBytes(StandardCharsets.UTF_8))), "must exclude " + bad);
        }
        assertTrue(hasLeaf(leaves, posLeaf("slashprogress", key,
                        goodProgress.getBytes(StandardCharsets.UTF_8))),
                "canonical slashprogress accepted; deferred=" + r.deferred());
        for (String bad : List.of(wrongProgressSeized, wrongProgressPenalty,
                wrongProgressMinted)) {
            assertFalse(hasLeaf(leaves, posLeaf("slashprogress", key,
                    bad.getBytes(StandardCharsets.UTF_8))), "must exclude progress " + bad);
        }
        assertTrue(r.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:slashout")
                                || d.contains("pos_state:slashprogress")),
                r.deferred().toString());
    }

    @Test
    void leakDeltaAndLeakburnDeferWhenRequiredBondInputIsUnavailable() throws Exception {
        long slots = 32L;
        Fixture f = new Fixture(params(slots));
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 50L);
        f.putBlock(stake, 50L, -1L, true);
        Block b0 = f.beacon(f.genesis, f.genesis, 192L, 192L * slots,
                List.of(stake.getHash()));
        f.recordConfirmed(b0, List.of(stake));
        Block c = f.beacon(b0, b0, 224L, 224L * slots, List.of());
        f.recordConfirmed(c, List.of());
        StakeRecord active = new StakeRecord(pub, StakeService.MIN_STAKE, null);
        active.setBlockHash(stake.getHash());
        active.setTxHash(stake.getTransactions().get(0).getHash());
        active.setActivatedEpoch(0);
        f.activeStakes.add(active);
        // The bond row is absent and the named STAKE block body is missing:
        // replay cannot prove weight-only vs value-real, so it must defer.
        f.unreadable.add(stake.getHash());
        String burnKey = "leakburn_" + stake.getHash() + "_"
                + stake.getTransactions().get(0).getHash() + "_0";
        byte[] burnValue = (pubHex + "|" + StakeService.MIN_STAKE + "|192")
                .getBytes(StandardCharsets.UTF_8);
        List<Row> rows = List.of(
                posRow("leak", "delta_5_" + pubHex,
                        "v2:1:0:1".getBytes(StandardCharsets.UTF_8)),
                posRow("leak", "done_5_" + pubHex, new byte[] {1}),
                posRow("leak", burnKey, burnValue));
        SnapshotStateCollector.Result r = collector(f, rows).collect(c.getHash());
        List<StateTree.Leaf> leaves = r.moduleLeaves().get("stake");
        assertFalse(hasLeaf(leaves, posLeaf("leak", "delta_5_" + pubHex,
                "v2:1:0:1".getBytes(StandardCharsets.UTF_8))));
        assertFalse(hasLeaf(leaves, posLeaf("leak", "done_5_" + pubHex, new byte[] {1})));
        assertFalse(hasLeaf(leaves, posLeaf("leak", burnKey, burnValue)));
        assertTrue(r.deferred().stream().anyMatch(d -> d.contains("pos_state:leak")),
                r.deferred().toString());
    }

    private static Block crosstangleBlock(NetworkParameters p, Block parent,
            boolean release, String chainId, String vaultRef, long height) throws Exception {
        Block b = Block.createBlock(p, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        b.setHeight(height);
        if (release) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("chainId", chainId);
            data.put("anchorBlockHash", Sha256Hash.ZERO_HASH.toString());
            data.put("vaultRef", vaultRef);
            data.put("recipient", "recipient");
            data.put("amount", 100L);
            data.put("tokenIdHex", "tok");
            Transaction tx = new Transaction(p);
            tx.setDataClassName("VaultReleaseInfo");
            tx.setData(Json.jsonmapper().writeValueAsBytes(data));
            b.addTransaction(tx);
        }
        b.invalidateTransactionHashes();
        return b;
    }

    private static Map<String, StateRows.Kind> VAULT_KINDS = kinds(
            "chainId", StateRows.Kind.TEXT, "utxoBlockHash", StateRows.Kind.TEXT,
            "utxoIndex", StateRows.Kind.I64, "pegInBlockHash", StateRows.Kind.TEXT,
            "amount", StateRows.Kind.I64, "tokenIdHex", StateRows.Kind.TEXT,
            "ownerAddress", StateRows.Kind.TEXT, "spent", StateRows.Kind.BOOL);

    private static Row vaultRow(String chainId, String utxoBlock, String pegIn, boolean spent) {
        return new Row(List.of(chainId, utxoBlock, 0L),
                List.of(pegIn, 100L, "tok", "addr", spent));
    }

    private static StateTree.Leaf vaultLeaf(String chainId, String utxoBlock, String pegIn,
            boolean spent) {
        CoverageEntry e = entry("vault");
        return StateRows.rowLeaf("vault", columns(e.keyColumns(), VAULT_KINDS),
                List.of(chainId, utxoBlock, 0L), columns(e.includedColumns(), VAULT_KINDS),
                List.of(pegIn, 100L, "tok", "addr", spent));
    }

    @Test
    void vaultSpentIsCanonicalFromAncestryReleaseAndDeferredWhenUnprovable() throws Exception {
        Fixture f = new Fixture();
        Block peg = crosstangleBlock(f.params, f.genesis, false, "cid", null, 10L);
        f.putBlock(peg, 10L, -1L, true);
        Block peg2 = crosstangleBlock(f.params, f.genesis, false, "cid", null, 11L);
        f.putBlock(peg2, 11L, -1L, true);
        Block rel = crosstangleBlock(f.params, f.genesis, true, "cid",
                peg.getHash() + ":0", 12L);
        f.putBlock(rel, 12L, -1L, true);
        Block c = f.beacon(f.genesis, f.genesis, 100L, 800L,
                List.of(peg.getHash(), peg2.getHash(), rel.getHash()));
        f.recordConfirmed(c, List.of(peg, peg2, rel));

        String pegHash = peg.getHash().toString();
        String peg2Hash = peg2.getHash().toString();
        List<Row> rows = List.of(
                vaultRow("cid", h(72).toString(), pegHash, false),
                vaultRow("cid", h(73).toString(), peg2Hash, true));
        TableSnapshot vaults = table("vault", VAULT_KINDS, rows);
        SnapshotStateCollector.Result r = collector(f, List.of(), vaults)
                .collect(c.getHash());
        List<StateTree.Leaf> bridge = r.moduleLeaves().get("bridge");
        assertTrue(hasLeaf(bridge, vaultLeaf("cid", h(72).toString(), pegHash, true)),
                "release on ancestry canonicalizes spent=true; deferred=" + r.deferred());
        assertTrue(hasLeaf(bridge, vaultLeaf("cid", h(73).toString(), peg2Hash, false)),
                "no matching release canonicalizes spent=false");

        // Incomplete body scan: spent-true row defers; unspent row remains included.
        Fixture g = new Fixture();
        Block gpeg = crosstangleBlock(g.params, g.genesis, false, "cid", null, 10L);
        g.putBlock(gpeg, 10L, -1L, true);
        Block grel = crosstangleBlock(g.params, g.genesis, true, "cid",
                gpeg.getHash() + ":0", 12L);
        g.putBlock(grel, 12L, -1L, true);
        Block gc = g.beacon(g.genesis, g.genesis, 100L, 800L,
                List.of(gpeg.getHash(), grel.getHash()));
        g.recordConfirmed(gc, List.of(gpeg, grel));
        g.unreadable.add(grel.getHash());
        String gpegHash = gpeg.getHash().toString();
        List<Row> gRows = List.of(
                vaultRow("cid", h(74).toString(), gpegHash, true),
                vaultRow("cid", h(75).toString(), gpegHash, false));
        FakeRowSource src = new FakeRowSource();
        src.set(g.blocksTableExcluding(Set.of(grel.getHash())));
        src.set(g.posTable(List.of()));
        src.set(table("vault", VAULT_KINDS, gRows));
        SnapshotStateCollector.Result dr = new SnapshotStateCollector(g.store, src, g.params)
                .collect(gc.getHash());
        List<StateTree.Leaf> dbr = dr.moduleLeaves().get("bridge");
        assertFalse(hasLeaf(dbr, vaultLeaf("cid", h(75).toString(), gpegHash, false)),
                "an incomplete release index cannot prove spent=false");
        assertFalse(hasLeaf(dbr, vaultLeaf("cid", h(74).toString(), gpegHash, true)));
        String vaultDefers = String.join("\n", dr.deferred());
        assertTrue(vaultDefers.contains("vault-spent-canonicalization-unavailable"),
                dr.deferred().toString());
    }

    @Test
    void vaultFloorBaselineSpentIsPreservedAndVerifiedAgainstFloorImage() throws Exception {
        Fixture f = new Fixture();
        byte[] pub = h(140).getBytes();
        Block peg = crosstangleBlock(f.params, f.genesis, false, "cid", null, 10L);
        f.putBlock(peg, 4890L, -1L, true);
        Block floorBeacon = f.beacon(f.genesis, f.genesis, 4990L, 39_990L, List.of());
        Block c = f.beacon(floorBeacon, floorBeacon, 5000L, 40_000L, List.of());
        f.recordConfirmed(c, List.of());
        String utxo = h(141).toString();
        StateTree.Leaf floorLeaf = vaultLeaf("cid", utxo, peg.getHash().toString(), true);
        installFloor(f, "bridge", 4990L, 39_990L, floorBeacon, List.of(floorLeaf));

        List<Row> rows = List.of(vaultRow("cid", utxo, peg.getHash().toString(), true));
        SnapshotStateCollector.Result r = collector(f, List.of(),
                table("vault", VAULT_KINDS, rows)).collect(c.getHash());
        assertTrue(hasLeaf(r.moduleLeaves().get("bridge"), floorLeaf),
                "floor baseline spent=true preserved until a post-floor transition; deferred="
                        + r.deferred());
        assertTrue(r.deferred().stream().noneMatch(d -> d.contains("vault")),
                r.deferred().toString());
    }

    @Test
    void vaultFloorBaselinePostFloorReleaseIsIncludedAsTransition() throws Exception {
        Fixture f = new Fixture();
        Block peg = crosstangleBlock(f.params, f.genesis, false, "cid", null, 10L);
        f.putBlock(peg, 4890L, -1L, true);
        Block floorBeacon = f.beacon(f.genesis, f.genesis, 4990L, 39_990L, List.of());
        Block release = crosstangleBlock(f.params, floorBeacon, true, "cid",
                peg.getHash() + ":0", 4995L);
        f.putBlock(release, 4995L, -1L, true);
        f.prevReward.put(release.getHash(), floorBeacon.getHash());
        Block c = f.beacon(release, release, 5000L, 40_000L,
                List.of(release.getHash()));
        f.recordConfirmed(c, List.of(release));
        String utxo = h(141).toString();
        StateTree.Leaf floorLeaf = vaultLeaf("cid", utxo, peg.getHash().toString(), false);
        installFloor(f, "bridge", 4990L, 39_990L, floorBeacon, List.of(floorLeaf));

        List<Row> rows = List.of(vaultRow("cid", utxo, peg.getHash().toString(), true));
        SnapshotStateCollector.Result r = collector(f, List.of(),
                table("vault", VAULT_KINDS, rows)).collect(c.getHash());
        List<StateTree.Leaf> bridge = r.moduleLeaves().get("bridge");
        assertTrue(hasLeaf(bridge, vaultLeaf("cid", utxo, peg.getHash().toString(), true)),
                "above-floor VaultReleaseInfo is a post-floor transition; deferred="
                        + r.deferred());
        assertFalse(hasLeaf(bridge, floorLeaf),
                "the floor baseline spent=false value must not replace the transition");
        assertTrue(r.deferred().stream().noneMatch(d -> d.contains("vault")),
                r.deferred().toString());
    }

    // ---------------------------------------------------------------
    // stake_deposits lifecycle
    // ---------------------------------------------------------------

    private static final Map<String, StateRows.Kind> STAKE_KINDS = kinds(
            "pubkey", StateRows.Kind.BYTES, "amount", StateRows.Kind.I64,
            "withdrawal_credentials", StateRows.Kind.BYTES,
            "activated_epoch", StateRows.Kind.I64, "slashed", StateRows.Kind.BOOL,
            "exiting", StateRows.Kind.BOOL, "withdrawable_epoch", StateRows.Kind.I64,
            "blockhash", StateRows.Kind.BYTES, "txhash", StateRows.Kind.BYTES,
            "refund_lock", StateRows.Kind.BOOL, "randao_commitment", StateRows.Kind.BYTES);

    private static Row stakeRow(byte[] pubkey, BigInteger amount, byte[] creds,
            long activated, boolean slashed, boolean exiting, long withdrawable,
            byte[] blockhash, byte[] txhash, boolean refundLock, byte[] randao) {
        return new Row(List.of(pubkey), new ArrayList<>(Arrays.asList(amount.longValue(), creds,
                activated, slashed, exiting, withdrawable, blockhash, txhash, refundLock, randao)));
    }

    private static StateTree.Leaf stakeLeaf(byte[] pubkey, BigInteger amount, byte[] creds,
            long activated, boolean slashed, boolean exiting, long withdrawable,
            byte[] blockhash, byte[] txhash, boolean refundLock, byte[] randao) {
        CoverageEntry e = entry("stake_deposits");
        return StateRows.rowLeaf("stake_deposits", columns(e.keyColumns(), STAKE_KINDS),
                List.of((Object) pubkey), columns(e.includedColumns(), STAKE_KINDS),
                new ArrayList<>(Arrays.asList(amount.longValue(), creds, activated, slashed,
                        exiting, withdrawable, blockhash, txhash, refundLock, randao)));
    }

    @Test
    void stakeDepositsLifecycleColumnsAreDerivedFromAncestryAndDeferredWhenUnknown()
            throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        byte[] creds = validator.getPubKeyHash();
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 10L);
        f.putBlock(stake, 50L, -1L, true);
        Block bs = f.beacon(f.genesis, f.genesis, 50L, 400L, List.of(stake.getHash()));
        f.recordConfirmed(bs, List.of(stake));
        Block exit = exitBlock(f.params, bs, pub, 1L, 11L);
        setActionFact(f, exit, actionFact('X', pub));
        f.putBlock(exit, 60L, -1L, true);
        Block c = f.beacon(bs, bs, 100L, 800L, List.of(exit.getHash()));
        f.recordConfirmed(c, List.of(exit));

        AncestryFold.Derived derived = AncestryFold.walk(c.getHash(), 100L, f.store, f.params)
                .derive(f.store);
        AncestryFold.BranchGeneration gen = null;
        String pubHex = hex(pub);
        for (AncestryFold.BranchGeneration g : derived.generations()) {
            if (pubHex.equals(g.pubkeyHex())) {
                gen = g;
            }
        }
        assertNotNull(gen, "fixture must derive a generation");
        byte[] randao = StakeService.randaoCommitmentFromStakeBlock(stake);
        byte[] txhash = stake.getTransactions().get(0).getHash().getBytes();
        BigInteger amount = StakeService.MIN_STAKE;

        Row raw = stakeRow(pub, amount, creds, 999L, false, false, -1L,
                stake.getHash().getBytes(), txhash, true, h(88).getBytes());
        TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS, List.of(raw));
        SnapshotStateCollector.Result r = collector(f, List.of(), stakeTable)
                .collect(c.getHash());
        StateTree.Leaf expected = stakeLeaf(pub, amount, creds, gen.activationEpoch(),
                gen.slashPosition() >= 0, gen.exitPosition() >= 0,
                gen.withdrawableEpoch() >= 0 ? gen.withdrawableEpoch() : -1L,
                stake.getHash().getBytes(), txhash, false, randao);
        assertTrue(hasLeaf(r.moduleLeaves().get("stake"), expected),
                "canonical lifecycle leaf; deferred=" + r.deferred());
        assertTrue(r.deferred().stream().noneMatch(d -> d.startsWith("deferred:stake_deposits:")),
                r.deferred().toString());

        // Unknown pubkey with an on-ancestry owner block has no derivable lifecycle -> defer.
        byte[] unknownPub = h(66).getBytes();
        Row unknown = stakeRow(unknownPub, amount, creds, 999L, false, false, -1L,
                c.getHash().getBytes(), txhash, false, null);
        TableSnapshot unknownTable = table("stake_deposits", STAKE_KINDS, List.of(unknown));
        SnapshotStateCollector.Result dr = collector(f, List.of(), unknownTable)
                .collect(c.getHash());
        assertTrue(dr.deferred().stream().anyMatch(d -> d.startsWith("deferred:stake_deposits:")),
                dr.deferred().toString());
        assertFalse(hasLeaf(dr.moduleLeaves().get("stake"),
                stakeLeaf(unknownPub, amount, creds, 999L, false, false, -1L,
                        c.getHash().getBytes(), txhash, false, null)));
    }

    @Test
    void stakeDepositsRefundLockCanonicalizedFromAppliedSlashOutcome() throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 10L);
        f.putBlock(stake, 10L, -1L, true);
        Block b0 = f.beacon(f.genesis, f.genesis, 50L, 400L, List.of(stake.getHash()));
        f.recordConfirmed(b0, List.of(stake));
        f.activeStakes.add(new StakeRecord(h(66).getBytes(), StakeService.MIN_STAKE, null));
        String mintHex = h(68).toString();
        byte[] mint = h(68).getBytes();
        Block slash = slashingBlock(f.params, b0, pub, 15L, h(69).getBytes());
        setActionFact(f, slash, actionFact('L', pub));
        f.putBlock(slash, 20L, -1L, true);
        Block c = f.beacon(b0, b0, 100L, 800L, List.of(slash.getHash()));
        f.recordConfirmed(c, List.of(slash));
        String slashKey = c.getHash() + "|" + slash.getHash();
        StakeService.CanonicalSlashOutcome canonicalOutcome =
                StakeService.canonicalSlashOutcome(slash, pub, stake.getHash(),
                        c.getHash(), 99L, f.store, f.params);
        assertTrue(canonicalOutcome.available(), canonicalOutcome.deferReason());
        long seized = canonicalOutcome.seized().longValueExact();
        long penalty = canonicalOutcome.penalty().longValueExact();
        assertTrue(penalty < seized, "canonical refund must be positive");
        long withdrawable = 99L / SLOTS + StakeService.withdrawalDelayEpochs(SLOTS);
        String slashoutVal = slashOutcomeValue("applied", hex(pub),
                stake.getHash().toString(), StakeService.MIN_STAKE.longValueExact(),
                "-", 0L, -1L, false, true, "-", seized, penalty, true, 99L, withdrawable,
                mintHex, slash.getHash().toString());
        List<Row> posRows = List.of(posRow("slashout", slashKey,
                slashoutVal.getBytes(StandardCharsets.UTF_8)));
        Row rawLock = stakeRow(mint, BigInteger.TEN, h(70).getBytes(), -1L, false, false,
                -1L, slash.getHash().getBytes(), mint, false, null);
        TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS, List.of(rawLock));
        SnapshotStateCollector.Result r = collector(f, posRows, stakeTable)
                .collect(c.getHash());
        StateTree.Leaf expected = stakeLeaf(mint, BigInteger.TEN, h(70).getBytes(), -1L,
                true, false, withdrawable, slash.getHash().getBytes(), mint, true, null);
        assertTrue(hasLeaf(r.moduleLeaves().get("stake"), expected),
                "refund lock canonical leaf; deferred=" + r.deferred());
    }

    @Test
    void stakeDepositsRefundLockFloorBaselineUsesFloorVerifiedSlashoutOutcome()
            throws Exception {
        Fixture f = new Fixture();
        byte[] pub = h(190).getBytes();
        byte[] mint = h(191).getBytes();
        Block slash = slashingBlock(f.params, f.genesis, pub, 15L, h(192).getBytes());
        setActionFact(f, slash, actionFact('L', pub));
        f.putBlock(slash, 4890L, -1L, true);
        Block floorBeacon = f.beacon(f.genesis, f.genesis, 4990L, 39_990L,
                List.of(slash.getHash()));
        f.recordConfirmed(floorBeacon, List.of(slash));
        Block c = f.beacon(floorBeacon, floorBeacon, 5000L, 40_000L, List.of());
        f.recordConfirmed(c, List.of());

        String slashoutKey = slash.getHash().toString();
        long burn = 4890L;
        long withdrawable = burn / SLOTS + StakeService.withdrawalDelayEpochs(SLOTS);
        String slashoutVal = slashOutcomeValue("applied", hex(pub), "-", 100L, "-", 0L, -1L,
                false, true, "-", 100L, 10L, true, burn, withdrawable,
                hex(mint), slash.getHash().toString());
        StateTree.Leaf slashLeaf = posLeaf("slashout", slashoutKey,
                slashoutVal.getBytes(StandardCharsets.UTF_8));
        Row rawLock = stakeRow(mint, BigInteger.TEN, h(193).getBytes(), -1L, false, false,
                -1L, slash.getHash().getBytes(), mint, false, null);
        StateTree.Leaf expected = stakeLeaf(mint, BigInteger.TEN, h(193).getBytes(), -1L,
                true, false, withdrawable, slash.getHash().getBytes(), mint, true, null);
        installFloor(f, "stake", 4990L, 39_990L, floorBeacon, List.of(slashLeaf, expected));

        SnapshotStateCollector.Result r = collector(f,
                List.of(posRow("slashout", slashoutKey,
                        slashoutVal.getBytes(StandardCharsets.UTF_8))),
                table("stake_deposits", STAKE_KINDS, List.of(rawLock)))
                .collect(c.getHash());
        assertTrue(hasLeaf(r.moduleLeaves().get("stake"), expected),
                "floor refund lock canonical leaf; deferred=" + r.deferred());
        assertTrue(r.deferred().stream().noneMatch(d -> d.contains("stake_deposits")),
                r.deferred().toString());
    }

    @Test
    void stakeDepositsFloorBaselineOldStakeUsesFloorMembershipNotDefer() throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        byte[] creds = validator.getPubKeyHash();
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 10L);
        f.putBlock(stake, 50L, -1L, true);
        Block oldBeacon = f.beacon(f.genesis, f.genesis, 100L, 800L, List.of(stake.getHash()));
        f.recordConfirmed(oldBeacon, List.of(stake));
        Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L, List.of());
        f.recordConfirmed(floorBeacon, List.of());
        Block c = f.beacon(floorBeacon, floorBeacon, 5000L, 40_000L, List.of());
        f.recordConfirmed(c, List.of());

        AncestryFold.Derived fullDerived = AncestryFold
                .walk(c.getHash(), 5000L, f.store, f.params).derive(f.store);
        AncestryFold.BranchGeneration gen = null;
        for (AncestryFold.BranchGeneration g : fullDerived.generations()) {
            if (g != null && pubHex.equals(g.pubkeyHex())) {
                gen = g;
            }
        }
        assertNotNull(gen, "full fixture must derive a generation");
        byte[] randao = StakeService.randaoCommitmentFromStakeBlock(stake);
        byte[] txhash = stake.getTransactions().get(0).getHash().getBytes();
        BigInteger amount = StakeService.MIN_STAKE;
        StateTree.Leaf expected = stakeLeaf(pub, amount, creds, gen.activationEpoch(),
                false, false, -1L, stake.getHash().getBytes(), txhash, false, randao);
        Row raw = stakeRow(pub, amount, creds, gen.activationEpoch(), false, false, -1L,
                stake.getHash().getBytes(), txhash, false, randao);
        TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS, List.of(raw));

        installFloor(f, "stake", 4900L, 39_200L, floorBeacon, List.of(expected));
        installFloorTerminator(f, floorBeacon, 4900L, 39_200L);
        Set<Sha256Hash> trimmed = new HashSet<>();
        trimmed.add(stake.getHash());
        trimmed.add(oldBeacon.getHash());
        SnapshotStateCollector.Result r = collector(f, f.blocksTableExcluding(trimmed),
                List.of(), stakeTable).collect(c.getHash());
        assertTrue(hasLeaf(r.moduleLeaves().get("stake"), expected),
                "floor-baseline old stake leaf; deferred=" + r.deferred());
        assertTrue(r.deferred().stream().noneMatch(d -> d.contains("stake_deposits")),
                "floor-baseline stake_deposits must not defer: " + r.deferred());

        // A stored value that disagrees with the verified floor image cannot be
        // proven and must defer rather than silently drop or include.
        Row bad = stakeRow(pub, amount, creds, gen.activationEpoch(), false, false, -1L,
                stake.getHash().getBytes(), txhash, false, h(88).getBytes());
        SnapshotStateCollector.Result mismatch = collector(f, f.blocksTableExcluding(trimmed),
                List.of(), table("stake_deposits", STAKE_KINDS, List.of(bad)))
                .collect(c.getHash());
        assertFalse(hasLeaf(mismatch.moduleLeaves().get("stake"), expected));
        assertTrue(mismatch.deferred().stream().anyMatch(d ->
                        d.contains("owner-below-floor-value-mismatch")),
                mismatch.deferred().toString());
    }

    @Test
    void stakeDepositsFloorBaselineAboveFloorExitMatchesFullNodeAtLaterCheckpoint()
            throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        byte[] creds = validator.getPubKeyHash();
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 10L);
        f.putBlock(stake, 50L, -1L, true);
        Block oldBeacon = f.beacon(f.genesis, f.genesis, 100L, 800L, List.of(stake.getHash()));
        f.recordConfirmed(oldBeacon, List.of(stake));
        Block exitAbove = exitBlock(f.params, oldBeacon, pub, 11L, 11L);
        setActionFact(f, exitAbove, actionFact('X', pub));
        f.putBlock(exitAbove, 4951L, -1L, true);
        Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L, List.of());
        f.recordConfirmed(floorBeacon, List.of());
        Block aboveBeacon = f.beacon(floorBeacon, floorBeacon, 4950L, 39_600L,
                List.of(exitAbove.getHash()));
        f.recordConfirmed(aboveBeacon, List.of(exitAbove));
        Block c = f.beacon(aboveBeacon, aboveBeacon, 5000L, 40_000L, List.of());
        f.recordConfirmed(c, List.of());
        Block c2 = f.beacon(c, c, 5002L, 40_016L, List.of());
        f.recordConfirmed(c2, List.of());

        AncestryFold.Derived fullDerived = AncestryFold
                .walk(c2.getHash(), 5002L, f.store, f.params).derive(f.store);
        AncestryFold.BranchGeneration gen = null;
        for (AncestryFold.BranchGeneration g : fullDerived.generations()) {
            if (g != null && pubHex.equals(g.pubkeyHex())) {
                gen = g;
            }
        }
        assertNotNull(gen, "full fixture must derive a generation");
        assertTrue(gen.exitPosition() >= 0, "exit must be derived above the floor");
        byte[] randao = StakeService.randaoCommitmentFromStakeBlock(stake);
        byte[] txhash = stake.getTransactions().get(0).getHash().getBytes();
        BigInteger amount = StakeService.MIN_STAKE;
        // Real state rows carry the canonical baseline columns; the collector
        // still derives the above-floor offence transition on both stores.
        Row raw = stakeRow(pub, amount, creds, gen.activationEpoch(), false, false, -1L,
                stake.getHash().getBytes(), txhash, false, randao);
        TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS, List.of(raw));
        StateTree.Leaf expected = stakeLeaf(pub, amount, creds, gen.activationEpoch(),
                gen.slashPosition() >= 0, gen.exitPosition() >= 0,
                gen.withdrawableEpoch() >= 0 ? gen.withdrawableEpoch() : -1L,
                stake.getHash().getBytes(), txhash, false, randao);

        // Full store: full fold at C2.
        SnapshotStateCollector.Result full = collector(f, List.of(), stakeTable)
                .collect(c2.getHash());
        assertTrue(hasLeaf(full.moduleLeaves().get("stake"), expected),
                "full store canonical leaf; deferred=" + full.deferred());
        assertTrue(full.deferred().stream().noneMatch(d -> d.contains("stake_deposits")),
                full.deferred().toString());

        // Floor-imported store: floor membership at F (validator still active),
        // R17 terminator at F, and pre-window headers trimmed.
        StateTree.Leaf floorLeaf = stakeLeaf(pub, amount, creds, gen.activationEpoch(),
                false, false, -1L, stake.getHash().getBytes(), txhash, false, randao);
        installFloor(f, "stake", 4900L, 39_200L, floorBeacon, List.of(floorLeaf));
        installFloorTerminator(f, floorBeacon, 4900L, 39_200L);
        Set<Sha256Hash> trimmed = new HashSet<>();
        trimmed.add(stake.getHash());
        trimmed.add(oldBeacon.getHash());
        SnapshotStateCollector.Result floorNode = collector(f, f.blocksTableExcluding(trimmed),
                List.of(), stakeTable).collect(c2.getHash());
        assertTrue(floorNode.deferred().stream().noneMatch(d -> d.contains("stake_deposits")),
                "floor-baseline above-floor transition must not defer: "
                        + floorNode.deferred());
        List<StateTree.Leaf> fullRowLeaf = full.moduleLeaves().get("stake").stream()
                .filter(l -> Arrays.equals(l.keyMaterial(), expected.keyMaterial()))
                .toList();
        List<StateTree.Leaf> floorRowLeaf = floorNode.moduleLeaves().get("stake").stream()
                .filter(l -> Arrays.equals(l.keyMaterial(), expected.keyMaterial()))
                .toList();
        assertEquals(1, fullRowLeaf.size(), "full node stake_deposits row leaf");
        assertEquals(1, floorRowLeaf.size(), "floor node stake_deposits row leaf");
        assertSameLeaves("stake_deposits at C2", fullRowLeaf, floorRowLeaf);
        assertEquals(full.rowCounts().getOrDefault("stake_deposits", 0L),
                floorNode.rowCounts().getOrDefault("stake_deposits", 0L),
                "stake_deposits row counts");
    }

    @Test
    void floorBaselineCanonicalPosServicesUseFloorMembershipAndKeepAboveFloorTransitions()
            throws Exception {
        long floorCl = 4900L;
        long aboveCl = 4950L;
        long cCl = 5000L;
        long floorSlot = 39_200L;
        Fixture f = new Fixture();
        String prevSeeds = System.getProperty(GenesisValidatorSeeds.PROPERTY);
        PQKey valOldS = PQKey.createNew();
        PQKey valOldE = PQKey.createNew();
        PQKey valOldLegacy = PQKey.createNew();
        PQKey valOldX = PQKey.createNew();
        PQKey valOldG = PQKey.createNew();
        PQKey valAboveS = PQKey.createNew();
        PQKey valAboveE = PQKey.createNew();
        PQKey valAboveX = PQKey.createNew();
        PQKey valAboveG = PQKey.createNew();
        String seedsRaw = hex(valOldG.getPubKey()) + ":1000,"
                + hex(valAboveG.getPubKey()) + ":1000";
        System.setProperty(GenesisValidatorSeeds.PROPERTY, seedsRaw);
        try {
            List<Block> oldBlocks = new ArrayList<>();
            long oldHeaderCl = 40L;
            Block stakeOldS = BranchFactTestSupport.stakeBlock(f.params, f.genesis, valOldS,
                    StakeService.MIN_STAKE, 10L);
            Block slashOldS = slashingBlock(f.params, f.genesis, valOldS.getPubKey(), 12L,
                    h(301).getBytes());
            setActionFact(f, slashOldS, actionFact('L', valOldS.getPubKey()));
            Block stakeOldE = BranchFactTestSupport.stakeBlock(f.params, f.genesis, valOldE,
                    StakeService.MIN_STAKE, 10L);
            Block exitOldE = exitBlock(f.params, f.genesis, valOldE.getPubKey(), 6L, 11L);
            setActionFact(f, exitOldE, actionFact('X', valOldE.getPubKey()));
            Block exitOldLegacy = exitBlock(f.params, f.genesis, valOldLegacy.getPubKey(),
                    5L, 11L);
            setActionFact(f, exitOldLegacy, actionFact('X', valOldLegacy.getPubKey()));
            Block exitOldX = exitBlock(f.params, f.genesis, valOldX.getPubKey(), 7L, 11L);
            setActionFact(f, exitOldX, actionFact('X', valOldX.getPubKey()));
            Block stakeOldG = BranchFactTestSupport.stakeBlock(f.params, f.genesis, valOldG,
                    StakeService.MIN_STAKE, 10L);
            byte[] pubOldEv = h(302).getBytes();
            Block slashOldEv = slashingBlock(f.params, f.genesis, pubOldEv, 15L,
                    h(303).getBytes());
            setActionFact(f, slashOldEv, actionFact('L', pubOldEv));
            for (Block b : List.of(stakeOldS, slashOldS, stakeOldE, exitOldE,
                    exitOldLegacy, exitOldX, stakeOldG, slashOldEv)) {
                f.putBlock(b, oldHeaderCl++, -1L, true);
                oldBlocks.add(b);
            }
            List<Sha256Hash> oldRefs = new ArrayList<>();
            for (Block b : oldBlocks) {
                oldRefs.add(b.getHash());
            }
            Block oldBeacon = f.beacon(f.genesis, f.genesis, 100L, 800L, oldRefs);
            f.recordConfirmed(oldBeacon, oldBlocks);
            Block floorBeacon = f.beacon(oldBeacon, oldBeacon, floorCl, floorSlot, List.of());
            f.recordConfirmed(floorBeacon, List.of());

            List<Block> aboveBlocks = new ArrayList<>();
            long aboveHeaderCl = 4951L;
            Block stakeAboveS = BranchFactTestSupport.stakeBlock(f.params, floorBeacon, valAboveS,
                    StakeService.MIN_STAKE, 20L);
            Block slashAboveS = slashingBlock(f.params, floorBeacon, valAboveS.getPubKey(), 22L,
                    h(311).getBytes());
            setActionFact(f, slashAboveS, actionFact('L', valAboveS.getPubKey()));
            Block stakeAboveE = BranchFactTestSupport.stakeBlock(f.params, floorBeacon, valAboveE,
                    StakeService.MIN_STAKE, 20L);
            Block exitAboveE = exitBlock(f.params, floorBeacon, valAboveE.getPubKey(), 8L, 21L);
            setActionFact(f, exitAboveE, actionFact('X', valAboveE.getPubKey()));
            Block exitAboveX = exitBlock(f.params, floorBeacon, valAboveX.getPubKey(), 9L, 21L);
            setActionFact(f, exitAboveX, actionFact('X', valAboveX.getPubKey()));
            Block stakeAboveG = BranchFactTestSupport.stakeBlock(f.params, floorBeacon, valAboveG,
                    StakeService.MIN_STAKE, 20L);
            byte[] pubAboveEv = h(312).getBytes();
            Block slashAboveEv = slashingBlock(f.params, floorBeacon, pubAboveEv, 25L,
                    h(313).getBytes());
            setActionFact(f, slashAboveEv, actionFact('L', pubAboveEv));
            for (Block b : List.of(stakeAboveS, slashAboveS, stakeAboveE, exitAboveE,
                    exitAboveX, stakeAboveG, slashAboveEv)) {
                f.putBlock(b, aboveHeaderCl++, -1L, true);
                aboveBlocks.add(b);
            }
            List<Sha256Hash> aboveRefs = new ArrayList<>();
            for (Block b : aboveBlocks) {
                aboveRefs.add(b.getHash());
            }
            Block aboveBeacon = f.beacon(floorBeacon, floorBeacon, aboveCl, aboveCl * 8L,
                    aboveRefs);
            f.recordConfirmed(aboveBeacon, aboveBlocks);
            Block c = f.beacon(aboveBeacon, aboveBeacon, cCl, cCl * 8L, List.of());
            f.recordConfirmed(c, List.of());

            Sha256Hash evOld = StakeService.evidenceHashOfBlock(slashOldEv, f.store);
            Sha256Hash evAbove = StakeService.evidenceHashOfBlock(slashAboveEv, f.store);
            assertNotNull(evOld);
            assertNotNull(evAbove);

            String oldSKey = hex(valOldS.getPubKey()) + ":" + oldBeacon.getHash();
            byte[] oldSVal = ("99:" + stakeOldS.getHash()).getBytes(StandardCharsets.UTF_8);
            String oldEKey = hex(valOldE.getPubKey()) + ":" + oldBeacon.getHash();
            byte[] oldEVal = ("99:" + stakeOldE.getHash()).getBytes(StandardCharsets.UTF_8);
            String oldLegacyKey = hex(valOldLegacy.getPubKey());
            byte[] oldLegacyVal = "99".getBytes(StandardCharsets.UTF_8);
            String oldXKey = hex(valOldX.getPubKey()) + ":7";
            byte[] oldXVal = exitOldX.getHash().getBytes();
            String oldGKey = "p_" + hex(valOldG.getPubKey());
            byte[] oldGVal = ("1000|" + stakeOldG.getHash())
                    .getBytes(StandardCharsets.UTF_8);
            String oldEvKey = "a_" + evOld;
            byte[] oldEvVal = slashOldEv.getHash().getBytes();

            List<StateTree.Leaf> floorLeaves = List.of(
                    posLeaf("posslash", oldSKey, oldSVal),
                    posLeaf("posexit", oldEKey, oldEVal),
                    posLeaf("posexit", oldLegacyKey, oldLegacyVal),
                    posLeaf("exitnonce", oldXKey, oldXVal),
                    posLeaf("genseed", oldGKey, oldGVal),
                    posLeaf("posslash_ev", oldEvKey, oldEvVal));
            installFloor(f, "stake", floorCl, floorSlot, floorBeacon, floorLeaves);
            installFloorTerminator(f, floorBeacon, floorCl, floorSlot);

            String aboveSKey = hex(valAboveS.getPubKey()) + ":" + aboveBeacon.getHash();
            byte[] aboveSVal = ("4949:" + stakeAboveS.getHash())
                    .getBytes(StandardCharsets.UTF_8);
            String aboveEKey = hex(valAboveE.getPubKey()) + ":" + aboveBeacon.getHash();
            byte[] aboveEVal = ("4949:" + stakeAboveE.getHash())
                    .getBytes(StandardCharsets.UTF_8);
            String aboveXKey = hex(valAboveX.getPubKey()) + ":9";
            byte[] aboveXVal = exitAboveX.getHash().getBytes();
            String aboveGKey = "p_" + hex(valAboveG.getPubKey());
            byte[] aboveGVal = ("1000|" + stakeAboveG.getHash())
                    .getBytes(StandardCharsets.UTF_8);
            String aboveEvKey = "a_" + evAbove;
            byte[] aboveEvVal = slashAboveEv.getHash().getBytes();

            byte[] oldSMismatch = ("99:" + h(320)).getBytes(StandardCharsets.UTF_8);
            byte[] oldEMismatch = ("99:" + h(321)).getBytes(StandardCharsets.UTF_8);
            byte[] oldLegacyMismatch = "98".getBytes(StandardCharsets.UTF_8);
            byte[] oldXMismatch = h(322).getBytes();
            byte[] oldGMismatch = ("999|" + stakeOldG.getHash())
                    .getBytes(StandardCharsets.UTF_8);
            byte[] oldEvMismatch = h(323).getBytes();
            String absentSKey = hex(valOldS.getPubKey()) + ":" + h(330);
            String absentEKey = hex(valOldE.getPubKey()) + ":" + h(332);
            String absentLegacyKey = hex(h(333).getBytes());
            String absentXKey = hex(valOldX.getPubKey()) + ":8";
            String absentGKey = "p_" + hex(h(334).getBytes());
            String absentEvKey = "a_" + h(335);

            List<Row> posRows = new ArrayList<>();
            // Matching floor-baseline rows.
            posRows.add(posRow("posslash", oldSKey, oldSVal));
            posRows.add(posRow("posexit", oldEKey, oldEVal));
            posRows.add(posRow("posexit", oldLegacyKey, oldLegacyVal));
            posRows.add(posRow("exitnonce", oldXKey, oldXVal));
            posRows.add(posRow("genseed", oldGKey, oldGVal));
            posRows.add(posRow("posslash_ev", oldEvKey, oldEvVal));
            // Same key with a non-matching value -> deferred by floorCheck.
            posRows.add(posRow("posslash", oldSKey, oldSMismatch));
            posRows.add(posRow("posexit", oldEKey, oldEMismatch));
            posRows.add(posRow("posexit", oldLegacyKey, oldLegacyMismatch));
            posRows.add(posRow("exitnonce", oldXKey, oldXMismatch));
            posRows.add(posRow("genseed", oldGKey, oldGMismatch));
            posRows.add(posRow("posslash_ev", oldEvKey, oldEvMismatch));
            // Absent floor leaves -> excluded (not deferred).
            posRows.add(posRow("posslash", absentSKey, oldSVal));
            posRows.add(posRow("posexit", absentEKey, oldEVal));
            posRows.add(posRow("posexit", absentLegacyKey, oldLegacyVal));
            posRows.add(posRow("exitnonce", absentXKey, oldXVal));
            posRows.add(posRow("genseed", absentGKey, oldGVal));
            posRows.add(posRow("posslash_ev", absentEvKey, oldEvVal));
            // Above-floor transitions -> included directly.
            posRows.add(posRow("posslash", aboveSKey, aboveSVal));
            posRows.add(posRow("posexit", aboveEKey, aboveEVal));
            posRows.add(posRow("exitnonce", aboveXKey, aboveXVal));
            posRows.add(posRow("genseed", aboveGKey, aboveGVal));
            posRows.add(posRow("posslash_ev", aboveEvKey, aboveEvVal));

            Set<Sha256Hash> trimmed = new HashSet<>();
            trimmed.add(oldBeacon.getHash());
            trimmed.addAll(oldBlocks.stream().map(Block::getHash).toList());
            SnapshotStateCollector.Result r = collector(f,
                    f.blocksTableExcluding(trimmed), posRows).collect(c.getHash());
            List<StateTree.Leaf> stake = r.moduleLeaves().get("stake");
            assertNotNull(stake, "stake module leaves; deferred=" + r.deferred());

            assertTrue(hasLeaf(stake, posLeaf("posslash", oldSKey, oldSVal)),
                    "floor posslash leaf; deferred=" + r.deferred());
            assertTrue(hasLeaf(stake, posLeaf("posexit", oldEKey, oldEVal)),
                    "floor posexit branch leaf");
            assertTrue(hasLeaf(stake, posLeaf("posexit", oldLegacyKey, oldLegacyVal)),
                    "floor posexit legacy leaf");
            assertTrue(hasLeaf(stake, posLeaf("exitnonce", oldXKey, oldXVal)),
                    "floor exitnonce leaf");
            assertTrue(hasLeaf(stake, posLeaf("genseed", oldGKey, oldGVal)),
                    "floor genseed leaf");
            assertTrue(hasLeaf(stake, posLeaf("posslash_ev", oldEvKey, oldEvVal)),
                    "floor posslash_ev leaf");

            assertFalse(hasLeaf(stake, posLeaf("posslash", oldSKey, oldSMismatch)),
                    "mismatched floor posslash value must not be included");
            assertFalse(hasLeaf(stake, posLeaf("posexit", oldEKey, oldEMismatch)),
                    "mismatched floor posexit value must not be included");
            assertFalse(hasLeaf(stake, posLeaf("posexit", oldLegacyKey, oldLegacyMismatch)),
                    "mismatched floor posexit legacy value must not be included");
            assertFalse(hasLeaf(stake, posLeaf("exitnonce", oldXKey, oldXMismatch)),
                    "mismatched floor exitnonce value must not be included");
            assertFalse(hasLeaf(stake, posLeaf("genseed", oldGKey, oldGMismatch)),
                    "mismatched floor genseed value must not be included");
            assertFalse(hasLeaf(stake, posLeaf("posslash_ev", oldEvKey, oldEvMismatch)),
                    "mismatched floor posslash_ev value must not be included");

            assertFalse(hasLeaf(stake, posLeaf("posslash", absentSKey, oldSVal)),
                    "absent floor posslash leaf must be excluded");
            assertFalse(hasLeaf(stake, posLeaf("posexit", absentEKey, oldEVal)),
                    "absent floor posexit leaf must be excluded");
            assertFalse(hasLeaf(stake, posLeaf("posexit", absentLegacyKey, oldLegacyVal)),
                    "absent floor posexit legacy leaf must be excluded");
            assertFalse(hasLeaf(stake, posLeaf("exitnonce", absentXKey, oldXVal)),
                    "absent floor exitnonce leaf must be excluded");
            assertFalse(hasLeaf(stake, posLeaf("genseed", absentGKey, oldGVal)),
                    "absent floor genseed leaf must be excluded");
            assertFalse(hasLeaf(stake, posLeaf("posslash_ev", absentEvKey, oldEvVal)),
                    "absent floor posslash_ev leaf must be excluded");

            assertTrue(hasLeaf(stake, posLeaf("posslash", aboveSKey, aboveSVal)),
                    "above-floor posslash transition; deferred=" + r.deferred());
            assertTrue(hasLeaf(stake, posLeaf("posexit", aboveEKey, aboveEVal)),
                    "above-floor posexit transition");
            assertTrue(hasLeaf(stake, posLeaf("exitnonce", aboveXKey, aboveXVal)),
                    "above-floor exitnonce transition");
            assertTrue(hasLeaf(stake, posLeaf("genseed", aboveGKey, aboveGVal)),
                    "above-floor genseed transition");
            assertTrue(hasLeaf(stake, posLeaf("posslash_ev", aboveEvKey, aboveEvVal)),
                    "above-floor posslash_ev transition");

            assertTrue(r.deferred().contains(
                            "deferred:pos_state:posslash:owner-below-floor-value-mismatch=1"),
                    r.deferred().toString());
            assertTrue(r.deferred().contains(
                            "deferred:pos_state:posexit:owner-below-floor-value-mismatch=2"),
                    "expected legacy+branch mismatch count; deferred=" + r.deferred());
            assertTrue(r.deferred().contains(
                            "deferred:pos_state:exitnonce:owner-below-floor-value-mismatch=1"),
                    r.deferred().toString());
            assertTrue(r.deferred().contains(
                            "deferred:pos_state:genseed:owner-below-floor-value-mismatch=1"),
                    r.deferred().toString());
            assertTrue(r.deferred().contains(
                            "deferred:pos_state:posslash_ev:owner-below-floor-value-mismatch=1"),
                    r.deferred().toString());
            for (String service : List.of("posslash", "posexit", "exitnonce", "genseed",
                    "posslash_ev")) {
                for (String d : r.deferred()) {
                    if (d.contains("pos_state:" + service)) {
                        assertTrue(d.contains("owner-below-floor-value-mismatch"),
                                "unexpected deferral for " + service + ": " + d);
                    }
                }
            }
        } finally {
            if (prevSeeds == null) {
                System.clearProperty(GenesisValidatorSeeds.PROPERTY);
            } else {
                System.setProperty(GenesisValidatorSeeds.PROPERTY, prevSeeds);
            }
        }
    }

    @Test
    void slashoutAboveFloorOldStakeGenerationResolvesFromFloorBaseline() throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        byte[] creds = validator.getPubKeyHash();
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 10L);
        f.putBlock(stake, 50L, -1L, true);
        Block oldBeacon = f.beacon(f.genesis, f.genesis, 100L, 800L, List.of(stake.getHash()));
        f.recordConfirmed(oldBeacon, List.of(stake));
        Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L, List.of());
        f.recordConfirmed(floorBeacon, List.of());
        Block slash = slashingBlock(f.params, floorBeacon, pub, 4951L, h(500).getBytes());
        setActionFact(f, slash, actionFact('L', pub));
        f.putBlock(slash, 4951L, -1L, true);
        Block aboveBeacon = f.beacon(floorBeacon, floorBeacon, 4952L, 39_616L,
                List.of(slash.getHash()));
        f.recordConfirmed(aboveBeacon, List.of(slash));
        Block c = f.beacon(aboveBeacon, aboveBeacon, 5000L, 40_000L, List.of());
        f.recordConfirmed(c, List.of());
        Block c2 = f.beacon(c, c, 5002L, 40_016L, List.of());
        f.recordConfirmed(c2, List.of());

        AncestryFold.Derived fullDerived = AncestryFold
                .walk(c2.getHash(), 5002L, f.store, f.params).derive(f.store);
        AncestryFold.BranchGeneration gen = null;
        for (AncestryFold.BranchGeneration g : fullDerived.generations()) {
            if (g != null && pubHex.equals(g.pubkeyHex())) {
                gen = g;
            }
        }
        assertNotNull(gen, "full fixture must derive a generation");
        assertTrue(gen.slashPosition() >= 0, "above-floor slash must end the generation");
        long burn = 4951L;
        long withdrawable = burn / SLOTS + StakeService.withdrawalDelayEpochs(SLOTS);
        assertEquals(withdrawable, gen.withdrawableEpoch(),
                "generation withdrawable must match the above-floor slash position");

        StakeService.CanonicalSlashOutcome canonical =
                StakeService.canonicalSlashOutcome(slash, pub, stake.getHash(),
                        aboveBeacon.getHash(), burn, f.store, f.params);
        assertTrue(canonical.available(), canonical.deferReason());
        String key = aboveBeacon.getHash() + "|" + slash.getHash();
        String value = slashOutcomeValue("applied", pubHex, stake.getHash().toString(),
                StakeService.MIN_STAKE.longValueExact(), hex(creds), 0L, -1L,
                false, true, stake.getTransactions().get(0).getHash().toString(),
                canonical.seized().longValueExact(), canonical.penalty().longValueExact(),
                true, burn, withdrawable, h(501).toString(), slash.getHash().toString());
        byte[] valueBytes = value.getBytes(StandardCharsets.UTF_8);

        byte[] randao = StakeService.randaoCommitmentFromStakeBlock(stake);
        byte[] txHashBytes = stake.getTransactions().get(0).getHash().getBytes();
        BigInteger amount = StakeService.MIN_STAKE;
        Row raw = stakeRow(pub, amount, creds, gen.activationEpoch(), true, false,
                withdrawable, stake.getHash().getBytes(), txHashBytes, false, randao);
        TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS, List.of(raw));
        List<Row> posRows = List.of(posRow("slashout", key, valueBytes));

        SnapshotStateCollector.Result full = collector(f, posRows, stakeTable)
                .collect(c2.getHash());
        StateTree.Leaf slashLeaf = posLeaf("slashout", key, valueBytes);
        StateTree.Leaf stakeAtC = stakeLeaf(pub, amount, creds, gen.activationEpoch(),
                true, false, withdrawable, stake.getHash().getBytes(), txHashBytes,
                false, randao);
        assertTrue(hasLeaf(full.moduleLeaves().get("stake"), slashLeaf),
                "full node includes above-floor slashout; deferred=" + full.deferred());
        assertTrue(hasLeaf(full.moduleLeaves().get("stake"), stakeAtC),
                "full node includes updated stake lifecycle; deferred=" + full.deferred());

        StateTree.Leaf floorStakeLeaf = stakeLeaf(pub, amount, creds, gen.activationEpoch(),
                false, false, -1L, stake.getHash().getBytes(), txHashBytes, false, randao);
        installFloor(f, "stake", 4900L, 39_200L, floorBeacon, List.of(floorStakeLeaf));
        installFloorTerminator(f, floorBeacon, 4900L, 39_200L);
        f.unreadable.add(stake.getHash());
        Set<Sha256Hash> trimmed = new HashSet<>();
        trimmed.add(stake.getHash());
        trimmed.add(oldBeacon.getHash());
        SnapshotStateCollector.Result floorNode = collector(f,
                f.blocksTableExcluding(trimmed), posRows, stakeTable)
                .collect(c2.getHash());
        assertTrue(floorNode.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:slashout")
                                || d.contains("stake_deposits")),
                "floor baseline slashout must not defer: " + floorNode.deferred());
        assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"), slashLeaf),
                "floor node includes above-floor slashout with pre-floor generation");
        assertSameLeaves("stake row leaves",
                rowLeavesOnly(full.moduleLeaves().get("stake")),
                rowLeavesOnly(floorNode.moduleLeaves().get("stake")));

        // A tampered baseline row cannot authenticate the pre-floor generation:
        // the slashout row must defer instead of being emitted or silently dropped.
        Row tampered = stakeRow(pub, amount, creds, gen.activationEpoch(), true, false,
                withdrawable, stake.getHash().getBytes(), txHashBytes, false, h(502).getBytes());
        SnapshotStateCollector.Result badFloor = collector(f,
                f.blocksTableExcluding(trimmed), posRows,
                table("stake_deposits", STAKE_KINDS, List.of(tampered)))
                .collect(c2.getHash());
        assertFalse(hasLeaf(badFloor.moduleLeaves().get("stake"), slashLeaf));
        assertTrue(badFloor.deferred().stream()
                        .anyMatch(d -> d.contains("pos_state:slashout")),
                badFloor.deferred().toString());
        assertTrue(badFloor.deferred().stream()
                        .anyMatch(d -> d.contains("stake_deposits")),
                "tampered gens-empty above-floor baseline must defer: "
                        + badFloor.deferred());
    }

    @Test
    void branchExitAndSlashAboveFloorOldStakeResolveFromFloorBaseline() throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        byte[] creds = validator.getPubKeyHash();
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 10L);
        f.putBlock(stake, 50L, -1L, true);
        Block oldBeacon = f.beacon(f.genesis, f.genesis, 100L, 800L, List.of(stake.getHash()));
        f.recordConfirmed(oldBeacon, List.of(stake));
        Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L, List.of());
        f.recordConfirmed(floorBeacon, List.of());
        Block exitAbove = exitBlock(f.params, floorBeacon, pub, 12L, 4951L);
        setActionFact(f, exitAbove, actionFact('X', pub));
        Block slashAbove = slashingBlock(f.params, floorBeacon, pub, 4952L, h(510).getBytes());
        setActionFact(f, slashAbove, actionFact('L', pub));
        f.putBlock(exitAbove, 4951L, -1L, true);
        f.putBlock(slashAbove, 4952L, -1L, true);
        Block aboveBeacon = f.beacon(floorBeacon, floorBeacon, 4950L, 39_600L,
                List.of(exitAbove.getHash(), slashAbove.getHash()));
        f.recordConfirmed(aboveBeacon, List.of(exitAbove, slashAbove));
        Block c = f.beacon(aboveBeacon, aboveBeacon, 5000L, 40_000L, List.of());
        f.recordConfirmed(c, List.of());
        Block c2 = f.beacon(c, c, 5002L, 40_016L, List.of());
        f.recordConfirmed(c2, List.of());

        AncestryFold.Derived fullDerived = AncestryFold
                .walk(c2.getHash(), 5002L, f.store, f.params).derive(f.store);
        AncestryFold.BranchGeneration gen = null;
        for (AncestryFold.BranchGeneration g : fullDerived.generations()) {
            if (g != null && pubHex.equals(g.pubkeyHex())) {
                gen = g;
            }
        }
        assertNotNull(gen, "full fixture must derive a generation");
        assertTrue(gen.exitPosition() >= 0, "above-floor exit must be derived");
        assertTrue(gen.slashPosition() >= 0, "above-floor slash must be derived");
        long exitPos = -1L;
        long slashPos = -1L;
        for (AncestryFold.LifecycleEvent ev : fullDerived.lifecycleEvents()) {
            if (ev == null || ev.pubkey() == null || !pubHex.equals(hex(ev.pubkey()))) {
                continue;
            }
            if (ev.kind() == 'X') {
                exitPos = ev.effectivePosition();
            } else if (ev.kind() == 'L') {
                slashPos = ev.effectivePosition();
            }
        }
        assertTrue(exitPos >= 0 && slashPos >= 0, "branch lifecycle positions");

        String branchKey = pubHex + ":" + aboveBeacon.getHash();
        byte[] exitValue = ((exitPos) + ":" + stake.getHash())
                .getBytes(StandardCharsets.UTF_8);
        byte[] slashValue = ((slashPos) + ":" + stake.getHash())
                .getBytes(StandardCharsets.UTF_8);
        List<Row> posRows = List.of(
                posRow("posexit", branchKey, exitValue),
                posRow("posslash", branchKey, slashValue));

        byte[] randao = StakeService.randaoCommitmentFromStakeBlock(stake);
        byte[] txHashBytes = stake.getTransactions().get(0).getHash().getBytes();
        BigInteger amount = StakeService.MIN_STAKE;
        long withdrawable = gen.withdrawableEpoch() >= 0 ? gen.withdrawableEpoch() : -1L;
        Row raw = stakeRow(pub, amount, creds, gen.activationEpoch(), true, true,
                withdrawable, stake.getHash().getBytes(), txHashBytes, false, randao);
        TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS, List.of(raw));

        SnapshotStateCollector.Result full = collector(f, posRows, stakeTable)
                .collect(c2.getHash());
        assertTrue(hasLeaf(full.moduleLeaves().get("stake"),
                        posLeaf("posexit", branchKey, exitValue)),
                "full node includes above-floor posexit branch row; deferred="
                        + full.deferred());
        assertTrue(hasLeaf(full.moduleLeaves().get("stake"),
                        posLeaf("posslash", branchKey, slashValue)),
                "full node includes above-floor posslash branch row; deferred="
                        + full.deferred());

        StateTree.Leaf floorStakeLeaf = stakeLeaf(pub, amount, creds, gen.activationEpoch(),
                false, false, -1L, stake.getHash().getBytes(), txHashBytes, false, randao);
        installFloor(f, "stake", 4900L, 39_200L, floorBeacon, List.of(floorStakeLeaf));
        installFloorTerminator(f, floorBeacon, 4900L, 39_200L);
        f.unreadable.add(stake.getHash());
        Set<Sha256Hash> trimmed = new HashSet<>();
        trimmed.add(stake.getHash());
        trimmed.add(oldBeacon.getHash());
        SnapshotStateCollector.Result floorNode = collector(f,
                f.blocksTableExcluding(trimmed), posRows, stakeTable)
                .collect(c2.getHash());
        assertTrue(floorNode.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:posexit")
                                || d.contains("pos_state:posslash")
                                || d.contains("stake_deposits")),
                "floor baseline branch rows must not defer: " + floorNode.deferred());
        assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"),
                        posLeaf("posexit", branchKey, exitValue)),
                "floor node includes above-floor posexit with pre-floor generation");
        assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"),
                        posLeaf("posslash", branchKey, slashValue)),
                "floor node includes above-floor posslash with pre-floor generation");
        assertSameLeaves("stake row leaves",
                rowLeavesOnly(full.moduleLeaves().get("stake")),
                rowLeavesOnly(floorNode.moduleLeaves().get("stake")));
    }

    @Test
    void stakeInFloorWindowWithAboveFloorExitDoesNotDeferAndMatchesFullNode()
            throws Exception {
        Fixture f = new Fixture();
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        byte[] creds = validator.getPubKeyHash();
        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                StakeService.MIN_STAKE, 10L);
        f.putBlock(stake, 4800L, -1L, true);
        Block stakeBeacon = f.beacon(f.genesis, f.genesis, 4810L, 38_480L,
                List.of(stake.getHash()));
        f.recordConfirmed(stakeBeacon, List.of(stake));
        Block floorBeacon = f.beacon(stakeBeacon, stakeBeacon, 4900L, 39_200L, List.of());
        f.recordConfirmed(floorBeacon, List.of());
        Block exitAbove = exitBlock(f.params, floorBeacon, pub, 12L, 4951L);
        setActionFact(f, exitAbove, actionFact('X', pub));
        f.putBlock(exitAbove, 4951L, -1L, true);
        Block aboveBeacon = f.beacon(floorBeacon, floorBeacon, 4950L, 39_600L,
                List.of(exitAbove.getHash()));
        f.recordConfirmed(aboveBeacon, List.of(exitAbove));
        Block c = f.beacon(aboveBeacon, aboveBeacon, 5000L, 40_000L, List.of());
        f.recordConfirmed(c, List.of());
        Block c2 = f.beacon(c, c, 5002L, 40_016L, List.of());
        f.recordConfirmed(c2, List.of());

        AncestryFold.Derived fullDerived = AncestryFold
                .walk(c2.getHash(), 5002L, f.store, f.params).derive(f.store);
        AncestryFold.BranchGeneration gen = null;
        for (AncestryFold.BranchGeneration g : fullDerived.generations()) {
            if (g != null && pubHex.equals(g.pubkeyHex())) {
                gen = g;
            }
        }
        assertNotNull(gen, "full fixture must derive a generation");
        assertTrue(gen.exitPosition() >= 0, "above-floor exit must be derived");

        byte[] randao = StakeService.randaoCommitmentFromStakeBlock(stake);
        byte[] txHashBytes = stake.getTransactions().get(0).getHash().getBytes();
        BigInteger amount = StakeService.MIN_STAKE;
        long withdrawable = gen.withdrawableEpoch() >= 0 ? gen.withdrawableEpoch() : -1L;
        Row raw = stakeRow(pub, amount, creds, gen.activationEpoch(), false, false, -1L,
                stake.getHash().getBytes(), txHashBytes, false, randao);
        TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS, List.of(raw));
        StateTree.Leaf expectedCLeaf = stakeLeaf(pub, amount, creds, gen.activationEpoch(),
                gen.slashPosition() >= 0, gen.exitPosition() >= 0, withdrawable,
                stake.getHash().getBytes(), txHashBytes, false, randao);

        SnapshotStateCollector.Result full = collector(f, List.of(), stakeTable)
                .collect(c2.getHash());
        assertTrue(hasLeaf(full.moduleLeaves().get("stake"), expectedCLeaf),
                "full node canonical leaf; deferred=" + full.deferred());
        assertTrue(full.deferred().stream().noneMatch(d -> d.contains("stake_deposits")),
                full.deferred().toString());

        StateTree.Leaf floorLeaf = stakeLeaf(pub, amount, creds, gen.activationEpoch(),
                false, false, -1L, stake.getHash().getBytes(), txHashBytes, false, randao);
        installFloor(f, "stake", 4900L, 39_200L, floorBeacon, List.of(floorLeaf));
        installFloorTerminator(f, floorBeacon, 4900L, 39_200L);
        SnapshotStateCollector.Result floorNode = collector(f, List.of(), stakeTable)
                .collect(c2.getHash());
        assertTrue(floorNode.deferred().stream().noneMatch(d -> d.contains("stake_deposits")),
                "in-window floor-baseline above-floor transition must not defer: "
                        + floorNode.deferred());
        assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"), expectedCLeaf),
                "floor node canonical leaf; deferred=" + floorNode.deferred());
        assertSameLeaves("stake row leaves",
                rowLeavesOnly(full.moduleLeaves().get("stake")),
                rowLeavesOnly(floorNode.moduleLeaves().get("stake")));

        // A tampered baseline row (non-matching amount) cannot be authenticated
        // against the floor image and must defer rather than emit the leaf.
        Row tampered = stakeRow(pub, amount.add(BigInteger.ONE), creds,
                gen.activationEpoch(), false, false, -1L, stake.getHash().getBytes(),
                txHashBytes, false, randao);
        SnapshotStateCollector.Result bad = collector(f, List.of(),
                table("stake_deposits", STAKE_KINDS, List.of(tampered)))
                .collect(c2.getHash());
        assertFalse(hasLeaf(bad.moduleLeaves().get("stake"), expectedCLeaf));
        assertTrue(bad.deferred().stream().anyMatch(d -> d.contains("stake_deposits")),
                bad.deferred().toString());
    }

    @Test
    void aboveFloorStakeTopUpAuthenticatesFloorBaselineAndMatchesFullNode()
            throws Exception {
        for (boolean inWindow : new boolean[] {true, false}) {
            Fixture f = new Fixture();
            PQKey validator = PQKey.createNew();
            byte[] pub = validator.getPubKey();
            String pubHex = hex(pub);
            byte[] creds = validator.getPubKeyHash();

            Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                    StakeService.MIN_STAKE, 10L);
            long stakeCl = inWindow ? 4800L : 50L;
            long oldBeaconCl = inWindow ? 4810L : 100L;
            f.putBlock(stake, stakeCl, -1L, true);
            Block oldBeacon = f.beacon(f.genesis, f.genesis, oldBeaconCl,
                    oldBeaconCl * SLOTS, List.of(stake.getHash()));
            f.recordConfirmed(oldBeacon, List.of(stake));
            Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L, List.of());
            f.recordConfirmed(floorBeacon, List.of());

            Block topUp = BranchFactTestSupport.stakeBlock(f.params, floorBeacon, validator,
                    StakeService.MIN_STAKE, 20L);
            f.putBlock(topUp, 4949L, -1L, true);
            Block topUpBeacon = f.beacon(floorBeacon, floorBeacon, 4950L, 39_600L,
                    List.of(topUp.getHash()));
            f.recordConfirmed(topUpBeacon, List.of(topUp));

            Block slash = slashingBlock(f.params, topUpBeacon, pub, 4951L, h(600).getBytes());
            setActionFact(f, slash, actionFact('L', pub));
            f.putBlock(slash, 4951L, -1L, true);
            Block slashBeacon = f.beacon(topUpBeacon, topUpBeacon, 4952L, 39_616L,
                    List.of(slash.getHash()));
            f.recordConfirmed(slashBeacon, List.of(slash));
            Block c = f.beacon(slashBeacon, slashBeacon, 5000L, 40_000L, List.of());
            f.recordConfirmed(c, List.of());
            Block c2 = f.beacon(c, c, 5002L, 40_016L, List.of());
            f.recordConfirmed(c2, List.of());

            long activation = 10L;
            byte[] activationBytes = Long.toString(activation)
                    .getBytes(StandardCharsets.UTF_8);
            f.pos.put("stakeact/" + stake.getHash(), activationBytes);
            f.pos.put("stakeact/" + topUp.getHash(), activationBytes);

            AncestryFold.Derived fullDerived = AncestryFold
                    .walk(c2.getHash(), 5002L, f.store, f.params).derive(f.store);
            AncestryFold.BranchGeneration gen = null;
            for (AncestryFold.BranchGeneration g : fullDerived.generations()) {
                if (g != null && pubHex.equals(g.pubkeyHex())) {
                    gen = g;
                }
            }
            assertNotNull(gen, "full fixture must derive a generation");
            BigInteger total = StakeService.MIN_STAKE.multiply(BigInteger.valueOf(2));
            assertEquals(total, gen.amount(), "generation amount includes the top-up");
            assertEquals(stake.getHash(), gen.originStakeBlock(),
                    "top-up keeps the origin generation identity");
            assertEquals(activation, gen.activationEpoch(),
                    "top-up keeps the origin activation");
            assertTrue(gen.slashPosition() >= 0, "above-floor slash must end the generation");
            long burn = 4951L;
            long withdrawable = burn / SLOTS + StakeService.withdrawalDelayEpochs(SLOTS);
            assertEquals(withdrawable, gen.withdrawableEpoch(),
                    "generation withdrawable must match the above-floor slash position");
            long slashEffective = -1L;
            for (AncestryFold.LifecycleEvent ev : fullDerived.lifecycleEvents()) {
                if (ev != null && ev.kind() == 'L' && ev.pubkey() != null
                        && pubHex.equals(hex(ev.pubkey()))) {
                    slashEffective = ev.effectivePosition();
                }
            }
            assertTrue(slashEffective >= 0, "slash lifecycle position must be derived");

            StakeService.CanonicalSlashOutcome canonical =
                    StakeService.canonicalSlashOutcome(slash, pub, stake.getHash(),
                            slashBeacon.getHash(), burn, f.store, f.params);
            assertTrue(canonical.available(), canonical.deferReason());
            String slashKey = slashBeacon.getHash() + "|" + slash.getHash();
            String slashValue = slashOutcomeValue("applied", pubHex,
                    stake.getHash().toString(), total.longValueExact(), hex(creds), activation,
                    -1L, false, true, stake.getTransactions().get(0).getHash().toString(),
                    canonical.seized().longValueExact(), canonical.penalty().longValueExact(),
                    true, burn, withdrawable, h(601).toString(), slash.getHash().toString());
            byte[] slashValueBytes = slashValue.getBytes(StandardCharsets.UTF_8);
            String branchKey = pubHex + ":" + slashBeacon.getHash();
            String branchValue = slashEffective + ":" + stake.getHash();
            byte[] branchValueBytes = branchValue.getBytes(StandardCharsets.UTF_8);

            byte[] randao = StakeService.randaoCommitmentFromStakeBlock(stake);
            byte[] txHashBytes = stake.getTransactions().get(0).getHash().getBytes();
            Row raw = stakeRow(pub, total, creds, activation, true, false, withdrawable,
                    stake.getHash().getBytes(), txHashBytes, false, randao);
            TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS, List.of(raw));
            List<Row> posRows = List.of(
                    posRow("slashout", slashKey, slashValueBytes),
                    posRow("posslash", branchKey, branchValueBytes));

            SnapshotStateCollector.Result full = collector(f, posRows, stakeTable)
                    .collect(c2.getHash());
            StateTree.Leaf slashLeaf = posLeaf("slashout", slashKey, slashValueBytes);
            StateTree.Leaf branchLeaf = posLeaf("posslash", branchKey, branchValueBytes);
            StateTree.Leaf stakeAtC = stakeLeaf(pub, total, creds, activation, true, false,
                    withdrawable, stake.getHash().getBytes(), txHashBytes, false, randao);
            assertTrue(full.deferred().stream()
                            .noneMatch(d -> d.contains("stake_deposits")
                                    || d.contains("pos_state:slashout")
                                    || d.contains("pos_state:posslash")),
                    "full node must not defer: " + full.deferred());
            assertTrue(hasLeaf(full.moduleLeaves().get("stake"), slashLeaf),
                    "full node includes the applied slashout; deferred=" + full.deferred());
            assertTrue(hasLeaf(full.moduleLeaves().get("stake"), branchLeaf),
                    "full node includes the branch slash row; deferred=" + full.deferred());
            assertTrue(hasLeaf(full.moduleLeaves().get("stake"), stakeAtC),
                    "full node emits the topped-up stake leaf; deferred=" + full.deferred());

            StateTree.Leaf floorStakeLeaf = stakeLeaf(pub, StakeService.MIN_STAKE, creds,
                    activation, false, false, -1L, stake.getHash().getBytes(), txHashBytes,
                    false, randao);
            installFloor(f, "stake", 4900L, 39_200L, floorBeacon, List.of(floorStakeLeaf));
            installFloorTerminator(f, floorBeacon, 4900L, 39_200L);

            SnapshotStateCollector.Result floorNode;
            if (inWindow) {
                floorNode = collector(f, posRows, stakeTable).collect(c2.getHash());
            } else {
                f.unreadable.add(stake.getHash());
                Set<Sha256Hash> trimmed = new HashSet<>();
                trimmed.add(stake.getHash());
                trimmed.add(oldBeacon.getHash());
                floorNode = collector(f, f.blocksTableExcluding(trimmed), posRows, stakeTable)
                        .collect(c2.getHash());
            }
            String label = inWindow ? "in-window" : "pre-window";
            assertTrue(floorNode.deferred().stream()
                            .noneMatch(d -> d.contains("stake_deposits")
                                    || d.contains("pos_state:slashout")
                                    || d.contains("pos_state:posslash")),
                    label + " floor node must not defer: " + floorNode.deferred());
            assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"), slashLeaf),
                    label + " floor node includes the applied slashout; deferred="
                            + floorNode.deferred());
            assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"), branchLeaf),
                    label + " floor node includes the branch slash row; deferred="
                            + floorNode.deferred());
            assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"), stakeAtC),
                    label + " floor node emits the topped-up stake leaf; deferred="
                            + floorNode.deferred());
            assertSameLeaves(label + " stake row leaves",
                    rowLeavesOnly(full.moduleLeaves().get("stake")),
                    rowLeavesOnly(floorNode.moduleLeaves().get("stake")));
        }
    }

    @Test
    void aboveFloorLeakReductionAuthenticatesFloorBaselineAndMatchesFullNode()
            throws Exception {
        for (boolean withTopUp : new boolean[] {false, true}) {
            for (boolean withSlash : new boolean[] {false, true}) {
                for (boolean inWindow : new boolean[] {true, false}) {
                    Fixture f = new Fixture();
                    PQKey validator = PQKey.createNew();
                    byte[] pub = validator.getPubKey();
                    String pubHex = hex(pub);
                    byte[] creds = validator.getPubKeyHash();

                    Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis,
                            validator, StakeService.MIN_STAKE, 10L);
                    long stakeCl = inWindow ? 4800L : 50L;
                    long oldBeaconCl = inWindow ? 4810L : 100L;
                    f.putBlock(stake, stakeCl, -1L, true);
                    Block oldBeacon = f.beacon(f.genesis, f.genesis, oldBeaconCl,
                            oldBeaconCl * SLOTS, List.of(stake.getHash()));
                    f.recordConfirmed(oldBeacon, List.of(stake));
                    Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L,
                            List.of());
                    f.recordConfirmed(floorBeacon, List.of());

                    // Leak epoch 612 is scheduled by a beacon in chain epoch 613
                    // (4904 / 8 = 613) and its canonical boundary is that same
                    // beacon, above the floor at 4900.
                    Block leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 39_232L,
                            List.of());
                    f.recordConfirmed(leakBeacon, List.of());
                    Block aboveBase = leakBeacon;
                    Block topUp = null;
                    if (withTopUp) {
                        topUp = BranchFactTestSupport.stakeBlock(f.params, leakBeacon,
                                validator, StakeService.MIN_STAKE, 20L);
                        f.putBlock(topUp, 4906L, -1L, true);
                        Block topUpBeacon = f.beacon(leakBeacon, leakBeacon, 4908L,
                                39_264L, List.of(topUp.getHash()));
                        f.recordConfirmed(topUpBeacon, List.of(topUp));
                        aboveBase = topUpBeacon;
                    }
                    Block slash = null;
                    Block slashBeacon = null;
                    long burn = -1L;
                    if (withSlash) {
                        burn = 4909L;
                        slash = slashingBlock(f.params, aboveBase, pub, burn,
                                h(600).getBytes());
                        setActionFact(f, slash, actionFact('L', pub));
                        f.putBlock(slash, burn, -1L, true);
                        slashBeacon = f.beacon(aboveBase, aboveBase, 4910L, 39_280L,
                                List.of(slash.getHash()));
                        f.recordConfirmed(slashBeacon, List.of(slash));
                    }
                    Block c = f.beacon(withSlash ? slashBeacon : aboveBase,
                            withSlash ? slashBeacon : aboveBase, 4912L, 39_296L, List.of());
                    f.recordConfirmed(c, List.of());

                    byte[] stakeTxHash = stake.getTransactions().get(0).getHash().getBytes();
                    StakeRecord active = new StakeRecord(pub, StakeService.MIN_STAKE, null);
                    active.setBlockHash(stake.getHash());
                    active.setTxHash(stake.getTransactions().get(0).getHash());
                    active.setActivatedEpoch(0);
                    f.activeStakes.add(active);
                    f.bonds.put(pubHex, List.of(new StakeBond(stake.getHash(),
                            stake.getTransactions().get(0).getHash(), 0, pub,
                            StakeService.MIN_STAKE, 0L)));

                    long leakEpoch = 4904L / SLOTS - 1L;
                    CasperService.CanonicalLeakOutcome leakOutcome =
                            CasperService.canonicalLeakOutcome(leakEpoch, leakBeacon,
                                    f.store, f.params);
                    assertTrue(leakOutcome.available(), leakOutcome.deferReason());
                    assertTrue(leakOutcome.leakActive(), "fixture leak epoch must be active");
                    CasperService.CanonicalLeakDelta leakDelta =
                            leakOutcome.deltas().get(pubHex);
                    assertNotNull(leakDelta, "canonical leak delta must derive");
                    assertTrue(leakDelta.applied().signum() > 0);
                    BigInteger storedAmount = StakeService.MIN_STAKE
                            .subtract(leakDelta.applied());
                    if (withTopUp) {
                        storedAmount = storedAmount.add(StakeService.MIN_STAKE);
                    }
                    assertTrue(storedAmount.signum() > 0);

                    long activation = 10L;
                    byte[] activationBytes = Long.toString(activation)
                            .getBytes(StandardCharsets.UTF_8);
                    f.pos.put("stakeact/" + stake.getHash(), activationBytes);
                    if (topUp != null) {
                        f.pos.put("stakeact/" + topUp.getHash(), activationBytes);
                    }
                    AncestryFold.Derived fullDerived = AncestryFold
                            .walk(c.getHash(), 4912L, f.store, f.params).derive(f.store);
                    AncestryFold.BranchGeneration gen = null;
                    for (AncestryFold.BranchGeneration g : fullDerived.generations()) {
                        if (g != null && pubHex.equals(g.pubkeyHex())) {
                            gen = g;
                        }
                    }
                    assertNotNull(gen, "full fixture must derive a generation");
                    assertEquals(activation, gen.activationEpoch(),
                            "fixture activation fact must pin the generation activation");
                    byte[] randao = StakeService.randaoCommitmentFromStakeBlock(stake);
                    long withdrawable = withSlash ? gen.withdrawableEpoch() : -1L;
                    if (withSlash) {
                        assertTrue(withdrawable >= 0,
                                "above-floor slash must derive withdrawable epoch");
                    }

                    List<Row> posRows = new ArrayList<>();
                    StateTree.Leaf slashLeaf = null;
                    StateTree.Leaf branchLeaf = null;
                    if (withSlash) {
                        StakeService.CanonicalSlashOutcome canonical =
                                StakeService.canonicalSlashOutcome(slash, pub,
                                        stake.getHash(), slashBeacon.getHash(), burn,
                                        f.store, f.params);
                        assertTrue(canonical.available(), canonical.deferReason());
                        String slashKey = slashBeacon.getHash() + "|" + slash.getHash();
                        String slashValue = slashOutcomeValue("applied", pubHex,
                                stake.getHash().toString(),
                                stakeTotal(topUp).longValueExact(), hex(creds), activation,
                                -1L, false, true,
                                stake.getTransactions().get(0).getHash().toString(),
                                canonical.seized().longValueExact(),
                                canonical.penalty().longValueExact(), true, burn,
                                withdrawable, h(601).toString(),
                                slash.getHash().toString());
                        byte[] slashValueBytes =
                                slashValue.getBytes(StandardCharsets.UTF_8);
                        slashLeaf = posLeaf("slashout", slashKey, slashValueBytes);
                        posRows.add(posRow("slashout", slashKey, slashValueBytes));
                        long slashEffective = -1L;
                        for (AncestryFold.LifecycleEvent ev : fullDerived.lifecycleEvents()) {
                            if (ev != null && ev.kind() == 'L' && ev.pubkey() != null
                                    && pubHex.equals(hex(ev.pubkey()))) {
                                slashEffective = ev.effectivePosition();
                            }
                        }
                        assertTrue(slashEffective >= 0,
                                "slash lifecycle position must be derived");
                        String branchKey = pubHex + ":" + slashBeacon.getHash();
                        String branchValue = slashEffective + ":" + stake.getHash();
                        byte[] branchValueBytes =
                                branchValue.getBytes(StandardCharsets.UTF_8);
                        branchLeaf = posLeaf("posslash", branchKey, branchValueBytes);
                        posRows.add(posRow("posslash", branchKey, branchValueBytes));
                    }

                    Row raw = stakeRow(pub, storedAmount, creds, activation, withSlash,
                            false, withdrawable, stake.getHash().getBytes(),
                            stakeTxHash, false, randao);
                    TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS,
                            List.of(raw));
                    StateTree.Leaf stakeAtC = stakeLeaf(pub, storedAmount, creds,
                            activation, withSlash, false, withdrawable,
                            stake.getHash().getBytes(), stakeTxHash, false, randao);

                    SnapshotStateCollector.Result full = collector(f, posRows, stakeTable)
                            .collect(c.getHash());
                    assertTrue(full.deferred().stream()
                                    .noneMatch(d -> d.contains("stake_deposits")
                                            || d.contains("pos_state:slashout")
                                            || d.contains("pos_state:posslash")),
                            "full node must not defer (" + topUp + "," + slash + ","
                                    + inWindow + "): " + full.deferred());
                    assertTrue(hasLeaf(full.moduleLeaves().get("stake"), stakeAtC),
                            "full node emits stored post-leak stake leaf; deferred="
                                    + full.deferred());
                    if (withSlash) {
                        assertTrue(hasLeaf(full.moduleLeaves().get("stake"), slashLeaf),
                                "full node includes slashout; deferred="
                                        + full.deferred());
                        assertTrue(hasLeaf(full.moduleLeaves().get("stake"), branchLeaf),
                                "full node includes branch row; deferred="
                                        + full.deferred());
                    }

                    StateTree.Leaf floorStakeLeaf = stakeLeaf(pub, StakeService.MIN_STAKE,
                            creds, activation, false, false, -1L,
                            stake.getHash().getBytes(), stakeTxHash, false, randao);
                    installFloor(f, "stake", 4900L, 39_200L, floorBeacon,
                            List.of(floorStakeLeaf));
                    installFloorTerminator(f, floorBeacon, 4900L, 39_200L, 0L, true);

                    SnapshotStateCollector.Result floorNode;
                    if (inWindow) {
                        floorNode = collector(f, posRows, stakeTable).collect(c.getHash());
                    } else {
                        f.unreadable.add(stake.getHash());
                        Set<Sha256Hash> trimmed = new HashSet<>();
                        trimmed.add(stake.getHash());
                        trimmed.add(oldBeacon.getHash());
                        floorNode = collector(f, f.blocksTableExcluding(trimmed), posRows,
                                stakeTable).collect(c.getHash());
                    }
                    String label = "topUp=" + withTopUp + " slash=" + withSlash
                            + " inWindow=" + inWindow;
                    assertTrue(floorNode.deferred().stream()
                                    .noneMatch(d -> d.contains("stake_deposits")
                                            || d.contains("pos_state:slashout")
                                            || d.contains("pos_state:posslash")),
                            label + " floor node must not defer: "
                                    + floorNode.deferred());
                    assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"), stakeAtC),
                            label + " floor node emits stored post-leak stake leaf; "
                                    + "deferred=" + floorNode.deferred());
                    if (withSlash) {
                        assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"),
                                        slashLeaf),
                                label + " floor node includes slashout; deferred="
                                        + floorNode.deferred());
                        assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"),
                                        branchLeaf),
                                label + " floor node includes branch row; deferred="
                                        + floorNode.deferred());
                    }
                    assertSameLeaves(label + " stake row leaves",
                            rowLeavesOnly(full.moduleLeaves().get("stake")),
                            rowLeavesOnly(floorNode.moduleLeaves().get("stake")));

                    if (!withTopUp && !withSlash && inWindow) {
                        // An unavailable canonical leak delta for this pubkey
                        // must fail closed: the baseline cannot be reconstructed
                        // and the stake row must defer instead of guessing.
                        when(f.store.getActiveStakeDepositsOnAncestry(anyLong(),
                                any(Sha256Hash.class)))
                                .thenThrow(new TransientCheckException(
                                        "leak-basis-unavailable"));
                        SnapshotStateCollector.Result unavailable = collector(f, posRows,
                                stakeTable).collect(c.getHash());
                        assertFalse(hasLeaf(unavailable.moduleLeaves().get("stake"),
                                stakeAtC),
                                "unavailable leak outcome must not emit the stake leaf; "
                                        + unavailable.deferred());
                        assertTrue(unavailable.deferred().stream()
                                        .anyMatch(d -> d.contains("stake_deposits")),
                                "unavailable leak outcome must defer stake_deposits: "
                                        + unavailable.deferred());
                    }
                }
            }
        }
    }

    private static BigInteger stakeTotal(Block topUp) {
        return topUp == null ? StakeService.MIN_STAKE
                : StakeService.MIN_STAKE.multiply(BigInteger.valueOf(2));
    }

    /** Exact canonical v4 value-real leak record bytes for one burn/swap plan. */
    private static String expectedValueRealLeakRecord(BigInteger pre, BigInteger reduced,
            BigInteger applied, Sha256Hash mintBlock, Sha256Hash mintTx, BigInteger minted,
            long mintActivatedEpoch, byte[] creds, NetworkParameters params,
            List<StakeBond> burned) throws Exception {
        byte[] ownerHash = creds != null && creds.length == 20 ? creds
                : Utils.sha256hash160(creds == null ? new byte[0] : creds);
        Address owner = Address.fromHash160(params, ownerHash);
        String scriptHex = Utils.HEX
                .encode(ScriptBuilder.createOutputScript(owner).getProgram());
        String address = owner.toBase58();
        String sinkScriptHex = Utils.HEX.encode(PenaltySink.script(params).getProgram());
        String sinkAddress = PenaltySink.addressBase58(params);
        StringBuilder sb = new StringBuilder("v4:");
        sb.append(pre).append(':').append(reduced).append(':').append(applied).append(':')
                .append(mintBlock).append(':').append(mintTx).append(':').append(minted)
                .append(':').append(mintActivatedEpoch).append(':').append(scriptHex)
                .append(':').append(address).append(':').append(sinkScriptHex)
                .append(':').append(sinkAddress).append(':').append(burned.size());
        for (StakeBond bond : burned) {
            sb.append(':').append(bond.getBlockHash()).append('|').append(bond.getTxHash())
                    .append('|').append(bond.getOutputIndex()).append('|')
                    .append(bond.getAmount()).append('|').append(bond.getActivatedEpoch());
        }
        return sb.toString();
    }

    @Test
    void aboveFloorLeakReplayExcludesTopUpConfirmedAfterEarlierBoundary() throws Exception {
        long slots = 32L;
        Fixture f = new Fixture(params(slots));
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        byte[] creds = validator.getPubKeyHash();
        BigInteger baselineAmount = StakeService.MIN_STAKE;
        BigInteger topUpAmount = StakeService.MIN_STAKE;

        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                baselineAmount, 10L);
        f.putBlock(stake, 50L, -1L, true);
        Sha256Hash stakeTx = stake.getTransactions().get(0).getHash();
        Block floorBeacon = f.beacon(f.genesis, f.genesis, 160L, 160L * slots,
                List.of(stake.getHash()));
        f.recordConfirmed(floorBeacon, List.of(stake));
        Block b5 = f.beacon(floorBeacon, floorBeacon, 192L, 192L * slots, List.of());
        f.recordConfirmed(b5, List.of());

        // Top-up confirmed AFTER the epoch-5 leak boundary, before epoch 6.
        Block topUp = BranchFactTestSupport.stakeBlock(f.params, b5, validator, topUpAmount, 20L);
        f.putBlock(topUp, 208L, -1L, true);
        Sha256Hash topUpTx = topUp.getTransactions().get(0).getHash();
        Block topUpBeacon = f.beacon(b5, b5, 208L, 208L * slots,
                List.of(topUp.getHash()));
        f.recordConfirmed(topUpBeacon, List.of(topUp));
        Block b6 = f.beacon(topUpBeacon, topUpBeacon, 224L, 224L * slots, List.of());
        f.recordConfirmed(b6, List.of());

        BigInteger d5 = InactivityLeakMath.delta(baselineAmount, 5L, slots);
        BigInteger after5 = baselineAmount.subtract(d5);
        BigInteger pre6 = after5.add(topUpAmount);
        BigInteger d6 = InactivityLeakMath.delta(pre6, 6L, slots);
        BigInteger after6 = pre6.subtract(d6);
        Map<Long, BigInteger> basisByEpoch = Map.of(5L, baselineAmount, 6L, pre6);
        when(f.store.getActiveStakeDepositsOnAncestry(anyLong(), any(Sha256Hash.class)))
                .thenAnswer(inv -> {
                    long epoch = (Long) inv.getArgument(0);
                    BigInteger amount = basisByEpoch.getOrDefault(epoch, baselineAmount);
                    StakeRecord r = new StakeRecord(pub, amount, creds);
                    r.setBlockHash(stake.getHash());
                    r.setTxHash(stakeTx);
                    r.setActivatedEpoch(0L);
                    return new ArrayList<>(List.of(r));
                });
        StakeRecord cTip = new StakeRecord(pub, after6, creds);
        cTip.setBlockHash(stake.getHash());
        cTip.setTxHash(stakeTx);
        cTip.setActivatedEpoch(0L);
        when(f.store.getStakeDeposit(pub)).thenReturn(cTip);

        StakeBond original = new StakeBond(stake.getHash(), stakeTx, 0, pub, baselineAmount, 0L);
        original.setBurnedAt(192L);
        original.setBurnedBy(b5.getHash());
        StakeBond replacement5 = new StakeBond(b5.getHash(),
                CasperService.canonicalLeakMintTxHash(5L, pub), 0, pub, after5, 0L);
        replacement5.setBurnedAt(224L);
        replacement5.setBurnedBy(b6.getHash());
        StakeBond topUpBond = new StakeBond(topUp.getHash(), topUpTx, 0, pub, topUpAmount, 0L);
        topUpBond.setBurnedAt(224L);
        topUpBond.setBurnedBy(b6.getHash());
        StakeBond replacement6 = new StakeBond(b6.getHash(),
                CasperService.canonicalLeakMintTxHash(6L, pub), 0, pub, after6, 0L);
        f.bonds.put(pubHex, List.of(original, replacement5, topUpBond, replacement6));

        CasperService.CanonicalLeakOutcome o5 =
                CasperService.canonicalLeakOutcome(5L, b5, f.store, f.params);
        assertTrue(o5.available(), o5.deferReason());
        assertTrue(o5.leakActive(), "epoch 5 must leak");
        CasperService.CanonicalLeakDelta d5Delta = o5.deltas().get(pubHex);
        assertNotNull(d5Delta, "epoch 5 delta must derive");
        assertEquals(d5, d5Delta.applied());
        assertEquals(after5, d5Delta.reduced());
        assertEquals(after5, d5Delta.minted());
        assertEquals(1, d5Delta.burned().size(),
                "a top-up confirmed after the boundary must not enter the earlier epoch's burn list");
        assertEquals(stake.getHash(), d5Delta.burned().get(0).blockHash());
        assertEquals(expectedValueRealLeakRecord(baselineAmount, after5, d5, b5.getHash(),
                CasperService.canonicalLeakMintTxHash(5L, pub), after5, 0L, creds, f.params,
                List.of(original)), d5Delta.recordValue());
        assertFalse(d5Delta.recordValue().contains(topUp.getHash().toString()),
                "later top-up bond must be absent from the epoch-5 record bytes");

        CasperService.CanonicalLeakOutcome o6 =
                CasperService.canonicalLeakOutcome(6L, b6, f.store, f.params);
        assertTrue(o6.available(), o6.deferReason());
        assertTrue(o6.leakActive(), "epoch 6 must leak");
        CasperService.CanonicalLeakDelta d6Delta = o6.deltas().get(pubHex);
        assertNotNull(d6Delta, "epoch 6 delta must derive");
        assertEquals(d6, d6Delta.applied());
        assertEquals(after6, d6Delta.reduced());
        assertEquals(after6, d6Delta.minted());
        assertEquals(2, d6Delta.burned().size(),
                "epoch 6 burns the replacement bond and the between-boundary top-up");
        assertEquals(replacement5.getBlockHash(), d6Delta.burned().get(0).blockHash());
        assertEquals(topUp.getHash(), d6Delta.burned().get(1).blockHash());
        assertEquals(expectedValueRealLeakRecord(pre6, after6, d6, b6.getHash(),
                CasperService.canonicalLeakMintTxHash(6L, pub), after6, 0L, creds, f.params,
                List.of(replacement5, topUpBond)), d6Delta.recordValue());

        // A pruned between-boundary top-up block must be resolved from the
        // branch confirmation ledger, not admitted into the earlier epoch.
        f.unreadable.add(topUp.getHash());
        CasperService.CanonicalLeakOutcome o5Pruned =
                CasperService.canonicalLeakOutcome(5L, b5, f.store, f.params);
        assertTrue(o5Pruned.available(), o5Pruned.deferReason());
        CasperService.CanonicalLeakDelta d5Pruned = o5Pruned.deltas().get(pubHex);
        assertNotNull(d5Pruned, "epoch 5 delta must derive with a pruned top-up block");
        assertEquals(1, d5Pruned.burned().size(),
                "pruned later top-up block must still be excluded from epoch 5");
        assertEquals(stake.getHash(), d5Pruned.burned().get(0).blockHash());
        assertEquals(expectedValueRealLeakRecord(baselineAmount, after5, d5, b5.getHash(),
                CasperService.canonicalLeakMintTxHash(5L, pub), after5, 0L, creds, f.params,
                List.of(original)), d5Pruned.recordValue());

        // Without a readable creation block or any confirmation fact the bond
        // cannot be proven to exist at the boundary: fail closed (defer).
        f.pos.keySet().removeIf(k -> k.startsWith("stakeconf/" + topUp.getHash()));
        CasperService.CanonicalLeakOutcome o5Unknown =
                CasperService.canonicalLeakOutcome(5L, b5, f.store, f.params);
        assertTrue(o5Unknown.available(), o5Unknown.deferReason());
        assertNull(o5Unknown.deltas().get(pubHex),
                "unresolved pruned bond creation must not produce an applied delta");
        assertNotNull(o5Unknown.deltaDeferReasons().get(pubHex),
                "unresolved pruned bond creation must defer the delta");
    }

    @Test
    void sameBoundaryLeakTransitionsRecordApplicationTimeCurrentAndFloorBaseline()
            throws Exception {
        long slots = 8L;
        for (boolean withSlash : new boolean[] {false, true}) {
            Fixture f = new Fixture(params(slots));
            PQKey validator = PQKey.createNew();
            byte[] pub = validator.getPubKey();
            String pubHex = hex(pub);
            byte[] creds = validator.getPubKeyHash();
            BigInteger baselineAmount = StakeService.MIN_STAKE;
            BigInteger topUpAmount = StakeService.MIN_STAKE;

            Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                    baselineAmount, 10L);
            f.putBlock(stake, 50L, -1L, true);
            Sha256Hash stakeTx = stake.getTransactions().get(0).getHash();
            Block oldBeacon = f.beacon(f.genesis, f.genesis, 100L, 800L,
                    List.of(stake.getHash()));
            f.recordConfirmed(oldBeacon, List.of(stake));
            Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L, List.of());
            f.recordConfirmed(floorBeacon, List.of());

            Block topUp = null;
            Block slash = null;
            long slashBurn = -1L;
            Block leakBeacon;
            if (withSlash) {
                slashBurn = 4903L;
                slash = slashingBlock(f.params, floorBeacon, pub, 20L, h(600).getBytes());
                setActionFact(f, slash, actionFact('L', pub));
                f.putBlock(slash, 4904L, -1L, true);
                leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 39_232L,
                        List.of(slash.getHash()));
                f.recordConfirmed(leakBeacon, List.of(slash));
            } else {
                topUp = BranchFactTestSupport.stakeBlock(f.params, floorBeacon, validator,
                        topUpAmount, 20L);
                f.putBlock(topUp, 4904L, -1L, true);
                leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 39_232L,
                        List.of(topUp.getHash()));
                f.recordConfirmed(leakBeacon, List.of(topUp));
            }
            Block c = f.beacon(leakBeacon, leakBeacon, 4912L, 39_296L, List.of());
            f.recordConfirmed(c, List.of());

            long leakEpoch = 4904L / slots - 1L;
            StakeRecord active = new StakeRecord(pub, baselineAmount, creds);
            active.setBlockHash(stake.getHash());
            active.setTxHash(stakeTx);
            active.setActivatedEpoch(0L);
            f.activeStakes.add(active);
            StakeBond original = new StakeBond(stake.getHash(), stakeTx, 0, pub,
                    baselineAmount, 0L);
            StakeBond topUpBond = null;
            if (withSlash) {
                original.setBurnedAt(slashBurn);
                original.setBurnedBy(slash.getHash());
                f.bonds.put(pubHex, List.of(original));
            } else {
                original.setBurnedAt(4904L);
                original.setBurnedBy(leakBeacon.getHash());
                topUpBond = new StakeBond(topUp.getHash(),
                        topUp.getTransactions().get(0).getHash(), 0, pub, topUpAmount, 0L);
                topUpBond.setBurnedAt(4904L);
                topUpBond.setBurnedBy(leakBeacon.getHash());
                f.bonds.put(pubHex, List.of(original, topUpBond));
            }

            StateTree.Leaf slashLeaf = null;
            StateTree.Leaf branchLeaf = null;
            List<Row> posRows = new ArrayList<>();
            byte[] activationBytes = Long.toString(10L).getBytes(StandardCharsets.UTF_8);
            f.pos.put("stakeact/" + stake.getHash(), activationBytes);
            if (topUp != null) {
                f.pos.put("stakeact/" + topUp.getHash(), activationBytes);
            }
            AncestryFold.Derived fullDerived = AncestryFold
                    .walk(c.getHash(), 4912L, f.store, f.params).derive(f.store);
            AncestryFold.BranchGeneration gen = null;
            for (AncestryFold.BranchGeneration g : fullDerived.generations()) {
                if (g != null && pubHex.equals(g.pubkeyHex())) {
                    gen = g;
                }
            }
            assertNotNull(gen, "full fixture must derive a generation");
            byte[] randao = StakeService.randaoCommitmentFromStakeBlock(stake);
            long withdrawable = withSlash ? gen.withdrawableEpoch() : -1L;

            if (withSlash) {
                StakeService.CanonicalSlashOutcome canonical =
                        StakeService.canonicalSlashOutcome(slash, pub, stake.getHash(),
                                leakBeacon.getHash(), slashBurn, f.store, f.params);
                assertTrue(canonical.available(), canonical.deferReason());
                String slashKey = leakBeacon.getHash() + "|" + slash.getHash();
                String slashValue = slashOutcomeValue("applied", pubHex,
                        stake.getHash().toString(), baselineAmount.longValueExact(),
                        hex(creds), 10L, -1L, false, true, stakeTx.toString(),
                        canonical.seized().longValueExact(),
                        canonical.penalty().longValueExact(), true, slashBurn,
                        withdrawable, h(601).toString(), slash.getHash().toString());
                byte[] slashValueBytes = slashValue.getBytes(StandardCharsets.UTF_8);
                // The confirmed boundary slashing records its terminal branch
                // outcome; replay fails closed without it.
                f.pos.put("slashout/" + slashKey, slashValueBytes);
                slashLeaf = posLeaf("slashout", slashKey, slashValueBytes);
                posRows.add(posRow("slashout", slashKey, slashValueBytes));
                long slashEffective = -1L;
                for (AncestryFold.LifecycleEvent ev : fullDerived.lifecycleEvents()) {
                    if (ev != null && ev.kind() == 'L' && ev.pubkey() != null
                            && pubHex.equals(hex(ev.pubkey()))) {
                        slashEffective = ev.effectivePosition();
                    }
                }
                assertTrue(slashEffective >= 0);
                String branchKey = pubHex + ":" + leakBeacon.getHash();
                String branchValue = slashEffective + ":" + stake.getHash();
                byte[] branchValueBytes = branchValue.getBytes(StandardCharsets.UTF_8);
                branchLeaf = posLeaf("posslash", branchKey, branchValueBytes);
                posRows.add(posRow("posslash", branchKey, branchValueBytes));
            }

            CasperService.CanonicalLeakOutcome outcome =
                    CasperService.canonicalLeakOutcome(leakEpoch, leakBeacon, f.store, f.params);
            assertTrue(outcome.available(), outcome.deferReason());
            assertTrue(outcome.leakActive(), "boundary leak epoch must be active");
            BigInteger nominal = InactivityLeakMath.delta(baselineAmount,
                    outcome.delayCanonical(), slots);
            assertTrue(nominal.signum() > 0);
            BigInteger current = withSlash ? baselineAmount
                    : baselineAmount.add(topUpAmount);
            BigInteger reduced = current.subtract(nominal);
            assertTrue(reduced.signum() > 0, "fixture leak must leave a positive stake");
            CasperService.CanonicalLeakDelta delta = outcome.deltas().get(pubHex);
            assertNotNull(delta, "same-boundary delta must derive");
            assertEquals(current.subtract(reduced), delta.applied());
            assertEquals(reduced, delta.reduced());

            if (withSlash) {
                // Slash at the boundary confiscates the original bond before the
                // leak, so the leak is a value-less weight reduction (v2 record).
                String expected = "v2:" + baselineAmount + ":" + reduced + ":"
                        + delta.applied();
                assertEquals(expected, delta.recordValue());
                assertTrue(delta.burned().isEmpty());
                assertEquals(BigInteger.ZERO, delta.minted());
            } else {
                String expected = expectedValueRealLeakRecord(baselineAmount, reduced,
                        delta.applied(), leakBeacon.getHash(),
                        CasperService.canonicalLeakMintTxHash(leakEpoch, pub), reduced, 0L,
                        creds, f.params, List.of(original, topUpBond));
                assertEquals(expected, delta.recordValue());
                assertEquals(2, delta.burned().size());
                assertEquals(reduced, delta.minted());
            }

            Row raw = stakeRow(pub, reduced, creds, 10L, withSlash, false, withdrawable,
                    stake.getHash().getBytes(), stakeTx.getBytes(), false, randao);
            TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS, List.of(raw));
            StateTree.Leaf stakeAtC = stakeLeaf(pub, reduced, creds, 10L, withSlash, false,
                    withdrawable, stake.getHash().getBytes(), stakeTx.getBytes(), false, randao);

            SnapshotStateCollector.Result full =
                    collector(f, posRows, stakeTable).collect(c.getHash());
            assertTrue(full.deferred().stream()
                            .noneMatch(d -> d.contains("stake_deposits")
                                    || d.contains("pos_state:slashout")
                                    || d.contains("pos_state:posslash")),
                    "full node must not defer: " + full.deferred());
            assertTrue(hasLeaf(full.moduleLeaves().get("stake"), stakeAtC),
                    "full node must emit the application-time stake leaf; deferred="
                            + full.deferred());
            if (withSlash) {
                assertTrue(hasLeaf(full.moduleLeaves().get("stake"), slashLeaf),
                        "full node must include the boundary slashout; deferred="
                                + full.deferred());
                assertTrue(hasLeaf(full.moduleLeaves().get("stake"), branchLeaf),
                        "full node must include the boundary posslash row; deferred="
                                + full.deferred());
            }

            StateTree.Leaf floorStakeLeaf = stakeLeaf(pub, baselineAmount, creds, 10L, false,
                    false, -1L, stake.getHash().getBytes(), stakeTx.getBytes(), false, randao);
            installFloor(f, "stake", 4900L, 39_200L, floorBeacon, List.of(floorStakeLeaf));
            installFloorTerminator(f, floorBeacon, 4900L, 39_200L, 0L, true);

            f.unreadable.add(stake.getHash());
            Set<Sha256Hash> trimmed = new HashSet<>();
            trimmed.add(stake.getHash());
            trimmed.add(oldBeacon.getHash());
            SnapshotStateCollector.Result floorNode =
                    collector(f, f.blocksTableExcluding(trimmed), posRows, stakeTable)
                            .collect(c.getHash());
            assertTrue(floorNode.deferred().stream()
                            .noneMatch(d -> d.contains("stake_deposits")
                                    || d.contains("pos_state:slashout")
                                    || d.contains("pos_state:posslash")),
                    "floor node must not defer: " + floorNode.deferred());
            assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"), stakeAtC),
                    "floor node must emit the application-time stake leaf; deferred="
                            + floorNode.deferred());
            if (withSlash) {
                assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"), slashLeaf),
                        "floor node must include the boundary slashout; deferred="
                                + floorNode.deferred());
                assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"), branchLeaf),
                        "floor node must include the boundary posslash row; deferred="
                                + floorNode.deferred());
            }
            assertSameLeaves("boundary leak topUp=" + topUp + " slash=" + withSlash,
                    rowLeavesOnly(full.moduleLeaves().get("stake")),
                    rowLeavesOnly(floorNode.moduleLeaves().get("stake")));
        }
    }

    @Test
    void boundaryTopUpReplaysWhenCTipRowIsSlashedOrExiting() throws Exception {
        long slots = 8L;
        for (boolean exiting : new boolean[] {false, true}) {
            Fixture f = new Fixture(params(slots));
            PQKey validator = PQKey.createNew();
            byte[] pub = validator.getPubKey();
            String pubHex = hex(pub);
            byte[] creds = validator.getPubKeyHash();
            BigInteger baselineAmount = StakeService.MIN_STAKE;
            BigInteger topUpAmount = StakeService.MIN_STAKE;

            Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                    baselineAmount, 10L);
            f.putBlock(stake, 50L, -1L, true);
            Sha256Hash stakeTx = stake.getTransactions().get(0).getHash();
            Block oldBeacon = f.beacon(f.genesis, f.genesis, 100L, 800L,
                    List.of(stake.getHash()));
            f.recordConfirmed(oldBeacon, List.of(stake));
            Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L, List.of());
            f.recordConfirmed(floorBeacon, List.of());

            Block topUp = BranchFactTestSupport.stakeBlock(f.params, floorBeacon, validator,
                    topUpAmount, 20L);
            f.putBlock(topUp, 4904L, -1L, true);
            Block leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 39_232L,
                    List.of(topUp.getHash()));
            f.recordConfirmed(leakBeacon, List.of(topUp));
            Block c = f.beacon(leakBeacon, leakBeacon, 4912L, 39_296L, List.of());
            f.recordConfirmed(c, List.of());

            long leakEpoch = 4904L / slots - 1L;
            StakeRecord active = new StakeRecord(pub, baselineAmount, creds);
            active.setBlockHash(stake.getHash());
            active.setTxHash(stakeTx);
            active.setActivatedEpoch(0L);
            f.activeStakes.add(active);

            // The live C-tip row reflects a post-boundary slashed/exiting state.
            // Replay must still start from the epoch basis and apply the
            // same-boundary top-up transition.
            StakeRecord cTip = new StakeRecord(pub, baselineAmount, creds);
            cTip.setBlockHash(stake.getHash());
            cTip.setTxHash(stakeTx);
            cTip.setActivatedEpoch(0L);
            cTip.setSlashed(!exiting);
            cTip.setExiting(exiting);
            when(f.store.getStakeDeposit(pub)).thenReturn(cTip);

            StakeBond original = new StakeBond(stake.getHash(), stakeTx, 0, pub,
                    baselineAmount, 0L);
            original.setBurnedAt(4904L);
            original.setBurnedBy(leakBeacon.getHash());
            StakeBond topUpBond = new StakeBond(topUp.getHash(),
                    topUp.getTransactions().get(0).getHash(), 0, pub, topUpAmount, 0L);
            topUpBond.setBurnedAt(4904L);
            topUpBond.setBurnedBy(leakBeacon.getHash());
            f.bonds.put(pubHex, List.of(original, topUpBond));

            CasperService.CanonicalLeakOutcome outcome =
                    CasperService.canonicalLeakOutcome(leakEpoch, leakBeacon, f.store, f.params);
            assertTrue(outcome.available(), outcome.deferReason());
            assertTrue(outcome.leakActive(), "boundary leak epoch must be active");
            BigInteger nominal = InactivityLeakMath.delta(baselineAmount,
                    outcome.delayCanonical(), slots);
            BigInteger current = baselineAmount.add(topUpAmount);
            BigInteger reduced = current.subtract(nominal);
            assertTrue(reduced.signum() > 0, "fixture leak must leave a positive stake");
            CasperService.CanonicalLeakDelta delta = outcome.deltas().get(pubHex);
            assertNotNull(delta, "delta must derive when the C-tip row is "
                    + (exiting ? "exiting" : "slashed"));
            assertEquals(nominal, delta.applied());
            assertEquals(reduced, delta.reduced());
            String expected = expectedValueRealLeakRecord(baselineAmount, reduced, nominal,
                    leakBeacon.getHash(), CasperService.canonicalLeakMintTxHash(leakEpoch, pub),
                    reduced, 0L, creds, f.params, List.of(original, topUpBond));
            assertEquals(expected, delta.recordValue());

            String key = "delta_" + leakEpoch + "_" + pubHex;
            byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
            SnapshotStateCollector.Result r =
                    collector(f, List.of(posRow("leak", key, expectedBytes)))
                            .collect(c.getHash());
            assertTrue(hasLeaf(r.moduleLeaves().get("stake"),
                            posLeaf("leak", key, expectedBytes)),
                    "collector must include the boundary top-up delta row; deferred="
                            + r.deferred());
            assertTrue(r.deferred().stream()
                            .noneMatch(d -> d.contains("pos_state:leak")),
                    r.deferred().toString());
        }
    }

    @Test
    void boundarySeedReplacementReplaysFromBasisNotCTipIdentity() throws Exception {
        long slots = 8L;
        Fixture f = new Fixture(params(slots));
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        byte[] creds = validator.getPubKeyHash();
        BigInteger seedAmount = StakeService.MIN_STAKE;
        BigInteger replacementAmount = StakeService.MIN_STAKE.multiply(BigInteger.valueOf(2));

        Block floorBeacon = f.beacon(f.genesis, f.genesis, 4900L, 39_200L, List.of());
        f.recordConfirmed(floorBeacon, List.of());
        Block replacement = BranchFactTestSupport.stakeBlock(f.params, floorBeacon, validator,
                replacementAmount, 20L);
        f.putBlock(replacement, 4904L, -1L, true);
        Block leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 39_232L,
                List.of(replacement.getHash()));
        f.recordConfirmed(leakBeacon, List.of(replacement));
        Block c = f.beacon(leakBeacon, leakBeacon, 4912L, 39_296L, List.of());
        f.recordConfirmed(c, List.of());

        long leakEpoch = 4904L / slots - 1L;
        StakeRecord seed = new StakeRecord(pub, seedAmount, creds);
        seed.setTxHash(GenesisValidatorSeeds.seedMarker(pub));
        seed.setActivatedEpoch(0L);
        f.activeStakes.add(seed);

        // The live C-tip row points at the replacement STAKE block. Replay
        // must still see the epoch-basis seed identity and replace it.
        StakeRecord cTip = new StakeRecord(pub, replacementAmount, creds);
        cTip.setBlockHash(replacement.getHash());
        cTip.setTxHash(replacement.getTransactions().get(0).getHash());
        cTip.setActivatedEpoch(0L);
        when(f.store.getStakeDeposit(pub)).thenReturn(cTip);

        StakeBond replacementBond = new StakeBond(replacement.getHash(),
                replacement.getTransactions().get(0).getHash(), 0, pub,
                replacementAmount, 0L);
        replacementBond.setBurnedAt(4904L);
        replacementBond.setBurnedBy(leakBeacon.getHash());
        f.bonds.put(pubHex, List.of(replacementBond));

        CasperService.CanonicalLeakOutcome outcome =
                CasperService.canonicalLeakOutcome(leakEpoch, leakBeacon, f.store, f.params);
        assertTrue(outcome.available(), outcome.deferReason());
        assertTrue(outcome.leakActive(), "boundary leak epoch must be active");
        BigInteger nominal = InactivityLeakMath.delta(seedAmount,
                outcome.delayCanonical(), slots);
        BigInteger reduced = replacementAmount.subtract(nominal);
        assertTrue(reduced.signum() > 0, "fixture leak must leave a positive stake");
        CasperService.CanonicalLeakDelta delta = outcome.deltas().get(pubHex);
        assertNotNull(delta, "seed replacement delta must derive");
        assertEquals(nominal, delta.applied());
        assertEquals(reduced, delta.reduced());
        String expected = expectedValueRealLeakRecord(seedAmount, reduced, nominal,
                leakBeacon.getHash(), CasperService.canonicalLeakMintTxHash(leakEpoch, pub),
                reduced, 0L, creds, f.params, List.of(replacementBond));
        assertEquals(expected, delta.recordValue());
        assertFalse(delta.recordValue().contains(":" + seedAmount.add(replacementAmount) + ":"),
                "seed must be replaced, not added to the replacement amount");

        String key = "delta_" + leakEpoch + "_" + pubHex;
        byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result r =
                collector(f, List.of(posRow("leak", key, expectedBytes)))
                        .collect(c.getHash());
        assertTrue(hasLeaf(r.moduleLeaves().get("stake"),
                        posLeaf("leak", key, expectedBytes)),
                "collector must include the seed-replacement delta row; deferred="
                        + r.deferred());
        assertTrue(r.deferred().stream()
                        .noneMatch(d -> d.contains("pos_state:leak")),
                r.deferred().toString());
    }

    @Test
    void encodedValidatorSnapshotRestoresBasisIdentityForValueRealLeakRecord()
            throws Exception {
        long slots = 8L;
        Fixture f = new Fixture(params(slots));
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        byte[] creds = validator.getPubKeyHash();
        BigInteger amount = StakeService.MIN_STAKE;
        long activation = 10L;

        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                amount, 10L);
        f.putBlock(stake, 4800L, -1L, true);
        Sha256Hash stakeTx = stake.getTransactions().get(0).getHash();
        Block oldBeacon = f.beacon(f.genesis, f.genesis, 4810L, 4810L * slots,
                List.of(stake.getHash()));
        f.recordConfirmed(oldBeacon, List.of(stake));
        f.pos.put("stakeact/" + stake.getHash(),
                Long.toString(activation).getBytes(StandardCharsets.UTF_8));
        Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 4900L * slots, List.of());
        f.recordConfirmed(floorBeacon, List.of());
        Block leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 4904L * slots, List.of());
        f.recordConfirmed(leakBeacon, List.of());
        long leakEpoch = 4904L / slots - 1L;

        StakeRecord basis = new StakeRecord(pub, amount, creds);
        basis.setBlockHash(stake.getHash());
        basis.setTxHash(stakeTx);
        basis.setActivatedEpoch(activation);
        basis.setRandaoCommitment(StakeService.randaoCommitmentFromStakeBlock(stake));
        installValidatorSnapshot(f, 611L, floorBeacon, 612L, basis);
        f.activeStakes.clear();

        List<StakeRecord> seated = SlotService.seatValidatorsForEpoch(leakEpoch, leakBeacon,
                f.store, slots);
        assertEquals(1, seated.size(),
                "seat read must resolve the encoded posvalidators boundary row");
        assertEquals(stake.getHash(), seated.get(0).getBlockHash());
        assertEquals(stakeTx, seated.get(0).getTxHash());
        assertEquals(hex(creds), hex(seated.get(0).getWithdrawalCredentials()));
        assertEquals(activation, seated.get(0).getActivatedEpoch());

        List<StakeRecord> decoded = SlotService.getBoundaryValidatorSnapshot(611L,
                floorBeacon.getHash(), f.store, slots);
        assertEquals(1, decoded.size(), "frozen snapshot must decode");
        StakeRecord snap = decoded.get(0);
        assertEquals(stake.getHash(), snap.getBlockHash(),
                "encoded snapshot must restore the STAKE block identity");
        assertEquals(stakeTx, snap.getTxHash(),
                "encoded snapshot must restore the STAKE tx hash");
        assertEquals(hex(creds), hex(snap.getWithdrawalCredentials()),
                "encoded snapshot must restore withdrawal credentials");
        assertEquals(activation, snap.getActivatedEpoch(),
                "encoded snapshot must restore the activation epoch");
        assertEquals(amount, snap.getAmount());

        // The live C-tip row has since been slashed/exited. Replay must use
        // the decoded basis identity and not these mutable flags.
        StakeRecord cTip = new StakeRecord(pub, amount, creds);
        cTip.setBlockHash(stake.getHash());
        cTip.setTxHash(stakeTx);
        cTip.setActivatedEpoch(activation);
        cTip.setSlashed(true);
        cTip.setExiting(true);
        when(f.store.getStakeDeposit(pub)).thenReturn(cTip);

        StakeBond original = new StakeBond(stake.getHash(), stakeTx, 0, pub, amount, 0L);
        original.setBurnedAt(4904L);
        original.setBurnedBy(leakBeacon.getHash());
        f.bonds.put(pubHex, List.of(original));

        CasperService.CanonicalLeakOutcome outcome =
                CasperService.canonicalLeakOutcome(leakEpoch, leakBeacon, f.store, f.params);
        assertTrue(outcome.available(), outcome.deferReason());
        assertTrue(outcome.leakActive(), "leak epoch must be active");
        assertEquals(amount, outcome.basis().get(pubHex));
        BigInteger nominal = InactivityLeakMath.delta(amount,
                outcome.delayCanonical(), slots);
        BigInteger reduced = amount.subtract(nominal);
        assertTrue(reduced.signum() > 0);
        CasperService.CanonicalLeakDelta delta = outcome.deltas().get(pubHex);
        assertNotNull(delta, "encoded snapshot basis must produce a delta");
        String expected = expectedValueRealLeakRecord(amount, reduced, nominal,
                leakBeacon.getHash(), CasperService.canonicalLeakMintTxHash(leakEpoch, pub),
                reduced, activation, creds, f.params, List.of(original));
        assertEquals(expected, delta.recordValue(),
                "canonical record bytes must match a simulated live apply");
    }

    @Test
    void encodedValidatorSnapshotPreservesSeedIdentityForBoundaryReplacement()
            throws Exception {
        long slots = 8L;
        Fixture f = new Fixture(params(slots));
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        byte[] creds = validator.getPubKeyHash();
        BigInteger seedAmount = StakeService.MIN_STAKE;
        BigInteger replacementAmount = StakeService.MIN_STAKE.multiply(BigInteger.valueOf(2));

        Block floorBeacon = f.beacon(f.genesis, f.genesis, 4900L, 4900L * slots, List.of());
        f.recordConfirmed(floorBeacon, List.of());
        Block replacement = BranchFactTestSupport.stakeBlock(f.params, floorBeacon, validator,
                replacementAmount, 20L);
        f.putBlock(replacement, 4904L, -1L, true);
        Block leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 4904L * slots,
                List.of(replacement.getHash()));
        f.recordConfirmed(leakBeacon, List.of(replacement));
        Block c = f.beacon(leakBeacon, leakBeacon, 4912L, 4912L * slots, List.of());
        f.recordConfirmed(c, List.of());
        long leakEpoch = 4904L / slots - 1L;

        StakeRecord seed = new StakeRecord(pub, seedAmount, creds);
        seed.setTxHash(GenesisValidatorSeeds.seedMarker(pub));
        seed.setActivatedEpoch(0L);
        installValidatorSnapshot(f, 611L, floorBeacon, 612L, seed);
        f.activeStakes.clear();

        List<StakeRecord> seated = SlotService.seatValidatorsForEpoch(leakEpoch, leakBeacon,
                f.store, slots);
        assertEquals(1, seated.size(),
                "seat read must resolve the encoded seed snapshot row");
        assertNull(seated.get(0).getBlockHash(), "seed basis must stay block-less");
        assertEquals(GenesisValidatorSeeds.seedMarker(pub), seated.get(0).getTxHash(),
                "encoded seed snapshot must restore the seed marker");
        assertEquals(hex(creds), hex(seated.get(0).getWithdrawalCredentials()));
        assertEquals(0L, seated.get(0).getActivatedEpoch());

        List<StakeRecord> decoded = SlotService.getBoundaryValidatorSnapshot(611L,
                floorBeacon.getHash(), f.store, slots);
        assertEquals(1, decoded.size(), "frozen seed snapshot must decode");
        assertNull(decoded.get(0).getBlockHash(), "seed basis must stay block-less");
        assertEquals(GenesisValidatorSeeds.seedMarker(pub), decoded.get(0).getTxHash(),
                "encoded seed snapshot must restore the seed marker");
        assertEquals(hex(creds), hex(decoded.get(0).getWithdrawalCredentials()));
        assertEquals(0L, decoded.get(0).getActivatedEpoch());

        // The C-tip row is the replacement STAKE (post-boundary identity).
        StakeRecord cTip = new StakeRecord(pub, replacementAmount, creds);
        cTip.setBlockHash(replacement.getHash());
        cTip.setTxHash(replacement.getTransactions().get(0).getHash());
        cTip.setActivatedEpoch(0L);
        when(f.store.getStakeDeposit(pub)).thenReturn(cTip);
        StakeBond replacementBond = new StakeBond(replacement.getHash(),
                replacement.getTransactions().get(0).getHash(), 0, pub, replacementAmount, 0L);
        replacementBond.setBurnedAt(4904L);
        replacementBond.setBurnedBy(leakBeacon.getHash());
        f.bonds.put(pubHex, List.of(replacementBond));

        CasperService.CanonicalLeakOutcome outcome =
                CasperService.canonicalLeakOutcome(leakEpoch, leakBeacon, f.store, f.params);
        assertTrue(outcome.available(), outcome.deferReason());
        assertTrue(outcome.leakActive(), "leak epoch must be active");
        BigInteger nominal = InactivityLeakMath.delta(seedAmount,
                outcome.delayCanonical(), slots);
        BigInteger reduced = replacementAmount.subtract(nominal);
        assertTrue(reduced.signum() > 0);
        CasperService.CanonicalLeakDelta delta = outcome.deltas().get(pubHex);
        assertNotNull(delta, "seed replacement delta must derive from encoded snapshot");
        assertEquals(nominal, delta.applied());
        assertEquals(reduced, delta.reduced());
        String expected = expectedValueRealLeakRecord(seedAmount, reduced, nominal,
                leakBeacon.getHash(), CasperService.canonicalLeakMintTxHash(leakEpoch, pub),
                reduced, 0L, creds, f.params, List.of(replacementBond));
        assertEquals(expected, delta.recordValue(),
                "seed replacement must replace, not add to, the boundary STAKE");
        assertFalse(delta.recordValue().contains(":" + seedAmount.add(replacementAmount) + ":"));
    }

    @Test
    void fallbackSeatRowClearsPostBoundaryLifecycleFlagsForBoundaryTopUp() throws Exception {
        long slots = 8L;
        Fixture f = new Fixture(params(slots));
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        byte[] creds = validator.getPubKeyHash();
        BigInteger baselineAmount = StakeService.MIN_STAKE;
        BigInteger topUpAmount = StakeService.MIN_STAKE;

        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                baselineAmount, 10L);
        f.putBlock(stake, 50L, -1L, true);
        Sha256Hash stakeTx = stake.getTransactions().get(0).getHash();
        Block oldBeacon = f.beacon(f.genesis, f.genesis, 100L, 800L,
                List.of(stake.getHash()));
        f.recordConfirmed(oldBeacon, List.of(stake));
        Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L, List.of());
        f.recordConfirmed(floorBeacon, List.of());
        Block topUp = BranchFactTestSupport.stakeBlock(f.params, floorBeacon, validator,
                topUpAmount, 20L);
        f.putBlock(topUp, 4904L, -1L, true);
        Block leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 39_232L,
                List.of(topUp.getHash()));
        f.recordConfirmed(leakBeacon, List.of(topUp));
        Block c = f.beacon(leakBeacon, leakBeacon, 4912L, 39_296L, List.of());
        f.recordConfirmed(c, List.of());
        long leakEpoch = 4904L / slots - 1L;

        // Fallback row from the ancestry reader: correct amount/identity but
        // C-tip lifecycle columns already mutated after the epoch boundary.
        StakeRecord fallbackRow = new StakeRecord(pub, baselineAmount, creds);
        fallbackRow.setBlockHash(stake.getHash());
        fallbackRow.setTxHash(stakeTx);
        fallbackRow.setActivatedEpoch(0L);
        fallbackRow.setSlashed(true);
        fallbackRow.setExiting(true);
        when(f.store.getActiveStakeDepositsOnAncestry(anyLong(), any(Sha256Hash.class)))
                .thenAnswer(inv -> {
                    Sha256Hash anchor = inv.getArgument(1);
                    if (anchor.equals(floorBeacon.getHash())) {
                        return new ArrayList<>();
                    }
                    if (anchor.equals(leakBeacon.getHash())) {
                        return new ArrayList<>(List.of(fallbackRow));
                    }
                    return new ArrayList<>();
                });

        List<StakeRecord> seat = SlotService.seatValidatorsForEpoch(leakEpoch, leakBeacon,
                f.store, slots);
        assertEquals(1, seat.size(), "fixture must take the non-snapshot fallback seat path");
        assertFalse(seat.get(0).isSlashed(),
                "fallback seat row must not carry the node-local slashed column");
        assertFalse(seat.get(0).isExiting(),
                "fallback seat row must not carry the node-local exiting column");

        StakeBond original = new StakeBond(stake.getHash(), stakeTx, 0, pub,
                baselineAmount, 0L);
        original.setBurnedAt(4904L);
        original.setBurnedBy(leakBeacon.getHash());
        StakeBond topUpBond = new StakeBond(topUp.getHash(),
                topUp.getTransactions().get(0).getHash(), 0, pub, topUpAmount, 0L);
        topUpBond.setBurnedAt(4904L);
        topUpBond.setBurnedBy(leakBeacon.getHash());
        f.bonds.put(pubHex, List.of(original, topUpBond));

        CasperService.CanonicalLeakOutcome outcome =
                CasperService.canonicalLeakOutcome(leakEpoch, leakBeacon, f.store, f.params);
        assertTrue(outcome.available(), outcome.deferReason());
        assertTrue(outcome.leakActive(), "leak epoch must be active");
        BigInteger nominal = InactivityLeakMath.delta(baselineAmount,
                outcome.delayCanonical(), slots);
        BigInteger current = baselineAmount.add(topUpAmount);
        BigInteger reduced = current.subtract(nominal);
        assertTrue(reduced.signum() > 0);
        CasperService.CanonicalLeakDelta delta = outcome.deltas().get(pubHex);
        assertNotNull(delta, "fallback basis must still apply the boundary top-up");
        assertEquals(nominal, delta.applied());
        assertEquals(reduced, delta.reduced());
        String expected = expectedValueRealLeakRecord(baselineAmount, reduced, nominal,
                leakBeacon.getHash(), CasperService.canonicalLeakMintTxHash(leakEpoch, pub),
                reduced, 0L, creds, f.params, List.of(original, topUpBond));
        assertEquals(expected, delta.recordValue(),
                "post-boundary C-tip flags must not skip the top-up transition");
    }

    @Test
    void fallbackSeatRowHydratesSeedIdentityReplacedAfterBasis() throws Exception {
        long slots = 8L;
        String prevSeeds = System.getProperty(GenesisValidatorSeeds.PROPERTY);
        try {
            Fixture f = new Fixture(params(slots));
            PQKey validator = PQKey.createNew();
            byte[] pub = validator.getPubKey();
            String pubHex = hex(pub);
            byte[] creds = validator.getPubKeyHash();
            BigInteger seedAmount = StakeService.MIN_STAKE;
            BigInteger replacementAmount = StakeService.MIN_STAKE
                    .multiply(BigInteger.valueOf(2));
            System.setProperty(GenesisValidatorSeeds.PROPERTY,
                    pubHex + ":" + seedAmount);

            Block floorBeacon = f.beacon(f.genesis, f.genesis, 4900L, 39_200L, List.of());
            f.recordConfirmed(floorBeacon, List.of());
            Block replacement = BranchFactTestSupport.stakeBlock(f.params, floorBeacon,
                    validator, replacementAmount, 20L);
            f.putBlock(replacement, 4904L, -1L, true);
            Block leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 39_232L,
                    List.of(replacement.getHash()));
            f.recordConfirmed(leakBeacon, List.of(replacement));
            Block c = f.beacon(leakBeacon, leakBeacon, 4912L, 39_296L, List.of());
            f.recordConfirmed(c, List.of());
            long leakEpoch = 4904L / slots - 1L;

            // Fallback row's identity was mutated to the post-boundary
            // replacement: even its block/tx hash point at the replacement
            // STAKE. The basis is still the configured genesis seed.
            StakeRecord fallbackRow = new StakeRecord(pub, seedAmount, creds);
            fallbackRow.setBlockHash(replacement.getHash());
            fallbackRow.setTxHash(replacement.getTransactions().get(0).getHash());
            fallbackRow.setActivatedEpoch(0L);
            fallbackRow.setSlashed(true);
            fallbackRow.setExiting(true);
            when(f.store.getActiveStakeDepositsOnAncestry(anyLong(),
                    any(Sha256Hash.class))).thenAnswer(inv -> {
                        Sha256Hash anchor = inv.getArgument(1);
                        if (anchor.equals(floorBeacon.getHash())) {
                            return new ArrayList<>();
                        }
                        if (anchor.equals(leakBeacon.getHash())) {
                            return new ArrayList<>(List.of(fallbackRow));
                        }
                        return new ArrayList<>();
                    });

            List<StakeRecord> seat = SlotService.seatValidatorsForEpoch(leakEpoch, leakBeacon,
                    f.store, slots);
            assertEquals(1, seat.size(), "fixture must take the non-snapshot fallback seat path");
            StakeRecord seatRow = seat.get(0);
            assertFalse(seatRow.isSlashed());
            assertFalse(seatRow.isExiting());
            assertEquals(-1L, seatRow.getWithdrawableEpoch());
            assertNull(seatRow.getBlockHash(),
                    "fallback seat row must not carry the post-boundary replacement STAKE identity");
            assertEquals(GenesisValidatorSeeds.seedMarker(pub), seatRow.getTxHash(),
                    "fallback seat row must restore the configured seed marker");
            assertArrayEquals(GenesisValidatorSeeds.withdrawalCredentials(pub),
                    seatRow.getWithdrawalCredentials(),
                    "fallback seat row must restore the configured seed credentials");
            assertEquals(seedAmount, seatRow.getAmount(),
                    "fallback seat row must preserve the configured seed amount");
            assertEquals(0L, seatRow.getActivatedEpoch(),
                    "fallback seat row must restore the genesis-seed activation");
            assertNull(seatRow.getRandaoCommitment(),
                    "seed basis must not inherit the replaced STAKE randao commitment");

            StakeBond replacementBond = new StakeBond(replacement.getHash(),
                    replacement.getTransactions().get(0).getHash(), 0, pub,
                    replacementAmount, 0L);
            replacementBond.setBurnedAt(4904L);
            replacementBond.setBurnedBy(leakBeacon.getHash());
            f.bonds.put(pubHex, List.of(replacementBond));

            CasperService.CanonicalLeakOutcome outcome =
                    CasperService.canonicalLeakOutcome(leakEpoch, leakBeacon, f.store, f.params);
            assertTrue(outcome.available(), outcome.deferReason());
            assertTrue(outcome.leakActive(), "leak epoch must be active");
            BigInteger nominal = InactivityLeakMath.delta(seedAmount,
                    outcome.delayCanonical(), slots);
            BigInteger reduced = replacementAmount.subtract(nominal);
            assertTrue(reduced.signum() > 0);
            CasperService.CanonicalLeakDelta delta = outcome.deltas().get(pubHex);
            assertNotNull(delta, "mutated fallback identity must still replay as a seed replacement");
            assertEquals(nominal, delta.applied());
            assertEquals(reduced, delta.reduced());
            String expected = expectedValueRealLeakRecord(seedAmount, reduced, nominal,
                    leakBeacon.getHash(), CasperService.canonicalLeakMintTxHash(leakEpoch, pub),
                    reduced, 0L, creds, f.params, List.of(replacementBond));
            assertEquals(expected, delta.recordValue(),
                    "seed replacement arithmetic must use the configured seed, not the mutated C-tip row");
            assertFalse(delta.recordValue().contains(":" + seedAmount.add(replacementAmount) + ":"));
        } finally {
            if (prevSeeds == null) {
                System.clearProperty(GenesisValidatorSeeds.PROPERTY);
            } else {
                System.setProperty(GenesisValidatorSeeds.PROPERTY, prevSeeds);
            }
        }
    }

    @Test
    void fallbackSeatRowHydratesActiveGenerationIdentity() throws Exception {
        long slots = 8L;
        Fixture f = new Fixture(params(slots));
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        BigInteger originalAmount = StakeService.MIN_STAKE;
        BigInteger replacementAmount = StakeService.MIN_STAKE.multiply(BigInteger.valueOf(2));

        Block original = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                originalAmount, 10L);
        f.putBlock(original, 50L, -1L, true);
        Sha256Hash originalTx = original.getTransactions().get(0).getHash();
        Block oldBeacon = f.beacon(f.genesis, f.genesis, 100L, 800L,
                List.of(original.getHash()));
        f.recordConfirmed(oldBeacon, List.of(original));
        Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L, List.of());
        f.recordConfirmed(floorBeacon, List.of());
        Block replacement = BranchFactTestSupport.stakeBlock(f.params, floorBeacon, validator,
                replacementAmount, 20L);
        f.putBlock(replacement, 4904L, -1L, true);
        Block leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 39_232L,
                List.of(replacement.getHash()));
        f.recordConfirmed(leakBeacon, List.of(replacement));
        Block c = f.beacon(leakBeacon, leakBeacon, 4912L, 39_296L, List.of());
        f.recordConfirmed(c, List.of());
        long leakEpoch = 4904L / slots - 1L;

        // The fallback row was mutated to the post-boundary replacement
        // identity; the active generation at the basis is the original STAKE.
        StakeRecord mutated = new StakeRecord(pub, originalAmount, null);
        mutated.setBlockHash(replacement.getHash());
        mutated.setTxHash(replacement.getTransactions().get(0).getHash());
        mutated.setActivatedEpoch(-1L);
        mutated.setRandaoCommitment(null);
        mutated.setSlashed(true);
        mutated.setExiting(true);
        when(f.store.getActiveStakeDepositsOnAncestry(anyLong(),
                any(Sha256Hash.class))).thenAnswer(inv -> {
                    Sha256Hash anchor = inv.getArgument(1);
                    if (anchor.equals(leakBeacon.getHash())) {
                        return new ArrayList<>(List.of(mutated));
                    }
                    return new ArrayList<>();
                });

        StakeRecord expected = StakeService.stakeRecordFromBlock(original, f.store, f.params);
        assertNotNull(expected, "fixture original STAKE must derive a record");
        List<StakeRecord> seat = SlotService.seatValidatorsForEpoch(leakEpoch, leakBeacon,
                f.store, slots);
        assertEquals(1, seat.size());
        StakeRecord seatRow = seat.get(0);
        assertFalse(seatRow.isSlashed());
        assertFalse(seatRow.isExiting());
        assertEquals(originalAmount, seatRow.getAmount());
        assertEquals(original.getHash(), seatRow.getBlockHash(),
                "fallback seat row must hydrate the basis generation STAKE identity");
        assertEquals(originalTx, seatRow.getTxHash());
        assertArrayEquals(expected.getWithdrawalCredentials(),
                seatRow.getWithdrawalCredentials());
        assertTrue(seatRow.getActivatedEpoch() >= 0,
                "fallback seat row must hydrate the generation activation");
        assertArrayEquals(expected.getRandaoCommitment(), seatRow.getRandaoCommitment(),
                "fallback seat row must hydrate the basis generation RANDAO commitment");
        assertNotNull(seatRow.getRandaoCommitment());
        assertFalse(Arrays.equals(replacement.getTransactions().get(0).getHash().getBytes(),
                seatRow.getTxHash().getBytes()),
                "fallback seat row must not keep the post-boundary replacement tx");
        // Consumer-level parity: the leak replay uses the same canonical row.
        StakeBond bond = new StakeBond(original.getHash(), originalTx, 0, pub,
                originalAmount, 0L);
        bond.setBurnedAt(4904L);
        bond.setBurnedBy(leakBeacon.getHash());
        f.bonds.put(pubHex, List.of(bond));
        CasperService.CanonicalLeakOutcome outcome =
                CasperService.canonicalLeakOutcome(leakEpoch, leakBeacon, f.store, f.params);
        assertTrue(outcome.available(), outcome.deferReason());
        assertTrue(outcome.leakActive());
        assertNotNull(outcome.deltas().get(pubHex),
                "fallback seat identity must feed the same canonical leak consumer");
    }

    @Test
    void boundarySlashWithoutRecordedOutcomeDefersInsteadOfApplying() throws Exception {
        long slots = 8L;
        Fixture f = new Fixture(params(slots));
        PQKey validator = PQKey.createNew();
        byte[] pub = validator.getPubKey();
        String pubHex = hex(pub);
        byte[] creds = validator.getPubKeyHash();
        BigInteger amount = StakeService.MIN_STAKE;

        Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                amount, 10L);
        f.putBlock(stake, 50L, -1L, true);
        Sha256Hash stakeTx = stake.getTransactions().get(0).getHash();
        Block oldBeacon = f.beacon(f.genesis, f.genesis, 100L, 800L,
                List.of(stake.getHash()));
        f.recordConfirmed(oldBeacon, List.of(stake));
        Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L, List.of());
        f.recordConfirmed(floorBeacon, List.of());

        long slashBurn = 4903L;
        Block slash = slashingBlock(f.params, floorBeacon, pub, 20L, h(600).getBytes());
        setActionFact(f, slash, actionFact('L', pub));
        f.putBlock(slash, 4904L, -1L, true);
        Block leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 39_232L,
                List.of(slash.getHash()));
        f.recordConfirmed(leakBeacon, List.of(slash));
        Block c = f.beacon(leakBeacon, leakBeacon, 4912L, 39_296L, List.of());
        f.recordConfirmed(c, List.of());

        long leakEpoch = 4904L / slots - 1L;
        StakeRecord active = new StakeRecord(pub, amount, creds);
        active.setBlockHash(stake.getHash());
        active.setTxHash(stakeTx);
        active.setActivatedEpoch(0L);
        f.activeStakes.add(active);
        StakeBond original = new StakeBond(stake.getHash(), stakeTx, 0, pub, amount, 0L);
        original.setBurnedAt(slashBurn);
        original.setBurnedBy(slash.getHash());
        f.bonds.put(pubHex, List.of(original));
        // Deliberately no slashout/<leakBeacon>|<slash> outcome row.

        CasperService.CanonicalLeakOutcome outcome =
                CasperService.canonicalLeakOutcome(leakEpoch, leakBeacon, f.store, f.params);
        assertTrue(outcome.available(), outcome.deferReason());
        assertTrue(outcome.leakActive(), "boundary leak epoch must be active");
        assertNull(outcome.deltas().get(pubHex),
                "missing slash outcome must not fabricate an applied slash");
        String defer = outcome.deltaDeferReasons().get(pubHex);
        assertNotNull(defer, "missing slash outcome must defer the delta: "
                + outcome.deltaDeferReasons());
        assertTrue(defer.contains("slash-outcome-unavailable"), defer);

        String key = "delta_" + leakEpoch + "_" + pubHex;
        byte[] value = "v2:1:0:1".getBytes(StandardCharsets.UTF_8);
        SnapshotStateCollector.Result r = collector(f,
                List.of(posRow("leak", key, value))).collect(c.getHash());
        assertFalse(hasLeaf(r.moduleLeaves().get("stake"),
                posLeaf("leak", key, value)));
        assertTrue(r.deferred().stream().anyMatch(d -> d.contains("pos_state:leak")),
                "collector must defer the delta row: " + r.deferred().toString());
    }

    @Test
    void leakBondResolutionFailsClosedOnUnknownCreationState() throws Exception {
        long slots = 8L;
        for (String mode : List.of("position", "ancestry", "kind")) {
            Fixture f = new Fixture(params(slots));
            PQKey validator = PQKey.createNew();
            byte[] pub = validator.getPubKey();
            String pubHex = hex(pub);
            byte[] creds = validator.getPubKeyHash();
            BigInteger amount = StakeService.MIN_STAKE;

            Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis, validator,
                    amount, 10L);
            f.putBlock(stake, 50L, -1L, true);
            Sha256Hash stakeTx = stake.getTransactions().get(0).getHash();
            Block oldBeacon = f.beacon(f.genesis, f.genesis, 100L, 800L,
                    List.of(stake.getHash()));
            f.recordConfirmed(oldBeacon, List.of(stake));
            Block floorBeacon = f.beacon(oldBeacon, oldBeacon, 4900L, 39_200L, List.of());
            f.recordConfirmed(floorBeacon, List.of());
            Block leakBeacon = f.beacon(floorBeacon, floorBeacon, 4904L, 39_232L, List.of());
            f.recordConfirmed(leakBeacon, List.of());
            Block c = f.beacon(leakBeacon, leakBeacon, 4912L, 39_296L, List.of());
            f.recordConfirmed(c, List.of());
            long leakEpoch = 4904L / slots - 1L;

            StakeRecord active = new StakeRecord(pub, amount, creds);
            active.setBlockHash(stake.getHash());
            active.setTxHash(stakeTx);
            active.setActivatedEpoch(0L);
            f.activeStakes.add(active);

            Block creation;
            if (mode.equals("position")) {
                creation = Block.createBlock(f.params, floorBeacon, floorBeacon);
                creation.setBlockType(BlockType.BLOCKTYPE_BEACON);
                f.putBlock(creation, -1L, -1L, false);
            } else if (mode.equals("ancestry")) {
                creation = f.beacon(f.genesis, f.genesis, 120L, 960L, List.of());
            } else {
                creation = Block.createBlock(f.params, floorBeacon, floorBeacon);
                creation.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
                f.putBlock(creation, 60L, -1L, false);
            }
            f.bonds.put(pubHex, List.of(
                    new StakeBond(creation.getHash(), stakeTx, 0, pub, amount, 0L)));

            CasperService.CanonicalLeakOutcome outcome =
                    CasperService.canonicalLeakOutcome(leakEpoch, leakBeacon, f.store, f.params);
            assertTrue(outcome.available(), mode + ": " + outcome.deferReason());
            assertTrue(outcome.leakActive(), mode + ": leak epoch must be active");
            assertNull(outcome.deltas().get(pubHex),
                    mode + ": unknown bond state must not emit a delta");
            String defer = outcome.deltaDeferReasons().get(pubHex);
            assertNotNull(defer, mode + ": missing defer reason: "
                    + outcome.deltaDeferReasons());
            assertTrue(defer.contains("leak-bond-creation"), mode + ": defer=" + defer);

            String key = "delta_" + leakEpoch + "_" + pubHex;
            byte[] value = "v2:1:0:1".getBytes(StandardCharsets.UTF_8);
            SnapshotStateCollector.Result r = collector(f,
                    List.of(posRow("leak", key, value))).collect(c.getHash());
            assertFalse(hasLeaf(r.moduleLeaves().get("stake"),
                    posLeaf("leak", key, value)), mode);
            assertTrue(r.deferred().stream().anyMatch(d -> d.contains("pos_state:leak")),
                    mode + ": collector must defer the delta row: " + r.deferred());
        }
    }

    @Test
    void consecutiveAboveFloorLeakEpochsAuthenticateFloorBaselineAndMatchFullNode()
            throws Exception {
        long slots = 32L;
        for (boolean withTopUp : new boolean[] {false, true}) {
            for (boolean withSlash : new boolean[] {false, true}) {
                Fixture f = new Fixture(params(slots));
                PQKey validator = PQKey.createNew();
                byte[] pub = validator.getPubKey();
                String pubHex = hex(pub);
                byte[] creds = validator.getPubKeyHash();

                Block stake = BranchFactTestSupport.stakeBlock(f.params, f.genesis,
                        validator, StakeService.MIN_STAKE, 10L);
                f.putBlock(stake, 50L, -1L, true);
                Sha256Hash stakeTx = stake.getTransactions().get(0).getHash();
                byte[] stakeTxHash = stakeTx.getBytes();

                Block floorBeacon = f.beacon(f.genesis, f.genesis, 160L, 160L * slots,
                        List.of(stake.getHash()));
                f.recordConfirmed(floorBeacon, List.of(stake));
                // Leak epochs 5, 6 and 7 have canonical boundaries at
                // chainlengths 192, 224 and 256: three consecutive above-floor
                // inactivity-leak applications.
                Block b5 = f.beacon(floorBeacon, floorBeacon, 192L, 192L * slots,
                        List.of());
                f.recordConfirmed(b5, List.of());
                Block b6 = f.beacon(b5, b5, 224L, 224L * slots, List.of());
                f.recordConfirmed(b6, List.of());
                Block b7 = f.beacon(b6, b6, 256L, 256L * slots, List.of());
                f.recordConfirmed(b7, List.of());

                // Historical per-epoch active basis: the amount left after
                // the previous above-floor leak epoch (delays 5/6/7 at 32
                // slots).
                BigInteger baselineAmount = StakeService.MIN_STAKE;
                BigInteger d5 = InactivityLeakMath.delta(baselineAmount, 5L, slots);
                BigInteger after5 = baselineAmount.subtract(d5);
                BigInteger d6 = InactivityLeakMath.delta(after5, 6L, slots);
                BigInteger after6 = after5.subtract(d6);
                BigInteger d7 = InactivityLeakMath.delta(after6, 7L, slots);
                BigInteger after7 = after6.subtract(d7);
                assertTrue(after7.signum() > 0,
                        "fixture leaks must leave a positive stake");

                Map<Long, BigInteger> basisByEpoch = Map.of(5L, baselineAmount,
                        6L, after5, 7L, after6);
                when(f.store.getActiveStakeDepositsOnAncestry(anyLong(),
                        any(Sha256Hash.class))).thenAnswer(inv -> {
                            long epoch = (Long) inv.getArgument(0);
                            BigInteger amount = basisByEpoch.getOrDefault(epoch,
                                    baselineAmount);
                            StakeRecord r = new StakeRecord(pub, amount, null);
                            r.setBlockHash(stake.getHash());
                            r.setTxHash(stakeTx);
                            r.setActivatedEpoch(0);
                            return new ArrayList<>(List.of(r));
                        });

                Block aboveBase = b7;
                Block topUp = null;
                if (withTopUp) {
                    topUp = BranchFactTestSupport.stakeBlock(f.params, b7, validator,
                            StakeService.MIN_STAKE, 20L);
                    f.putBlock(topUp, 258L, -1L, true);
                    Block topUpBeacon = f.beacon(b7, b7, 260L, 260L * slots,
                            List.of(topUp.getHash()));
                    f.recordConfirmed(topUpBeacon, List.of(topUp));
                    aboveBase = topUpBeacon;
                }
                Block slash = null;
                Block slashBeacon = null;
                long burn = -1L;
                if (withSlash) {
                    burn = 263L;
                    slash = slashingBlock(f.params, aboveBase, pub, burn,
                            h(600).getBytes());
                    setActionFact(f, slash, actionFact('L', pub));
                    f.putBlock(slash, burn, -1L, true);
                    slashBeacon = f.beacon(aboveBase, aboveBase, 264L, 264L * slots,
                            List.of(slash.getHash()));
                    f.recordConfirmed(slashBeacon, List.of(slash));
                }
                Block c = f.beacon(withSlash ? slashBeacon : aboveBase,
                        withSlash ? slashBeacon : aboveBase, 266L, 266L * slots,
                        List.of());
                f.recordConfirmed(c, List.of());

                BigInteger storedAmount = after7;
                if (withTopUp) {
                    storedAmount = storedAmount.add(StakeService.MIN_STAKE);
                }

                // The live row at C is the fully leaked amount; canonical
                // per-epoch replay must not clamp earlier reductions to it.
                StakeRecord cTip = new StakeRecord(pub, storedAmount, creds);
                cTip.setBlockHash(stake.getHash());
                cTip.setTxHash(stakeTx);
                cTip.setActivatedEpoch(0);
                when(f.store.getStakeDeposit(pub)).thenReturn(cTip);

                // Model the leak bond swap sequence on the C-tip bond table:
                // each boundary burns the prior live bond and mints the reduced
                // replacement at the boundary beacon.
                StakeBond originalBond = new StakeBond(stake.getHash(), stakeTx, 0, pub,
                        baselineAmount, 0L);
                originalBond.setBurnedAt(192L);
                originalBond.setBurnedBy(b5.getHash());
                StakeBond replacement5 = new StakeBond(b5.getHash(),
                        CasperService.canonicalLeakMintTxHash(5L, pub), 0, pub, after5, 0L);
                replacement5.setBurnedAt(224L);
                replacement5.setBurnedBy(b6.getHash());
                StakeBond replacement6 = new StakeBond(b6.getHash(),
                        CasperService.canonicalLeakMintTxHash(6L, pub), 0, pub, after6, 0L);
                replacement6.setBurnedAt(256L);
                replacement6.setBurnedBy(b7.getHash());
                StakeBond replacement7 = new StakeBond(b7.getHash(),
                        CasperService.canonicalLeakMintTxHash(7L, pub), 0, pub, after7, 0L);
                f.bonds.put(pubHex, List.of(originalBond, replacement5, replacement6,
                        replacement7));

                BigInteger[] nominal = {d5, d6, d7};
                BigInteger[] expectedPre = {baselineAmount, after5, after6};
                BigInteger[] expectedMinted = {after5, after6, after7};
                Block[] boundaries = {b5, b6, b7};
                long[] delays = {5L, 6L, 7L};
                for (int i = 0; i < 3; i++) {
                    CasperService.CanonicalLeakOutcome outcome =
                            CasperService.canonicalLeakOutcome(5L + i, boundaries[i],
                                    f.store, f.params);
                    assertTrue(outcome.available(), outcome.deferReason());
                    assertTrue(outcome.leakActive(),
                            "leak epoch " + (5 + i) + " must be active");
                    assertEquals(delays[i], outcome.delayCanonical());
                    assertEquals(expectedPre[i], outcome.basis().get(pubHex),
                            "basis at leak epoch " + (5 + i));
                    CasperService.CanonicalLeakDelta delta =
                            outcome.deltas().get(pubHex);
                    assertNotNull(delta, "delta at leak epoch " + (5 + i));
                    assertEquals(nominal[i], delta.applied(),
                            "historical applied reduction at leak epoch "
                                    + (5 + i));
                    assertEquals(expectedMinted[i], delta.minted(),
                            "replacement bond minted at leak epoch " + (5 + i));
                    assertEquals(1, delta.burned().size(),
                            "only the prior live bond burns at leak epoch "
                                    + (5 + i));
                }

                byte[] activationBytes = Long.toString(10L)
                        .getBytes(StandardCharsets.UTF_8);
                f.pos.put("stakeact/" + stake.getHash(), activationBytes);
                if (topUp != null) {
                    f.pos.put("stakeact/" + topUp.getHash(), activationBytes);
                }
                AncestryFold.Derived fullDerived = AncestryFold
                        .walk(c.getHash(), 266L, f.store, f.params).derive(f.store);
                AncestryFold.BranchGeneration gen = null;
                for (AncestryFold.BranchGeneration g : fullDerived.generations()) {
                    if (g != null && pubHex.equals(g.pubkeyHex())) {
                        gen = g;
                    }
                }
                assertNotNull(gen, "full fixture must derive a generation");
                assertEquals(10L, gen.activationEpoch());
                byte[] randao = StakeService.randaoCommitmentFromStakeBlock(stake);
                long withdrawable = withSlash ? gen.withdrawableEpoch() : -1L;
                if (withSlash) {
                    assertTrue(withdrawable >= 0,
                            "above-floor slash must derive withdrawable epoch");
                }

                List<Row> posRows = new ArrayList<>();
                StateTree.Leaf slashLeaf = null;
                StateTree.Leaf branchLeaf = null;
                if (withSlash) {
                    StakeService.CanonicalSlashOutcome canonical =
                            StakeService.canonicalSlashOutcome(slash, pub,
                                    stake.getHash(), slashBeacon.getHash(), burn,
                                    f.store, f.params);
                    assertTrue(canonical.available(), canonical.deferReason());
                    String slashKey = slashBeacon.getHash() + "|"
                            + slash.getHash();
                    String slashValue = slashOutcomeValue("applied", pubHex,
                            stake.getHash().toString(),
                            stakeTotal(topUp).longValueExact(), hex(creds), 10L,
                            -1L, false, true, stakeTx.toString(),
                            canonical.seized().longValueExact(),
                            canonical.penalty().longValueExact(), true, burn,
                            withdrawable, h(601).toString(),
                            slash.getHash().toString());
                    byte[] slashValueBytes =
                            slashValue.getBytes(StandardCharsets.UTF_8);
                    slashLeaf = posLeaf("slashout", slashKey, slashValueBytes);
                    posRows.add(posRow("slashout", slashKey, slashValueBytes));
                    long slashEffective = -1L;
                    for (AncestryFold.LifecycleEvent ev
                            : fullDerived.lifecycleEvents()) {
                        if (ev != null && ev.kind() == 'L' && ev.pubkey() != null
                                && pubHex.equals(hex(ev.pubkey()))) {
                            slashEffective = ev.effectivePosition();
                        }
                    }
                    assertTrue(slashEffective >= 0,
                            "slash lifecycle position must be derived");
                    String branchKey = pubHex + ":" + slashBeacon.getHash();
                    String branchValue = slashEffective + ":" + stake.getHash();
                    byte[] branchValueBytes =
                            branchValue.getBytes(StandardCharsets.UTF_8);
                    branchLeaf = posLeaf("posslash", branchKey, branchValueBytes);
                    posRows.add(posRow("posslash", branchKey, branchValueBytes));
                }

                Row raw = stakeRow(pub, storedAmount, creds, 10L, withSlash,
                        false, withdrawable, stake.getHash().getBytes(),
                        stakeTxHash, false, randao);
                TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS,
                        List.of(raw));
                StateTree.Leaf stakeAtC = stakeLeaf(pub, storedAmount, creds,
                        10L, withSlash, false, withdrawable,
                        stake.getHash().getBytes(), stakeTxHash, false, randao);

                SnapshotStateCollector.Result full = collector(f, posRows,
                        stakeTable).collect(c.getHash());
                String label = "topUp=" + withTopUp + " slash=" + withSlash;
                assertTrue(full.deferred().stream()
                                .noneMatch(d -> d.contains("stake_deposits")
                                        || d.contains("pos_state:slashout")
                                        || d.contains("pos_state:posslash")),
                        label + " full node must not defer: " + full.deferred());
                assertTrue(hasLeaf(full.moduleLeaves().get("stake"), stakeAtC),
                        label + " full node emits stored stake leaf; deferred="
                                + full.deferred());
                if (withSlash) {
                    assertTrue(hasLeaf(full.moduleLeaves().get("stake"), slashLeaf),
                            label + " full node includes slashout; deferred="
                                    + full.deferred());
                    assertTrue(hasLeaf(full.moduleLeaves().get("stake"), branchLeaf),
                            label + " full node includes branch row; deferred="
                                    + full.deferred());
                }

                StateTree.Leaf floorStakeLeaf = stakeLeaf(pub, baselineAmount,
                        creds, 10L, false, false, -1L,
                        stake.getHash().getBytes(), stakeTxHash, false, randao);
                installFloor(f, "stake", 160L, 160L * slots, floorBeacon,
                        List.of(floorStakeLeaf));
                installFloorTerminator(f, floorBeacon, 160L, 160L * slots, 0L, true);

                SnapshotStateCollector.Result floorNode =
                        collector(f, posRows, stakeTable).collect(c.getHash());
                assertTrue(floorNode.deferred().stream()
                                .noneMatch(d -> d.contains("stake_deposits")
                                        || d.contains("pos_state:slashout")
                                        || d.contains("pos_state:posslash")),
                        label + " floor node must not defer: "
                                + floorNode.deferred());
                assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"), stakeAtC),
                        label + " floor node emits stored stake leaf; deferred="
                                + floorNode.deferred());
                if (withSlash) {
                    assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"),
                                    slashLeaf),
                            label + " floor node includes slashout; deferred="
                                    + floorNode.deferred());
                    assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"),
                                    branchLeaf),
                            label + " floor node includes branch row; deferred="
                                    + floorNode.deferred());
                }
                assertSameLeaves(label + " stake row leaves",
                        rowLeavesOnly(full.moduleLeaves().get("stake")),
                        rowLeavesOnly(floorNode.moduleLeaves().get("stake")));
            }
        }
    }

    @Test
    void unreplacedGenesisSeedBranchRowDoesNotDeferOnFloorNode() throws Exception {
        String prevSeeds = System.getProperty(GenesisValidatorSeeds.PROPERTY);
        try {
            for (boolean exit : new boolean[] {true, false}) {
                Fixture f = new Fixture();
                PQKey validator = PQKey.createNew();
                byte[] pub = validator.getPubKey();
                String pubHex = hex(pub);
                long seedAmount = StakeService.MIN_STAKE.longValueExact();
                System.setProperty(GenesisValidatorSeeds.PROPERTY,
                        pubHex + ":" + seedAmount);

                Block floorBeacon = f.beacon(f.genesis, f.genesis, 4900L, 39_200L, List.of());
                f.recordConfirmed(floorBeacon, List.of());
                Block offence = exit
                        ? exitBlock(f.params, floorBeacon, pub, 12L, 4951L)
                        : slashingBlock(f.params, floorBeacon, pub, 4951L, h(700).getBytes());
                setActionFact(f, offence, actionFact(exit ? 'X' : 'L', pub));
                f.putBlock(offence, 4951L, -1L, true);
                Block aboveBeacon = f.beacon(floorBeacon, floorBeacon, 4950L, 39_600L,
                        List.of(offence.getHash()));
                f.recordConfirmed(aboveBeacon, List.of(offence));
                Block c = f.beacon(aboveBeacon, aboveBeacon, 5000L, 40_000L, List.of());
                f.recordConfirmed(c, List.of());

                AncestryFold.Derived fullDerived = AncestryFold
                        .walk(c.getHash(), 5000L, f.store, f.params).derive(f.store);
                char kind = exit ? 'X' : 'L';
                long position = -1L;
                for (AncestryFold.LifecycleEvent ev : fullDerived.lifecycleEvents()) {
                    if (ev != null && ev.kind() == kind && ev.pubkey() != null
                            && pubHex.equals(hex(ev.pubkey()))) {
                        position = ev.effectivePosition();
                    }
                }
                assertTrue(position >= 0, "above-floor seed offence position must be derived");

                String service = exit ? "posexit" : "posslash";
                String key = pubHex + ":" + aboveBeacon.getHash();
                byte[] value = (position + ":" + Sha256Hash.of(pub))
                        .getBytes(StandardCharsets.UTF_8);
                List<Row> posRows = List.of(posRow(service, key, value));
                Row seedRow = stakeRow(pub, BigInteger.valueOf(seedAmount),
                        GenesisValidatorSeeds.withdrawalCredentials(pub), 0L, false, false,
                        -1L, null, GenesisValidatorSeeds.seedMarker(pub).getBytes(), false,
                        null);
                TableSnapshot stakeTable = table("stake_deposits", STAKE_KINDS,
                        List.of(seedRow));

                SnapshotStateCollector.Result full = collector(f, posRows, stakeTable)
                        .collect(c.getHash());
                assertTrue(full.deferred().stream()
                                .noneMatch(d -> d.contains(service)
                                        || d.contains("stake_deposits")),
                        "full node must not defer: " + full.deferred());
                assertTrue(hasLeaf(full.moduleLeaves().get("stake"),
                                posLeaf(service, key, value)),
                        "full node includes the seed branch row; deferred="
                                + full.deferred());

                installFloor(f, "stake", 4900L, 39_200L, floorBeacon, List.of());
                installFloorTerminator(f, floorBeacon, 4900L, 39_200L);
                SnapshotStateCollector.Result floorNode = collector(f, posRows, stakeTable)
                        .collect(c.getHash());
                assertTrue(floorNode.deferred().stream()
                                .noneMatch(d -> d.contains(service)
                                        || d.contains("stake_deposits")),
                        "floor node must not defer: " + floorNode.deferred());
                assertTrue(hasLeaf(floorNode.moduleLeaves().get("stake"),
                                posLeaf(service, key, value)),
                        "floor node includes the seed branch row; deferred="
                                + floorNode.deferred());
                assertSameLeaves(service + " stake row leaves",
                        rowLeavesOnly(full.moduleLeaves().get("stake")),
                        rowLeavesOnly(floorNode.moduleLeaves().get("stake")));
            }
        } finally {
            if (prevSeeds == null) {
                System.clearProperty(GenesisValidatorSeeds.PROPERTY);
            } else {
                System.setProperty(GenesisValidatorSeeds.PROPERTY, prevSeeds);
            }
        }
    }

    // ---------------------------------------------------------------
    // Finding 1: the canonical logical checkpoint epoch is verified
    // against a real reward-ancestry witness, never a vacuous
    // self-comparison against the checkpoint itself.
    // ---------------------------------------------------------------

    @Test
    void missedSlotLogicalEpochRequiresACanonicalWitness() throws Exception {
        Fixture f = new Fixture();
        // 8 slots per epoch, so epoch 3's chainlength boundary is 24. This
        // reward chain skips it (22 -> 23 -> 25): beacon 23 is the first
        // beacon at/below the boundary, i.e. the canonical boundary of
        // logical epoch 3, while chainlength/8 is only 2.
        Block b16 = f.beacon(f.genesis, f.genesis, 16L, 128L, List.of());
        f.recordConfirmed(b16, List.of());
        Block b22 = f.beacon(b16, b16, 22L, 176L, List.of());
        f.recordConfirmed(b22, List.of());
        Block b23 = f.beacon(b22, b22, 23L, 184L, List.of());
        f.recordConfirmed(b23, List.of());
        Block witnessTip = f.beacon(b23, b23, 25L, 200L, List.of());
        f.recordConfirmed(witnessTip, List.of());
        SnapshotSelector.Witness witness = new SnapshotSelector.Witness(
                witnessTip.getHash().getBytes(), 25L);

        // No witness: the missed-slot claim is refused. The old tautological
        // boundary check compared the checkpoint with itself and accepted it.
        assertThrows(TransientCheckException.class,
                () -> collector(f, List.of()).collect(b23.getHash(), 3L),
                "a missed-slot logical epoch without a witness must be refused");
        // A witness that does not cross the epoch boundary proves nothing.
        assertThrows(TransientCheckException.class,
                () -> collector(f, List.of()).collect(b23.getHash(), 3L,
                        new SnapshotSelector.Witness(b23.getHash().getBytes(), 23L)));
        // R1 self-witness forgery: claiming a chainlength above the boundary
        // for the checkpoint itself must be refused because its real
        // chain-state chainlength (23) does not cross the boundary (24).
        assertThrows(TransientCheckException.class,
                () -> collector(f, List.of()).collect(b23.getHash(), 3L,
                        new SnapshotSelector.Witness(b23.getHash().getBytes(), 25L)),
                "a self-witness with a forged chainlength must be refused");
        // A witness whose canonical boundary is another block refuses the claim.
        assertThrows(TransientCheckException.class,
                () -> collector(f, List.of()).collect(b22.getHash(), 3L, witness),
                "block 22 is not the canonical boundary the witness walks to");
        // The derived epoch of a mid-epoch chainlength is accepted without a
        // witness: it asserts no boundary above the checkpoint, and the epoch
        // boundary is the ancestor at chainlength 16.
        SnapshotStateCollector.Result midEpoch = collector(f, List.of())
                .collect(b22.getHash(), 2L);
        assertEquals(2L, midEpoch.checkpoint().epoch());
        // An exact epoch-2 boundary (chainlength 16) may not claim epoch 3.
        assertThrows(TransientCheckException.class,
                () -> collector(f, List.of()).collect(b16.getHash(), 3L),
                "chainlength 16 is an exact epoch-2 boundary, not a missed epoch-3 one");
        // A claim more than one epoch above the derived epoch is refused even
        // with a witness.
        assertThrows(TransientCheckException.class,
                () -> collector(f, List.of()).collect(b22.getHash(), 4L, witness));

        // The checkpoint the witness proves is accepted with logical epoch 3.
        SnapshotStateCollector.Result accepted = collector(f, List.of())
                .collect(b23.getHash(), 3L, witness);
        assertEquals(3L, accepted.checkpoint().epoch(),
                "the floor H| epoch must carry the canonical logical epoch");
        assertEquals(23L, accepted.checkpoint().chainlength());

        // The exact chainlength boundary still works without any witness.
        SnapshotStateCollector.Result exact = collector(f, List.of())
                .collect(b16.getHash(), 2L);
        assertEquals(2L, exact.checkpoint().epoch());
    }

}
