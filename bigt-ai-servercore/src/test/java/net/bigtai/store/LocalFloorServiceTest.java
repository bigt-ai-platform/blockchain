package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.BranchFacts;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.HistoryWindowPruner;
import net.bigtai.server.service.PosTransitionService;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * DB-free coverage of local (floorSource=0) floor advancement:
 * monotonic/idempotent commit, durable anchor seeding and R20/B23 prune
 * integration, apply-marker ordering/reconciliation, missing-state refusal and
 * interaction with in-flight imports and existing snapshot floors.
 */
class LocalFloorServiceTest {

    private static final long SLOTS = SnapshotConstants.SLOTS_PER_EPOCH;
    private static final long WINDOW = SnapshotConstants.wConfirmed(SLOTS);

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private static byte[] h(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 17 + i + 1);
        }
        return out;
    }

    private static Sha256Hash checkpoint(int seed) {
        return Sha256Hash.wrap(h(seed));
    }

    private static CoverageManifest manifest() {
        return CoverageManifest.baseline(Map.of("core", 1, "lookback", 1));
    }

    private static SnapshotFloorAssembler.Bundle bundle(byte[] checkpointHash, long chainlength,
            int floorSource) throws Exception {
        return bundle(checkpointHash, chainlength, chainlength / SLOTS, floorSource, null);
    }

    private static SnapshotFloorAssembler.Bundle bundle(byte[] checkpointHash, long chainlength,
            long epoch, int floorSource, SnapshotFloorVerifier.BoundaryProof boundaryProof)
            throws Exception {
        long slot = chainlength * SLOTS;
        Map<String, List<StateTree.Leaf>> modules = new LinkedHashMap<>();
        List<StateTree.Leaf> core = new ArrayList<>();
        core.add(new StateTree.Leaf(
                StateTree.keyMaterial("outputs", new StateCodec.Writer().u64(1).toBytes()),
                ("core-" + chainlength).getBytes(StandardCharsets.UTF_8)));
        modules.put("core", core);
        long highestFinalized = Math.max(-1L, epoch - 1L);
        List<StateTree.Leaf> lookback = new ArrayList<>();
        // Authenticated lookback entries: the finality singleton, the
        // checkpoint-epoch ckpt binding and the windowed floorterm rows.
        byte[] finalizedHash = highestFinalized >= 0L ? h(6) : new byte[32];
        lookback.add(new LookbackCodec.FinalityEntry(highestFinalized, finalizedHash, true)
                .toLeaf());
        lookback.add(new LookbackCodec.HdrchainEntry(
                SnapshotConstants.expectedHeaderAnchorChainlength(chainlength, SLOTS), h(6))
                .toLeaf());
        // The authenticated ckpt entry binds the epoch boundary: the checkpoint
        // itself at an exact boundary, otherwise the ancestor at epoch * SLOTS.
        long boundaryChainlength = Math.min(chainlength, epoch * SLOTS);
        byte[] boundaryHash = boundaryChainlength == chainlength ? checkpointHash : h(9);
        boolean ckptFinalized = epoch == 0L
                || (highestFinalized >= 0L && epoch <= highestFinalized);
        lookback.add(new LookbackCodec.CkptEntry(epoch, boundaryHash, boundaryChainlength, true,
                ckptFinalized).toLeaf());
        long checkpointSourceEpoch = highestFinalized >= 0L && highestFinalized < epoch
                ? highestFinalized : -1L;
        lookback.add(new LookbackCodec.JustEntry(epoch, checkpointSourceEpoch,
                checkpointSourceEpoch >= 0L ? finalizedHash : new byte[32], epoch,
                boundaryHash, true).toLeaf());
        if (highestFinalized >= 0L) {
            long finalizedBoundaryCl = Math.min(chainlength, highestFinalized * SLOTS);
            lookback.add(new LookbackCodec.CkptEntry(highestFinalized, finalizedHash,
                    finalizedBoundaryCl, true, true).toLeaf());
            long finalizedSourceEpoch = highestFinalized > 0L ? highestFinalized - 1L : -1L;
            lookback.add(new LookbackCodec.JustEntry(highestFinalized, finalizedSourceEpoch,
                    finalizedSourceEpoch >= 0L ? h(10) : new byte[32], highestFinalized,
                    finalizedHash, true).toLeaf());
        }
        lookback.add(new LookbackCodec.FloorTermEntry(List.of(), List.of(), List.of()).toLeaf());
        modules.put("lookback", lookback);

        StateSnapshotBuilder builder = new StateSnapshotBuilder("bigt-test", 0L, h(3),
                checkpointHash, chainlength, slot, epoch, h(5), 2, manifest());
        for (Map.Entry<String, List<StateTree.Leaf>> e : modules.entrySet()) {
            builder.addModule(e.getKey(), 1, e.getValue());
        }
        StateSnapshotBuilder.Result built = builder.build();

        SnapshotFloorAssembler.Inputs inputs = new SnapshotFloorAssembler.Inputs(
                CoverageManifest.SCHEMA_VERSION, 2, h(5), 0L, "bigt-test", h(3),
                checkpointHash, chainlength, slot, epoch, SLOTS, floorSource, h(6), modules,
                built, Math.max(-1L, epoch - 1L), true, List.of(), List.of(), List.of(),
                boundaryProof);
        // The assembler binds the finality expectations to the lookback leaves.
        return SnapshotFloorAssembler.assemble(inputs);
    }

    private static SnapshotFloorAssembler.Bundle localBundle(int checkpointSeed, long chainlength)
            throws Exception {
        return bundle(h(checkpointSeed), chainlength, SnapshotFloor.FLOOR_SOURCE_LOCAL);
    }

    private static SnapshotFloorAssembler.Bundle snapshotBundle(int checkpointSeed,
            long chainlength) throws Exception {
        return bundle(h(checkpointSeed), chainlength, SnapshotFloor.FLOOR_SOURCE_SNAPSHOT);
    }

    private static SnapshotFloorAssembler.Bundle withBoundaryProof(
            SnapshotFloorAssembler.Bundle b, SnapshotFloorVerifier.BoundaryProof proof) {
        return new SnapshotFloorAssembler.Bundle(b.floor(), b.membership(),
                b.membershipImages(), b.anchor(), b.terminator(), b.completion(), b.identity(),
                b.expectedHighestFinalizedEpoch(), b.expectedFinalityComplete(),
                b.lookbackEvidence(), proof);
    }

    private static LocalFloorService service(FakeStore core, FakeStore... importStores) {
        List<SnapshotImportStore> stores = new ArrayList<>();
        if (importStores.length == 0) {
            stores.add(core);
        } else {
            for (FakeStore store : importStores) {
                stores.add(store);
            }
        }
        return new LocalFloorService(core.proxy(), stores);
    }

    // ------------------------------------------------------------------
    // Happy path, marker and anchor persistence
    // ------------------------------------------------------------------

    @Test
    void localFloorAdvancePersistsVerifiedBundleSeedsAnchorAndMarksStores() throws Exception {
        FakeStore core = new FakeStore("core");
        FakeStore module = new FakeStore("module-store");
        Sha256Hash cp = checkpoint(10);
        SnapshotFloorAssembler.Bundle b = localBundle(10, 5000L);
        LocalFloorService svc = service(core, core, module);

        SnapshotFloor result = svc.advance(cp, b);

        assertEquals(SnapshotFloor.FLOOR_SOURCE_LOCAL, result.floorSource);
        assertArrayEquals(SnapshotRecords.ZERO_HASH, result.snapshotId);
        assertArrayEquals(SnapshotRecords.ZERO_HASH, result.snapshotCommitment);

        SnapfloorState snapfloor = new SnapfloorState(core.proxy());
        SnapshotFloor stored = snapfloor.loadFloor();
        assertNotNull(stored);
        assertArrayEquals(b.floor().encode(), stored.encode());
        assertArrayEquals(b.membership().encode(), snapfloor.loadMembership().encode());
        Map<String, FloorMembershipImage> images = snapfloor.loadMembershipImages();
        assertEquals(b.membershipImages().keySet(), images.keySet());
        for (Map.Entry<String, FloorMembershipImage> e : b.membershipImages().entrySet()) {
            assertArrayEquals(e.getValue().encode(), images.get(e.getKey()).encode());
        }
        // Durable R20/B23 anchor is seeded atomically with the floor.
        HeaderChainAnchor anchor = snapfloor.loadHeaderChainAnchor(
                b.floor().headerAnchorChainlength);
        assertNotNull(anchor);
        assertEquals(5000L, anchor.checkpointChainlength);
        assertArrayEquals(cp.getBytes(), anchor.checkpointHash);
        assertArrayEquals(b.floor().headerChainDigest, anchor.headerChainDigest);
        // R17 floor_<C> terminator is seeded and the journal stays clear.
        byte[] terminator = core.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(cp.getBytes()));
        assertArrayEquals(b.terminator().toBytes(), terminator);
        assertNull(snapfloor.loadJournal());

        // Every store's apply marker equals the local floor identity (ZERO snapshot id).
        for (FakeStore store : List.of(core, module)) {
            SnapshotImportStore.AppliedMarker marker = store.readAppliedMarker();
            assertNotNull(marker);
            assertArrayEquals(SnapshotRecords.ZERO_HASH, marker.appliedSnapshotId);
            assertArrayEquals(cp.getBytes(), marker.appliedCheckpointHash);
            assertEquals(5000L, marker.appliedCheckpointChainlength);
        }
    }

    @Test
    void localFloorAdvanceDefersWhileQueuedDepositOrLeakIsAtOrBelowCheckpoint()
            throws Exception {
        FakeStore core = new FakeStore("core");
        LocalFloorService svc = service(core);
        Sha256Hash cp = checkpoint(10);
        SnapshotFloorAssembler.Bundle b = localBundle(10, 5000L);
        byte[] queued = ByteBuffer.allocate(89)
                .putLong(5000L)
                .putLong(0L)
                .putLong(0L)
                .put(h(11))
                .put(h(12))
                .put((byte) 1)
                .array();
        core.save(PosTransitionService.SERVICE, "p_queued", queued);

        assertThrows(TransientCheckException.class, () -> svc.advance(cp, b),
                "queued deposit at the checkpoint must hold the local floor");
        assertNull(new SnapfloorState(core.proxy()).loadFloor());
        core.pos.remove(PosTransitionService.SERVICE + "\0p_queued");

        Sha256Hash boundary = checkpoint(13);
        core.addReward(boundary, 4999L);
        core.save(CasperService.LEAK_SERVICE, "pending_624", boundary.getBytes());
        assertThrows(TransientCheckException.class, () -> svc.advance(cp, b),
                "pending leak below the checkpoint must hold the local floor");
        assertNull(new SnapfloorState(core.proxy()).loadFloor());
        core.pos.remove(CasperService.LEAK_SERVICE + "\0pending_624");

        assertNotNull(svc.advance(cp, b), "the floor is built once the queue is empty");
    }

    @Test
    void localFloorAdvanceDoesNotHoldForQueuedWorkAboveTheCheckpoint() throws Exception {
        FakeStore core = new FakeStore("core");
        LocalFloorService svc = service(core);
        Sha256Hash cp = checkpoint(10);
        SnapshotFloorAssembler.Bundle b = localBundle(10, 5000L);
        byte[] queued = ByteBuffer.allocate(89)
                .putLong(5001L)
                .putLong(0L)
                .putLong(0L)
                .put(h(11))
                .put(h(12))
                .put((byte) 1)
                .array();
        core.save(PosTransitionService.SERVICE, "p_above", queued);
        Sha256Hash boundary = checkpoint(13);
        core.addReward(boundary, 5001L);
        core.save(CasperService.LEAK_SERVICE, "pending_625", boundary.getBytes());

        assertNotNull(svc.advance(cp, b));
    }

    @Test
    void aa2PendingLeakWithUnresolvedBoundaryHoldsTheFloor() throws Exception {
        FakeStore core = new FakeStore("core");
        core.save(CasperService.LEAK_SERVICE, "pending_623", checkpoint(13).getBytes());
        assertThrows(TransientCheckException.class,
                () -> service(core).advance(checkpoint(10), localBundle(10, 5000L)));
    }

    @Test
    void aa2QueuedTransitionWithUnknownPositionHoldsTheFloor() throws Exception {
        FakeStore core = new FakeStore("core");
        core.save(PosTransitionService.SERVICE, "p_unknown", ByteBuffer.allocate(89)
                .putLong(-1L).putLong(0L).putLong(0L).put(h(11)).put(h(12))
                .put((byte) 1).array());
        assertThrows(TransientCheckException.class,
                () -> service(core).advance(checkpoint(10), localBundle(10, 5000L)));
    }

    @Test
    void localFloorSeededAnchorEnablesHistoryWindowCleanup() throws Exception {
        FakeStore core = new FakeStore("core");
        NetworkParameters params = testParams();
        long checkpointCl = WINDOW + 100L;
        long cutoff = checkpointCl - WINDOW; // 100
        Sha256Hash cp = checkpoint(11);
        Sha256Hash oldBlock = Sha256Hash.wrap(h(40));
        Sha256Hash oldReward = Sha256Hash.wrap(h(41));
        Sha256Hash boundaryBlock = Sha256Hash.wrap(h(42));
        Sha256Hash boundaryReward = Sha256Hash.wrap(h(43));
        core.addBlock(oldBlock, cutoff - 1);
        core.addReward(oldReward, cutoff - 1);
        core.addBlock(boundaryBlock, cutoff);
        core.addReward(boundaryReward, cutoff);

        // Without a durable anchor, R20 header/txreward cleanup is deferred.
        HistoryWindowPruner.Result before = HistoryWindowPruner.pruneFinalizedWindow(
                core.proxy(), cp, checkpointCl, params.getSlotsPerEpoch());
        assertTrue(before.deferred());
        assertTrue(before.reason().contains("anchor"), before.reason());
        assertEquals(0, before.headerRowsPruned());
        assertEquals(0, before.rewardRowsPruned());
        assertNotNull(core.block(oldBlock));
        assertNotNull(core.reward(oldReward));

        // A verified local floor commit seeds the matching durable anchor.
        new LocalFloorService(core.proxy(), List.<SnapshotImportStore>of(core)).advance(cp,
                localBundle(11, checkpointCl));

        HistoryWindowPruner.Result after = HistoryWindowPruner.pruneFinalizedWindow(
                core.proxy(), cp, checkpointCl, params.getSlotsPerEpoch());
        assertFalse(after.deferred(), after.reason());
        assertEquals(1, after.headerRowsPruned());
        assertEquals(1, after.rewardRowsPruned());
        assertNull(core.block(oldBlock));
        assertNull(core.reward(oldReward));
        assertNotNull(core.block(boundaryBlock));
        assertNotNull(core.reward(boundaryReward));
    }

    // ------------------------------------------------------------------
    // Monotonicity, idempotence, restart, terminator replacement
    // ------------------------------------------------------------------

    @Test
    void localFloorAdvanceIsMonotonicIdempotentAndRemovesSupersededTerminator()
            throws Exception {
        FakeStore core = new FakeStore("core");
        LocalFloorService svc = service(core);
        Sha256Hash cp5000 = checkpoint(20);
        SnapshotFloorAssembler.Bundle low = localBundle(20, 5000L);
        SnapshotFloorAssembler.Bundle high = localBundle(21, 6000L);

        svc.advance(cp5000, low);

        // Idempotent repeat at the same checkpoint.
        svc.advance(cp5000, low);
        assertEquals(5000L, svc.loadFloor().checkpointChainlength);

        // Downgrade is refused and writes nothing.
        Sha256Hash cp4000 = checkpoint(22);
        assertThrows(BlockStoreException.class,
                () -> svc.advance(cp4000, localBundle(22, 4000L)));
        assertEquals(5000L, svc.loadFloor().checkpointChainlength);
        assertNull(new SnapfloorState(core.proxy()).loadHeaderChainAnchor(
                SnapshotConstants.expectedHeaderAnchorChainlength(4000L)));
        assertNull(core.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(cp4000.getBytes())));

        // Same-height conflicting checkpoint is refused.
        Sha256Hash cpOther5000 = checkpoint(23);
        assertThrows(BlockStoreException.class,
                () -> svc.advance(cpOther5000, localBundle(23, 5000L)));
        assertEquals(checkpoint(20), Sha256Hash.wrap(svc.loadFloor().checkpointHash));
        assertNull(core.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(cpOther5000.getBytes())));

        // Higher floor advances, removes the old floor_<old> terminator and
        // retains the older durable anchor.
        Sha256Hash cp6000 = checkpoint(21);
        svc.advance(cp6000, high);
        assertEquals(6000L, svc.loadFloor().checkpointChainlength);
        assertArrayEquals(h(21), svc.loadFloor().checkpointHash);
        assertNull(core.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(cp5000.getBytes())));
        assertArrayEquals(high.terminator().toBytes(),
                core.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                        FloorTerminator.floorKey(cp6000.getBytes())));
        SnapfloorState snapfloor = new SnapfloorState(core.proxy());
        assertNotNull(snapfloor.loadHeaderChainAnchor(
                low.floor().headerAnchorChainlength));
        HeaderChainAnchor highAnchor = snapfloor.loadHeaderChainAnchor(
                high.floor().headerAnchorChainlength);
        assertNotNull(highAnchor);
        assertArrayEquals(cp6000.getBytes(), highAnchor.checkpointHash);
        SnapshotImportStore.AppliedMarker marker = core.readAppliedMarker();
        assertArrayEquals(cp6000.getBytes(), marker.appliedCheckpointHash);
        assertEquals(6000L, marker.appliedCheckpointChainlength);
    }

    @Test
    void restartIsIdempotentAndCrashBeforeCoreCommitReconcilesMarkers() throws Exception {
        FakeStore core = new FakeStore("core");
        FakeStore other = new FakeStore("other");
        Sha256Hash cp5000 = checkpoint(30);
        SnapshotFloorAssembler.Bundle low = localBundle(30, 5000L);
        service(core, core, other).advance(cp5000, low);

        // A fresh service (restart) repeats the same floor idempotently.
        service(core, core, other).advance(cp5000, low);
        assertEquals(5000L, service(core, core, other).loadFloor().checkpointChainlength);

        // A crash in the core completion transaction leaves the old floor
        // authoritative while the markers are already ahead; no partial anchor
        // or terminator is written.
        Sha256Hash cp6000 = checkpoint(31);
        SnapshotFloorAssembler.Bundle high = localBundle(31, 6000L);
        LocalFloorService svc = service(core, core, other);
        core.failCommit = true;
        assertThrows(BlockStoreException.class, () -> svc.advance(cp6000, high));
        assertEquals(5000L, svc.loadFloor().checkpointChainlength);
        assertArrayEquals(cp5000.getBytes(), svc.loadFloor().checkpointHash);
        SnapfloorState snapfloor = new SnapfloorState(core.proxy());
        assertNull(snapfloor.loadHeaderChainAnchor(high.floor().headerAnchorChainlength));
        assertNull(core.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(cp6000.getBytes())));
        // Markers were written ahead before the failed core transaction.
        assertArrayEquals(cp6000.getBytes(), core.readAppliedMarker().appliedCheckpointHash);
        assertEquals(6000L, core.readAppliedMarker().appliedCheckpointChainlength);

        // Recovery reconciliation resets markers to the current floor.
        svc.synchronizeApplyMarkers();
        for (FakeStore store : List.of(core, other)) {
            SnapshotImportStore.AppliedMarker marker = store.readAppliedMarker();
            assertArrayEquals(SnapshotRecords.ZERO_HASH, marker.appliedSnapshotId);
            assertArrayEquals(cp5000.getBytes(), marker.appliedCheckpointHash);
            assertEquals(5000L, marker.appliedCheckpointChainlength);
        }

        // Retry after the simulated crash succeeds.
        svc.advance(cp6000, high);
        assertEquals(6000L, svc.loadFloor().checkpointChainlength);
        assertArrayEquals(cp6000.getBytes(), core.readAppliedMarker().appliedCheckpointHash);
    }

    // ------------------------------------------------------------------
    // Import floor interaction
    // ------------------------------------------------------------------

    @Test
    void existingSnapshotFloorIsRefusedAtSameOrLowerHeightAndAdvancedHigher()
            throws Exception {
        FakeStore core = new FakeStore("core");
        FakeStore other = new FakeStore("other");
        Sha256Hash snapCp = checkpoint(40);
        SnapshotFloorAssembler.Bundle snapshot = snapshotBundle(40, 5000L);
        new SnapfloorCoreJournal(core.proxy()).writeCompletion(snapshot.completion());
        core.writeAppliedMarker(snapshot.floor().snapshotId, snapCp.getBytes(), 5000L);
        other.writeAppliedMarker(snapshot.floor().snapshotId, snapCp.getBytes(), 5000L);

        LocalFloorService svc = service(core, core, other);

        // Same-height local floor cannot replace a snapshot floor.
        assertThrows(BlockStoreException.class,
                () -> svc.advance(snapCp, localBundle(40, 5000L)));
        // Lower-height local floor cannot downgrade a snapshot floor.
        assertThrows(BlockStoreException.class,
                () -> svc.advance(checkpoint(41), localBundle(41, 4000L)));
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, svc.loadFloor().floorSource);

        // Import-then-local-floor-advance at a strictly higher checkpoint is allowed.
        Sha256Hash localCp = checkpoint(42);
        SnapshotFloorAssembler.Bundle local = localBundle(42, 6000L);
        svc.advance(localCp, local);

        assertEquals(SnapshotFloor.FLOOR_SOURCE_LOCAL, svc.loadFloor().floorSource);
        assertEquals(6000L, svc.loadFloor().checkpointChainlength);
        assertNull(core.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(snapCp.getBytes())));
        assertArrayEquals(local.terminator().toBytes(),
                core.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                        FloorTerminator.floorKey(localCp.getBytes())));
        // Imported anchor remains retained until operator reset.
        assertNotNull(new SnapfloorState(core.proxy()).loadHeaderChainAnchor(
                snapshot.floor().headerAnchorChainlength));
        // Markers no longer carry the stale imported snapshot identity.
        for (FakeStore store : List.of(core, other)) {
            SnapshotImportStore.AppliedMarker marker = store.readAppliedMarker();
            assertArrayEquals(SnapshotRecords.ZERO_HASH, marker.appliedSnapshotId);
            assertArrayEquals(localCp.getBytes(), marker.appliedCheckpointHash);
            assertEquals(6000L, marker.appliedCheckpointChainlength);
        }
    }

    @Test
    void snapshotImportCompletionDoesNotSeedAStakeHistoryFold() throws Exception {
        FakeStore core = new FakeStore("core");
        Sha256Hash snapCp = checkpoint(43);
        SnapshotFloorAssembler.Bundle snapshot = snapshotBundle(43, 5000L);
        new SnapfloorCoreJournal(core.proxy()).writeCompletion(snapshot.completion());

        assertNotNull(core.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(snapCp.getBytes())),
                "the verified floor terminator is still written atomically");
        assertNull(core.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE, "fold_" + snapCp.toString()),
                "C1/I3 is unapproved: import must not seed a live stake-history fold");
    }

    @Test
    void inFlightOrMismatchedJournalRefusesAndMatchingActiveJournalIsCleared()
            throws Exception {
        FakeStore core = new FakeStore("core");
        LocalFloorService svc = service(core);
        Sha256Hash cp5000 = checkpoint(50);
        SnapshotFloorAssembler.Bundle low = localBundle(50, 5000L);
        svc.advance(cp5000, low);
        SnapshotFloor oldFloor = svc.loadFloor();
        SnapfloorState snapfloor = new SnapfloorState(core.proxy());

        Sha256Hash cp6000 = checkpoint(51);
        SnapshotFloorAssembler.Bundle high = localBundle(51, 6000L);

        ImportJournal prepared = new ImportJournal(ImportJournal.PHASE_PREPARED, h(90), h(91),
                5000L, oldFloor.checkpointSlot, oldFloor.checkpointEpoch, oldFloor.stateRoot,
                oldFloor.stateCoverageDigest, List.of());
        snapfloor.saveJournal(prepared);
        assertThrows(BlockStoreException.class, () -> svc.advance(cp6000, high));
        assertEquals(5000L, svc.loadFloor().checkpointChainlength);
        assertNull(snapfloor.loadHeaderChainAnchor(high.floor().headerAnchorChainlength));
        assertNotNull(snapfloor.loadJournal());

        ImportJournal committed = new ImportJournal(ImportJournal.PHASE_COMMITTED, h(90), h(91),
                5000L, oldFloor.checkpointSlot, oldFloor.checkpointEpoch, oldFloor.stateRoot,
                oldFloor.stateCoverageDigest, List.of());
        snapfloor.saveJournal(committed);
        assertThrows(BlockStoreException.class, () -> svc.advance(cp6000, high));
        assertEquals(5000L, svc.loadFloor().checkpointChainlength);
        assertNotNull(snapfloor.loadJournal());

        // An ACTIVE marker that does not match the current floor is corrupt/defer.
        ImportJournal mismatchedActive = new ImportJournal(ImportJournal.PHASE_ACTIVE,
                oldFloor.snapshotId, oldFloor.snapshotCommitment, oldFloor.checkpointChainlength,
                oldFloor.checkpointSlot + 1, oldFloor.checkpointEpoch, oldFloor.stateRoot,
                oldFloor.stateCoverageDigest, List.of());
        snapfloor.saveJournal(mismatchedActive);
        assertThrows(BlockStoreException.class, () -> svc.advance(cp6000, high));
        assertEquals(5000L, svc.loadFloor().checkpointChainlength);
        assertNotNull(snapfloor.loadJournal());

        // A matching ACTIVE marker is deleted in the same core transaction as the new floor.
        ImportJournal matchingActive = new ImportJournal(ImportJournal.PHASE_ACTIVE,
                oldFloor.snapshotId, oldFloor.snapshotCommitment, oldFloor.checkpointChainlength,
                oldFloor.checkpointSlot, oldFloor.checkpointEpoch, oldFloor.stateRoot,
                oldFloor.stateCoverageDigest, List.of());
        snapfloor.saveJournal(matchingActive);
        svc.advance(cp6000, high);
        assertEquals(6000L, svc.loadFloor().checkpointChainlength);
        assertNull(snapfloor.loadJournal());
    }

    @Test
    void activeJournalWithoutCurrentFloorRefuses() throws Exception {
        FakeStore core = new FakeStore("core");
        SnapshotFloorAssembler.Bundle b = localBundle(55, 5000L);
        new SnapfloorState(core.proxy()).saveJournal(new ImportJournal(
                ImportJournal.PHASE_ACTIVE, SnapshotRecords.ZERO_HASH,
                SnapshotRecords.ZERO_HASH, 5000L, b.floor().checkpointSlot,
                b.floor().checkpointEpoch, b.floor().stateRoot,
                b.floor().stateCoverageDigest, List.of()));
        assertThrows(BlockStoreException.class,
                () -> service(core).advance(checkpoint(55), b));
        assertNull(service(core).loadFloor());
    }

    // ------------------------------------------------------------------
    // Missing/unreadable state refusal
    // ------------------------------------------------------------------

    @Test
    void corruptOrIncompleteExistingFloorRefusesWithoutWriting() throws Exception {
        // Corrupt existing floor record.
        FakeStore corrupt = new FakeStore("core");
        corrupt.save(SnapfloorState.SERVICE, SnapfloorState.FLOOR_KEY, new byte[] { 1, 2, 3 });
        SnapshotFloorAssembler.Bundle b = localBundle(60, 5000L);
        assertThrows(BlockStoreException.class,
                () -> service(corrupt).advance(checkpoint(60), b));
        assertNull(new SnapfloorState(corrupt.proxy()).loadHeaderChainAnchor(
                b.floor().headerAnchorChainlength));
        assertNull(corrupt.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(checkpoint(60).getBytes())));
        assertNull(corrupt.readAppliedMarker());

        // Existing floor whose durable anchor is missing.
        FakeStore missingAnchor = new FakeStore("core");
        service(missingAnchor).advance(checkpoint(61), localBundle(61, 5000L));
        missingAnchor.pos.remove(SnapfloorState.SERVICE + "\0" + HeaderChainAnchor.stateKey(
                SnapshotConstants.expectedHeaderAnchorChainlength(5000L)));
        SnapshotFloorAssembler.Bundle high = localBundle(62, 6000L);
        assertThrows(BlockStoreException.class,
                () -> service(missingAnchor).advance(checkpoint(62), high));
        assertEquals(5000L, service(missingAnchor).loadFloor().checkpointChainlength);
        assertNull(missingAnchor.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(checkpoint(62).getBytes())));

        // Existing floor whose terminator is missing.
        FakeStore missingTerminator = new FakeStore("core");
        service(missingTerminator).advance(checkpoint(63), localBundle(63, 5000L));
        missingTerminator.pos.remove(SnapfloorCoreJournal.ANCCKPT_SERVICE + "\0"
                + FloorTerminator.floorKey(checkpoint(63).getBytes()));
        assertThrows(BlockStoreException.class,
                () -> service(missingTerminator).advance(checkpoint(64), localBundle(64, 6000L)));
        assertEquals(5000L, service(missingTerminator).loadFloor().checkpointChainlength);

        // Existing floor whose membership index is missing.
        FakeStore missingMembership = new FakeStore("core");
        service(missingMembership).advance(checkpoint(65), localBundle(65, 5000L));
        missingMembership.pos.remove(SnapfloorState.SERVICE + "\0"
                + SnapfloorState.MEMBERSHIP_KEY);
        assertThrows(BlockStoreException.class,
                () -> service(missingMembership).advance(checkpoint(66), localBundle(66, 6000L)));
        assertEquals(5000L, service(missingMembership).loadFloor().checkpointChainlength);
    }

    @Test
    void conflictingExistingTerminatorAndSnapshotSourceBundleAreRefused()
            throws Exception {
        FakeStore core = new FakeStore("core");
        LocalFloorService svc = service(core);
        Sha256Hash cp = checkpoint(70);
        SnapshotFloorAssembler.Bundle b = localBundle(70, 5000L);
        // An unrelated existing floor_<C> terminator disagrees with the bundle.
        core.save(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(cp.getBytes()),
                localBundle(70, 5001L).terminator().toBytes());
        assertThrows(BlockStoreException.class, () -> svc.advance(cp, b));
        assertNull(svc.loadFloor());
        assertNull(new SnapfloorState(core.proxy()).loadHeaderChainAnchor(
                b.floor().headerAnchorChainlength));
        assertNull(core.readAppliedMarker());

        // A snapshot-source bundle is never accepted by the local floor service.
        FakeStore fresh = new FakeStore("core");
        SnapshotFloorAssembler.Bundle snapshot = snapshotBundle(71, 5000L);
        assertThrows(BlockStoreException.class,
                () -> service(fresh).advance(checkpoint(71), snapshot));
        assertNull(service(fresh).loadFloor());
        assertNull(fresh.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(checkpoint(71).getBytes())));
    }

    @Test
    void markerFailureAbortsBeforeCoreCommitAndRestoresEarlierMarkers() throws Exception {
        FakeStore core = new FakeStore("core");
        FakeStore a = new FakeStore("a-store");
        FakeStore b = new FakeStore("b-store");
        Sha256Hash cp5000 = checkpoint(80);
        service(core, core, a, b).advance(cp5000, localBundle(80, 5000L));

        Sha256Hash cp6000 = checkpoint(81);
        SnapshotFloorAssembler.Bundle high = localBundle(81, 6000L);
        b.failMarker = true;
        assertThrows(BlockStoreException.class,
                () -> service(core, core, a, b).advance(cp6000, high));

        // Core floor/anchor/terminator are untouched.
        LocalFloorService svc = service(core, core, a, b);
        assertEquals(5000L, svc.loadFloor().checkpointChainlength);
        assertNull(new SnapfloorState(core.proxy()).loadHeaderChainAnchor(
                high.floor().headerAnchorChainlength));
        assertNull(core.pos(SnapfloorCoreJournal.ANCCKPT_SERVICE,
                FloorTerminator.floorKey(cp6000.getBytes())));
        // Earlier stores were restored to the old floor marker.
        for (FakeStore store : List.of(core, a)) {
            SnapshotImportStore.AppliedMarker marker = store.readAppliedMarker();
            assertArrayEquals(cp5000.getBytes(), marker.appliedCheckpointHash);
            assertEquals(5000L, marker.appliedCheckpointChainlength);
        }
    }

    @Test
    void computeAndAdvanceDefersMissingStateBeforeAnyWrite() throws Exception {
        BlockStoreInterface core = mock(BlockStoreInterface.class);
        when(core.getRewardChainLength(any())).thenReturn(-1L);
        SnapshotStateRowSource rows = mock(SnapshotStateRowSource.class);
        FakeStore markers = new FakeStore("core");
        LocalFloorService svc = new LocalFloorService(core, List.<SnapshotImportStore>of(markers));
        byte[] genesis = h(2);

        assertThrows(TransientCheckException.class, () -> svc.computeAndAdvance(
                TestParams.get(), rows, checkpoint(90), 0L, genesis));
        assertNull(markers.readAppliedMarker());
        verify(core, never()).savePosState(any(), any(), any());
        verify(core, never()).beginDatabaseBatchWrite();
    }

    // ------------------------------------------------------------------
    // U5: local missed-slot boundary proof verification
    // ------------------------------------------------------------------

    private static final long MISSED_CL = 5004L;
    private static final long MISSED_EPOCH = 626L;

    private static FakeStore missedSlotCore(Sha256Hash checkpoint) {
        FakeStore core = new FakeStore("core");
        core.addReward(checkpoint, MISSED_CL);
        return core;
    }

    private static SnapshotFloorAssembler.Bundle missedSlotBundle(Sha256Hash checkpoint,
            SnapshotFloorVerifier.BoundaryProof proof) throws Exception {
        return bundle(checkpoint.getBytes(), MISSED_CL, MISSED_EPOCH,
                SnapshotFloor.FLOOR_SOURCE_LOCAL, proof);
    }

    private static SnapshotFloorVerifier.BoundaryProof witnessProof(Sha256Hash witness,
            long chainlength) {
        return SnapshotFloorVerifier.BoundaryProof.witness(
                new SnapshotSelector.Witness(witness.getBytes(), chainlength));
    }

    @Test
    void localMissedSlotFloorAcceptsCanonicalCrossingWitness() throws Exception {
        Sha256Hash cp = checkpoint(101);
        Sha256Hash witness = checkpoint(102);
        FakeStore core = missedSlotCore(cp);
        core.addReward(witness, 5016L);
        core.putFact(witness, 5016L, cp);
        core.putFact(cp, MISSED_CL, null);
        SnapshotFloorAssembler.Bundle bundle = missedSlotBundle(cp,
                witnessProof(witness, 5016L));

        SnapshotFloor floor = service(core).advance(cp, bundle);

        assertEquals(MISSED_EPOCH, floor.checkpointEpoch);
        assertEquals(MISSED_CL, floor.checkpointChainlength);
        assertNotNull(new SnapfloorState(core.proxy()).loadFloor());
        assertNotNull(core.readAppliedMarker());
    }

    @Test
    void localMissedSlotFloorRefusesMissingOrPinnedProofWithoutWrites() throws Exception {
        Sha256Hash cp = checkpoint(111);
        SnapshotFloorAssembler.Bundle valid = missedSlotBundle(cp,
                witnessProof(checkpoint(112), 5016L));

        FakeStore missingCore = missedSlotCore(cp);
        BlockStoreException missing = assertThrows(BlockStoreException.class,
                () -> service(missingCore).advance(cp, withBoundaryProof(valid, null)));
        assertTrue(missing.getMessage().contains("boundary proof is missing"),
                missing.getMessage());
        assertNull(new SnapfloorState(missingCore.proxy()).loadFloor());
        assertNull(missingCore.readAppliedMarker());

        FakeStore pinnedCore = missedSlotCore(cp);
        BlockStoreException pinned = assertThrows(BlockStoreException.class,
                () -> service(pinnedCore).advance(cp,
                        withBoundaryProof(valid,
                                SnapshotFloorVerifier.BoundaryProof.pinnedAnchor())));
        assertTrue(pinned.getMessage().contains("pinned-anchor"), pinned.getMessage());
        assertNull(new SnapfloorState(pinnedCore.proxy()).loadFloor());
        assertNull(pinnedCore.readAppliedMarker());
    }

    @Test
    void localMissedSlotFloorRefusesSelfForgedNonCrossingAndWrongAncestryWitnesses()
            throws Exception {
        Sha256Hash cp = checkpoint(121);
        Sha256Hash witness = checkpoint(122);
        // Assemble a valid bundle first, then substitute each unproven witness
        // so the refusal is exercised by LocalFloorService, not the assembler.
        SnapshotFloorAssembler.Bundle base = missedSlotBundle(cp,
                witnessProof(checkpoint(124), 5016L));
        // Self witness (the floor checkpoint claims to prove its own boundary).
        FakeStore selfCore = missedSlotCore(cp);
        BlockStoreException self = assertThrows(BlockStoreException.class,
                () -> service(selfCore).advance(cp, withBoundaryProof(base,
                        witnessProof(cp, 5016L))));
        assertTrue(self.getMessage().contains("floor checkpoint itself"), self.getMessage());
        assertNull(new SnapfloorState(selfCore.proxy()).loadFloor());
        assertNull(selfCore.readAppliedMarker());

        // Forged witness: no reward-chain row exists for the claimed witness.
        FakeStore forgedCore = missedSlotCore(cp);
        BlockStoreException forged = assertThrows(BlockStoreException.class,
                () -> service(forgedCore).advance(cp, withBoundaryProof(base,
                        witnessProof(witness, 5016L))));
        assertTrue(forged.getMessage().contains("not a reward-chain block"), forged.getMessage());
        assertNull(new SnapfloorState(forgedCore.proxy()).loadFloor());
        assertNull(forgedCore.readAppliedMarker());

        // Non-crossing witness: its actual chainlength does not cross epoch*slots.
        FakeStore shallowCore = missedSlotCore(cp);
        shallowCore.addReward(witness, 5008L);
        shallowCore.putFact(witness, 5008L, cp);
        shallowCore.putFact(cp, MISSED_CL, null);
        BlockStoreException shallow = assertThrows(BlockStoreException.class,
                () -> service(shallowCore).advance(cp, withBoundaryProof(base,
                        witnessProof(witness, 5016L))));
        assertTrue(shallow.getMessage().contains("cannot be proven"), shallow.getMessage());
        assertNull(new SnapfloorState(shallowCore.proxy()).loadFloor());
        assertNull(shallowCore.readAppliedMarker());

        // Crossing witness whose canonical boundary walk lands on another block.
        Sha256Hash other = checkpoint(123);
        FakeStore wrongCore = missedSlotCore(cp);
        wrongCore.addReward(witness, 5016L);
        wrongCore.addReward(other, 5004L);
        wrongCore.putFact(witness, 5016L, other);
        wrongCore.putFact(other, 5004L, null);
        BlockStoreException wrong = assertThrows(BlockStoreException.class,
                () -> service(wrongCore).advance(cp, withBoundaryProof(base,
                        witnessProof(witness, 5016L))));
        assertTrue(wrong.getMessage().contains("not the canonical missed-slot boundary"),
                wrong.getMessage());
        assertNull(new SnapfloorState(wrongCore.proxy()).loadFloor());
        assertNull(wrongCore.readAppliedMarker());
    }

    // ------------------------------------------------------------------
    // Construction guards
    // ------------------------------------------------------------------

    @Test
    void constructorRequiresCoreJournalAndUniqueMarkerStores() {
        FakeStore core = new FakeStore("core");
        assertThrows(IllegalArgumentException.class,
                () -> new LocalFloorService(null, List.<SnapshotImportStore>of(core)));
        assertThrows(IllegalArgumentException.class,
                () -> new LocalFloorService(core.proxy(), (List<SnapshotImportStore>) null));
        assertThrows(IllegalArgumentException.class,
                () -> new LocalFloorService(core.proxy(), List.<SnapshotImportStore>of()));
        assertThrows(IllegalArgumentException.class,
                () -> new LocalFloorService(core.proxy(),
                        List.<SnapshotImportStore>of(new FakeStore("dup"), new FakeStore("dup"))));
    }

    private static NetworkParameters testParams() {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        return params;
    }

    // ------------------------------------------------------------------
    // In-memory store + import marker fake
    // ------------------------------------------------------------------

    private static final class FakeStore implements InvocationHandler, SnapshotImportStore {
        final String name;
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<String, byte[]> settings = new HashMap<>();
        final Map<Sha256Hash, Long> blocks = new HashMap<>();
        final Map<Sha256Hash, Long> rewards = new HashMap<>();
        AppliedMarker marker;
        Map<String, byte[]> backupPos;
        Map<String, byte[]> backupSettings;
        boolean inBatch;
        boolean failCommit;
        boolean failMarker;
        int beginCalls;
        int commitCalls;
        int abortCalls;

        FakeStore(String name) {
            this.name = name;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        void save(String service, String key, byte[] value) {
            pos.put(service + "\0" + key, value.clone());
        }

        byte[] pos(String service, String key) {
            return pos.get(service + "\0" + key);
        }

        void addBlock(Sha256Hash hash, long chainlength) {
            blocks.put(hash, chainlength);
        }

        void addReward(Sha256Hash hash, long chainlength) {
            rewards.put(hash, chainlength);
        }

        void putFact(Sha256Hash beacon, long chainlength, Sha256Hash prevReward) {
            String text = "C|1\nR|" + chainlength + "|0|"
                    + (prevReward == null ? "-" : prevReward) + "\n";
            save(BranchFacts.SERVICE, "b_"
                    + net.bigtai.core.Utils.HEX.encode(beacon.getBytes()),
                    text.getBytes(StandardCharsets.UTF_8));
        }

        Long block(Sha256Hash hash) {
            return blocks.get(hash);
        }

        Long reward(Sha256Hash hash) {
            return rewards.get(hash);
        }

        private void begin() {
            beginCalls++;
            if (!inBatch) {
                backupPos = new HashMap<>();
                for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                    backupPos.put(e.getKey(), e.getValue().clone());
                }
                backupSettings = new HashMap<>();
                for (Map.Entry<String, byte[]> e : settings.entrySet()) {
                    backupSettings.put(e.getKey(), e.getValue().clone());
                }
            }
            inBatch = true;
        }

        private void commit() throws BlockStoreException {
            commitCalls++;
            if (failCommit) {
                failCommit = false;
                throw new BlockStoreException("injected core commit failure");
            }
            backupPos = null;
            backupSettings = null;
            inBatch = false;
        }

        private void abort() {
            abortCalls++;
            if (backupPos != null) {
                pos.clear();
                pos.putAll(backupPos);
            }
            if (backupSettings != null) {
                settings.clear();
                settings.putAll(backupSettings);
            }
            backupPos = null;
            backupSettings = null;
            inBatch = false;
        }

        @Override
        public String storeName() {
            return name;
        }

        @Override
        public void stage(byte[] snapshotId, List<SnapshotRecords.StagedRow> rows) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void swapStaged(byte[] snapshotId, byte[] checkpointHash,
                long checkpointChainlength) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void discardStaging(byte[] snapshotId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void discardOrphanStaging(byte[] snapshotIdOrNull) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<byte[]> listStagedSnapshotIds() {
            return List.of();
        }

        @Override
        public List<SnapshotRecords.StagedRow> readStaged(byte[] snapshotId) {
            return List.of();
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
                long checkpointChainlength) throws BlockStoreException {
            if (failMarker) {
                failMarker = false;
                throw new BlockStoreException("injected marker failure in " + name);
            }
            marker = new AppliedMarker(snapshotId, checkpointHash, checkpointChainlength);
        }

        @Override
        public void clearAppliedMarker() {
            marker = null;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "savePosState":
                    save((String) args[0], (String) args[1], (byte[]) args[2]);
                    return null;
                case "getPosState": {
                    byte[] value = pos.get(args[0] + "\0" + args[1]);
                    return value == null ? null : value.clone();
                }
                case "deletePosState":
                    pos.remove(args[0] + "\0" + args[1]);
                    return null;
                case "getPosStateByServicePrefix": {
                    String base = args[0] + "\0";
                    String prefix = (String) args[1];
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(base)
                                && e.getKey().substring(base.length()).startsWith(prefix)) {
                            out.put(e.getKey().substring(base.length()), e.getValue().clone());
                        }
                    }
                    return out;
                }
                case "getPosStateKeysByServicePrefix": {
                    String base = args[0] + "\0";
                    String prefix = (String) args[1];
                    Set<String> out = new HashSet<>();
                    for (String k : pos.keySet()) {
                        if (k.startsWith(base)
                                && k.substring(base.length()).startsWith(prefix)) {
                            out.add(k.substring(base.length()));
                        }
                    }
                    return out;
                }
                case "saveSettingValue":
                    settings.put((String) args[0], ((byte[]) args[1]).clone());
                    return null;
                case "getSettingValue": {
                    byte[] value = settings.get(args[0]);
                    return value == null ? null : value.clone();
                }
                case "beginDatabaseBatchWrite":
                    begin();
                    return null;
                case "isDatabaseBatchWrite":
                    return inBatch;
                case "commitDatabaseBatchWrite":
                    commit();
                    return null;
                case "abortDatabaseBatchWrite":
                    abort();
                    return null;
                case "getBlockEvaluationsByhashs": {
                    Long cl = blocks.get(args[0]);
                    return cl == null ? null
                            : BlockEvaluation.build((Sha256Hash) args[0], 0, cl, 0, 0, 2, true);
                }
                case "getRewardChainLength": {
                    Long cl = rewards.get(args[0]);
                    return cl == null ? -1L : cl;
                }
                case "getRewardPrevBlockHash":
                    return null;
                case "getParams":
                    return testParams();
                case "pruneHeaderRowsBelow": {
                    long below = (Long) args[0];
                    int limit = (Integer) args[1];
                    List<Sha256Hash> remove = new ArrayList<>();
                    for (Map.Entry<Sha256Hash, Long> e : blocks.entrySet()) {
                        if (remove.size() >= limit) {
                            break;
                        }
                        if (e.getValue() >= 0 && e.getValue() < below) {
                            remove.add(e.getKey());
                        }
                    }
                    remove.forEach(blocks::remove);
                    return remove.size();
                }
                case "pruneRewardRowsBelow": {
                    long below = (Long) args[0];
                    int limit = (Integer) args[1];
                    List<Sha256Hash> remove = new ArrayList<>();
                    for (Map.Entry<Sha256Hash, Long> e : rewards.entrySet()) {
                        if (remove.size() >= limit) {
                            break;
                        }
                        if (e.getValue() >= 0 && e.getValue() < below) {
                            remove.add(e.getKey());
                        }
                    }
                    remove.forEach(rewards::remove);
                    return remove.size();
                }
                case "toString":
                    return "local-floor-fake-" + name;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return -1L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == List.class) {
                        return new ArrayList<>();
                    }
                    if (method.getReturnType() == Set.class) {
                        return new TreeSet<>();
                    }
                    if (method.getReturnType() == Map.class) {
                        return new HashMap<>();
                    }
                    return null;
            }
        }
    }
}
