package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import net.bigtai.state.CoverageManifest;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/** Snapshot serving source lifecycle binding/clearing and re-advertisement tests. */
class SnapshotServingLifecycleTest {

    private static byte[] filled(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static SnapshotServingSource source(int fill) {
        byte[] genesis = filled(fill, 32);
        byte[] checkpoint = filled(fill + 1, 32);
        Map<String, Integer> versions = Map.of("core", 1);
        CoverageManifest coverage = CoverageManifest.baseline(versions);
        List<StateTree.Leaf> leaves = List.of(
                new StateTree.Leaf(
                        StateTree.keyMaterial("outputs",
                                new StateCodec.Writer().u64(0).toBytes()),
                        ("value-" + fill).getBytes(StandardCharsets.UTF_8)));
        StateSnapshotBuilder builder = new StateSnapshotBuilder("lifecycle-test", 0L,
                genesis, checkpoint, 5000L, 40_000L, 625L, filled(9, 32), 2, coverage);
        builder.addModule("core", 1, leaves);
        StateSnapshotBuilder.Result built = builder.build();
        Map<String, List<StateTree.Leaf>> byModule = new LinkedHashMap<>();
        byModule.put("core", leaves);
        return SnapshotServingSource.fromBuilt(built, byModule, filled(0x7a, 12),
                filled(0x7b, 20));
    }

    private static final class FakeBinding implements SnapshotServingLifecycle.Binding {
        SnapshotServingSource installedSource;
        SnapshotVoteCollector installedVotes;
        boolean serving;
        int installCalls;
        final List<Boolean> servingCalls = new ArrayList<>();

        @Override
        public void installSnapshotSource(SnapshotServingSource source,
                SnapshotVoteCollector voteCollector) {
            installCalls++;
            installedSource = source;
            installedVotes = voteCollector;
        }

        @Override
        public void setSnapshotServing(boolean serving) {
            this.serving = serving;
            servingCalls.add(serving);
        }

        @Override
        public boolean snapshotServing() {
            return serving;
        }
    }

    @Test
    void verifiedFloorCommitBindsSourceAndAdvertisesNodeSnapshotBit() {
        FakeBinding binding = new FakeBinding();
        SnapshotServingLifecycle lifecycle = new SnapshotServingLifecycle(binding);
        SnapshotServingSource source = source(1);

        assertTrue(lifecycle.onFloorCommitted(source, null));

        assertSame(source, binding.installedSource);
        assertSame(source, lifecycle.source());
        assertTrue(binding.serving);
        assertTrue(lifecycle.snapshotServing());
        assertTrue(lifecycle.isAdvertised());
        assertEquals(1, binding.installCalls);
        assertEquals(List.of(true), binding.servingCalls);
    }

    @Test
    void importStartClearsSourceAndWithdrawsBit() {
        FakeBinding binding = new FakeBinding();
        SnapshotServingLifecycle lifecycle = new SnapshotServingLifecycle(binding);
        lifecycle.onVerifiedFloorCommitted(source(1), null);

        lifecycle.onImportStarted();

        assertNull(binding.installedSource);
        assertNull(binding.installedVotes);
        assertNull(lifecycle.source());
        assertFalse(binding.serving);
        assertFalse(lifecycle.isAdvertised());
        assertFalse(lifecycle.snapshotServing());
    }

    @Test
    void importCompletionRunsPostImportHooksThenBindsAndReAdvertises() throws Exception {
        FakeBinding binding = new FakeBinding();
        List<String> events = new ArrayList<>();
        SnapshotPostImportHooks hooks = new SnapshotPostImportHooks()
                .add("clear-cache-a", outcome -> events.add("clear-cache-a"))
                .add("clear-cache-b", outcome -> events.add("clear-cache-b"));
        SnapshotServingLifecycle lifecycle =
                new SnapshotServingLifecycle(binding, null, hooks);
        lifecycle.onVerifiedFloorCommitted(source(1), null);
        events.clear();

        SnapshotServingSource fresh = source(2);
        List<String> executed = lifecycle.onImportCompleted(fresh, null);

        assertEquals(List.of("clear-cache-a", "clear-cache-b"), executed);
        assertEquals(List.of("clear-cache-a", "clear-cache-b"), events);
        assertSame(fresh, binding.installedSource);
        assertTrue(binding.serving);
        assertTrue(lifecycle.isAdvertised());
    }

    @Test
    void failingPostImportHookLeavesServingClearedAndPropagates() {
        FakeBinding binding = new FakeBinding();
        SnapshotPostImportHooks hooks = new SnapshotPostImportHooks()
                .add("ok", outcome -> {
                })
                .add("boom", outcome -> {
                    throw new IllegalStateException("cache reset failed");
                });
        SnapshotServingLifecycle lifecycle =
                new SnapshotServingLifecycle(binding, null, hooks);
        lifecycle.onVerifiedFloorCommitted(source(1), null);

        Exception ex = assertThrows(IllegalStateException.class,
                () -> lifecycle.onImportCompleted(source(2), null));
        assertTrue(ex.getMessage().contains("cache reset failed"));
        assertNull(binding.installedSource);
        assertFalse(binding.serving);
        assertFalse(lifecycle.isAdvertised());
        assertNull(lifecycle.source());
    }

    @Test
    void noSnapshotAndClearAreIdempotentAndWithdrawTheBit() {
        FakeBinding binding = new FakeBinding();
        SnapshotServingLifecycle lifecycle = new SnapshotServingLifecycle(binding);
        lifecycle.onVerifiedFloorCommitted(source(1), null);

        lifecycle.onNoSnapshot();
        lifecycle.clear();

        assertNull(binding.installedSource);
        assertFalse(binding.serving);
        assertFalse(lifecycle.isAdvertised());
    }

    @Test
    void readinessGateWithholdsAdvertisementUntilJournalIsReadable() {
        FakeBinding binding = new FakeBinding();
        AtomicBoolean journalBusy = new AtomicBoolean(true);
        SnapshotLiveReadiness readiness = new SnapshotLiveReadiness(
                journalBusy::get);
        SnapshotServingLifecycle lifecycle =
                new SnapshotServingLifecycle(binding, readiness, null);
        SnapshotServingSource source = source(1);

        assertFalse(lifecycle.onVerifiedFloorCommitted(source, null));
        assertSame(source, binding.installedSource);
        assertFalse(binding.serving);
        assertFalse(lifecycle.isAdvertised());

        journalBusy.set(false);
        assertTrue(lifecycle.reAdvertise());
        assertTrue(binding.serving);
        assertTrue(lifecycle.isAdvertised());
    }

    @Test
    void floorRebuildClearsAndReAdvertisesOnCompletion() {
        FakeBinding binding = new FakeBinding();
        SnapshotLiveReadiness readiness = new SnapshotLiveReadiness();
        SnapshotServingLifecycle lifecycle =
                new SnapshotServingLifecycle(binding, readiness, null);
        lifecycle.onVerifiedFloorCommitted(source(1), null);

        lifecycle.onFloorRebuildStarted();
        assertTrue(readiness.isRebuilding());
        assertFalse(readiness.isReady(SnapshotLiveReadiness.Operation.SERVING));
        assertNull(binding.installedSource);
        assertFalse(binding.serving);

        SnapshotServingSource rebuilt = source(2);
        assertTrue(lifecycle.onFloorRebuildCompleted(rebuilt, null));
        assertFalse(readiness.isRebuilding());
        assertSame(rebuilt, binding.installedSource);
        assertTrue(binding.serving);
    }

    @Test
    void nullBindingIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new SnapshotServingLifecycle(null));
    }
}
