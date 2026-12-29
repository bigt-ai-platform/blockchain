package net.bigtai.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor.ModuleEntry;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.KafkaFloorOffsetMarker;
import net.bigtai.store.SnapfloorState;

/** Startup Kafka floor offset bootstrap tests (fake broker seams, no real Kafka). */
class KafkaFloorOffsetBootstrapTest {

    private static final long CL = 5000L;

    private final Map<String, byte[]> settings = new HashMap<>();
    private final Map<String, byte[]> pos = new HashMap<>();
    private BlockStoreInterface store;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(BlockStoreInterface.class);
        doAnswer(inv -> {
            settings.put(inv.getArgument(0), ((byte[]) inv.getArgument(1)).clone());
            return null;
        }).when(store).saveSettingValue(anyString(), any(byte[].class));
        doAnswer(inv -> {
            byte[] value = settings.get(inv.getArgument(0));
            return value == null ? null : value.clone();
        }).when(store).getSettingValue(anyString());
        doAnswer(inv -> {
            pos.put(inv.getArgument(0) + "\0" + inv.getArgument(1),
                    ((byte[]) inv.getArgument(2)).clone());
            return null;
        }).when(store).savePosState(anyString(), anyString(), any(byte[].class));
        doAnswer(inv -> {
            byte[] value = pos.get(inv.getArgument(0) + "\0" + inv.getArgument(1));
            return value == null ? null : value.clone();
        }).when(store).getPosState(anyString(), anyString());
    }

    private static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 19 + i + 1);
        }
        return out;
    }

    private SnapshotFloor storeFloor() throws Exception {
        SnapshotFloor floor = new SnapshotFloor(SnapshotConstants.SCHEMA_VERSION_BASELINE, 2L,
                hash(1), 7L, "bigt-test", hash(2), hash(3), CL, 40_000L, CL / 8L, hash(4),
                hash(5), hash(6), hash(7),
                List.of(new ModuleEntry("core", 1L, hash(20), hash(21), 5L, 2L)),
                SnapshotConstants.expectedHeaderAnchorChainlength(CL, 8L), hash(8),
                SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, SnapshotFloor.FLAG_VERIFIED);
        pos.put(SnapfloorState.SERVICE + "\0" + SnapfloorState.FLOOR_KEY, floor.encode());
        return floor;
    }

    private static final class FakeAdmin implements KafkaFloorOffsetBootstrap.OffsetAdmin {
        final Set<Integer> topicPartitions = new HashSet<>();
        final Map<Integer, Long> committed = new HashMap<>();
        final List<String> sets = new ArrayList<>();
        boolean failList;
        boolean failSet;

        @Override
        public Set<Integer> partitions(String topic) {
            return topicPartitions;
        }

        @Override
        public Map<Integer, Long> committedOffsets(String groupId, String topic,
                Set<Integer> partitions) throws Exception {
            if (failList) {
                throw new IllegalStateException("admin down");
            }
            Map<Integer, Long> out = new HashMap<>();
            for (Integer p : partitions) {
                if (committed.containsKey(p)) {
                    out.put(p, committed.get(p));
                }
            }
            return out;
        }

        @Override
        public void setCommittedOffset(String groupId, String topic, int partition,
                long nextOffset) throws Exception {
            if (failSet) {
                throw new IllegalStateException("alter failed");
            }
            sets.add("p" + partition + "->" + nextOffset);
            committed.put(partition, nextOffset);
        }
    }

    private static final class FakeSeeker implements KafkaFloorOffsetBootstrap.PositionSeeker {
        final List<String> seeks = new ArrayList<>();

        @Override
        public void seek(int partition, long nextOffset) {
            seeks.add("p" + partition + "->" + nextOffset);
        }
    }

    @Test
    void newAndLaggingGroupsAreInitializedOrResetToFloorPlusOne() throws Exception {
        SnapshotFloor floor = storeFloor();
        KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 100L);
        KafkaFloorOffsetMarker.recordFloor(store, floor, 1, 50L);

        FakeAdmin admin = new FakeAdmin();
        admin.topicPartitions.add(0);
        admin.topicPartitions.add(1);
        // Partition 0 is a brand-new group member; partition 1 is lagging.
        admin.committed.put(1, 20L);
        FakeSeeker seeker = new FakeSeeker();

        KafkaFloorOffsetBootstrap.Result result = KafkaFloorOffsetBootstrap.bootstrap(
                store, "blocks", "group", admin, seeker,
                KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR);

        assertEquals(KafkaFloorOffsetBootstrap.Status.RESET, result.status());
        assertFalse(result.refused());
        assertTrue(result.changedOffsets());
        assertEquals(101L, admin.committed.get(0).longValue());
        assertEquals(51L, admin.committed.get(1).longValue());
        assertEquals(List.of("p0->101", "p1->51"), seeker.seeks);
        assertEquals(2, admin.sets.size());
        // Prominent reset logging/messages for both actions.
        assertEquals(2, result.messages().stream()
                .filter(m -> m.startsWith(KafkaFloorOffsetBootstrap.RESET_LOG_PREFIX)).count());
        assertEquals(KafkaFloorOffsetBootstrap.ActionKind.INITIALIZED_NEW_GROUP_AT_FLOOR,
                result.actions().get(0).action());
        assertEquals(KafkaFloorOffsetBootstrap.ActionKind.RESET_COMMITTED_BELOW_FLOOR,
                result.actions().get(1).action());
    }

    @Test
    void offsetsAlreadyAtOrAboveFloorAreUntouched() throws Exception {
        SnapshotFloor floor = storeFloor();
        KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 100L);
        FakeAdmin admin = new FakeAdmin();
        admin.topicPartitions.add(0);
        admin.committed.put(0, 101L);
        FakeSeeker seeker = new FakeSeeker();

        KafkaFloorOffsetBootstrap.Result result = KafkaFloorOffsetBootstrap.bootstrap(
                store, "blocks", "group", admin, seeker,
                KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR);
        assertEquals(KafkaFloorOffsetBootstrap.Status.NO_CHANGE, result.status());
        assertTrue(admin.sets.isEmpty());
        assertTrue(seeker.seeks.isEmpty());
    }

    @Test
    void refusePolicyAndResetFailureRefuseStartupWithProminentMessages() throws Exception {
        SnapshotFloor floor = storeFloor();
        KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 100L);
        FakeAdmin admin = new FakeAdmin();
        admin.topicPartitions.add(0);
        admin.committed.put(0, 40L);

        KafkaFloorOffsetBootstrap.Result refused = KafkaFloorOffsetBootstrap.bootstrap(
                store, "blocks", "group", admin, null,
                KafkaFloorOffsetBootstrap.Policy.REFUSE_IF_BELOW_FLOOR);
        assertEquals(KafkaFloorOffsetBootstrap.Status.REFUSED, refused.status());
        assertTrue(refused.refused());
        assertTrue(admin.sets.isEmpty());
        assertTrue(refused.messages().stream()
                .anyMatch(m -> m.startsWith(KafkaFloorOffsetBootstrap.REFUSAL_LOG_PREFIX)));
        assertEquals(KafkaFloorOffsetBootstrap.ActionKind.REFUSED_BELOW_FLOOR,
                refused.actions().get(0).action());

        // Reset attempted but the admin rewrite fails -> refuse too.
        admin.committed.put(0, 40L);
        admin.failSet = true;
        KafkaFloorOffsetBootstrap.Result failed = KafkaFloorOffsetBootstrap.bootstrap(
                store, "blocks", "group", admin, null,
                KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR);
        assertEquals(KafkaFloorOffsetBootstrap.Status.REFUSED, failed.status());
        assertEquals(KafkaFloorOffsetBootstrap.ActionKind.RESET_FAILED,
                failed.actions().get(0).action());
        assertTrue(failed.messages().stream()
                .anyMatch(m -> m.startsWith(KafkaFloorOffsetBootstrap.REFUSAL_LOG_PREFIX)));
    }

    @Test
    void missingMappingPolicyAndAdminErrorsFallBackSafely() throws Exception {
        // No floor/marker: earliest + replay guard fallback, no admin calls.
        FakeAdmin admin = new FakeAdmin();
        admin.topicPartitions.add(0);
        KafkaFloorOffsetBootstrap.Result none = KafkaFloorOffsetBootstrap.bootstrap(
                store, "blocks", "group", admin, null,
                KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR);
        assertEquals(KafkaFloorOffsetBootstrap.Status.NO_FLOOR_MAPPING, none.status());
        assertFalse(none.refused());
        assertTrue(admin.sets.isEmpty());

        SnapshotFloor floor = storeFloor();
        KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 100L);

        // Explicit UNBOUND_FALLBACK leaves offsets alone even with a marker.
        FakeAdmin fallbackAdmin = new FakeAdmin();
        fallbackAdmin.topicPartitions.add(0);
        fallbackAdmin.committed.put(0, 1L);
        KafkaFloorOffsetBootstrap.Result fallback = KafkaFloorOffsetBootstrap.bootstrap(
                store, "blocks", "group", fallbackAdmin, null,
                KafkaFloorOffsetBootstrap.Policy.UNBOUND_FALLBACK);
        assertEquals(KafkaFloorOffsetBootstrap.Status.FALLBACK_UNCHANGED, fallback.status());
        assertEquals(1L, fallbackAdmin.committed.get(0).longValue());

        // Topic partition with no marker binding is warned but other bindings apply.
        KafkaFloorOffsetMarker.recordFloor(store, floor, 1, 200L);
        FakeAdmin mixedAdmin = new FakeAdmin();
        mixedAdmin.topicPartitions.add(0);
        mixedAdmin.topicPartitions.add(1);
        mixedAdmin.topicPartitions.add(2);
        mixedAdmin.committed.put(1, 10L);
        mixedAdmin.committed.put(2, 10L);
        KafkaFloorOffsetBootstrap.Result mixed = KafkaFloorOffsetBootstrap.bootstrap(
                store, "blocks", "group", mixedAdmin, null,
                KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR);
        assertEquals(KafkaFloorOffsetBootstrap.Status.RESET, mixed.status());
        assertEquals(201L, mixedAdmin.committed.get(1).longValue());
        assertEquals(10L, mixedAdmin.committed.get(2).longValue(), "unmapped partition untouched");
        assertTrue(mixed.actions().stream()
                .anyMatch(a -> a.action()
                        == KafkaFloorOffsetBootstrap.ActionKind.MISSING_PARTITION_BINDING));

        // Admin list failure reports ADMIN_ERROR and does not refuse boot.
        FakeAdmin failingAdmin = new FakeAdmin();
        failingAdmin.topicPartitions.add(0);
        failingAdmin.failList = true;
        KafkaFloorOffsetBootstrap.Result error = KafkaFloorOffsetBootstrap.bootstrap(
                store, "blocks", "group", failingAdmin, null,
                KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR);
        assertEquals(KafkaFloorOffsetBootstrap.Status.ADMIN_ERROR, error.status());
        assertFalse(error.refused());
    }

    @Test
    void blockStreamHandlerAbortsOnlyOnRefusalAndAppliesOffsetsOtherwise() throws Exception {
        SnapshotFloor floor = storeFloor();
        KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 100L);
        FakeAdmin admin = new FakeAdmin();
        admin.topicPartitions.add(0);
        admin.committed.put(0, 10L);

        BlockStreamHandler handler = new BlockStreamHandler();
        handler.kafkaConfiguration = new KafkaConfiguration();
        handler.setBootstrapSeams(store, admin, null,
                KafkaFloorOffsetBootstrap.Policy.REFUSE_IF_BELOW_FLOOR);
        assertFalse(handler.bootstrapFloorOffsets("unused", "group-1"),
                "refusal must abort the stream start attempt");
        assertEquals(10L, admin.committed.get(0).longValue());

        handler.setBootstrapSeams(store, admin, null,
                KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR);
        assertTrue(handler.bootstrapFloorOffsets("unused", "group-1"));
        assertEquals(101L, admin.committed.get(0).longValue());
    }

    @Test
    void dryRunReportsWouldChangeWithoutWritingOrSeeking() throws Exception {
        SnapshotFloor floor = storeFloor();
        KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 100L);
        FakeAdmin admin = new FakeAdmin();
        admin.topicPartitions.add(0);
        admin.committed.put(0, 10L);
        FakeSeeker seeker = new FakeSeeker();

        KafkaFloorOffsetBootstrap.Result resetDry = KafkaFloorOffsetBootstrap.bootstrap(
                store, "blocks", "group", admin, seeker,
                KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR, true);
        assertEquals(KafkaFloorOffsetBootstrap.Status.DRY_RUN_WOULD_CHANGE,
                resetDry.status());
        assertFalse(resetDry.refused());
        assertFalse(resetDry.changedOffsets());
        assertTrue(admin.sets.isEmpty(), "dry-run must never alter committed offsets");
        assertTrue(seeker.seeks.isEmpty(), "dry-run must never seek the consumer");
        assertEquals(10L, admin.committed.get(0).longValue());
        assertEquals(KafkaFloorOffsetBootstrap.ActionKind.WOULD_RESET_TO_FLOOR,
                resetDry.actions().get(0).action());
        assertTrue(resetDry.messages().stream()
                .anyMatch(m -> m.startsWith(KafkaFloorOffsetBootstrap.RESET_LOG_PREFIX)
                        && m.contains("DRY-RUN")));

        KafkaFloorOffsetBootstrap.Result refuseDry = KafkaFloorOffsetBootstrap.bootstrap(
                store, "blocks", "group", admin, seeker,
                KafkaFloorOffsetBootstrap.Policy.REFUSE_IF_BELOW_FLOOR, true);
        assertEquals(KafkaFloorOffsetBootstrap.Status.DRY_RUN_WOULD_CHANGE,
                refuseDry.status());
        assertEquals(KafkaFloorOffsetBootstrap.ActionKind.WOULD_REFUSE_BELOW_FLOOR,
                refuseDry.actions().get(0).action());
        assertTrue(admin.sets.isEmpty());
    }
}
