package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.VerifiedFloorFixture;

/**
 * Finding 1 regression: the configured snapshot era is threaded into the
 * finality-anchor wrappers used by snapshot commitment and the state
 * collector's randao singleton. An era-N verified floor on a pruned store with
 * no pre-floor blocks or branch facts must still produce the finalized anchor
 * from its authenticated lookback finality fact; an explicit era mismatch has
 * to fail closed and era 0 must remain unchanged.
 */
class CasperServiceFinalizedAnchorEraTest {

    private static final long SLOTS = 8L;
    private static final long CL = 10_000L;
    private static final long EPOCH = CL / SLOTS;

    private static NetworkParameters params() {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        return params;
    }

    private static Sha256Hash hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 31 + i + 1);
        }
        return Sha256Hash.wrap(out);
    }

    private static VerifiedFloorFixture fixture(Sha256Hash checkpoint, long eraId)
            throws Exception {
        return new VerifiedFloorFixture(params(), CL, EPOCH, CL * SLOTS, eraId, checkpoint,
                SnapshotFloor.FLOOR_SOURCE_LOCAL).seed();
    }

    @Test
    void eraNVerifiedFloorProducesAnchorWithoutPreFloorBodies() throws Exception {
        Sha256Hash checkpoint = hash(60);
        VerifiedFloorFixture f = fixture(checkpoint, 7L);
        // No blocks and no branch facts are seeded: only the verified floor's
        // authenticated lookback finality fact can supply the anchor.
        BlockStoreInterface store = f.store();
        SnapshotFloorVerifier.LookbackEvidence evidence = f.evidence;

        CasperService.ChainFinalityAnchor anchor =
                CasperService.finalizedAnchorOnAncestry(checkpoint, CL, store, SLOTS, 7L);

        assertNotNull(anchor);
        assertEquals(EPOCH - 1L, anchor.epoch());
        assertEquals(Sha256Hash.wrap(evidence.finality().highestFinalizedCheckpointHash),
                anchor.blockHash());
        assertEquals(evidence.highestFinalizedCheckpoint().boundaryChainlength,
                anchor.chainlength());
        // The same anchor is produced through the strict-below wrapper.
        CasperService.ChainFinalityAnchor below =
                CasperService.finalizedAnchorOnAncestryBelow(checkpoint, CL, store, SLOTS,
                        EPOCH + 1L, 7L);
        assertNotNull(below);
        assertEquals(anchor.epoch(), below.epoch());
        assertEquals(anchor.blockHash(), below.blockHash());
        assertEquals(anchor.chainlength(), below.chainlength());
    }

    @Test
    void eraZeroFloorAnchorBehaviorIsUnchanged() throws Exception {
        Sha256Hash checkpoint = hash(61);
        VerifiedFloorFixture f = fixture(checkpoint, 0L);
        BlockStoreInterface store = f.store();

        CasperService.ChainFinalityAnchor legacy =
                CasperService.finalizedAnchorOnAncestry(checkpoint, CL, store, SLOTS);
        CasperService.ChainFinalityAnchor explicit =
                CasperService.finalizedAnchorOnAncestry(checkpoint, CL, store, SLOTS, 0L);

        assertEquals(legacy.blockHash(), explicit.blockHash());
        assertEquals(legacy.chainlength(), explicit.chainlength());
        assertEquals(Sha256Hash.wrap(f.evidence.finality().highestFinalizedCheckpointHash),
                explicit.blockHash());
    }

    @Test
    void defaultCommitmentSelectorUsesEraNFloorAnchor() throws Exception {
        Sha256Hash checkpoint = hash(62);
        VerifiedFloorFixture f = fixture(checkpoint, 7L);
        BlockStoreInterface store = f.store();
        Sha256Hash expectedAnchor =
                Sha256Hash.wrap(f.evidence.finality().highestFinalizedCheckpointHash);
        when(store.getBlockSlot(any(Sha256Hash.class))).thenReturn(4_000L);

        SnapshotCommitmentService.AncestryProvider provider =
                SnapshotCommitmentService.defaultAncestryProvider(() -> 7L);
        SnapshotSelector.Anchor anchor = provider.finalizedAtOrBelow(store, params(), checkpoint,
                CL, EPOCH);

        assertNotNull(anchor);
        assertEquals(expectedAnchor, Sha256Hash.wrap(anchor.checkpointHash()));
        assertEquals(EPOCH - 1L, anchor.epoch());
        assertEquals(f.evidence.highestFinalizedCheckpoint().boundaryChainlength,
                anchor.chainlength());
        assertEquals(4_000L, anchor.slot());

        // Era 0 on the same era-7 floor must fail closed instead of deferring
        // into an era-0 anchor.
        SnapshotCommitmentService.AncestryProvider eraZero =
                SnapshotCommitmentService.defaultAncestryProvider(() -> 0L);
        assertThrows(TransientCheckException.class,
                () -> eraZero.finalizedAtOrBelow(store, params(), checkpoint, CL, EPOCH));
    }

    @Test
    void explicitEraMismatchFailsClosed() throws Exception {
        Sha256Hash checkpoint = hash(63);
        VerifiedFloorFixture f = fixture(checkpoint, 7L);
        BlockStoreInterface store = f.store();

        assertThrows(TransientCheckException.class,
                () -> CasperService.finalizedAnchorOnAncestry(checkpoint, CL, store, SLOTS, 0L));
        assertThrows(TransientCheckException.class,
                () -> CasperService.finalizedAnchorOnAncestry(checkpoint, CL, store, SLOTS, 6L));
        assertThrows(TransientCheckException.class,
                () -> CasperService.finalizedAnchorOnAncestryBelow(checkpoint, CL, store, SLOTS,
                        EPOCH + 1L, 0L));
        // A caller with no established era leaves the non-default-era floor
        // unused; the deterministic walk has no bodies and fails incomplete.
        assertThrows(TransientCheckException.class,
                () -> CasperService.finalizedAnchorOnAncestry(checkpoint, CL, store, SLOTS));
        assertThrows(IllegalArgumentException.class,
                () -> CasperService.finalizedAnchorOnAncestry(checkpoint, CL, store, SLOTS, -1L));
    }
}
