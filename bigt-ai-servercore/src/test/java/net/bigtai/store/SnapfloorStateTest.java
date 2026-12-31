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
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotFloorVerifier;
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
import net.bigtai.state.SnapshotSelector;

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
    void pendingCompletionRoundTripAndClear() throws Exception {
        assertNull(state.loadPendingCompletion());
        SnapshotFloor f = floor();
        byte[] moduleRoot = hash(20);
        FloorMembership membership = new FloorMembership(hash(4), hash(7), 5000L,
                List.of(new MembershipModule("core", moduleRoot, 1L, 42L + 36L + 5L, hash(30))));
        FloorMembershipImage image = new FloorMembershipImage(moduleRoot, 1L,
                List.of(new ImageLeaf(keyMaterial("blocks", new byte[] { 1, 2, 3 }), hash(31))));
        HeaderChainAnchor anchor = new HeaderChainAnchor(5000L, hash(3), 311L, hash(8));
        FloorTerminator terminator = new FloorTerminator(
                new FloorTerminator.Header(hash(3), 5000L, 625L, 4000L, 624L, true),
                List.of(), List.of(), List.of(),
                new FloorTerminator.DigestRow(hash(4), hash(5), hash(6), hash(7)));
        LookbackCodec.FinalityEntry finality = new LookbackCodec.FinalityEntry(624L, hash(40),
                true);
        LookbackCodec.CkptEntry ckpt = new LookbackCodec.CkptEntry(625L, hash(3), 5000L, true,
                false);
        LookbackCodec.JustEntry just = new LookbackCodec.JustEntry(625L, 624L, hash(40), 625L,
                hash(3), true);
        LookbackCodec.CkptEntry finalizedCkpt = new LookbackCodec.CkptEntry(624L, hash(40), 4992L,
                true, true);
        LookbackCodec.JustEntry finalizedJust = new LookbackCodec.JustEntry(624L, 623L, hash(41),
                624L, hash(40), true);
        SnapshotFloorVerifier.LookbackEvidence evidence =
                new SnapshotFloorVerifier.LookbackEvidence(finality,
                        new LookbackCodec.FloorTermEntry(List.of(), List.of(), List.of()), ckpt,
                        just, finalizedCkpt, finalizedJust);
        SnapshotFloorVerifier.BoundaryProof proof = SnapshotFloorVerifier.BoundaryProof.witness(
                new SnapshotSelector.Witness(hash(50), 5001L));
        SnapshotImportCoordinator.Completion completion =
                new SnapshotImportCoordinator.Completion(f, membership, Map.of("core", image),
                        anchor, terminator, 624L, true, null, evidence, proof);

        state.savePendingCompletion(completion);
        SnapshotImportCoordinator.Completion loaded = state.loadPendingCompletion();
        assertNotNull(loaded);
        assertArrayEquals(f.encode(), loaded.floor().encode());
        assertArrayEquals(membership.encode(), loaded.membership().encode());
        assertArrayEquals(image.encode(), loaded.membershipImages().get("core").encode());
        assertArrayEquals(anchor.encode(), loaded.headerChainAnchor().encode());
        assertArrayEquals(terminator.toBytes(), loaded.floorTerminator().toBytes());
        assertEquals(624L, loaded.expectedHighestFinalizedEpoch());
        assertEquals(true, loaded.expectedFinalityComplete());
        assertArrayEquals(ckpt.valueBytes(), loaded.lookbackEvidence().checkpointEpoch().valueBytes());
        assertArrayEquals(finalizedJust.valueBytes(),
                loaded.lookbackEvidence().highestFinalizedJustification().valueBytes());
        assertNotNull(loaded.boundaryProof());
        assertArrayEquals(hash(50), loaded.boundaryProof().witness().hash());
        assertEquals(5001L, loaded.boundaryProof().witness().chainlength());

        state.clearPendingCompletion();
        assertNull(state.loadPendingCompletion());
        assertNull(pos.get(SnapfloorState.SERVICE + "\0" + SnapfloorState.PENDING_COMPLETION_KEY));
        // Clearing an absent artifact is a no-op.
        state.clearPendingCompletion();
        assertNull(state.loadPendingCompletion());
    }

    private static SnapshotImportCoordinator.Completion evidenceCompletion(SnapshotFloor f,
            LookbackCodec.HdrchainEntry hdrchain) {
        byte[] moduleRoot = hash(20);
        FloorMembership membership = new FloorMembership(hash(4), hash(7), 5000L,
                List.of(new MembershipModule("core", moduleRoot, 1L, 42L + 36L + 5L, hash(30))));
        FloorMembershipImage image = new FloorMembershipImage(moduleRoot, 1L,
                List.of(new ImageLeaf(keyMaterial("blocks", new byte[] { 1, 2, 3 }), hash(31))));
        HeaderChainAnchor anchor = new HeaderChainAnchor(5000L, hash(3), 311L, hash(8));
        FloorTerminator terminator = new FloorTerminator(
                new FloorTerminator.Header(hash(3), 5000L, 625L, 4000L, 624L, true),
                List.of(), List.of(), List.of(),
                new FloorTerminator.DigestRow(hash(4), hash(5), hash(6), hash(7)));
        LookbackCodec.FinalityEntry finality = new LookbackCodec.FinalityEntry(624L, hash(40),
                true);
        LookbackCodec.CkptEntry ckpt = new LookbackCodec.CkptEntry(625L, hash(3), 5000L, true,
                false);
        LookbackCodec.JustEntry just = new LookbackCodec.JustEntry(625L, 624L, hash(40), 625L,
                hash(3), true);
        LookbackCodec.CkptEntry finalizedCkpt = new LookbackCodec.CkptEntry(624L, hash(40), 4992L,
                true, true);
        LookbackCodec.JustEntry finalizedJust = new LookbackCodec.JustEntry(624L, 623L, hash(41),
                624L, hash(40), true);
        SnapshotFloorVerifier.LookbackEvidence evidence =
                new SnapshotFloorVerifier.LookbackEvidence(finality,
                        new LookbackCodec.FloorTermEntry(List.of(), List.of(), List.of()), ckpt,
                        just, finalizedCkpt, finalizedJust, hdrchain);
        return new SnapshotImportCoordinator.Completion(f, membership, Map.of("core", image),
                anchor, terminator, 624L, true, null, evidence, null);
    }

    @Test
    void floorEvidenceRoundTripsHdrchainAndLegacyV1Decodes() throws Exception {
        assertNull(state.loadFloorEvidence());
        SnapshotFloor f = floor();
        LookbackCodec.HdrchainEntry hdrchain = new LookbackCodec.HdrchainEntry(311L, hash(42));
        SnapshotImportCoordinator.Completion completion = evidenceCompletion(f, hdrchain);
        state.saveFloorEvidence(completion);
        assertNotNull(pos.get(SnapfloorState.SERVICE + "\0" + SnapfloorState.FLOOR_EVIDENCE_KEY));

        SnapshotImportCoordinator.Completion loaded = state.loadFloorEvidence();
        assertNotNull(loaded);
        assertArrayEquals(f.encode(), loaded.floor().encode());
        assertNotNull(loaded.lookbackEvidence().hdrchain());
        assertArrayEquals(hdrchain.valueBytes(), loaded.lookbackEvidence().hdrchain().valueBytes());
        assertEquals(311L, loaded.lookbackEvidence().hdrchain().anchorChainlength);
        assertArrayEquals(hash(42), loaded.lookbackEvidence().hdrchain().headerChainDigest);

        // A legacy v1 record carries no hdrchain field and must still decode.
        SnapshotImportCoordinator.Completion noHdrchain = evidenceCompletion(f, null);
        byte[] v2 = SnapshotCompletionRecord.encode(noHdrchain);
        byte[] v1 = java.util.Arrays.copyOf(v2, v2.length - 1);
        v1[0] = 0;
        v1[1] = 1;
        SnapshotImportCoordinator.Completion legacy = SnapshotCompletionRecord.decode(v1);
        assertNotNull(legacy.lookbackEvidence());
        assertNull(legacy.lookbackEvidence().hdrchain());
        assertEquals(624L, legacy.expectedHighestFinalizedEpoch());

        state.clearFloorEvidence();
        assertNull(state.loadFloorEvidence());
        state.clearFloorEvidence();
        assertNull(state.loadFloorEvidence());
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

        pos.put(SnapfloorState.SERVICE + "\0" + SnapfloorState.PENDING_COMPLETION_KEY,
                new byte[] { 9, 10 });
        assertThrows(BlockStoreException.class, () -> state.loadPendingCompletion());

        pos.put(SnapfloorState.SERVICE + "\0" + SnapfloorState.FLOOR_EVIDENCE_KEY,
                new byte[] { 11, 12 });
        assertThrows(BlockStoreException.class, () -> state.loadFloorEvidence());
    }
}
