package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembership.MembershipModule;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage.ImageLeaf;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.ImportJournal.StoreEntry;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor.ModuleEntry;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * DB-free crash-matrix coverage of the R24/A.10 snapshot import coordinator
 * using in-memory {@link SnapshotImportStore} and
 * {@link SnapshotImportCoordinator.CoreJournal} implementations.
 */
class SnapshotImportCoordinatorTest {

    // ------------------------------------------------------------------
    // Fixture
    // ------------------------------------------------------------------

    private static final long CL = 5000L;
    private static final long SLOT = 4000L;
    private static final long EPOCH = 625L;
    private static final long ANCHOR_CL = SnapshotConstants.expectedHeaderAnchorChainlength(CL);

    private record Fixture(byte[] snapshotId, byte[] commitment, byte[] checkpointHash,
            byte[] stateRoot, byte[] coverageDigest, SnapshotFloor floor,
            FloorMembership membership, Map<String, FloorMembershipImage> images,
            HeaderChainAnchor anchor, FloorTerminator terminator, List<StagedRow> coreRows,
            List<StagedRow> lookbackRows, SnapshotFloorVerifier.LookbackEvidence evidence,
            SnapshotImportCoordinator.ChainExpectation expectation) {
        List<StagedRow> rows() {
            List<StagedRow> all = new ArrayList<>(coreRows);
            all.addAll(lookbackRows);
            return List.copyOf(all);
        }
    }

