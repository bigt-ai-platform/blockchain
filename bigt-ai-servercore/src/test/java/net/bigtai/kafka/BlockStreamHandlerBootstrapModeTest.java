package net.bigtai.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

/** Block stream start-path bootstrap mode: disabled default, dry-run, enforce. */
class BlockStreamHandlerBootstrapModeTest {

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
        }).when(store).saveSettingValue(anyString(), org.mockito.ArgumentMatchers.any(byte[].class));
        doAnswer(inv -> {
            byte[] v = settings.get(inv.getArgument(0));
            return v == null ? null : v.clone();
        }).when(store).getSettingValue(anyString());
        doAnswer(inv -> {
            pos.put(inv.getArgument(0) + "\0" + inv.getArgument(1),
                    ((byte[]) inv.getArgument(2)).clone());
            return null;
        }).when(store).savePosState(anyString(), anyString(),
                org.mockito.ArgumentMatchers.any(byte[].class));
        doAnswer(inv -> {
            byte[] v = pos.get(inv.getArgument(0) + "\0" + inv.getArgument(1));
            return v == null ? null : v.clone();
        }).when(store).getPosState(anyString(), anyString());
        doAnswer(inv -> null).when(store).close();
    }

    private static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 19 + i + 1);
        }
        return out;
    }

    private void recordFloor() throws Exception {
        SnapshotFloor floor = new SnapshotFloor(SnapshotConstants.SCHEMA_VERSION_BASELINE, 2L,
                hash(1), 7L, "bigt-test", hash(2), hash(3), CL, 40_000L, CL / 8L, hash(4),
                hash(5), hash(6), hash(7),
                List.of(new ModuleEntry("core", 1L, hash(20), hash(21), 5L, 2L)),
                SnapshotConstants.expectedHeaderAnchorChainlength(CL, 8L), hash(8),
                SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, SnapshotFloor.FLAG_VERIFIED);
        pos.put(SnapfloorState.SERVICE + "\0" + SnapfloorState.FLOOR_KEY, floor.encode());
        KafkaFloorOffsetMarker.recordFloor(store, floor, 0, 100L);
    }

    private static final class FakeAdmin
            implements KafkaFloorOffsetBootstrap.OffsetAdmin, AutoCloseable {
        final Set<Integer> partitions = new HashSet<>(Set.of(0));
        final Map<Integer, Long> committed = new HashMap<>();
        final List<String> sets = new ArrayList<>();
        boolean closed;

        void partition0Committed(long offset) {
            committed.put(0, offset);
        }

        @Override
        public Set<Integer> partitions(String topic) {
            return partitions;
        }

        @Override
        public Map<Integer, Long> committedOffsets(String groupId, String topic,
                Set<Integer> partitions) {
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
                long nextOffset) {
            sets.add("p" + partition + "->" + nextOffset);
            committed.put(partition, nextOffset);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    void disabledDefaultCreatesNoAdminAndLeavesOffsetsAlone() throws Exception {
        recordFloor();
        FakeAdmin admin = new FakeAdmin();
        admin.partition0Committed(10L);
        BlockStreamHandler handler = new BlockStreamHandler();
        handler.kafkaConfiguration = new KafkaConfiguration(); // default DISABLED
        handler.bootstrapStore = store;
        handler.floorOffsetBootstrapAdmin = admin;

        assertTrue(handler.bootstrapFloorOffsets("unused", "group"));
        assertTrue(admin.sets.isEmpty());
        assertEquals(10L, admin.committed.get(0).longValue());
    }

    @Test
    void dryRunModeLogsButNeverWritesOffsets() throws Exception {
        recordFloor();
        FakeAdmin admin = new FakeAdmin();
        admin.partition0Committed(10L);
        BlockStreamHandler handler = new BlockStreamHandler();
        KafkaConfiguration config = new KafkaConfiguration();
        config.setFloorOffsetBootstrapMode(
                KafkaConfiguration.FloorOffsetBootstrapMode.DRY_RUN);
        handler.kafkaConfiguration = config;
        handler.bootstrapStore = store;
        handler.floorOffsetBootstrapAdmin = admin;

        assertTrue(handler.bootstrapFloorOffsets("unused", "group"));
        assertTrue(admin.sets.isEmpty(), "dry-run must not alter committed offsets");
        assertEquals(10L, admin.committed.get(0).longValue());
    }

    @Test
    void enforceModeRefusesBelowFloorAndClosesFactoryClient() throws Exception {
        recordFloor();
        FakeAdmin admin = new FakeAdmin();
        admin.partition0Committed(10L);
        BlockStreamHandler handler = new BlockStreamHandler();
        KafkaConfiguration config = new KafkaConfiguration();
        config.setFloorOffsetBootstrapMode(
                KafkaConfiguration.FloorOffsetBootstrapMode.ENFORCE);
        config.setFloorOffsetBootstrapPolicy(
                KafkaFloorOffsetBootstrap.Policy.REFUSE_IF_BELOW_FLOOR);
        handler.kafkaConfiguration = config;
        handler.bootstrapStore = store;
        handler.setBootstrapAdminFactory((servers, topic) -> admin);

        assertTrue(!handler.bootstrapFloorOffsets("unused", "group"),
                "enforce refusal must abort the stream start attempt");
        assertTrue(admin.sets.isEmpty());
        assertTrue(admin.closed, "admin client created by the handler must be closed");
    }

    @Test
    void enforceModeResetsBelowFloor() throws Exception {
        recordFloor();
        FakeAdmin admin = new FakeAdmin();
        admin.partition0Committed(10L);
        BlockStreamHandler handler = new BlockStreamHandler();
        KafkaConfiguration config = new KafkaConfiguration();
        config.setFloorOffsetBootstrapMode(
                KafkaConfiguration.FloorOffsetBootstrapMode.ENFORCE);
        handler.kafkaConfiguration = config;
        handler.bootstrapStore = store;
        handler.floorOffsetBootstrapAdmin = admin;

        assertTrue(handler.bootstrapFloorOffsets("unused", "group"));
        assertEquals(101L, admin.committed.get(0).longValue());
        assertEquals(List.of("p0->101"), admin.sets);
    }
}
