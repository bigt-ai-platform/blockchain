package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.VerifiedFloorFixture;

/**
 * A floor terminator carries only the R15 window. A node that advanced a local
 * floor must still read the same lifecycle history as a node without one: a
 * stake older than the window, its exit and its release schedule are inputs of
 * the withdrawal transition every node has to apply identically.
 */
class AncestryFoldFloorHistoryTest {

    private static final long SLOTS = 8L;
    private static final long CL = 10_000L;
    private static final long FOLD_CL = 9 * AncestryCheckpointIndex.CHECKPOINT_STRIDE;
    private static final long TIP = 10 * AncestryCheckpointIndex.CHECKPOINT_STRIDE;
    private static final long STAKE_CL = 100L;
    private static final long EXIT_CL = 1_000L;
    private static final long WINDOW_START = CL - SnapshotConstants.wConfirmed(SLOTS);
    private static final byte[] PUBKEY = new byte[] { 2, 7, 7, 7 };
    private static final Sha256Hash STAKE = Sha256Hash.of("stake".getBytes(StandardCharsets.UTF_8));
    private static final Sha256Hash EXIT = Sha256Hash.of("exit".getBytes(StandardCharsets.UTF_8));

    private static NetworkParameters params() {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        return params;
    }

    private static Sha256Hash beacon(long cl) {
        return Sha256Hash.of(ByteBuffer.allocate(8).putLong(cl).array());
    }

    private static BranchFacts.LifecycleFact event(long cl, Sha256Hash block, char kind) {
        return new BranchFacts.LifecycleFact(cl, block, kind, PUBKEY, BigInteger.TEN,
                new byte[] { 1 }, null, 0L, cl / SLOTS, beacon(cl), 0L, true);
    }

    private static void appendEvent(StringBuilder sb, BranchFacts.LifecycleFact e) {
        sb.append("E|").append(e.position()).append('|').append(e.blockHash()).append('|')
                .append(e.kind()).append('|').append(Utils.HEX.encode(e.pubkey())).append('|')
                .append(e.amount()).append("|01|-|").append(e.activation()).append('|')
                .append(e.evaluationEpoch()).append('|').append(e.confirmingBeacon())
                .append('|').append(e.bondOutputIndex()).append("|1\n");
    }