    private static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 31 + i + 1);
        }
        return out;
    }

    private static Fixture fixture() {
        return buildFixture(CL, EPOCH, SLOT, hash(1), hash(2), hash(3), hash(5), hash(6), hash(7),
                hash(8), hash(21), 9);
    }

    /**
     * Builds a complete verified floor bundle fixture: a {@code core} module
     * with two {@code pos_state:attestation} rows and the {@code lookback}
     * module with the authenticated {@code finality}, {@code floorterm} and
     * checkpoint-epoch {@code ckpt} entries. The staged rows are exactly the
     * union of the membership-image leaves.
     */
    private static Fixture buildFixture(long cl, long epoch, long slot, byte[] paramsDigest,
            byte[] genesisHash, byte[] checkpointHash, byte[] snapshotId, byte[] commitment,
            byte[] coverageDigest, byte[] headerChainDigest, byte[] manifestSeed,
            int valueSeed) {
        byte[] keyBytes = new StateCodec.Writer().str("demo-key").toBytes();
        byte[] leafValue = new byte[] { (byte) valueSeed, 8, 7, 6 };
        byte[] keyBytes2 = new StateCodec.Writer().str("demo-key-2").toBytes();
        byte[] leafValue2 = new byte[] { 1, 2, 3 };
        String domainTag = "pos_state:attestation";
        Map<String, List<StateTree.Leaf>> modules = new LinkedHashMap<>();
        List<StateTree.Leaf> core = new ArrayList<>();
        core.add(new StateTree.Leaf(StateTree.keyMaterial(domainTag, keyBytes), leafValue));
        core.add(new StateTree.Leaf(StateTree.keyMaterial(domainTag, keyBytes2), leafValue2));
        modules.put("core", core);

        LookbackCodec.FinalityEntry finality = new LookbackCodec.FinalityEntry(epoch - 1,
                hash(valueSeed + 30), true);
        LookbackCodec.CkptEntry ckpt = new LookbackCodec.CkptEntry(epoch, checkpointHash, cl,
                true, false);
        byte[] finalizedHash = finality.highestFinalizedCheckpointHash;
        LookbackCodec.CkptEntry finalizedCkpt = new LookbackCodec.CkptEntry(epoch - 1,
                finalizedHash, (epoch - 1) * 8L, true, true);
        LookbackCodec.JustEntry checkpointJust = new LookbackCodec.JustEntry(epoch, epoch - 1,
                finalizedHash, epoch, checkpointHash, true);
        long finalizedSourceEpoch = epoch - 1 > 0 ? epoch - 2 : -1L;
        LookbackCodec.JustEntry finalizedJust = new LookbackCodec.JustEntry(epoch - 1,
                finalizedSourceEpoch,
                finalizedSourceEpoch >= 0 ? hash(valueSeed + 31) : new byte[32],
                epoch - 1, finalizedHash, true);
        LookbackCodec.FloorTermEntry floorTerm =
                new LookbackCodec.FloorTermEntry(List.of(), List.of(), List.of());
        long anchorCl = SnapshotConstants.expectedHeaderAnchorChainlength(cl, 8L);
        LookbackCodec.HdrchainEntry hdrchain = new LookbackCodec.HdrchainEntry(anchorCl,
                headerChainDigest);
        List<StateTree.Leaf> lookback = new ArrayList<>();
        lookback.add(finality.toLeaf());
        lookback.add(hdrchain.toLeaf());
        lookback.add(ckpt.toLeaf());
        lookback.add(finalizedCkpt.toLeaf());
        lookback.add(checkpointJust.toLeaf());
        lookback.add(finalizedJust.toLeaf());
        lookback.add(floorTerm.toLeaf());
        modules.put("lookback", lookback);

        List<ModuleEntry> floorModules = new ArrayList<>();
        List<MembershipModule> membershipModules = new ArrayList<>();
        Map<String, FloorMembershipImage> images = new LinkedHashMap<>();
        for (Map.Entry<String, List<StateTree.Leaf>> e : modules.entrySet()) {
            String moduleName = e.getKey();
            String namespace = StateSnapshotBuilder.namespaceForModule(moduleName);
            List<StateTree.Leaf> leaves = new ArrayList<>(e.getValue());
            leaves.sort((a, b) -> StateCodec.compareUnsigned(a.keyHash(namespace),
                    b.keyHash(namespace)));
            byte[] moduleRoot = StateTree.root(namespace, leaves);
            List<ImageLeaf> imageLeaves = new ArrayList<>(leaves.size());
            List<byte[]> keyHashes = new ArrayList<>(leaves.size());
            for (StateTree.Leaf leaf : leaves) {
                imageLeaves.add(new ImageLeaf(leaf.keyMaterial(), leaf.valueHash()));
                keyHashes.add(leaf.keyHash(namespace));
            }
            FloorMembershipImage image = new FloorMembershipImage(moduleRoot,
                    imageLeaves.size(), imageLeaves);
            long imageBytes = FloorMembershipImage.encodedSize(image.leaves);
            byte[] keySetDigest = SnapshotRecords.keySetDigest(moduleName, imageLeaves.size(),
                    keyHashes);
            floorModules.add(new ModuleEntry(moduleName, 1L, moduleRoot, manifestSeed,
                    imageLeaves.size(), 1L));
            membershipModules.add(new MembershipModule(moduleName, moduleRoot,
                    imageLeaves.size(), imageBytes, keySetDigest));
            images.put(moduleName, image);
        }
        byte[] stateRoot = SnapshotRecords.stateRoot(floorModules);
        SnapshotFloor floor = new SnapshotFloor(SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L,
                paramsDigest, 7L, "bigt-test", genesisHash, checkpointHash, cl, slot, epoch,
                stateRoot, snapshotId, commitment, coverageDigest, floorModules, anchorCl,
                headerChainDigest, SnapshotFloor.FLOOR_SOURCE_SNAPSHOT,
                SnapshotFloor.FLAG_VERIFIED);
        FloorMembership membership = new FloorMembership(stateRoot, coverageDigest, cl,
                membershipModules);
        HeaderChainAnchor anchor = new HeaderChainAnchor(cl, checkpointHash, anchorCl,
                headerChainDigest);
        FloorTerminator terminator = new FloorTerminator(
                new FloorTerminator.Header(checkpointHash, cl, epoch, slot, epoch - 1, true),
                List.of(), List.of(), List.of(),
                new FloorTerminator.DigestRow(stateRoot, snapshotId, commitment, coverageDigest));

        List<StagedRow> coreRows = List.of(
                new StagedRow(domainTag, keyBytes, leafValue),
                new StagedRow(domainTag, keyBytes2, leafValue2));
        List<StagedRow> lookbackRows = List.of(
                new StagedRow(LookbackCodec.DOMAIN_FINALITY, new byte[0], finality.valueBytes()),
                new StagedRow(LookbackCodec.DOMAIN_HDRCHAIN, new byte[0], hdrchain.valueBytes()),
                new StagedRow(LookbackCodec.DOMAIN_CKPT, ckpt.keyBytes(), ckpt.valueBytes()),
                new StagedRow(LookbackCodec.DOMAIN_CKPT, finalizedCkpt.keyBytes(),
                        finalizedCkpt.valueBytes()),
                new StagedRow(LookbackCodec.DOMAIN_JUST, checkpointJust.keyBytes(),
                        checkpointJust.valueBytes()),
                new StagedRow(LookbackCodec.DOMAIN_JUST, finalizedJust.keyBytes(),
                        finalizedJust.valueBytes()),
                new StagedRow(LookbackCodec.DOMAIN_FLOORTERM, new byte[0],
                        floorTerm.valueBytes()));
        SnapshotFloorVerifier.LookbackEvidence evidence =
                new SnapshotFloorVerifier.LookbackEvidence(finality, floorTerm, ckpt,
                        checkpointJust, finalizedCkpt, finalizedJust, hdrchain);
        SnapshotImportCoordinator.ChainExpectation expectation =
                new SnapshotImportCoordinator.ChainExpectation(
                        (int) SnapshotConstants.SCHEMA_VERSION_BASELINE, 1, paramsDigest,
                        "bigt-test", 7L, genesisHash, 8L, checkpointHash, cl, slot, epoch);
        return new Fixture(snapshotId, commitment, checkpointHash, stateRoot, coverageDigest,
                floor, membership, images, anchor, terminator, coreRows, lookbackRows,
                evidence, expectation);
    }

    private static SnapshotFloor localFloor() {
        byte[] root = hash(41);
        ModuleEntry module = new ModuleEntry("core", 1L, root, SnapshotRecords.ZERO_HASH, 0L, 0L);
        byte[] stateRoot = SnapshotRecords.stateRoot(List.of(module));
        return new SnapshotFloor(SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L, hash(1), 7L,
                "bigt-test", hash(2), hash(3), CL, SLOT, EPOCH, stateRoot,
                SnapshotRecords.ZERO_HASH, SnapshotRecords.ZERO_HASH, hash(7), List.of(module),
                ANCHOR_CL, hash(8), SnapshotFloor.FLOOR_SOURCE_LOCAL,
                SnapshotFloor.FLAG_VERIFIED);
    }

    private static SnapshotImportCoordinator.ImportRequest request(Fixture f, String... storeNames) {
        Map<String, List<StagedRow>> rows = new LinkedHashMap<>();
        if (storeNames.length == 0) {
            for (String name : List.of("a-store")) {
                rows.put(name, f.rows());
            }
        } else if (storeNames.length == 1) {
            rows.put(storeNames[0], f.rows());
        } else {
            // Split the modules across stores: the first store owns core, the
            // second owns lookback and any further store stages nothing.
            for (int i = 0; i < storeNames.length; i++) {
                rows.put(storeNames[i], i == 0 ? f.coreRows()
                        : (i == 1 ? f.lookbackRows() : List.of()));
            }
        }
        return new SnapshotImportCoordinator.ImportRequest(f.snapshotId(), f.commitment(),
                f.floor().checkpointChainlength, f.floor().checkpointSlot,
                f.floor().checkpointEpoch, f.stateRoot(), f.coverageDigest(), f.floor(),
                f.membership(), f.images(), f.anchor(), f.terminator(),
                f.floor().checkpointEpoch - 1, true, rows, f.evidence(), f.expectation());
    }

    private static Fixture fixtureAt(long cl, long epoch, long slot, int seed) {
        return buildFixture(cl, epoch, slot, hash(seed), hash(seed + 1), hash(seed + 2),
                hash(seed + 4), hash(seed + 5), hash(seed + 6), hash(seed + 7),
                hash(seed + 20), seed);
    }

    private static ImportJournal activeJournal(Fixture f, long chainlength, long slot, long epoch) {
        return new ImportJournal(ImportJournal.PHASE_ACTIVE, f.snapshotId(), f.commitment(),
                chainlength, slot, epoch, f.stateRoot(), f.coverageDigest(),
                List.of(new StoreEntry("a-store", 0L, SnapshotRecords.stagedHash(List.of()))));
    }

    private static List<SnapshotImportStore> stores(SnapshotImportStore... stores) {
        return Arrays.asList(stores);
    }

    // ------------------------------------------------------------------
    // In-memory fakes
    // ------------------------------------------------------------------

    private static final class CrashError extends Error {
        private static final long serialVersionUID = 1L;

        CrashError(String message) {
            super(message);
        }
    }

    private static final class FakeStore implements SnapshotImportStore {
        private final String name;
        private final Map<String, Map<String, StagedRow>> staging = new LinkedHashMap<>();
        private final Map<String, Map<String, Long>> ordinals = new LinkedHashMap<>();
        private final Map<String, Map<String, byte[]>> live = new LinkedHashMap<>();
        private AppliedMarker marker;
        int swapCalls;
        boolean crashAfterStage;
        boolean crashBeforeSwap;
        boolean crashInsideSwap;
        boolean crashAfterSwapCommit;
        boolean failStage;
        final List<String> swapOrder;

        FakeStore(String name, List<String> swapOrder) {
            this.name = name;
            this.swapOrder = swapOrder;
        }

        FakeStore(String name) {
            this(name, new ArrayList<>());
        }

        @Override
        public String storeName() {
            return name;
        }

        @Override
        public void stage(byte[] snapshotId, List<StagedRow> rows) throws BlockStoreException {
            if (failStage) {
                failStage = false;
                throw new BlockStoreException("injected staging failure in " + name);
            }
            String sid = hex(snapshotId);
            Map<String, StagedRow> map = staging.computeIfAbsent(sid, k -> new LinkedHashMap<>());
            for (StagedRow row : rows) {
                map.put(row.domain + "\0" + hex(row.leafKey), row);
            }
            recomputeOrdinals(sid);
            if (crashAfterStage) {
                crashAfterStage = false;
                throw new CrashError("crash after staging " + name);
            }
        }

        private void recomputeOrdinals(String sid) {
            Map<String, Long> out = new LinkedHashMap<>();
            Map<String, List<StagedRow>> byDomain = new LinkedHashMap<>();
            for (StagedRow row : staging.getOrDefault(sid, Map.of()).values()) {
                byDomain.computeIfAbsent(row.domain, k -> new ArrayList<>()).add(row);
            }
            for (Map.Entry<String, List<StagedRow>> e : byDomain.entrySet()) {
                List<StagedRow> rows = e.getValue();
                rows.sort((a, b) -> StateCodec.compareUnsigned(a.leafKey, b.leafKey));
                for (int i = 0; i < rows.size(); i++) {
                    out.put(rows.get(i).domain + "\0" + hex(rows.get(i).leafKey), (long) i);
                }
            }
            ordinals.put(sid, out);
        }

        long rowOrdinal(byte[] snapshotId, String domain, byte[] leafKey) {
            Map<String, Long> map = ordinals.get(hex(snapshotId));
            if (map == null) {
                return -1L;
            }
            Long v = map.get(domain + "\0" + hex(leafKey));
            return v == null ? -1L : v;
        }

        @Override
        public void swapStaged(byte[] snapshotId, byte[] checkpointHash,
                long checkpointChainlength) throws BlockStoreException {
            swapCalls++;
            swapOrder.add(name);
            if (crashBeforeSwap) {
                crashBeforeSwap = false;
                throw new CrashError("crash before swap " + name);
            }
            List<StagedRow> rows = stagedRows(hex(snapshotId));
            Map<String, Map<String, byte[]>> nextLive = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, byte[]>> e : live.entrySet()) {
                nextLive.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
            }
            Map<String, List<StagedRow>> byDomain = new LinkedHashMap<>();
            for (StagedRow row : rows) {
                byDomain.computeIfAbsent(row.domain, k -> new ArrayList<>()).add(row);
            }
            for (Map.Entry<String, List<StagedRow>> e : byDomain.entrySet()) {
                Map<String, byte[]> domainRows = new LinkedHashMap<>();
                for (StagedRow row : e.getValue()) {
                    domainRows.put(hex(row.leafKey), row.leafValue.clone());
                }
                nextLive.put(e.getKey(), domainRows);
            }
            AppliedMarker nextMarker = new AppliedMarker(snapshotId, checkpointHash,
                    checkpointChainlength);
            if (crashInsideSwap) {
                crashInsideSwap = false;
                throw new CrashError("crash inside swap transaction " + name);
            }
            live.clear();
            live.putAll(nextLive);
            marker = nextMarker;
            if (crashAfterSwapCommit) {
                crashAfterSwapCommit = false;
                throw new CrashError("crash after swap commit " + name);
            }
        }

        @Override
        public void discardStaging(byte[] snapshotId) {
            staging.remove(hex(snapshotId));
            ordinals.remove(hex(snapshotId));
        }

        @Override
        public void discardOrphanStaging(byte[] snapshotIdOrNull) {
            if (snapshotIdOrNull == null) {
                staging.clear();
                ordinals.clear();
                return;
            }
            String keep = hex(snapshotIdOrNull);
            staging.keySet().removeIf(k -> !k.equals(keep));
            ordinals.keySet().removeIf(k -> !k.equals(keep));
        }

        @Override
        public List<byte[]> listStagedSnapshotIds() {
            List<byte[]> out = new ArrayList<>();
            for (String sid : staging.keySet()) {
                out.add(unhex(sid));
            }
            out.sort(StateCodec::compareUnsigned);
            return out;
        }

        @Override
        public List<StagedRow> readStaged(byte[] snapshotId) {
            return stagedRows(hex(snapshotId));
        }

        private List<StagedRow> stagedRows(String sid) {
            List<StagedRow> out = new ArrayList<>(staging.getOrDefault(sid, Map.of()).values());
            out.sort((a, b) -> {
                int d = StateCodec.compareUnsigned(
                        a.domain.getBytes(StandardCharsets.UTF_8),
                        b.domain.getBytes(StandardCharsets.UTF_8));
                return d != 0 ? d : StateCodec.compareUnsigned(a.leafKey, b.leafKey);
            });
            return out;
        }

        @Override
        public AppliedMarker readAppliedMarker() {
            if (marker == null) {
                return null;
            }
            return new AppliedMarker(marker.appliedSnapshotId, marker.appliedCheckpointHash,
                    marker.appliedCheckpointChainlength);
        }

        @Override
        public void writeAppliedMarker(byte[] snapshotId, byte[] checkpointHash,
                long checkpointChainlength) {
            marker = new AppliedMarker(snapshotId, checkpointHash, checkpointChainlength);
        }

        @Override
        public void clearAppliedMarker() {
            marker = null;
        }

        boolean hasStaging() {
            return !staging.isEmpty();
        }

        int liveDomains() {
            return live.size();
        }

        byte[] liveValue(String domain, byte[] leafKey) {
            Map<String, byte[]> rows = live.get(domain);
            return rows == null ? null : rows.get(hex(leafKey));
        }
    }

    private static final class FakeCoreJournal
            implements SnapshotImportCoordinator.CoreJournal {
        ImportJournal journal;
        SnapshotFloor floor;
        SnapshotImportCoordinator.Completion lastCompletion;
        SnapshotImportCoordinator.Completion pending;
        int completionWrites;
        int crashBeforeSavePhase = -1;
        boolean crashBeforeCompletion;
        boolean crashAfterCompletion;

        @Override
        public ImportJournal loadJournal() {
            return journal;
        }

        @Override
        public void saveJournal(ImportJournal journal) {
            if (crashBeforeSavePhase == journal.phase) {
                crashBeforeSavePhase = -1;
                throw new CrashError("crash before saving journal phase " + journal.phase);
            }
            this.journal = journal;
        }

        @Override
        public void clearJournal() {
            journal = null;
        }

        @Override
        public SnapshotFloor loadFloor() {
            return floor;
        }

        @Override
        public void writeCompletion(SnapshotImportCoordinator.Completion completion) {
            if (crashBeforeCompletion) {
                crashBeforeCompletion = false;
                throw new CrashError("crash during completion transaction");
            }
            lastCompletion = completion;
            floor = completion.floor();
            journal = completion.activeJournal();
            pending = null;
            completionWrites++;
            if (crashAfterCompletion) {
                crashAfterCompletion = false;
                throw new CrashError("crash after completion transaction commit");
            }
        }

        @Override
        public void savePendingCompletion(SnapshotImportCoordinator.Completion completion) {
            pending = completion;
        }

        @Override
        public SnapshotImportCoordinator.Completion loadPendingCompletion() {
            return pending;
        }

        @Override
        public void clearPendingCompletion() {
            pending = null;
        }

        void setActiveJournal(ImportJournal active) {
            journal = active;
        }
    }

    private static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }

    private static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static SnapshotImportCoordinator coordinator(FakeCoreJournal core,
            SnapshotImportStore... stores) {
        return new SnapshotImportCoordinator(core, stores(stores));
    }

    private static void assertMarker(ImportJournal ignored, FakeStore store, Fixture f) {
        SnapshotImportStore.AppliedMarker marker = store.readAppliedMarker();
        assertNotNull(marker);
        assertArrayEquals(f.snapshotId(), marker.appliedSnapshotId);
        assertArrayEquals(f.checkpointHash(), marker.appliedCheckpointHash);
        assertEquals(CL, marker.appliedCheckpointChainlength);
    }

    // ------------------------------------------------------------------
    // Happy path and active completion marker
    // ------------------------------------------------------------------

    @Test
    void importStagesCommitsSwapsAndCompletesInNameOrder() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        List<String> swapOrder = new ArrayList<>();
        FakeStore z = new FakeStore("z-store", swapOrder);
        FakeStore a = new FakeStore("a-store", swapOrder);
        // Unsorted input order must be normalized to UTF-8 name order.
        SnapshotImportCoordinator c = coordinator(core, z, a);

        assertEquals(List.of("a-store", "z-store"),
                c.stores().stream().map(SnapshotImportStore::storeName).toList());
        // Pre-existing orphan staging from an older attempt is cleaned after completion.
        byte[] oldSnapshot = hash(99);
        a.stage(oldSnapshot, List.of(new StagedRow("pos_state:attestation", new byte[] { 7 }, new byte[] { 8 })));

        c.importSnapshot(request(f, "a-store", "z-store"));

        assertEquals(List.of("a-store", "z-store"), swapOrder);
        assertNull(core.journal);
        assertEquals(1, core.completionWrites);
        assertNotNull(core.floor);
        assertArrayEquals(f.stateRoot(), core.lastCompletion.floor().stateRoot);
        assertNotNull(core.lastCompletion.membership());
        assertNotNull(core.lastCompletion.headerChainAnchor());
        assertNotNull(core.lastCompletion.floorTerminator());
        assertMarker(core.journal, a, f);
        assertMarker(core.journal, z, f);
        assertFalse(a.hasStaging());
        assertFalse(z.hasStaging());
        assertNull(a.liveValue("pos_state:attestation", new byte[] { 7 }));
        assertArrayEquals(f.coreRows().get(0).leafValue,
                a.liveValue("pos_state:attestation", f.coreRows().get(0).leafKey));
        assertArrayEquals(f.lookbackRows().get(0).leafValue,
                z.liveValue(LookbackCodec.DOMAIN_FINALITY, new byte[0]));
        assertNull(z.liveValue("pos_state:attestation", f.coreRows().get(0).leafKey),
                "the module partition must keep core rows out of the lookback store");
        assertFalse(c.refusesReadsWhileJournalPreparedOrCommitted());
    }

    @Test
    void activeCompletionMarkerIsLeftForRecoveryWhichClearsAndCleansStaging() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        SnapshotImportCoordinator c = new SnapshotImportCoordinator(core, stores(a, b), true);

        c.importSnapshot(request(f, "a-store", "b-store"));

        assertNotNull(core.journal);
        assertEquals(ImportJournal.PHASE_ACTIVE, core.journal.phase);
        assertNotNull(core.floor);
        assertTrue(a.hasStaging(), "staging is deleted only after completion cleanup");
        assertTrue(b.hasStaging());
        assertFalse(c.refusesReadsWhileJournalPreparedOrCommitted());

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.CLEARED_ACTIVE_JOURNAL,
                result.action());
        assertNull(core.journal);
        assertFalse(a.hasStaging());
        assertFalse(b.hasStaging());
        assertMarker(core.journal, a, f);
        assertMarker(core.journal, b, f);
    }

    // ------------------------------------------------------------------
    // Crash matrix
    // ------------------------------------------------------------------

    @Test
    void crashBeforePreparedDuringStagingRecoversAsNoJournalOrphans() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        b.crashAfterStage = true;
        SnapshotImportCoordinator c = coordinator(core, a, b);

        assertThrows(CrashError.class, () -> c.importSnapshot(request(f, "a-store", "b-store")));

        assertNull(core.journal, "no PREPARED journal was durable");
        assertTrue(a.hasStaging());
        assertTrue(b.hasStaging());
        // Deterministic 0-based ordinal within (snapshot, store, domain) by leaf_key.
        byte[] k0 = f.rows().get(0).leafKey;
        byte[] k1 = f.rows().get(1).leafKey;
        byte[] lower = StateCodec.compareUnsigned(k0, k1) <= 0 ? k0 : k1;
        byte[] higher = lower == k0 ? k1 : k0;
        assertEquals(0L, a.rowOrdinal(f.snapshotId(), "pos_state:attestation", lower));
        assertEquals(1L, a.rowOrdinal(f.snapshotId(), "pos_state:attestation", higher));
        assertNull(a.readAppliedMarker());
        assertNull(b.readAppliedMarker());
        assertEquals(0, a.liveDomains());
        assertEquals(0, b.liveDomains());

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.NO_JOURNAL_CLEANUP,
                result.action());
        assertFalse(a.hasStaging());
        assertFalse(b.hasStaging());
        assertNull(a.readAppliedMarker());
        assertNull(b.readAppliedMarker());
        assertEquals(0, a.swapCalls);
        assertEquals(0, b.swapCalls);
    }

    @Test
    void crashAfterPreparedBeforeCommittedDiscardsStagingAndClearsJournal() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        core.crashBeforeSavePhase = ImportJournal.PHASE_COMMITTED;
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        SnapshotImportCoordinator c = coordinator(core, a, b);

        assertThrows(CrashError.class, () -> c.importSnapshot(request(f, "a-store", "b-store")));

        assertNotNull(core.journal);
        assertEquals(ImportJournal.PHASE_PREPARED, core.journal.phase);
        assertEquals(2, core.journal.stores.size());
        assertEquals("a-store", core.journal.stores.get(0).storeName);
        assertEquals("b-store", core.journal.stores.get(1).storeName);
        assertEquals(f.coreRows().size(), core.journal.stores.get(0).stagedRowCount);
        assertArrayEquals(SnapshotRecords.stagedHash(a.readStaged(f.snapshotId())),
                core.journal.stores.get(0).stagedHash);
        assertTrue(c.refusesReadsWhileJournalPreparedOrCommitted());
        assertEquals(0, a.liveDomains());
        assertEquals(0, b.liveDomains());

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.DISCARDED_PREPARED_IMPORT,
                result.action());
        assertNull(core.journal);
        assertFalse(a.hasStaging());
        assertFalse(b.hasStaging());
        assertEquals(0, a.swapCalls);
        assertEquals(0, b.swapCalls);
        assertNull(a.readAppliedMarker());
        assertNull(b.readAppliedMarker());
    }

    @Test
    void crashAfterCommittedBeforeAnySwapRollsForward() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        a.crashBeforeSwap = true;
        SnapshotImportCoordinator c = coordinator(core, a, b);

        assertThrows(CrashError.class, () -> c.importSnapshot(request(f, "a-store", "b-store")));

        assertNotNull(core.journal);
        assertEquals(ImportJournal.PHASE_COMMITTED, core.journal.phase);
        assertTrue(c.refusesReadsWhileJournalPreparedOrCommitted());
        assertNull(core.floor);
        assertEquals(0, a.liveDomains());
        assertEquals(0, b.liveDomains());
        assertNull(a.readAppliedMarker());
        assertNull(b.readAppliedMarker());

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.ROLLED_FORWARD_COMMITTED_IMPORT,
                result.action());
        assertNull(core.journal);
        assertNotNull(core.floor);
        assertMarker(core.journal, a, f);
        assertMarker(core.journal, b, f);
        assertEquals(1, a.liveDomains());
        assertEquals(5, b.liveDomains());
        assertFalse(a.hasStaging());
        assertFalse(b.hasStaging());
    }

    @Test
    void midStoreSwapCrashRollsBackThatStoreAndRecoveryRerunsIt() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        a.crashInsideSwap = true;
        SnapshotImportCoordinator c = coordinator(core, a, b);

        assertThrows(CrashError.class, () -> c.importSnapshot(request(f, "a-store", "b-store")));

        assertEquals(ImportJournal.PHASE_COMMITTED, core.journal.phase);
        // The store transaction rolled back atomically: live and marker unchanged.
        assertEquals(0, a.liveDomains());
        assertNull(a.readAppliedMarker());
        assertEquals(0, b.liveDomains(), "later stores were not reached");

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.ROLLED_FORWARD_COMMITTED_IMPORT,
                result.action());
        assertNull(core.journal);
        assertMarker(core.journal, a, f);
        assertMarker(core.journal, b, f);
        assertEquals(1, a.liveDomains());
        assertEquals(5, b.liveDomains());
    }

    @Test
    void crashBetweenStoreSwapsSkipsAppliedStoreAndCompletesTheRest() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        b.crashBeforeSwap = true;
        SnapshotImportCoordinator c = coordinator(core, a, b);

        assertThrows(CrashError.class, () -> c.importSnapshot(request(f, "a-store", "b-store")));

        assertEquals(ImportJournal.PHASE_COMMITTED, core.journal.phase);
        assertMarker(core.journal, a, f);
        assertEquals(1, a.liveDomains());
        assertNull(b.readAppliedMarker());
        assertEquals(0, b.liveDomains());
        int aSwapsBeforeRecovery = a.swapCalls;

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.ROLLED_FORWARD_COMMITTED_IMPORT,
                result.action());
        assertEquals(aSwapsBeforeRecovery, a.swapCalls,
                "store whose marker already matches COMMITTED is not swapped again");
        assertMarker(core.journal, a, f);
        assertMarker(core.journal, b, f);
        assertEquals(5, b.liveDomains());
        assertNull(core.journal);
    }

    @Test
    void crashBeforeCompletionTransactionRollsForwardWithoutRepeatingSwaps() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        core.crashBeforeCompletion = true;
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        SnapshotImportCoordinator c = coordinator(core, a, b);

        assertThrows(CrashError.class, () -> c.importSnapshot(request(f, "a-store", "b-store")));

        assertEquals(ImportJournal.PHASE_COMMITTED, core.journal.phase);
        assertMarker(core.journal, a, f);
        assertMarker(core.journal, b, f);
        assertNull(core.floor, "completion transaction rolled back before commit");
        assertEquals(0, core.completionWrites);

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.ROLLED_FORWARD_COMMITTED_IMPORT,
                result.action());
        assertEquals(1, a.swapCalls);
        assertEquals(1, b.swapCalls);
        assertEquals(1, core.completionWrites);
        assertNotNull(core.floor);
        assertNull(core.journal);
        assertFalse(a.hasStaging());
        assertFalse(b.hasStaging());
    }

    @Test
    void crashAfterCompletionJournalClearedRecoversAsNoJournalCleanup() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        core.crashAfterCompletion = true;
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        SnapshotImportCoordinator c = coordinator(core, a, b);

        assertThrows(CrashError.class, () -> c.importSnapshot(request(f, "a-store", "b-store")));

        assertNull(core.journal, "completion transaction cleared the journal");
        assertNotNull(core.floor);
        assertTrue(a.hasStaging(), "crash before post-completion staging cleanup");
        assertTrue(b.hasStaging());

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.NO_JOURNAL_CLEANUP,
                result.action());
        assertNotNull(core.floor);
        assertFalse(a.hasStaging());
        assertFalse(b.hasStaging());
        assertMarker(core.journal, a, f);
        assertMarker(core.journal, b, f);
        assertEquals(1, core.completionWrites);
    }

    @Test
    void crashAfterCompletionWithActiveMarkerRecoversByClearingMarker() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        core.crashAfterCompletion = true;
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        SnapshotImportCoordinator c = new SnapshotImportCoordinator(core, stores(a, b), true);

        assertThrows(CrashError.class, () -> c.importSnapshot(request(f, "a-store", "b-store")));

        assertNotNull(core.journal);
        assertEquals(ImportJournal.PHASE_ACTIVE, core.journal.phase);
        assertNotNull(core.floor);
        assertTrue(a.hasStaging());

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.CLEARED_ACTIVE_JOURNAL,
                result.action());
        assertNull(core.journal);
        assertNotNull(core.floor);
        assertFalse(a.hasStaging());
        assertFalse(b.hasStaging());
        assertMarker(core.journal, a, f);
        assertMarker(core.journal, b, f);
    }

    @Test
    void orphanStagingWithNoJournalIsDeletedEvenBesideOlderActiveMarker() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        SnapshotFloor local = localFloor();
        core.floor = local;
        core.setActiveJournal(new ImportJournal(ImportJournal.PHASE_ACTIVE,
                local.snapshotId, local.snapshotCommitment, CL, SLOT, EPOCH, local.stateRoot,
                local.stateCoverageDigest, List.of()));
        // The ACTIVE marker described an older completed snapshot matching the
        // floor; new orphan staging rows must not be masked by it.
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        byte[] orphanA = hash(70);
        byte[] orphanB = hash(71);
        a.stage(orphanA, List.of(new StagedRow("pos_state:attestation", new byte[] { 1 }, new byte[] { 2 })));
        b.stage(orphanB, List.of(new StagedRow("pos_state:attestation", new byte[] { 3 }, new byte[] { 4 })));
        a.writeAppliedMarker(hash(80), hash(81), 999L); // stale marker ahead of floor
        SnapshotImportCoordinator c = coordinator(core, a, b);

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.CLEARED_ACTIVE_JOURNAL,
                result.action());
        assertNull(core.journal);
        assertFalse(a.hasStaging());
        assertFalse(b.hasStaging());
        // Markers reconciled to the local floor identity: ZERO snapshot id.
        for (FakeStore store : List.of(a, b)) {
            SnapshotImportStore.AppliedMarker marker = store.readAppliedMarker();
            assertNotNull(marker);
            assertArrayEquals(SnapshotRecords.ZERO_HASH, marker.appliedSnapshotId);
            assertArrayEquals(core.floor.checkpointHash, marker.appliedCheckpointHash);
            assertEquals(core.floor.checkpointChainlength, marker.appliedCheckpointChainlength);
        }
    }

    @Test
    void orphanStagingNoJournalNoFloorClearsStaleMarkers() throws Exception {
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        byte[] orphan = hash(72);
        a.stage(orphan, List.of(new StagedRow("pos_state:attestation", new byte[] { 1 }, new byte[] { 2 })));
        a.writeAppliedMarker(hash(82), hash(83), 123L);
        SnapshotImportCoordinator c = coordinator(core, a);

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.NO_JOURNAL_CLEANUP,
                result.action());
        assertFalse(a.hasStaging());
        assertNull(a.readAppliedMarker());
        assertNull(core.floor);
    }

    // ------------------------------------------------------------------
    // ACTIVE marker matching/mismatching and read refusal helper
    // ------------------------------------------------------------------

    @Test
    void activeMarkerMatchingFloorIsValidatedAndMismatchDefers() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        SnapshotImportCoordinator c = coordinator(core, a);

        core.floor = f.floor();
        core.setActiveJournal(activeJournal(f, CL, SLOT, EPOCH));
        assertFalse(c.refusesReadsWhileJournalPreparedOrCommitted());
        assertEquals(SnapshotImportCoordinator.RecoveryAction.CLEARED_ACTIVE_JOURNAL,
                c.recover().action());
        assertNull(core.journal);

        // Mismatching slot: defer as corrupt, do not clear the marker.
        core.setActiveJournal(activeJournal(f, CL, SLOT + 1, EPOCH));
        assertThrows(BlockStoreException.class, c::refusesReadsWhileJournalPreparedOrCommitted);
        assertThrows(BlockStoreException.class, c::recover);
        assertNotNull(core.journal);
        assertEquals(ImportJournal.PHASE_ACTIVE, core.journal.phase);

        // ACTIVE without an authoritative floor also defers.
        core.floor = null;
        core.setActiveJournal(activeJournal(f, CL, SLOT, EPOCH));
        assertThrows(BlockStoreException.class, c::recover);
        assertNotNull(core.journal);
    }

    @Test
    void refusesReadsWhileJournalPreparedOrCommittedHelper() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        SnapshotImportCoordinator c = coordinator(core, a);

        assertFalse(c.refusesReadsWhileJournalPreparedOrCommitted());
        core.journal = new ImportJournal(ImportJournal.PHASE_PREPARED, f.snapshotId(),
                f.commitment(), CL, SLOT, EPOCH, f.stateRoot(), f.coverageDigest(), List.of());
        assertTrue(c.refusesReadsWhileJournalPreparedOrCommitted());
        core.journal = new ImportJournal(ImportJournal.PHASE_COMMITTED, f.snapshotId(),
                f.commitment(), CL, SLOT, EPOCH, f.stateRoot(), f.coverageDigest(), List.of());
        assertTrue(c.refusesReadsWhileJournalPreparedOrCommitted());
        core.floor = f.floor();
        core.journal = activeJournal(f, CL, SLOT, EPOCH);
        assertFalse(c.refusesReadsWhileJournalPreparedOrCommitted());
    }

    // ------------------------------------------------------------------
    // Local floor advance marker reconciliation
    // ------------------------------------------------------------------

    @Test
    void localFloorAdvanceReconcilesAheadMarkersBackToCurrentFloor() throws Exception {
        FakeCoreJournal core = new FakeCoreJournal();
        SnapshotFloor local = localFloor();
        core.floor = local;
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        a.writeAppliedMarker(hash(90), hash(91), CL); // stale imported marker
        SnapshotImportCoordinator c = coordinator(core, a, b);

        SnapshotImportCoordinator.RecoveryResult result = c.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.NO_JOURNAL_CLEANUP,
                result.action());
        for (FakeStore store : List.of(a, b)) {
            SnapshotImportStore.AppliedMarker marker = store.readAppliedMarker();
            assertNotNull(marker);
            assertArrayEquals(SnapshotRecords.ZERO_HASH, marker.appliedSnapshotId);
            assertArrayEquals(local.checkpointHash, marker.appliedCheckpointHash);
            assertEquals(local.checkpointChainlength, marker.appliedCheckpointChainlength);
        }
    }

    // ------------------------------------------------------------------
    // Failure before COMMITTED caught by the coordinator
    // ------------------------------------------------------------------

    @Test
    void ordinaryPreCommittedFailureDiscardsStagingAndLeavesLiveUntouched() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        b.failStage = true;
        SnapshotImportCoordinator c = coordinator(core, a, b);

        assertThrows(BlockStoreException.class,
                () -> c.importSnapshot(request(f, "a-store", "b-store")));

        assertNull(core.journal);
        assertFalse(a.hasStaging());
        assertFalse(b.hasStaging());
        assertEquals(0, a.liveDomains());
        assertEquals(0, b.liveDomains());
        assertNull(a.readAppliedMarker());
        assertNull(b.readAppliedMarker());
        assertEquals(0, core.completionWrites);
    }

    // ------------------------------------------------------------------
    // C6: floor monotonicity before staging
    // ------------------------------------------------------------------

    @Test
    void importRefusesLowerAndConflictingFloorsBeforeStaging() throws Exception {
        Fixture high = fixtureAt(5008L, 626L, 5008L, 11);
        Fixture low = fixtureAt(4992L, 624L, 4992L, 12);
        Fixture conflict = fixtureAt(5008L, 626L, 5008L, 13);
        FakeCoreJournal core = new FakeCoreJournal();
        core.floor = high.floor();
        FakeStore a = new FakeStore("a-store");
        SnapshotImportCoordinator c = coordinator(core, a);

        byte[] floorBytes = high.floor().encode();
        assertThrows(BlockStoreException.class, () -> c.importSnapshot(request(low, "a-store")),
                "a lower floor must be refused");
        assertFalse(a.hasStaging(), "refused lower floor must not stage rows");
        assertEquals(0, core.completionWrites);
        assertNull(core.journal);
        assertArrayEquals(floorBytes, core.floor.encode(),
                "existing floor must remain untouched");

        assertThrows(BlockStoreException.class,
                () -> c.importSnapshot(request(conflict, "a-store")),
                "a conflicting floor at the same height must be refused");
        assertFalse(a.hasStaging(), "refused conflicting floor must not stage rows");
        assertEquals(0, core.completionWrites);
        assertArrayEquals(floorBytes, core.floor.encode(),
                "existing floor must remain untouched after conflict");
    }

    @Test
    void refusedImportDoesNotPoisonChainExpectationOrRecoveryTrust() throws Exception {
        Fixture high = fixtureAt(5008L, 626L, 5008L, 11);
        Fixture low = fixtureAt(4992L, 624L, 4992L, 12);
        FakeCoreJournal core = new FakeCoreJournal();
        core.floor = high.floor();
        FakeStore a = new FakeStore("a-store");
        SnapshotImportCoordinator c = coordinator(core, a);
        assertNull(c.chainExpectation());
        long defaultSlots = c.slotsPerEpoch();

        assertThrows(BlockStoreException.class, () -> c.importSnapshot(request(low, "a-store")),
                "a lower floor must be refused");
        assertNull(c.chainExpectation(),
                "a refused import must not adopt the request chain expectation");
        assertEquals(defaultSlots, c.slotsPerEpoch());
        assertFalse(a.hasStaging());
        assertNull(core.journal);
        assertArrayEquals(high.floor().encode(), core.floor.encode(),
                "refused import must leave the existing floor untouched");

        // An expectation mismatch refusal must also leave the coordinator unpoisoned.
        SnapshotImportCoordinator c2 = coordinator(core, a);
        assertThrows(BlockStoreException.class,
                () -> c2.importSnapshot(requestWithExpectation(high,
                        mutated(high.expectation(), 0, 0, false, "other-chain", 0L, false, 0L,
                                false, 0L, 0L, 0L), high.evidence())));
        assertNull(c2.chainExpectation());
        assertEquals(defaultSlots, c2.slotsPerEpoch());

        // No poisoned expectation may let a later COMMITTED recovery proceed;
        // recovery without an explicit expectation must fail closed.
        SnapshotImportCoordinator c3 = coordinator(core, a);
        c3.importSnapshot(request(high, "a-store"));
        assertNotNull(c3.chainExpectation(), "an accepted import adopts its expectation");
        core.journal = new ImportJournal(ImportJournal.PHASE_COMMITTED, low.snapshotId(),
                low.commitment(), low.floor().checkpointChainlength, low.floor().checkpointSlot,
                low.floor().checkpointEpoch, low.stateRoot(), low.coverageDigest(),
                List.of(new StoreEntry("a-store", low.rows().size(),
                        SnapshotRecords.stagedHash(low.rows()))));
        SnapshotImportCoordinator fresh = coordinator(core, a);
        BlockStoreException missing = assertThrows(BlockStoreException.class, fresh::recover);
        assertTrue(missing.getMessage().contains("trusted chain expectation is required"),
                missing.getMessage());
    }

    @Test
    void identicalFloorImportIsIdempotentAndHigherFloorImports() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        core.floor = f.floor();
        FakeStore a = new FakeStore("a-store");
        SnapshotImportCoordinator c = coordinator(core, a);

        c.importSnapshot(request(f, "a-store"));
        assertEquals(1, core.completionWrites);
        assertArrayEquals(f.floor().encode(), core.floor.encode());
        assertMarker(core.journal, a, f);
        assertFalse(a.hasStaging());

        Fixture higher = fixtureAt(5008L, 626L, 5008L, 21);
        FakeStore b = new FakeStore("b-store");
        SnapshotImportCoordinator c2 = coordinator(core, b);
        c2.importSnapshot(request(higher, "b-store"));
        assertEquals(2, core.completionWrites);
        assertArrayEquals(higher.floor().encode(), core.floor.encode());
        assertNotNull(b.readAppliedMarker());
        assertFalse(b.hasStaging());
    }

    @Test
    void committedRecoveryRejectsMismatchedFinalityAndKeepsJournal() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        core.journal = new ImportJournal(ImportJournal.PHASE_COMMITTED, f.snapshotId(),
                f.commitment(), CL, SLOT, EPOCH, f.stateRoot(), f.coverageDigest(),
                List.of(new StoreEntry("a-store", f.rows().size(),
                        SnapshotRecords.stagedHash(f.rows()))));
        FakeStore a = new FakeStore("a-store");
        a.stage(f.snapshotId(), f.rows());
        SnapshotImportCoordinator c = coordinator(core, a);

        SnapshotImportCoordinator.Completion mismatched =
                new SnapshotImportCoordinator.Completion(f.floor(), f.membership(), f.images(),
                        f.anchor(), f.terminator(), EPOCH - 2L, true, null, f.evidence());
        assertThrows(BlockStoreException.class, () -> c.recover(mismatched, f.expectation()),
                "COMMITTED recovery must reject a lookback:finality mismatch");
        assertEquals(ImportJournal.PHASE_COMMITTED, core.journal.phase,
                "failed recovery must leave the COMMITTED journal for retry");
        assertEquals(0, core.completionWrites);
        assertNull(core.floor);
        assertNull(a.readAppliedMarker());

        SnapshotImportCoordinator.Completion correct =
                new SnapshotImportCoordinator.Completion(f.floor(), f.membership(), f.images(),
                        f.anchor(), f.terminator(), EPOCH - 1, true, null, f.evidence());
        SnapshotImportCoordinator.RecoveryResult result = c.recover(correct, f.expectation());
        assertEquals(SnapshotImportCoordinator.RecoveryAction.ROLLED_FORWARD_COMMITTED_IMPORT,
                result.action());
        assertEquals(1, core.completionWrites);
        assertNotNull(core.floor);
        assertNull(core.journal);
    }

    @Test
    void committedRecoveryRollsForwardFromPersistedCompletionWithConfiguredResolver()
            throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        ImportJournal journal = new ImportJournal(ImportJournal.PHASE_COMMITTED,
                f.snapshotId(), f.commitment(), CL, SLOT, EPOCH, f.stateRoot(),
                f.coverageDigest(),
                List.of(new StoreEntry("a-store", f.rows().size(),
                        SnapshotRecords.stagedHash(f.rows()))));
        core.journal = journal;
        FakeStore a = new FakeStore("a-store");
        a.stage(f.snapshotId(), f.rows());
        SnapshotImportCoordinator.Completion verified =
                new SnapshotImportCoordinator.Completion(f.floor(), f.membership(), f.images(),
                        f.anchor(), f.terminator(), EPOCH - 1, true, null, f.evidence());
        core.savePendingCompletion(verified);

        // A fresh coordinator after a process restart has no in-memory
        // completion; the configured resolver rebuilds it from persisted state.
        SnapshotImportCoordinator restarted =
                new SnapshotImportCoordinator(core, stores(a), false,
                        ignored -> core.loadPendingCompletion(), 8L, f.expectation());
        SnapshotImportCoordinator.RecoveryResult first = restarted.recover();

        assertEquals(SnapshotImportCoordinator.RecoveryAction.ROLLED_FORWARD_COMMITTED_IMPORT,
                first.action());
        assertArrayEquals(f.snapshotId(), first.snapshotId());
        assertEquals(1, core.completionWrites);
        assertArrayEquals(f.floor().encode(), core.floor.encode());
        assertNull(core.journal);
        assertNull(core.pending, "completion roll-forward clears the recovery artifact");
        assertMarker(journal, a, f);
        assertFalse(a.hasStaging());
        byte[] floorBytes = core.floor.encode();

        // Recovery is idempotent: a second pass has nothing left to do and
        // performs no completion, swap or staging write.
        SnapshotImportCoordinator.RecoveryResult second = restarted.recover();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.NO_JOURNAL_CLEANUP,
                second.action());
        assertEquals(1, core.completionWrites);
        assertArrayEquals(floorBytes, core.floor.encode());
        assertFalse(a.hasStaging());
        assertEquals(1, a.swapCalls);
    }

    @Test
    void committedRecoveryWithoutResolverOrArtifactFailsClosedAndPreservesState()
            throws Exception {
        Fixture f = fixture();
        Fixture lower = fixtureAt(4992L, 624L, 4992L, 31);
        List<SnapshotImportCoordinator.CompletionResolver> resolvers = new ArrayList<>();
        resolvers.add(null);
        resolvers.add(journal -> null);
        for (SnapshotImportCoordinator.CompletionResolver resolver : resolvers) {
            FakeCoreJournal core = new FakeCoreJournal();
            core.floor = lower.floor();
            core.journal = new ImportJournal(ImportJournal.PHASE_COMMITTED, f.snapshotId(),
                    f.commitment(), CL, SLOT, EPOCH, f.stateRoot(), f.coverageDigest(),
                    List.of(new StoreEntry("a-store", f.rows().size(),
                            SnapshotRecords.stagedHash(f.rows()))));
            FakeStore a = new FakeStore("a-store");
            a.stage(f.snapshotId(), f.rows());
            a.writeAppliedMarker(hash(88), hash(89), 70L);
            byte[] floorBytes = core.floor.encode();
            byte[] journalBytes = core.journal.encode();
            byte[] stagedBytes = SnapshotRecords.stagedHash(a.readStaged(f.snapshotId()));
            List<byte[]> stagedIds = a.listStagedSnapshotIds();

            SnapshotImportCoordinator restarted =
                    new SnapshotImportCoordinator(core, stores(a), false, resolver, 8L,
                            f.expectation());
            assertThrows(BlockStoreException.class, restarted::recover,
                    "missing completion resolver/artifact must fail closed");

            assertArrayEquals(floorBytes, core.floor.encode());
            assertEquals(ImportJournal.PHASE_COMMITTED, core.journal.phase);
            assertArrayEquals(journalBytes, core.journal.encode());
            assertEquals(0, core.completionWrites);
            assertEquals(0, a.swapCalls);
            assertEquals(0, a.liveDomains());
            SnapshotImportStore.AppliedMarker marker = a.readAppliedMarker();
            assertNotNull(marker);
            assertArrayEquals(hash(88), marker.appliedSnapshotId);
            assertArrayEquals(hash(89), marker.appliedCheckpointHash);
            assertEquals(70L, marker.appliedCheckpointChainlength);
            assertEquals(stagedIds.size(), a.listStagedSnapshotIds().size());
            assertArrayEquals(stagedBytes,
                    SnapshotRecords.stagedHash(a.readStaged(f.snapshotId())));
            assertTrue(a.hasStaging());
        }
    }

    // ------------------------------------------------------------------
    // Finding 4: COMMITTED roll-forward validates floor monotonicity before
    // any staging discard, swap or marker write.
    // ------------------------------------------------------------------

    @Test
    void committedRecoveryRefusesLowerFloorAndLeavesEverythingUnchanged() throws Exception {
        Fixture f = fixture();
        Fixture higher = fixtureAt(5008L, 626L, 5008L, 21);
        FakeCoreJournal core = new FakeCoreJournal();
        core.floor = higher.floor();
        core.journal = new ImportJournal(ImportJournal.PHASE_COMMITTED, f.snapshotId(),
                f.commitment(), CL, SLOT, EPOCH, f.stateRoot(), f.coverageDigest(),
                List.of(new StoreEntry("a-store", f.rows().size(),
                        SnapshotRecords.stagedHash(f.rows()))));
        FakeStore a = new FakeStore("a-store");
        a.stage(f.snapshotId(), f.rows());
        SnapshotImportCoordinator c = coordinator(core, a);

        byte[] floorBytes = core.floor.encode();
        byte[] journalBytes = core.journal.encode();
        SnapshotImportCoordinator.Completion completion =
                new SnapshotImportCoordinator.Completion(f.floor(), f.membership(), f.images(),
                        f.anchor(), f.terminator(), EPOCH - 1, true, null, f.evidence());

        assertThrows(BlockStoreException.class, () -> c.recover(completion, f.expectation()),
                "a floor below the current floor must be refused before any roll-forward");

        assertArrayEquals(floorBytes, core.floor.encode(),
                "existing floor must remain untouched");
        assertEquals(ImportJournal.PHASE_COMMITTED, core.journal.phase,
                "the COMMITTED journal must stay for retry");
        assertArrayEquals(journalBytes, core.journal.encode(),
                "journal bytes must remain untouched");
        assertEquals(0, core.completionWrites, "no completion may be written");
        assertEquals(0, a.swapCalls, "no store may be swapped");
        assertEquals(0, a.liveDomains(), "no live domain may change");
        assertNull(a.readAppliedMarker(), "no applied marker may be written");
        assertTrue(a.hasStaging(), "staging must not be discarded before monotonicity");
    }

    // ------------------------------------------------------------------
    // Finding 5: staged rows and journal entries are bound before any swap.
    // ------------------------------------------------------------------

    @Test
    void committedRecoveryRefusesMutatedStagingBeforeAnySwap() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        core.journal = new ImportJournal(ImportJournal.PHASE_COMMITTED, f.snapshotId(),
                f.commitment(), CL, SLOT, EPOCH, f.stateRoot(), f.coverageDigest(),
                List.of(new StoreEntry("a-store", f.rows().size(),
                        SnapshotRecords.stagedHash(f.rows()))));
        FakeStore a = new FakeStore("a-store");
        a.stage(f.snapshotId(), f.rows());
        // Tamper with the durable staging after the COMMITTED journal: an extra
        // row that the journal never described.
        a.stage(f.snapshotId(), List.of(new StagedRow("lookback:ckpt", new byte[] { 9 },
                new byte[] { 9 })));
        SnapshotImportCoordinator c = coordinator(core, a);

        SnapshotImportCoordinator.Completion completion =
                new SnapshotImportCoordinator.Completion(f.floor(), f.membership(), f.images(),
                        f.anchor(), f.terminator(), EPOCH - 1, true, null, f.evidence());
        assertThrows(BlockStoreException.class, () -> c.recover(completion, f.expectation()),
                "staging that no longer matches the COMMITTED journal must be refused");

        assertEquals(ImportJournal.PHASE_COMMITTED, core.journal.phase);
        assertEquals(0, core.completionWrites);
        assertEquals(0, a.swapCalls, "no swap may happen after a staging mismatch");
        assertEquals(0, a.liveDomains());
        assertNull(a.readAppliedMarker());
        assertNull(core.floor);
    }

    @Test
    void committedRecoveryBindsStagingToMembershipImagesNotJustTheJournal() throws Exception {
        Fixture f = fixture();
        // Staging and the COMMITTED journal agree with each other, but the
        // value differs from the floor membership image they claim to restore.
        List<StagedRow> tampered = new ArrayList<>();
        boolean changed = false;
        for (StagedRow row : f.rows()) {
            if (!changed && "pos_state:attestation".equals(row.domain)) {
                byte[] value = row.leafValue.clone();
                value[0] ^= 0x5A;
                tampered.add(new StagedRow(row.domain, row.leafKey, value));
                changed = true;
            } else {
                tampered.add(row);
            }
        }
        assertTrue(changed, "fixture must contain a core staged row");
        FakeCoreJournal core = new FakeCoreJournal();
        core.journal = new ImportJournal(ImportJournal.PHASE_COMMITTED, f.snapshotId(),
                f.commitment(), CL, SLOT, EPOCH, f.stateRoot(), f.coverageDigest(),
                List.of(new StoreEntry("a-store", tampered.size(),
                        SnapshotRecords.stagedHash(tampered))));
        FakeStore a = new FakeStore("a-store");
        a.stage(f.snapshotId(), tampered);
        SnapshotImportCoordinator c = coordinator(core, a);

        SnapshotImportCoordinator.Completion completion =
                new SnapshotImportCoordinator.Completion(f.floor(), f.membership(), f.images(),
                        f.anchor(), f.terminator(), EPOCH - 1, true, null, f.evidence());
        assertThrows(BlockStoreException.class, () -> c.recover(completion, f.expectation()),
                "jointly stale staging and journal must be refused against the membership images");

        assertEquals(ImportJournal.PHASE_COMMITTED, core.journal.phase);
        assertEquals(0, core.completionWrites);
        assertEquals(0, a.swapCalls, "no swap may happen after a membership mismatch");
        assertEquals(0, a.liveDomains());
        assertNull(a.readAppliedMarker());
        assertNull(core.floor);
        assertTrue(a.hasStaging(), "refused recovery must not discard the staging it rejected");
    }

    @Test
    void committedRecoveryRefusesJournalHashMismatchBeforeAnySwap() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        core.journal = new ImportJournal(ImportJournal.PHASE_COMMITTED, f.snapshotId(),
                f.commitment(), CL, SLOT, EPOCH, f.stateRoot(), f.coverageDigest(),
                List.of(new StoreEntry("a-store", f.rows().size(), hash(77))));
        FakeStore a = new FakeStore("a-store");
        a.stage(f.snapshotId(), f.rows());
        SnapshotImportCoordinator c = coordinator(core, a);

        SnapshotImportCoordinator.Completion completion =
                new SnapshotImportCoordinator.Completion(f.floor(), f.membership(), f.images(),
                        f.anchor(), f.terminator(), EPOCH - 1, true, null, f.evidence());
        assertThrows(BlockStoreException.class, () -> c.recover(completion, f.expectation()),
                "a journal stagedHash that does not re-hash must be refused");

        assertEquals(ImportJournal.PHASE_COMMITTED, core.journal.phase);
        assertEquals(0, a.swapCalls);
        assertEquals(0, a.liveDomains());
        assertNull(a.readAppliedMarker());
    }

    @Test
    void committedRecoveryRefusesUnknownJournalStoreEntry() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        core.journal = new ImportJournal(ImportJournal.PHASE_COMMITTED, f.snapshotId(),
                f.commitment(), CL, SLOT, EPOCH, f.stateRoot(), f.coverageDigest(),
                List.of(new StoreEntry("a-store", f.rows().size(),
                        SnapshotRecords.stagedHash(f.rows())),
                        new StoreEntry("ghost-store", 0L, SnapshotRecords.stagedHash(
                                List.of()))));
        FakeStore a = new FakeStore("a-store");
        a.stage(f.snapshotId(), f.rows());
        SnapshotImportCoordinator c = coordinator(core, a);

        SnapshotImportCoordinator.Completion completion =
                new SnapshotImportCoordinator.Completion(f.floor(), f.membership(), f.images(),
                        f.anchor(), f.terminator(), EPOCH - 1, true, null, f.evidence());
        assertThrows(BlockStoreException.class, () -> c.recover(completion, f.expectation()));
        assertEquals(0, a.swapCalls);
        assertEquals(0, a.liveDomains());
    }

    @Test
    void importRejectsStagedRowsThatDoNotCoverTheMembershipImages() throws Exception {
        Fixture f = fixture();

        // Extra row: a valid coverage domain row that no membership image owns.
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        SnapshotImportCoordinator c = coordinator(core, a);
        List<StagedRow> extra = new ArrayList<>(f.rows());
        extra.add(new StagedRow("pos_state:casper", new byte[] { 4 }, new byte[] { 5 }));
        SnapshotImportCoordinator.ImportRequest extraRequest = new SnapshotImportCoordinator
                .ImportRequest(f.snapshotId(), f.commitment(), CL, SLOT, EPOCH, f.stateRoot(),
                        f.coverageDigest(), f.floor(), f.membership(), f.images(), f.anchor(),
                        f.terminator(), EPOCH - 1, true,
                        Map.of("a-store", extra), f.evidence(), f.expectation());
        assertThrows(BlockStoreException.class, () -> c.importSnapshot(extraRequest),
                "an extra staged row must be refused");
        assertFalse(a.hasStaging());
        assertNull(core.journal);
        assertEquals(0, a.swapCalls);

        // Missing row: a membership leaf with no staged row.
        List<StagedRow> missing = new ArrayList<>(f.rows());
        missing.remove(missing.size() - 1);
        SnapshotImportCoordinator.ImportRequest missingRequest = new SnapshotImportCoordinator
                .ImportRequest(f.snapshotId(), f.commitment(), CL, SLOT, EPOCH, f.stateRoot(),
                        f.coverageDigest(), f.floor(), f.membership(), f.images(), f.anchor(),
                        f.terminator(), EPOCH - 1, true,
                        Map.of("a-store", missing), f.evidence(), f.expectation());
        assertThrows(BlockStoreException.class, () -> c.importSnapshot(missingRequest),
                "a missing staged row must be refused");
        assertFalse(a.hasStaging());
        assertEquals(0, a.swapCalls);

        // Tampered value: the row exists but its value differs from the image.
        List<StagedRow> tampered = new ArrayList<>(f.rows());
        StagedRow first = tampered.get(0);
        tampered.set(0, new StagedRow(first.domain, first.leafKey, new byte[] { 0, 0, 0 }));
        SnapshotImportCoordinator.ImportRequest tamperedRequest = new SnapshotImportCoordinator
                .ImportRequest(f.snapshotId(), f.commitment(), CL, SLOT, EPOCH, f.stateRoot(),
                        f.coverageDigest(), f.floor(), f.membership(), f.images(), f.anchor(),
                        f.terminator(), EPOCH - 1, true,
                        Map.of("a-store", tampered), f.evidence(), f.expectation());
        assertThrows(BlockStoreException.class, () -> c.importSnapshot(tamperedRequest),
                "a tampered staged value must be refused");
        assertFalse(a.hasStaging());
        assertEquals(0, a.swapCalls);
    }

    @Test
    void importRejectsStagedRowsForAnUnknownStore() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        SnapshotImportCoordinator c = coordinator(core, a);
        Map<String, List<StagedRow>> rows = new LinkedHashMap<>();
        rows.put("a-store", f.rows());
        rows.put("ghost-store", List.of(new StagedRow("pos_state:casper", new byte[] { 1 },
                new byte[] { 2 })));
        SnapshotImportCoordinator.ImportRequest request = new SnapshotImportCoordinator
                .ImportRequest(f.snapshotId(), f.commitment(), CL, SLOT, EPOCH, f.stateRoot(),
                        f.coverageDigest(), f.floor(), f.membership(), f.images(), f.anchor(),
                        f.terminator(), EPOCH - 1, true, rows, f.evidence(), f.expectation());
        assertThrows(BlockStoreException.class, () -> c.importSnapshot(request));
        assertFalse(a.hasStaging());
        assertNull(core.journal);
    }

    @Test
    void importRejectsUnknownStagedDomain() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        SnapshotImportCoordinator c = coordinator(core, a);
        List<StagedRow> rows = new ArrayList<>(f.rows());
        rows.add(new StagedRow("pos_state:not-a-domain", new byte[] { 1 }, new byte[] { 2 }));
        SnapshotImportCoordinator.ImportRequest request = new SnapshotImportCoordinator
                .ImportRequest(f.snapshotId(), f.commitment(), CL, SLOT, EPOCH, f.stateRoot(),
                        f.coverageDigest(), f.floor(), f.membership(), f.images(), f.anchor(),
                        f.terminator(), EPOCH - 1, true, Map.of("a-store", rows), f.evidence(),
                        f.expectation());
        assertThrows(BlockStoreException.class, () -> c.importSnapshot(request));
        assertFalse(a.hasStaging());
        assertEquals(0, a.swapCalls);
    }

    // ------------------------------------------------------------------
    // S1: trusted chain expectation for import and recovery.
    // ------------------------------------------------------------------

    private static SnapshotImportCoordinator.ImportRequest requestWithExpectation(
            Fixture f, SnapshotImportCoordinator.ChainExpectation expectation,
            SnapshotFloorVerifier.LookbackEvidence evidence) {
        return new SnapshotImportCoordinator.ImportRequest(f.snapshotId(), f.commitment(),
                f.floor().checkpointChainlength, f.floor().checkpointSlot,
                f.floor().checkpointEpoch, f.stateRoot(), f.coverageDigest(), f.floor(),
                f.membership(), f.images(), f.anchor(), f.terminator(),
                f.floor().checkpointEpoch - 1, true, Map.of("a-store", f.rows()),
                evidence, expectation);
    }

    private static byte[] flipped(byte[] source) {
        byte[] out = source.clone();
        out[0] ^= 0x5A;
        return out;
    }

    private static SnapshotImportCoordinator.ChainExpectation mutated(
            SnapshotImportCoordinator.ChainExpectation base, int schemaDelta, int ruleDelta,
            boolean flipParams, String chainId, long eraDelta, boolean flipGenesis,
            long slots, boolean flipAnchorHash, long anchorClDelta, long anchorSlotDelta,
            long anchorEpochDelta) {
        return new SnapshotImportCoordinator.ChainExpectation(
                base.schemaVersion() + schemaDelta, base.ruleVersion() + ruleDelta,
                flipParams ? flipped(base.parametersDigest()) : base.parametersDigest(),
                chainId != null ? chainId : base.chainId(), base.eraId() + eraDelta,
                flipGenesis ? flipped(base.genesisHash()) : base.genesisHash(),
                slots > 0 ? slots : base.slotsPerEpoch(),
                flipAnchorHash ? flipped(base.pinnedCheckpointHash())
                        : base.pinnedCheckpointHash(),
                base.pinnedCheckpointChainlength() + anchorClDelta,
                base.pinnedCheckpointSlot() + anchorSlotDelta,
                base.pinnedCheckpointEpoch() + anchorEpochDelta);
    }

    @Test
    void importFailsClosedWithoutTrustedChainExpectation() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        FakeStore a = new FakeStore("a-store");
        SnapshotImportCoordinator c = coordinator(core, a);
        SnapshotImportCoordinator.ImportRequest noExpectation =
                new SnapshotImportCoordinator.ImportRequest(f.snapshotId(), f.commitment(),
                        CL, SLOT, EPOCH, f.stateRoot(), f.coverageDigest(), f.floor(),
                        f.membership(), f.images(), f.anchor(), f.terminator(), EPOCH - 1,
                        true, Map.of("a-store", f.rows()), f.evidence());

        assertThrows(BlockStoreException.class, () -> c.importSnapshot(noExpectation),
                "an import without a trusted chain expectation must fail closed");
        assertFalse(a.hasStaging());
        assertNull(core.journal);
        assertEquals(0, core.completionWrites);
        assertEquals(0, a.swapCalls);

        // A coordinator-level expectation satisfies the requirement.
        FakeCoreJournal configuredCore = new FakeCoreJournal();
        FakeStore configuredStore = new FakeStore("a-store");
        SnapshotImportCoordinator configured = new SnapshotImportCoordinator(configuredCore,
                stores(configuredStore), false, null, 8L, f.expectation());
        configured.importSnapshot(noExpectation);
        assertEquals(1, configuredCore.completionWrites);
        assertFalse(configuredStore.hasStaging());
    }

    @Test
    void importRefusesFloorIdentityOrPinnedAnchorMismatchBeforeAnyMutation() throws Exception {
        Fixture f = fixture();
        SnapshotImportCoordinator.ChainExpectation base = f.expectation();
        List<SnapshotImportCoordinator.ChainExpectation> wrong = List.of(
                mutated(base, 1, 0, false, null, 0L, false, 0L, false, 0L, 0L, 0L),
                mutated(base, 0, 1, false, null, 0L, false, 0L, false, 0L, 0L, 0L),
                mutated(base, 0, 0, true, null, 0L, false, 0L, false, 0L, 0L, 0L),
                mutated(base, 0, 0, false, "other-chain", 0L, false, 0L, false, 0L, 0L, 0L),
                mutated(base, 0, 0, false, null, 1L, false, 0L, false, 0L, 0L, 0L),
                mutated(base, 0, 0, false, null, 0L, true, 0L, false, 0L, 0L, 0L),
                mutated(base, 0, 0, false, null, 0L, false, 4L, false, 0L, 0L, 0L),
                mutated(base, 0, 0, false, null, 0L, false, 0L, true, 0L, 0L, 0L),
                mutated(base, 0, 0, false, null, 0L, false, 0L, false, 1L, 0L, 0L),
                mutated(base, 0, 0, false, null, 0L, false, 0L, false, 0L, 1L, 0L),
                mutated(base, 0, 0, false, null, 0L, false, 0L, false, 0L, 0L, 1L));
        for (SnapshotImportCoordinator.ChainExpectation expectation : wrong) {
            FakeCoreJournal core = new FakeCoreJournal();
            FakeStore a = new FakeStore("a-store");
            SnapshotImportCoordinator c = coordinator(core, a);
            assertThrows(BlockStoreException.class,
                    () -> c.importSnapshot(requestWithExpectation(f, expectation, f.evidence())),
                    "a disagreed chain/schema/rule/parameters/anchor expectation must be refused: "
                            + expectation);
            assertFalse(a.hasStaging(), "refused import must not stage rows");
            assertEquals(0, a.swapCalls, "refused import must not swap stores");
            assertNull(a.readAppliedMarker(), "refused import must not write markers");
            assertNull(core.journal, "refused import must not write a journal");
            assertEquals(0, core.completionWrites);
            assertNull(core.floor, "refused import must not write the floor");
        }
    }

    @Test
    void recoveryRefusesExpectationMismatchAndLeavesEveryStateUnchanged() throws Exception {
        Fixture f = fixture();
        Fixture lower = fixtureAt(4992L, 624L, 4992L, 31);
        for (SnapshotImportCoordinator.ChainExpectation wrong : List.of(
                mutated(f.expectation(), 0, 0, false, "other-chain", 0L, false, 0L, false, 0L,
                        0L, 0L),
                mutated(f.expectation(), 0, 0, false, null, 0L, false, 0L, true, 0L, 0L, 0L))) {
            FakeCoreJournal core = new FakeCoreJournal();
            core.floor = lower.floor();
            ImportJournal journal = new ImportJournal(ImportJournal.PHASE_COMMITTED,
                    f.snapshotId(), f.commitment(), CL, SLOT, EPOCH, f.stateRoot(),
                    f.coverageDigest(),
                    List.of(new StoreEntry("a-store", f.rows().size(),
                            SnapshotRecords.stagedHash(f.rows()))));
            core.journal = journal;
            FakeStore a = new FakeStore("a-store");
            a.stage(f.snapshotId(), f.rows());
            a.writeAppliedMarker(hash(88), hash(89), 70L);
            SnapshotImportCoordinator c = coordinator(core, a);
            byte[] floorBytes = core.floor.encode();
            byte[] journalBytes = core.journal.encode();
            byte[] stagedBytes = SnapshotRecords.stagedHash(a.readStaged(f.snapshotId()));
            List<byte[]> stagedIds = a.listStagedSnapshotIds();
            SnapshotImportCoordinator.Completion completion =
                    new SnapshotImportCoordinator.Completion(f.floor(), f.membership(),
                            f.images(), f.anchor(), f.terminator(), EPOCH - 1, true, null,
                            f.evidence());

            assertThrows(BlockStoreException.class, () -> c.recover(completion, wrong),
                    "recovery must refuse a floor that disagrees with the trusted expectation");

            assertArrayEquals(floorBytes, core.floor.encode(),
                    "existing floor must remain byte-identical");
            assertEquals(ImportJournal.PHASE_COMMITTED, core.journal.phase);
            assertArrayEquals(journalBytes, core.journal.encode(),
                    "COMMITTED journal must remain byte-identical");
            assertEquals(0, core.completionWrites, "no completion may be written");
            assertEquals(0, a.swapCalls, "no store may be swapped");
            assertEquals(0, a.liveDomains(), "no live store row may change");
            SnapshotImportStore.AppliedMarker marker = a.readAppliedMarker();
            assertNotNull(marker);
            assertArrayEquals(hash(88), marker.appliedSnapshotId,
                    "existing marker must not change");
            assertArrayEquals(hash(89), marker.appliedCheckpointHash);
            assertEquals(70L, marker.appliedCheckpointChainlength);
            assertEquals(stagedIds.size(), a.listStagedSnapshotIds().size());
            assertArrayEquals(stagedBytes,
                    SnapshotRecords.stagedHash(a.readStaged(f.snapshotId())),
                    "staging must remain unchanged");
        }
    }

    @Test
    void committedRecoveryFailsClosedWithoutTrustedChainExpectation() throws Exception {
        Fixture f = fixture();
        FakeCoreJournal core = new FakeCoreJournal();
        ImportJournal journal = new ImportJournal(ImportJournal.PHASE_COMMITTED,
                f.snapshotId(), f.commitment(), CL, SLOT, EPOCH, f.stateRoot(),
                f.coverageDigest(),
                List.of(new StoreEntry("a-store", f.rows().size(),
                        SnapshotRecords.stagedHash(f.rows()))));
        core.journal = journal;
        FakeStore a = new FakeStore("a-store");
        a.stage(f.snapshotId(), f.rows());
        SnapshotImportCoordinator c = coordinator(core, a);
        byte[] journalBytes = core.journal.encode();
        SnapshotImportCoordinator.Completion completion =
                new SnapshotImportCoordinator.Completion(f.floor(), f.membership(), f.images(),
                        f.anchor(), f.terminator(), EPOCH - 1, true, null, f.evidence());

        assertThrows(BlockStoreException.class, () -> c.recover(completion));
        assertArrayEquals(journalBytes, core.journal.encode());
        assertEquals(0, a.swapCalls);
        assertEquals(0, core.completionWrites);
        assertTrue(a.hasStaging());
        assertNull(a.readAppliedMarker());
    }

    // ------------------------------------------------------------------
    // S2: import path refuses incomplete or semantically impossible lookback
    // evidence before any staging.
    // ------------------------------------------------------------------

    @Test
    void importRefusesIncompleteOrImpossibleLookbackEvidenceBeforeStaging() throws Exception {
        Fixture f = fixture();
        SnapshotFloorVerifier.LookbackEvidence good = f.evidence();
        LookbackCodec.CkptEntry finalized = good.highestFinalizedCheckpoint();
        LookbackCodec.JustEntry finalizedJust = good.highestFinalizedJustification();
        LookbackCodec.CkptEntry checkpoint = good.checkpointEpoch();
        LookbackCodec.JustEntry checkpointJust = good.checkpointJustification();
        List<SnapshotFloorVerifier.LookbackEvidence> bad = List.of(
                new SnapshotFloorVerifier.LookbackEvidence(good.finality(), good.floorTerm(),
                        checkpoint, null, finalized, finalizedJust),
                new SnapshotFloorVerifier.LookbackEvidence(good.finality(), good.floorTerm(),
                        checkpoint, checkpointJust, null, null),
                new SnapshotFloorVerifier.LookbackEvidence(good.finality(), good.floorTerm(),
                        new LookbackCodec.CkptEntry(checkpoint.epoch, checkpoint.checkpointHash,
                                checkpoint.boundaryChainlength, true, true),
                        checkpointJust, finalized, finalizedJust),
                new SnapshotFloorVerifier.LookbackEvidence(good.finality(), good.floorTerm(),
                        checkpoint, checkpointJust,
                        new LookbackCodec.CkptEntry(finalized.epoch, finalized.checkpointHash,
                                finalized.boundaryChainlength, false, true),
                        new LookbackCodec.JustEntry(finalizedJust.epoch,
                                finalizedJust.sourceEpoch, finalizedJust.sourceCheckpointHash,
                                finalizedJust.targetEpoch, finalizedJust.targetCheckpointHash,
                                false)),
                new SnapshotFloorVerifier.LookbackEvidence(
                        new LookbackCodec.FinalityEntry(good.finality().highestFinalizedEpoch,
                                new byte[32], true),
                        good.floorTerm(), checkpoint, checkpointJust, finalized, finalizedJust),
                new SnapshotFloorVerifier.LookbackEvidence(
                        new LookbackCodec.FinalityEntry(-1L, new byte[32], true),
                        good.floorTerm(), checkpoint, checkpointJust, null, null));
        for (SnapshotFloorVerifier.LookbackEvidence evidence : bad) {
            FakeCoreJournal core = new FakeCoreJournal();
            FakeStore a = new FakeStore("a-store");
            SnapshotImportCoordinator c = coordinator(core, a);
            assertThrows(BlockStoreException.class,
                    () -> c.importSnapshot(
                            requestWithExpectation(f, f.expectation(), evidence)),
                    "incomplete/impossible lookback evidence must be refused");
            assertFalse(a.hasStaging());
            assertEquals(0, a.swapCalls);
            assertNull(core.journal);
            assertEquals(0, core.completionWrites);
        }
    }
}
