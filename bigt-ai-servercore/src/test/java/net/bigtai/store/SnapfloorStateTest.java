package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembership.MembershipModule;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage.ImageLeaf;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.ImportJournal.StoreEntry;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor.ModuleEntry;

/**
 * DB-free coverage of the Node-local {@code snapfloor} typed accessors over
 * the existing {@code pos_state} interface (R24/A.10).
 */
class SnapfloorStateTest {

    private final Map<String, byte[]> pos = new HashMap<>();
    private SnapfloorState state;

    @BeforeEach
    void setUp() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        doAnswer(inv -> {
            pos.put(inv.getArgument(0) + "\0" + inv.getArgument(1),
                    ((byte[]) inv.getArgument(2)).clone());
            return null;
        }).when(store).savePosState(anyString(), anyString(), org.mockito.ArgumentMatchers.any(byte[].class));
        doAnswer(inv -> {
            byte[] v = pos.get(inv.getArgument(0) + "\0" + inv.getArgument(1));
            return v == null ? null : v.clone();
        }).when(store).getPosState(anyString(), anyString());
        doAnswer(inv -> {
            String service = inv.getArgument(0);
            String prefix = inv.getArgument(1);
            Map<String, byte[]> out = new HashMap<>();
            String base = service + "\0";
            for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                if (e.getKey().startsWith(base)) {
                    String key = e.getKey().substring(base.length());
                    if (key.startsWith(prefix)) {
                        out.put(key, e.getValue().clone());
                    }
                }
            }
            return out;
        }).when(store).getPosStateByServicePrefix(anyString(), anyString());
        doAnswer(inv -> pos.remove(inv.getArgument(0) + "\0" + inv.getArgument(1)))
                .when(store).deletePosState(anyString(), anyString());
        state = new SnapfloorState(store);
    }

    private static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed + i);
        }
        return out;
    }

    private static SnapshotFloor floor() {
        return new SnapshotFloor(SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L, hash(1), 7L,
                "bigt-test", hash(2), hash(3), 5000L, 4000L, 625L, hash(4), hash(5), hash(6),
                hash(7), List.of(new ModuleEntry("core", 1L, hash(20), hash(21), 5L, 2L)),
                311L, hash(8), SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, SnapshotFloor.FLAG_VERIFIED);
    }

    private static byte[] keyMaterial(String domainTag, byte[] keyBytes) {
        byte[] tag = domainTag.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[2 + tag.length + keyBytes.length];
        out[0] = (byte) (tag.length >>> 8);
        out[1] = (byte) tag.length;
        System.arraycopy(tag, 0, out, 2, tag.length);
        System.arraycopy(keyBytes, 0, out, 2 + tag.length, keyBytes.length);
        return out;
    }

    @Test
    void floorRoundTripAndAbsent() throws Exception {
        assertNull(state.loadFloor());
        SnapshotFloor f = floor();
        state.saveFloor(f);
        SnapshotFloor loaded = state.loadFloor();
        assertNotNull(loaded);
        assertEquals(5000L, loaded.checkpointChainlength);
        assertEquals(4000L, loaded.checkpointSlot);
        assertArrayEquals(f.stateRoot, loaded.stateRoot);
        assertEquals(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, loaded.floorSource);
        assertNotNull(pos.get(SnapfloorState.SERVICE + "\0" + SnapfloorState.FLOOR_KEY));
    }

    @Test
    void journalRoundTripAndClear() throws Exception {
        assertNull(state.loadJournal());
        ImportJournal journal = new ImportJournal(ImportJournal.PHASE_PREPARED, hash(5), hash(6),
                5000L, 4000L, 625L, hash(4), hash(7),
                List.of(new StoreEntry("core", 3L, hash(9))));
        state.saveJournal(journal);
        assertEquals(ImportJournal.PHASE_PREPARED, state.loadJournal().phase);
        assertEquals(1, state.loadJournal().stores.size());
        state.clearJournal();
        assertNull(state.loadJournal());
    }

    @Test
    void membershipAndPerModuleImagesRoundTrip() throws Exception {
        assertNull(state.loadMembership());
        assertTrue(state.loadMembershipImages().isEmpty());

        byte[] moduleRoot = hash(20);
        FloorMembership membership = new FloorMembership(hash(4), hash(7), 5000L,
                List.of(new MembershipModule("core", moduleRoot, 1L, 42L + 36L + 5L, hash(30))));
        state.saveMembership(membership);
        FloorMembership loaded = state.loadMembership();
        assertNotNull(loaded);
        assertEquals(5000L, loaded.floorChainlength);
        assertEquals(1, loaded.modules.size());
        assertEquals("core", loaded.modules.get(0).moduleName);

        FloorMembershipImage image = new FloorMembershipImage(moduleRoot, 1L,
                List.of(new ImageLeaf(keyMaterial("blocks", new byte[] { 1, 2, 3 }), hash(31))));
        state.saveMembershipImage("core", image);
        assertNotNull(pos.get(SnapfloorState.SERVICE + "\0mtree_core"));
        FloorMembershipImage one = state.loadMembershipImage("core");
        assertNotNull(one);
        assertEquals(1L, one.leafCount);
        assertEquals(1, one.leaves.size());
        Map<String, FloorMembershipImage> all = state.loadMembershipImages();
        assertEquals(1, all.size());
        assertTrue(all.containsKey("core"));
        assertNull(state.loadMembershipImage("missing"));
    }

    @Test
    void headerChainAnchorsRoundTripByLength() throws Exception {
        assertNull(state.loadHeaderChainAnchor(311L));
        assertTrue(state.loadHeaderChainAnchors().isEmpty());
        HeaderChainAnchor a311 = new HeaderChainAnchor(5000L, hash(3), 311L, hash(8));
        HeaderChainAnchor a0 = new HeaderChainAnchor(4689L, hash(9), 0L, hash(10));
        state.saveHeaderChainAnchor(a311);
        state.saveHeaderChainAnchor(a0);
        assertNotNull(pos.get(SnapfloorState.SERVICE + "\0hdranchain_311"));
        HeaderChainAnchor loaded = state.loadHeaderChainAnchor(311L);
        assertNotNull(loaded);
        assertEquals(5000L, loaded.checkpointChainlength);
        assertArrayEquals(hash(8), loaded.headerChainDigest);
        Map<Long, HeaderChainAnchor> all = state.loadHeaderChainAnchors();
        assertEquals(2, all.size());
        assertTrue(all.containsKey(0L));
        assertTrue(all.containsKey(311L));
        assertNull(state.loadHeaderChainAnchor(999L));
    }

    @Test
    void corruptStoredBytesAreReportedNotTreatedAsAbsent() {
        pos.put(SnapfloorState.SERVICE + "\0" + SnapfloorState.FLOOR_KEY, new byte[] { 1, 2, 3 });
        assertThrows(BlockStoreException.class, () -> state.loadFloor());

        pos.put(SnapfloorState.SERVICE + "\0mtree_core", new byte[] { 4, 5, 6 });
        assertThrows(BlockStoreException.class, () -> state.loadMembershipImage("core"));
        assertThrows(BlockStoreException.class, () -> state.loadMembershipImages());

        pos.put(SnapfloorState.SERVICE + "\0hdranchain_notanumber", new byte[] { 7, 8 });
        assertThrows(BlockStoreException.class, () -> state.loadHeaderChainAnchors());
    }
}