    /** Cumulative checkpoint fold from genesis through {@link #FOLD_CL}. */
    private static byte[] cumulativeFold() {
        StringBuilder sb = new StringBuilder("V|2\n");
        sb.append("H|").append(beacon(FOLD_CL)).append('|').append(FOLD_CL).append("|-1|-1|0\n");
        sb.append("G|1\n");
        for (long cl = 1; cl <= FOLD_CL; cl++) {
            sb.append("B|").append(beacon(cl)).append('|').append(cl).append('|')
                    .append(cl / SLOTS).append('|').append(cl % SLOTS == 0 ? '1' : '0').append('\n');
        }
        sb.append("C|").append(STAKE).append('|').append(STAKE_CL).append('|')
                .append(beacon(STAKE_CL)).append('\n');
        sb.append("C|").append(EXIT).append('|').append(EXIT_CL).append('|')
                .append(beacon(EXIT_CL)).append('\n');
        appendEvent(sb, event(STAKE_CL, STAKE, 'S'));
        appendEvent(sb, event(EXIT_CL, EXIT, 'X'));
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String fact(long cl) {
        return "C|1\nR|" + cl + "|" + (cl % SLOTS == 0 ? '1' : '0') + "|" + beacon(cl - 1) + "\n";
    }

    private static void putFold(VerifiedFloorFixture f, Sha256Hash checkpoint, byte[] bytes) {
        f.pos.put(AncestryCheckpointIndex.SERVICE + "/fold_"
                + Utils.HEX.encode(checkpoint.getBytes()), bytes);
    }

    /**
     * A windowed shortened fold, including the legacy third {@code seeded}
     * flag: must never answer a live read now that the unapproved seeding
     * design has been removed.
     */
    private static byte[] shortenedFold() {
        StringBuilder sb = new StringBuilder("V|1\n");
        sb.append("H|").append(beacon(TIP)).append('|').append(TIP).append("|-1|-1|0\n");
        sb.append("W|").append(WINDOW_START).append("|1\n");
        sb.append("B|").append(beacon(TIP)).append('|').append(TIP).append('|')
                .append(TIP / SLOTS).append("|1\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Legacy pre-fix windowed fold shape: a {@code V|1} row with no
     * {@code W|} line and no completeness proof, so a naive loader sees
     * {@code historyStart == 0}. Live consensus must reject it.
     */
    private static byte[] legacyWindowedFoldWithoutProof() {
        StringBuilder sb = new StringBuilder("V|1\n");
        sb.append("H|").append(beacon(TIP)).append('|').append(TIP).append("|-1|-1|0\n");
        for (long cl = WINDOW_START; cl <= TIP; cl++) {
            sb.append("B|").append(beacon(cl)).append('|').append(cl).append('|')
                    .append(cl / SLOTS).append('|').append(cl % SLOTS == 0 ? '1' : '0').append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static VerifiedFloorFixture fixture(int source, boolean withFloor, boolean withHistory)
            throws Exception {
        return fixture(source, withFloor, withHistory, 0L);
    }

    private static VerifiedFloorFixture fixture(int source, boolean withFloor, boolean withHistory,
            long eraId) throws Exception {
        VerifiedFloorFixture f = new VerifiedFloorFixture(params(), CL, CL / SLOTS, CL * SLOTS, eraId,
                beacon(CL), source,
                List.of(new FloorTerminator.BeaconRow(beacon(CL).getBytes(), CL, CL / SLOTS, true)),
                List.of(), List.of());
        if (withFloor) {
            f.seed();
        }
        for (long cl = withHistory ? FOLD_CL + 1 : CL + 1; cl <= TIP; cl++) {
            f.pos.put(BranchFacts.SERVICE + "/" + BranchFacts.key(beacon(cl)),
                    fact(cl).getBytes(StandardCharsets.UTF_8));
        }
        if (withHistory) {
            putFold(f, beacon(FOLD_CL), cumulativeFold());
        }
        BlockStoreInterface store = f.store();
        try {
            org.mockito.Mockito.when(store.getStakeBondsByBlock(STAKE)).thenReturn(List.of(
                    new StakeBond(STAKE, Sha256Hash.of("staketx".getBytes(StandardCharsets.UTF_8)),
                            0L, PUBKEY, BigInteger.TEN, 0L)));
            org.mockito.Mockito.when(store.getAllStakeDeposits()).thenReturn(List.of());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        doAnswer(inv -> {
            f.pos.put(inv.getArgument(0) + "/" + inv.getArgument(1), inv.getArgument(2));
            return null;
        }).when(store).savePosState(anyString(), anyString(), any(byte[].class));
        return f;
    }

    private static AncestryFold.BranchGeneration generation(AncestryFold fold,
            BlockStoreInterface store) throws Exception {
        return fold.derive(store).generations().stream()
                .filter(g -> STAKE.equals(g.originStakeBlock())).findFirst().orElse(null);
    }

    @Test
    void localFloorDoesNotHideStakeHistoryBelowItsWindow() throws Exception {
        assertTrue(STAKE_CL < CL - SnapshotConstants.wConfirmed(SLOTS), "stake must be pre-window");
        VerifiedFloorFixture plain = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, false, true);
        VerifiedFloorFixture floored = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, true, true);
        assertNotNull(AncestryCheckpointIndex.loadFloor(floored.store(), beacon(CL), SLOTS));

        AncestryFold expected = AncestryFold.walk(beacon(TIP), TIP, plain.store(), params());
        AncestryFold actual = AncestryFold.walk(beacon(TIP), TIP, floored.store(), params());

        AncestryFold.BranchGeneration want = generation(expected, plain.store());
        AncestryFold.BranchGeneration got = generation(actual, floored.store());
        assertNotNull(want);
        assertNotNull(got, "a local floor must not drop a stake older than its window");
        assertEquals(want.exitPosition(), got.exitPosition());
        assertEquals(want.withdrawableEpoch(), got.withdrawableEpoch());
        assertEquals(want.releaseEpoch(), got.releaseEpoch());
        assertEquals(expected.confirmedBlocks(), actual.confirmedBlocks());
        assertEquals(expected.beacons(), actual.beacons());
        assertEquals(0L, actual.historyStart(), "local floor continues to cumulative history");

        // The snapshot-root walk keeps ending at the floor window.
        AncestryFold window = AncestryFold.walkFromVerifiedFloor(beacon(TIP), TIP,
                floored.store(), params(), 0L);
        assertNull(generation(window, floored.store()));
        assertEquals(CL, window.beacons().get(0).chainlength());
        assertEquals(WINDOW_START, window.historyStart());
    }

    @Test
    void checkpointWrittenAboveALocalFloorStaysCumulative() throws Exception {
        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, true, true);
        AncestryCheckpointIndex.ensureSnapshot(beacon(TIP), TIP, -1L, SLOTS, f.store());
        AncestryCheckpointIndex.Fold saved = AncestryCheckpointIndex.load(f.store(), beacon(TIP));
        assertNotNull(saved);
        assertEquals(TIP, saved.beacons().size());
        assertTrue(saved.confirmed().containsKey(STAKE));
    }

    @Test
    void floorWithoutLowerHistoryDefersAndSnapshotRootKeepsTheWindow() throws Exception {
        for (int source : new int[] { SnapshotFloor.FLOOR_SOURCE_SNAPSHOT,
                SnapshotFloor.FLOOR_SOURCE_LOCAL }) {
            VerifiedFloorFixture f = fixture(source, true, false);
            assertThrows(TransientCheckException.class,
                    () -> AncestryFold.walk(beacon(TIP), TIP, f.store(), params()),
                    "missing lower history must defer, never fall back to the window");
            AncestryFold window = AncestryFold.walkFromVerifiedFloor(beacon(TIP), TIP,
                    f.store(), params(), 0L);
            assertTrue(window.isComplete());
            assertEquals(CL, window.beacons().get(0).chainlength());
        }
    }

    @Test
    void snapshotImportedFloorDoesNotUseOrPersistAWindowedFold() throws Exception {
        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, true, true);
        // Even a legacy seeded-looking windowed fold at the floor (W|start|1)
        // must not be trusted while C1/I3 awaits an approved design.
        StringBuilder seeded = new StringBuilder("V|1\n");
        seeded.append("H|").append(beacon(CL)).append('|').append(CL).append("|")
                .append(CL / SLOTS).append('|').append(CL / SLOTS - 1).append("|1\n");
        seeded.append("W|").append(WINDOW_START).append("|1\n");
        seeded.append("B|").append(beacon(CL)).append('|').append(CL).append('|')
                .append(CL / SLOTS).append("|1\n");
        putFold(f, beacon(CL), seeded.toString().getBytes(StandardCharsets.UTF_8));

        assertThrows(TransientCheckException.class,
                () -> AncestryFold.walk(beacon(TIP), TIP, f.store(), params()),
                "an imported floor must defer, never decide with a windowed/seeded fold");
        // Snapshot-root readers still get the verified floor window.
        AncestryFold window = AncestryFold.walkFromVerifiedFloor(beacon(TIP), TIP,
                f.store(), params(), 0L);
        assertTrue(window.isComplete());
        assertEquals(WINDOW_START, window.historyStart());
        // A windowed result is never persisted as a cumulative checkpoint.
        assertFalse(AncestryCheckpointIndex.ensureSnapshot(beacon(TIP), TIP, -1L, SLOTS,
                f.store()));
        assertNull(AncestryCheckpointIndex.load(f.store(), beacon(TIP)));
    }

    @Test
    void shortenedPersistedCheckpointIsIgnoredByLiveWalk() throws Exception {
        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, true, true);
        putFold(f, beacon(TIP), shortenedFold());
        AncestryFold fold = AncestryFold.walk(beacon(TIP), TIP, f.store(), params());
        assertTrue(fold.isComplete());
        assertEquals(0L, fold.historyStart(),
                "live walk must continue to cumulative history, not return the shortened fold");
        assertNotNull(generation(fold, f.store()));
        assertTrue(fold.confirmedBlocks().containsKey(STAKE));
    }

    @Test
    void legacyWindowedFoldWithoutCompletenessProofIsIgnoredByLiveWalk() throws Exception {
        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, true, true);
        putFold(f, beacon(TIP), legacyWindowedFoldWithoutProof());
        AncestryCheckpointIndex.Fold legacy = AncestryCheckpointIndex.load(f.store(), beacon(TIP));
        assertNotNull(legacy);
        assertFalse(legacy.usableForLiveConsensus(),
                "a legacy V|1 fold with no completeness proof must never be a live checkpoint");

        AncestryFold fold = AncestryFold.walk(beacon(TIP), TIP, f.store(), params());
        assertTrue(fold.isComplete());
        assertEquals(0L, fold.historyStart(),
                "live walk must continue to cumulative history, not return the legacy row");
        assertTrue(fold.completeHistory());
        assertNotNull(generation(fold, f.store()));
        assertTrue(fold.confirmedBlocks().containsKey(STAKE));
    }

