package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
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
import net.bigtai.state.ValidatorModule;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.SnapshotFloorAssembler;
import net.bigtai.store.SnapshotImportCoordinator;
import net.bigtai.store.SnapshotImportStore;

/** Runtime wiring lifecycle, readiness, refusal and restart tests. */
class SnapshotRuntimeCoordinatorTest {

    private static final long CL = 5000L;
    private static final long SLOT = 40_000L;
    private static final long EPOCH = 625L;

    private static byte[] filled(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private record Fixture(SnapshotServingSource source,
            net.bigtai.store.SnapshotFloorAssembler.Bundle bundle) {
        SnapshotFloor floor() {
            return bundle.floor();
        }
    }

    private static Fixture fixture(int fill, long chainlength) {
        return fixture(fill, chainlength, SnapshotFloor.FLOOR_SOURCE_SNAPSHOT);
    }

    private static Fixture fixture(int fill, long chainlength, int floorSource) {
        return fixture(fill, chainlength, floorSource, 0L);
    }

    private static Fixture fixture(int fill, long chainlength, int floorSource, long eraId) {
        byte[] genesis = filled(fill, 32);
        byte[] checkpoint = filled(fill + 1, 32);
        long epoch = chainlength / 8L;
        net.bigtai.params.TestParams params = new net.bigtai.params.TestParams();
        params.setSlotsPerEpoch(8L);
        byte[] parametersDigest = params.consensusDigest();
        int ruleVersion = params.getSnapshotRuleVersion();
        String chainId = params.getChainId();
        Map<String, Integer> versions = Map.of("core", 1, "lookback", 1);
        CoverageManifest coverage = CoverageManifest.baseline(versions);
        List<StateTree.Leaf> leaves = List.of(
                new StateTree.Leaf(
                        StateTree.keyMaterial("outputs",
                                new StateCodec.Writer().u64(0).toBytes()),
                        ("value-" + fill).getBytes(StandardCharsets.UTF_8)));
        long anchorCl = SnapshotConstants.expectedHeaderAnchorChainlength(chainlength, 8L);
        byte[] headerChainDigest = filled(0x55, 32);
        byte[] finalizedHash = filled(0x15, 32);
        List<StateTree.Leaf> lookbackLeaves = new ArrayList<>();
        lookbackLeaves.add(new LookbackCodec.FinalityEntry(epoch - 1, finalizedHash, true)
                .toLeaf());
        lookbackLeaves.add(new LookbackCodec.HdrchainEntry(anchorCl, headerChainDigest).toLeaf());
        lookbackLeaves.add(new LookbackCodec.CkptEntry(epoch, checkpoint, chainlength, true,
                false).toLeaf());
        lookbackLeaves.add(new LookbackCodec.JustEntry(epoch, epoch - 1, finalizedHash, epoch,
                checkpoint, true).toLeaf());
        lookbackLeaves.add(new LookbackCodec.CkptEntry(epoch - 1, finalizedHash,
                Math.min(chainlength, (epoch - 1) * 8L), true, true).toLeaf());
        lookbackLeaves.add(new LookbackCodec.JustEntry(epoch - 1, epoch - 2, filled(0x16, 32),
                epoch - 1, finalizedHash, true).toLeaf());
        lookbackLeaves.add(new LookbackCodec.FloorTermEntry(List.of(), List.of(), List.of())
                .toLeaf());
        StateSnapshotBuilder builder = new StateSnapshotBuilder(chainId, eraId,
                genesis, checkpoint, chainlength, SLOT, epoch, parametersDigest, ruleVersion,
                coverage);
        builder.addModule("core", 1, leaves);
        builder.addModule("lookback", 1, lookbackLeaves);
        StateSnapshotBuilder.Result built = builder.build();
        Map<String, List<StateTree.Leaf>> byModule = new LinkedHashMap<>();
        byModule.put("core", leaves);
        byModule.put("lookback", lookbackLeaves);
        SnapshotFloorAssembler.Bundle bundle;
        try {
            bundle = SnapshotFloorAssembler.assemble(new SnapshotFloorAssembler.Inputs(
                    coverage.schemaVersion(), ruleVersion, parametersDigest, eraId, chainId,
                    genesis, checkpoint, chainlength, SLOT, epoch, 8L, floorSource,
                    headerChainDigest, byModule, built, epoch - 1, true, List.of(), List.of(),
                    List.of()));
        } catch (Exception e) {
            throw new IllegalStateException("fixture floor assembly failed", e);
        }
        SnapshotServingSource source = SnapshotServingSource.fromBuilt(built, byModule,
                filled(0x7a, 12), filled(0x7b, 20));
        return new Fixture(source, bundle);
    }

    private static void seed(FakeStore store, Fixture f) throws Exception {
        SnapfloorState state = store.snapfloor();
        state.saveFloor(f.bundle.floor());
        state.saveMembership(f.bundle.membership());
        for (Map.Entry<String, FloorMembershipImage> e : f.bundle.membershipImages().entrySet()) {
            state.saveMembershipImage(e.getKey(), e.getValue());
        }
        state.saveHeaderChainAnchor(f.bundle.anchor());
        state.saveFloorEvidence(f.bundle.completion());
        store.putOfficial(net.bigtai.store.SnapfloorCoreJournal.ANCCKPT_SERVICE,
                f.bundle.terminator().floorKey(), f.bundle.terminator().toBytes());
        store.rewards.put(0L, new net.bigtai.core.TXReward(
                Sha256Hash.wrap(f.bundle.floor().genesisHash), true, false, null, null, 0L));
    }

    private static ImportJournal journal(Fixture f, int phase) {
        return new ImportJournal(phase, f.floor().snapshotId, f.floor().snapshotCommitment,
                f.floor().checkpointChainlength, f.floor().checkpointSlot,
                f.floor().checkpointEpoch, f.floor().stateRoot,
                f.floor().stateCoverageDigest,
                List.of(new StoreEntry("core", 0L, new byte[32])));
    }

    private static SnapshotVoteCollector voteCollector() {
        return new SnapshotVoteCollector(new BcPQSignatureProvider(),
                List.of(new ValidatorModule.Entry(filled(1, 2592), BigInteger.ONE)));
    }

    // ------------------------------------------------------------------
    // Floor indexed / cleared
    // ------------------------------------------------------------------

    @Test
    void floorIndexedBindsSourceAndVoteCollectorAndAdvertisesBit() throws Exception {
        Fixture f = fixture(1, CL);
        FakeStore store = new FakeStore();
        seed(store, f);
        store.resetWrites();
        FakeBinding binding = new FakeBinding();
        SnapshotVoteCollector votes = voteCollector();
        SnapshotRuntimeCoordinator coordinator =
                new SnapshotRuntimeCoordinator(store.proxy, binding, null, null, null);

        assertTrue(coordinator.onFloorIndexed(f.source, votes));

        assertSame(f.source, binding.installedSource);
        assertSame(votes, binding.installedVotes);
        assertTrue(binding.serving);
        assertTrue(coordinator.isIndexed());
        assertTrue(coordinator.isAdvertised());
        assertTrue(coordinator.snapshotServing());
        assertSame(coordinator.readiness(), votes.readiness());
        for (SnapshotLiveReadiness.Operation op : SnapshotLiveReadiness.Operation.values()) {
            assertTrue(coordinator.isReady(op), op + " must be ready");
        }
        assertEquals(0, store.writes, "indexing must not write the store");
    }

    @Test
    void floorClearRemovesSourceAndWithdrawsBitWithoutStoreWrites() throws Exception {
        Fixture f = fixture(1, CL);
        FakeStore store = new FakeStore();
        seed(store, f);
        store.resetWrites();
        FakeBinding binding = new FakeBinding();
        SnapshotRuntimeCoordinator coordinator =
                new SnapshotRuntimeCoordinator(store.proxy, binding, null, null, null);
        assertTrue(coordinator.onFloorIndexed(f.source, null));

        coordinator.onFloorCleared();

        assertNull(binding.installedSource);
        assertNull(coordinator.source());
        assertFalse(binding.serving);
        assertFalse(coordinator.isIndexed());
        assertFalse(coordinator.isAdvertised());
        assertEquals(0, store.writes, "clearing runtime serving must not write the store");
    }

    @Test
    void floorIndexedRefusesMismatchedOrMissingFloorFailClosed() throws Exception {
        Fixture stored = fixture(1, CL);
        Fixture other = fixture(2, CL);
        FakeStore store = new FakeStore();
        seed(store, stored);
        store.resetWrites();
        FakeBinding binding = new FakeBinding();
        SnapshotRuntimeCoordinator coordinator =
                new SnapshotRuntimeCoordinator(store.proxy, binding, null, null, null);

        assertFalse(coordinator.onFloorIndexed(other.source, null));
        assertNull(binding.installedSource);
        assertFalse(binding.serving);
        assertFalse(coordinator.isIndexed());
        assertEquals(0, store.writes);

        store.clearFloorForTest();
        store.resetWrites();
        assertFalse(coordinator.refreshFromPersistedFloor(stored.source, null));
        assertNull(binding.installedSource);
        assertFalse(binding.serving);
        assertEquals(0, store.writes);
    }

    @Test
    void sourceValidationBindsConfiguredEraAndRefusesMismatchedOrTamperedIdentity()
            throws Exception {
        Fixture era7 = fixture(1, CL, SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, 7L);
        FakeStore store = new FakeStore();
        seed(store, era7);
        store.resetWrites();
        FakeBinding binding = new FakeBinding();
        SnapshotRuntimeCoordinator configured =
                new SnapshotRuntimeCoordinator(
                        (SnapshotRuntimeCoordinator.StoreSource) () -> store.proxy, binding, null,
                        null, null, 7L);
        assertTrue(configured.onFloorIndexed(era7.source, null),
                "a configured era-7 coordinator must bind its era-7 verified floor");
        assertTrue(binding.serving);
        assertSame(era7.source, binding.installedSource);
        assertEquals(0, store.writes);

        FakeBinding wrongBinding = new FakeBinding();
        SnapshotRuntimeCoordinator era0 =
                new SnapshotRuntimeCoordinator(
                        (SnapshotRuntimeCoordinator.StoreSource) () -> store.proxy, wrongBinding,
                        null, null, null);
        assertFalse(era0.onFloorIndexed(era7.source, null),
                "an era-0 coordinator must refuse an era-7 floor");
        assertNull(wrongBinding.installedSource);
        assertFalse(era0.isIndexed());
        assertEquals(0, store.writes);

        // Tampered chain identity in the stored floor fails closed before serving.
        Fixture tampered = fixture(1, CL);
        FakeStore tamperedStore = new FakeStore();
        seed(tamperedStore, tampered);
        SnapshotFloor wrongChain = new SnapshotFloor(tampered.floor().schemaVersion,
                tampered.floor().ruleVersion, tampered.floor().parametersDigest,
                tampered.floor().eraId, "other-chain", tampered.floor().genesisHash,
                tampered.floor().checkpointHash, tampered.floor().checkpointChainlength,
                tampered.floor().checkpointSlot, tampered.floor().checkpointEpoch,
                tampered.floor().stateRoot, tampered.floor().snapshotId,
                tampered.floor().snapshotCommitment, tampered.floor().stateCoverageDigest,
                tampered.floor().modules, tampered.floor().headerAnchorChainlength,
                tampered.floor().headerChainDigest, tampered.floor().floorSource,
                tampered.floor().flags);
        tamperedStore.snapfloor().saveFloor(wrongChain);
        tamperedStore.resetWrites();
        FakeBinding tamperedBinding = new FakeBinding();
        SnapshotRuntimeCoordinator rejectTampered =
                new SnapshotRuntimeCoordinator(tamperedStore.proxy, tamperedBinding, null, null,
                        null);
        assertFalse(rejectTampered.onFloorIndexed(tampered.source, null));
        assertNull(tamperedBinding.installedSource);
        assertFalse(rejectTampered.isIndexed());
        assertEquals(0, tamperedStore.writes);
    }

    @Test
    void localFloorIndexedBindsComputedServingSourceIdempotentlyWithoutWrites() throws Exception {
        Fixture local = fixture(1, CL, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        Fixture other = fixture(2, CL, SnapshotFloor.FLOOR_SOURCE_LOCAL);
        FakeStore store = new FakeStore();
        seed(store, local);
        store.resetWrites();
        FakeBinding binding = new FakeBinding();
        SnapshotRuntimeCoordinator coordinator =
                new SnapshotRuntimeCoordinator(store.proxy, binding, null, null, null);

        assertTrue(coordinator.onFloorIndexed(local.source, null));
        assertSame(local.source, binding.installedSource);
        assertTrue(binding.serving);
        assertTrue(coordinator.isIndexed());
        assertEquals(0, store.writes, "local floor serving bind must not write the store");

        // Repeated registration of the same source is idempotent.
        assertTrue(coordinator.onFloorIndexed(local.source, null));
        assertSame(local.source, binding.installedSource);
        assertTrue(binding.serving);
        assertEquals(0, store.writes);

        // A different checkpoint/state source against the same local floor fails closed.
        assertFalse(coordinator.onFloorIndexed(other.source, null));
        assertNull(binding.installedSource);
        assertFalse(binding.serving);
        assertFalse(coordinator.isIndexed());
        assertEquals(0, store.writes);
    }

    // ------------------------------------------------------------------
    // Import lifecycle
    // ------------------------------------------------------------------

    @Test
    void importStartRefusesReadsServingAndSigningAndClearsSource() throws Exception {
        Fixture f = fixture(1, CL);
        FakeStore store = new FakeStore();
        seed(store, f);
        FakeBinding binding = new FakeBinding();
        SnapshotVoteCollector votes = voteCollector();
        SnapshotRuntimeCoordinator coordinator =
                new SnapshotRuntimeCoordinator(store.proxy, binding, null, null, null);
        assertTrue(coordinator.onFloorIndexed(f.source, votes));

        store.snapfloor().saveJournal(journal(f, ImportJournal.PHASE_PREPARED));
        store.resetWrites();
        coordinator.onImportStarted();

        assertNull(binding.installedSource);
        assertNull(binding.installedVotes);
        assertFalse(binding.serving);
        assertFalse(coordinator.isIndexed());
        for (SnapshotLiveReadiness.Operation op : SnapshotLiveReadiness.Operation.values()) {
            assertFalse(coordinator.isReady(op), op + " must be refused while PREPARED");
            SnapshotLiveReadiness.NotReadyException ex = assertThrows(
                    SnapshotLiveReadiness.NotReadyException.class,
                    () -> coordinator.readiness().requireReady(op));
            assertTrue(ex.getMessage().contains("PREPARED or COMMITTED"), ex.getMessage());
        }
        assertFalse(votes.readiness().isReady(SnapshotLiveReadiness.Operation.SIGNING));
        assertEquals(0, store.writes, "import start refusal must not write the store");
    }

    @Test
    void importCompletionRunsHooksThenRebindsAndAdvertises() throws Exception {
        Fixture old = fixture(1, CL);
        Fixture fresh = fixture(2, CL + 1000L);
        FakeStore store = new FakeStore();
        seed(store, old);
        store.snapfloor().saveJournal(journal(old, ImportJournal.PHASE_PREPARED));
        FakeBinding binding = new FakeBinding();
        List<String> events = new ArrayList<>();
        List<SnapshotSyncService.ImportOutcome> outcomes = new ArrayList<>();
        SnapshotPostImportHooks hooks = new SnapshotPostImportHooks()
                .add("reset-cache-a", outcome -> {
                    events.add("reset-cache-a");
                    outcomes.add(outcome);
                })
                .add("reset-cache-b", outcome -> events.add("reset-cache-b"));
        SnapshotVoteCollector votes = voteCollector();
        SnapshotRuntimeCoordinator coordinator = new SnapshotRuntimeCoordinator(
                store.proxy, binding, hooks, null, null);
        coordinator.onImportStarted();
        // Simulate the import completion transaction: new floor, journal cleared.
        seed(store, fresh);
        store.snapfloor().clearJournal();
        store.resetWrites();

        SnapshotSyncService.ImportOutcome outcome = new SnapshotSyncService.ImportOutcome(
                fresh.floor(), null, Map.of(), null, null, fresh.source.body(), Map.of());
        List<String> executed = coordinator.onImportCompleted(outcome, fresh.source, votes);

        assertEquals(List.of("reset-cache-a", "reset-cache-b"), executed);
        assertEquals(List.of("reset-cache-a", "reset-cache-b"), events);
        assertSame(outcome, outcomes.get(0));
        assertSame(fresh.source, binding.installedSource);
        assertSame(votes, binding.installedVotes);
        assertTrue(binding.serving);
        assertTrue(coordinator.isIndexed());
        assertTrue(coordinator.isAdvertised());
        assertTrue(coordinator.isReady(SnapshotLiveReadiness.Operation.SERVING));
        assertEquals(0, store.writes, "completion binding must not write the store");
    }

    @Test
    void importCompletionWithDurableCommittedJournalRefusesBindingButRunsHooks()
            throws Exception {
        Fixture fresh = fixture(2, CL + 1000L);
        FakeStore store = new FakeStore();
        seed(store, fresh);
        store.snapfloor().saveJournal(journal(fresh, ImportJournal.PHASE_COMMITTED));
        store.resetWrites();
        FakeBinding binding = new FakeBinding();
        List<String> events = new ArrayList<>();
        SnapshotPostImportHooks hooks = new SnapshotPostImportHooks()
                .add("reset", outcome -> events.add("reset"));
        SnapshotRuntimeCoordinator coordinator = new SnapshotRuntimeCoordinator(
                store.proxy, binding, hooks, null, null);

        List<String> executed = coordinator.onImportCompleted(null, fresh.source, null);

        assertEquals(List.of("reset"), executed);
        assertEquals(List.of("reset"), events);
        assertNull(binding.installedSource);
        assertFalse(binding.serving);
        assertFalse(coordinator.isIndexed());
        assertFalse(coordinator.isAdvertised());
        assertFalse(coordinator.isReady(SnapshotLiveReadiness.Operation.SERVING));
        assertEquals(0, store.writes, "refused completion must not write the store");
    }

    @Test
    void importFailureAndRebuildRefuseServingUntilRebuilt() throws Exception {
        Fixture a = fixture(1, CL);
        Fixture b = fixture(2, CL + 1000L);
        FakeStore store = new FakeStore();
        seed(store, a);
        store.resetWrites();
        FakeBinding binding = new FakeBinding();
        SnapshotRuntimeCoordinator coordinator =
                new SnapshotRuntimeCoordinator(store.proxy, binding, null, null, null);
        assertTrue(coordinator.onFloorIndexed(a.source, null));

        coordinator.onImportFailed();
        assertNull(binding.installedSource);
        assertFalse(binding.serving);
        assertFalse(coordinator.isIndexed());

        assertTrue(coordinator.onFloorIndexed(a.source, null));
        coordinator.onFloorRebuildStarted();
        assertTrue(coordinator.readiness().isRebuilding());
        assertNull(binding.installedSource);
        assertFalse(binding.serving);
        for (SnapshotLiveReadiness.Operation op : SnapshotLiveReadiness.Operation.values()) {
            assertFalse(coordinator.isReady(op));
        }

        // Rebuild completion with a source that does not match the persisted
        // floor is refused and leaves serving cleared.
        assertFalse(coordinator.onFloorRebuildCompleted(b.source, null));
        assertFalse(coordinator.readiness().isRebuilding());
        assertNull(binding.installedSource);
        assertFalse(binding.serving);

        seed(store, b);
        store.resetWrites();
        coordinator.onFloorRebuildStarted();
        assertTrue(coordinator.onFloorRebuildCompleted(b.source, null));
        assertSame(b.source, binding.installedSource);
        assertTrue(binding.serving);
        assertTrue(coordinator.isIndexed());
        assertEquals(0, store.writes, "rebuild lifecycle calls must not write the store");
    }

    // ------------------------------------------------------------------
    // Readiness from persisted journal/floor
    // ------------------------------------------------------------------

    @Test
    void journalPreparedAndCommittedReflectInReadiness() throws Exception {
        Fixture f = fixture(1, CL);
        FakeStore store = new FakeStore();
        FakeBinding binding = new FakeBinding();
        SnapshotRuntimeCoordinator coordinator =
                new SnapshotRuntimeCoordinator(store.proxy, binding, null, null, null);

        // No floor: fail closed for all snapshot operations.
        for (SnapshotLiveReadiness.Operation op : SnapshotLiveReadiness.Operation.values()) {
            assertFalse(coordinator.isReady(op), op + " must be refused without a floor");
        }

        seed(store, f);
        store.resetWrites();
        for (SnapshotLiveReadiness.Operation op : SnapshotLiveReadiness.Operation.values()) {
            assertTrue(coordinator.isReady(op));
        }
        for (int phase : new int[] { ImportJournal.PHASE_PREPARED,
                ImportJournal.PHASE_COMMITTED }) {
            store.snapfloor().saveJournal(journal(f, phase));
            store.resetWrites();
            for (SnapshotLiveReadiness.Operation op : SnapshotLiveReadiness.Operation.values()) {
                assertFalse(coordinator.isReady(op), op + " must be refused at phase " + phase);
                assertTrue(coordinator.readiness().notReadyReason(op)
                        .contains("PREPARED or COMMITTED"));
            }
            assertEquals(0, store.writes);
        }

        // An un-cleared ACTIVE completion marker is busy until recovery.
        store.snapfloor().saveJournal(journal(f, ImportJournal.PHASE_ACTIVE));
        store.resetWrites();
        assertFalse(coordinator.isReady(SnapshotLiveReadiness.Operation.SERVING));
        assertEquals(0, store.writes);
        store.snapfloor().clearJournal();

        // Corrupt journal fails closed for every operation.
        store.putOfficial(SnapfloorState.SERVICE, SnapfloorState.JOURNAL_KEY, new byte[] { 1, 2 });
        store.resetWrites();
        for (SnapshotLiveReadiness.Operation op : SnapshotLiveReadiness.Operation.values()) {
            assertFalse(coordinator.isReady(op));
            assertTrue(coordinator.readiness().notReadyReason(op).contains("unreadable"));
        }
        assertEquals(0, store.writes);
    }

    // ------------------------------------------------------------------
    // Restart / recovery
    // ------------------------------------------------------------------

    @Test
    void recoverAndBindClearsActiveJournalThenBindsDeterministically() throws Exception {
        Fixture f = fixture(1, CL);
        FakeStore store = new FakeStore();
        seed(store, f);
        store.snapfloor().saveJournal(journal(f, ImportJournal.PHASE_ACTIVE));
        FakeBinding binding = new FakeBinding();
        SnapshotImportCoordinator importer = new SnapshotImportCoordinator(
                new FakeCoreJournal(store), List.of(new FakeImportStore()));
        SnapshotRuntimeCoordinator coordinator = new SnapshotRuntimeCoordinator(
                store.proxy, binding, null, importer, null);

        SnapshotRuntimeCoordinator.RecoveryBinding first =
                coordinator.recoverAndBind(f.source, null);

        assertEquals(SnapshotImportCoordinator.RecoveryAction.CLEARED_ACTIVE_JOURNAL,
                first.recovery().action());
        assertTrue(first.indexed());
        assertTrue(first.advertised());
        assertSame(f.source, binding.installedSource);
        assertTrue(binding.serving);
        assertTrue(coordinator.isReady(SnapshotLiveReadiness.Operation.SERVING));

        // A second recovery is deterministic: no journal to clean, the
        // matching source is revalidated and advertised again.
        SnapshotRuntimeCoordinator.RecoveryBinding second = coordinator.recoverAndBind();
        assertEquals(SnapshotImportCoordinator.RecoveryAction.NO_JOURNAL_CLEANUP,
                second.recovery().action());
        assertTrue(second.indexed());
        assertTrue(second.advertised());
        assertSame(f.source, binding.installedSource);
        assertTrue(binding.serving);
    }

    @Test
    void recoverAndBindDiscardsPreparedJournalAndLeavesServingCleared() throws Exception {
        Fixture f = fixture(1, CL);
        FakeStore store = new FakeStore();
        seed(store, f);
        store.snapfloor().saveJournal(journal(f, ImportJournal.PHASE_PREPARED));
        FakeBinding binding = new FakeBinding();
        SnapshotImportCoordinator importer = new SnapshotImportCoordinator(
                new FakeCoreJournal(store), List.of(new FakeImportStore()));
        SnapshotRuntimeCoordinator coordinator = new SnapshotRuntimeCoordinator(
                store.proxy, binding, null, importer, null);

        SnapshotRuntimeCoordinator.RecoveryBinding result = coordinator.recoverAndBind();

        assertEquals(SnapshotImportCoordinator.RecoveryAction.DISCARDED_PREPARED_IMPORT,
                result.recovery().action());
        assertFalse(result.indexed());
        assertFalse(result.advertised());
        assertNull(binding.installedSource);
        assertFalse(binding.serving);
        assertTrue(coordinator.isReady(SnapshotLiveReadiness.Operation.SERVING));
        assertTrue(coordinator.onFloorIndexed(f.source, null));
        assertSame(f.source, binding.installedSource);
        assertTrue(binding.serving);
    }

    @Test
    void recoverWithoutImportCoordinatorFailsClosedAndWritesNothing() throws Exception {
        Fixture f = fixture(1, CL);
        FakeStore store = new FakeStore();
        seed(store, f);
        store.resetWrites();
        FakeBinding binding = new FakeBinding();
        SnapshotRuntimeCoordinator coordinator =
                new SnapshotRuntimeCoordinator(store.proxy, binding, null, null, null);

        assertThrows(BlockStoreException.class, coordinator::recoverAndBind);
        assertNull(binding.installedSource);
        assertFalse(binding.serving);
        assertFalse(coordinator.isIndexed());
        assertEquals(0, store.writes);
    }

    // ------------------------------------------------------------------
    // Fakes
    // ------------------------------------------------------------------

    private static final class FakeBinding implements SnapshotServingLifecycle.Binding {
        SnapshotServingSource installedSource;
        SnapshotVoteCollector installedVotes;
        boolean serving;

        @Override
        public void installSnapshotSource(SnapshotServingSource source,
                SnapshotVoteCollector voteCollector) {
            installedSource = source;
            installedVotes = voteCollector;
        }

        @Override
        public void setSnapshotServing(boolean serving) {
            this.serving = serving;
        }

        @Override
        public boolean snapshotServing() {
            return serving;
        }
    }

    /** In-memory pos_state core store plus a write counter. */
    private static final class FakeStore {
        final Map<String, Map<String, byte[]>> services = new LinkedHashMap<>();
        final Map<Long, net.bigtai.core.TXReward> rewards = new LinkedHashMap<>();
        final net.bigtai.params.NetworkParameters params;
        int writes;
        final BlockStoreInterface proxy;

        FakeStore() {
            net.bigtai.params.TestParams params = new net.bigtai.params.TestParams();
            params.setSlotsPerEpoch(8L);
            this.params = params;
            this.proxy = (BlockStoreInterface) Proxy.newProxyInstance(
                    SnapshotRuntimeCoordinatorTest.class.getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, (p, method, args) -> {
                        String name = method.getName();
                        switch (name) {
                            case "getParams":
                                return params;
                            case "getRewardConfirmedAtHeight":
                                return rewards.get((Long) args[0]);
                            case "getMaxConfirmedReward": {
                                net.bigtai.core.TXReward best = null;
                                for (net.bigtai.core.TXReward r : rewards.values()) {
                                    if (best == null
                                            || r.getChainLength() > best.getChainLength()) {
                                        best = r;
                                    }
                                }
                                return best;
                            }
                            case "getPosState":
                                return get((String) args[0], (String) args[1]);
                            case "savePosState":
                                writes++;
                                putOfficial((String) args[0], (String) args[1],
                                        (byte[]) args[2]);
                                return null;
                            case "deletePosState":
                                writes++;
                                Map<String, byte[]> service = services.get((String) args[0]);
                                if (service != null) {
                                    service.remove((String) args[1]);
                                }
                                return null;
                            case "getPosStateKeysByServicePrefix": {
                                Map<String, byte[]> s = services.get((String) args[0]);
                                java.util.Set<String> keys = new java.util.HashSet<>();
                                if (s != null) {
                                    String prefix = (String) args[1];
                                    for (String key : s.keySet()) {
                                        if (key.startsWith(prefix)) {
                                            keys.add(key);
                                        }
                                    }
                                }
                                return keys;
                            }
                            case "getPosStateByService": {
                                Map<String, byte[]> s = services.get((String) args[0]);
                                Map<String, byte[]> out = new LinkedHashMap<>();
                                if (s != null) {
                                    for (Map.Entry<String, byte[]> e : s.entrySet()) {
                                        out.put(e.getKey(), e.getValue().clone());
                                    }
                                }
                                return out;
                            }
                            case "getPosStateByServicePrefix": {
                                Map<String, byte[]> s = services.get((String) args[0]);
                                Map<String, byte[]> out = new LinkedHashMap<>();
                                if (s != null) {
                                    String prefix = (String) args[1];
                                    for (Map.Entry<String, byte[]> e : s.entrySet()) {
                                        if (e.getKey().startsWith(prefix)) {
                                            out.put(e.getKey(), e.getValue().clone());
                                        }
                                    }
                                }
                                return out;
                            }
                            case "beginDatabaseBatchWrite":
                            case "commitDatabaseBatchWrite":
                            case "abortDatabaseBatchWrite":
                                return null;
                            case "isDatabaseBatchWrite":
                                return false;
                            case "toString":
                                return "FakeStore";
                            default:
                                break;
                        }
                        if (method.getReturnType() == boolean.class) {
                            return false;
                        }
                        if (method.getReturnType() == int.class) {
                            return 0;
                        }
                        if (method.getReturnType() == long.class) {
                            return 0L;
                        }
                        if (method.getReturnType() == byte[].class) {
                            return new byte[32];
                        }
                        return null;
                    });
        }

        SnapfloorState snapfloor() {
            return new SnapfloorState(proxy);
        }

        void putOfficial(String service, String key, byte[] value) throws Exception {
            services.computeIfAbsent(service, k -> new LinkedHashMap<>())
                    .put(key, value.clone());
        }

        byte[] get(String service, String key) {
            Map<String, byte[]> s = services.get(service);
            if (s == null) {
                return null;
            }
            byte[] value = s.get(key);
            return value == null ? null : value.clone();
        }

        void resetWrites() throws Exception {
            writes = 0;
        }

        void clearFloorForTest() throws Exception {
            Map<String, byte[]> service = services.get(SnapfloorState.SERVICE);
            if (service != null) {
                service.remove(SnapfloorState.FLOOR_KEY);
            }
        }
    }

    private static final class FakeCoreJournal
            implements SnapshotImportCoordinator.CoreJournal {
        private final SnapfloorState state;

        FakeCoreJournal(FakeStore store) {
            this.state = store.snapfloor();
        }

        @Override
        public ImportJournal loadJournal() throws BlockStoreException {
            return state.loadJournal();
        }

        @Override
        public void saveJournal(ImportJournal journal) throws BlockStoreException {
            state.saveJournal(journal);
        }

        @Override
        public void clearJournal() throws BlockStoreException {
            state.clearJournal();
        }

        @Override
        public SnapshotFloor loadFloor() throws BlockStoreException {
            return state.loadFloor();
        }

        @Override
        public void writeCompletion(SnapshotImportCoordinator.Completion completion)
                throws BlockStoreException {
            state.saveFloor(completion.floor());
            if (completion.activeJournal() != null) {
                state.saveJournal(completion.activeJournal());
            } else {
                state.clearJournal();
            }
        }
    }

    private static final class FakeImportStore implements SnapshotImportStore {
        private final Map<String, List<StagedRow>> staging = new LinkedHashMap<>();
        private AppliedMarker marker;

        @Override
        public String storeName() {
            return "core";
        }

        @Override
        public void stage(byte[] snapshotId, List<StagedRow> rows) {
            staging.put(hex(snapshotId), List.copyOf(rows));
        }

        @Override
        public void swapStaged(byte[] snapshotId, byte[] checkpointHash,
                long checkpointChainlength) {
            marker = new AppliedMarker(snapshotId, checkpointHash, checkpointChainlength);
        }

        @Override
        public void discardStaging(byte[] snapshotId) {
            staging.remove(hex(snapshotId));
        }

        @Override
        public void discardOrphanStaging(byte[] snapshotIdOrNull) {
            if (snapshotIdOrNull == null) {
                staging.clear();
            } else {
                String keep = hex(snapshotIdOrNull);
                staging.keySet().removeIf(k -> !k.equals(keep));
            }
        }

        @Override
        public List<byte[]> listStagedSnapshotIds() {
            List<byte[]> out = new ArrayList<>();
            for (String sid : staging.keySet()) {
                out.add(unhex(sid));
            }
            return out;
        }

        @Override
        public List<StagedRow> readStaged(byte[] snapshotId) {
            return staging.getOrDefault(hex(snapshotId), List.of());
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

        private static String hex(byte[] bytes) {
            return java.util.HexFormat.of().formatHex(bytes);
        }

        private static byte[] unhex(String value) {
            return java.util.HexFormat.of().parseHex(value);
        }
    }
}