    @Test
    void completeCumulativeFoldCarriesCompletenessProof() throws Exception {
        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, true, true);
        assertTrue(AncestryCheckpointIndex.ensureSnapshot(beacon(TIP), TIP, -1L, SLOTS,
                f.store()));
        AncestryCheckpointIndex.Fold saved = AncestryCheckpointIndex.load(f.store(), beacon(TIP));
        assertNotNull(saved);
        assertTrue(saved.completeHistory());
        assertTrue(saved.usableForLiveConsensus());
        byte[] raw = f.pos.get(AncestryCheckpointIndex.SERVICE + "/fold_"
                + Utils.HEX.encode(beacon(TIP).getBytes()));
        assertNotNull(raw);
        String text = new String(raw, StandardCharsets.UTF_8);
        assertTrue(text.startsWith("V|2\n") && text.contains("\nG|1\n"),
                "a genuinely cumulative fold must carry the V2 completeness proof");
    }

    @Test
    void ensureSnapshotDoesNotWriteCompletenessProofForWindowedFold() throws Exception {
        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, true, true);
        AncestryFold window = AncestryFold.walkFromVerifiedFloor(beacon(TIP), TIP,
                f.store(), params(), 0L);
        assertTrue(window.historyStart() > 0L);
        assertFalse(window.completeHistory(),
                "a floor-window fold must not claim complete history");
        assertFalse(AncestryCheckpointIndex.ensureSnapshot(beacon(TIP), TIP, -1L, SLOTS,
                f.store()));
        assertNull(f.pos.get(AncestryCheckpointIndex.SERVICE + "/fold_"
                + Utils.HEX.encode(beacon(TIP).getBytes())));
        assertNull(AncestryCheckpointIndex.load(f.store(), beacon(TIP)));
    }

    @Test
    void legacyWindowedFoldWithoutCompletenessProofIsIgnoredByFinalityScan()
            throws Exception {
        // No verified floor: the walk reaches the cumulative checkpoint at
        // FOLD_CL, so only the checked-in fold can falsely claim finality.
        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, false, true);
        StringBuilder legacy = new StringBuilder("V|1\nH|" + beacon(TIP) + "|" + TIP
                + "|5|5|1\n");
        for (long cl = WINDOW_START; cl <= TIP; cl++) {
            legacy.append("B|").append(beacon(cl)).append('|').append(cl).append('|')
                    .append(cl / SLOTS).append('|').append(cl % SLOTS == 0 ? '1' : '0')
                    .append('\n');
        }
        putFold(f, beacon(TIP), legacy.toString().getBytes(StandardCharsets.UTF_8));
        CasperService.AncestryFinality fin = CasperService.finalityOnAncestry(beacon(TIP),
                TIP, f.store(), SLOTS, TIP / SLOTS);
        assertFalse(fin.complete,
                "a legacy unproven fold must not be used as a finality checkpoint");
        assertEquals(-1L, fin.highestFinalizedEpoch);
    }

    @Test
    void snapshotRootDoesNotTrustAnUnverifiedFloor() throws Exception {
        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, true, true);
        f.pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY,
                "corrupt-floor".getBytes(StandardCharsets.UTF_8));
        assertThrows(TransientCheckException.class,
                () -> AncestryFold.walkFromVerifiedFloor(beacon(TIP), TIP, f.store(), params(), 0L));
    }

    @Test
    void snapshotImportDoesNotSeedPreWindowHistory() throws Exception {
        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, true, false);
        // Pre-window confirmation ledgers present after import (full-state rows).
        f.pos.put(StakeService.STAKE_CONFIRMATION_SERVICE + "/" + STAKE + ":"
                        + beacon(STAKE_CL),
                Long.toString(STAKE_CL).getBytes(StandardCharsets.UTF_8));
        f.pos.put(StakeService.EXIT_LEDGER_SERVICE + "/" + Utils.HEX.encode(PUBKEY) + ":"
                        + beacon(EXIT_CL),
                ((EXIT_CL - 1L) + ":gen").getBytes(StandardCharsets.UTF_8));
        // No seeding happens on import completion while C1/I3 is unapproved.
        assertNull(AncestryCheckpointIndex.load(f.store(), beacon(CL)),
                "import must not write a seeded fold without an approved design");
        assertThrows(TransientCheckException.class,
                () -> AncestryFold.walk(beacon(TIP), TIP, f.store(), params()),
                "an imported node must defer rather than decide with a short history");
        assertFalse(AncestryCheckpointIndex.ensureSnapshot(beacon(TIP), TIP, -1L, SLOTS,
                f.store()));
        assertNull(AncestryCheckpointIndex.load(f.store(), beacon(TIP)));
    }

    @Test
    void storeConfiguredEraIsThreadedIntoLiveFoldAndEnsureSnapshot() throws Exception {
        VerifiedFloorFixture mismatch = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, true, true, 7L);
        mismatch.snapshotExpectedEraId = 0L;
        assertThrows(TransientCheckException.class,
                () -> AncestryFold.walk(beacon(TIP), TIP, mismatch.store(), params()),
                "an explicit/configured era mismatch must fail closed");

        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, true, true, 7L);
        f.snapshotExpectedEraId = 7L;
        AncestryFold fold = AncestryFold.walk(beacon(TIP), TIP, f.store(), params());
        assertTrue(fold.isComplete());
        assertNotNull(generation(fold, f.store()));
        AncestryFold branch = StakeService.branchFoldFor(beacon(TIP), f.store());
        assertTrue(branch.isComplete());

        AncestryCheckpointIndex.ensureSnapshot(beacon(TIP), TIP, -1L, SLOTS, f.store());
        assertNotNull(AncestryCheckpointIndex.load(f.store(), beacon(TIP)),
                "era-N verified floor must let ensureSnapshot record its cumulative fold");
    }

    @Test
    void slotServiceSeatBasisWalkUsesStoreConfiguredEra() throws Exception {
        VerifiedFloorFixture mismatch = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, true, true, 7L);
        mismatch.snapshotExpectedEraId = 0L;
        wireSeatAnchor(mismatch);
        assertThrows(TransientCheckException.class,
                () -> SlotService.seatValidatorsForEpoch(0L, beacon(TIP), mismatch.store(), SLOTS),
                "seat basis walk must fail closed on an era mismatch");

        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, true, true, 7L);
        f.snapshotExpectedEraId = 7L;
        wireSeatAnchor(f);
        assertTrue(SlotService.seatValidatorsForEpoch(0L, beacon(TIP), f.store(), SLOTS).isEmpty(),
                "an era-N node must read its verified floor when seating validators");
    }

    private static void wireSeatAnchor(VerifiedFloorFixture f) throws Exception {
        f.rewardChainlength.put(beacon(TIP), TIP);
        Transaction tx = new Transaction(params());
        tx.setData(new RewardInfo(beacon(TIP - 1L), new HashSet<>(), TIP).toByteArray());
        Block anchor = mock(Block.class);
        when(anchor.getHash()).thenReturn(beacon(TIP));
        when(anchor.getBlockType()).thenReturn(BlockType.BLOCKTYPE_BEACON);
        when(anchor.getTransactions()).thenReturn(List.of(tx));
        when(f.store().get(beacon(TIP))).thenReturn(anchor);
        when(f.store().getActiveStakeDepositsOnAncestry(0L, beacon(TIP))).thenReturn(List.of());
    }

    @Test
    void unreadableLowerHistoryDefersInsteadOfFallingBackToTheWindow() throws Exception {
        VerifiedFloorFixture f = fixture(SnapshotFloor.FLOOR_SOURCE_LOCAL, true, true);
        doThrow(new BlockStoreException("db down")).when(f.store())
                .getPosState(BranchFacts.SERVICE, BranchFacts.key(beacon(CL - 5)));
        assertThrows(TransientCheckException.class,
                () -> AncestryFold.walk(beacon(TIP), TIP, f.store(), params()));
    }
}
